package bms.player.beatoraja;

import java.util.Arrays;

import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.badlogic.gdx.Gdx;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinUser;

/**
 * Low-latency V-Sync (Windows only).
 * <p>
 * With V-Sync on, the driver lets the game queue several frames ahead of the display. The game renders a frame
 * right after the previous one was handed over, so a frame shows the notes as they were several refreshes before
 * it appears on screen (measured: 3 frames queued, 24 ms at 165 Hz).
 * <p>
 * Instead, this class starts each frame shortly before the refresh it is meant for, and starts at most one frame per
 * refresh, so no frames queue up:
 * <ul>
 * <li>A separate thread waits for the refreshes (vertical blanks) of the monitor the window is on with
 * {@code D3DKMTWaitForVerticalBlankEvent} and keeps the time of the last one and the refresh period. The thread
 * sometimes wakes up late (measured: up to 2 ms), never early, so the refresh time follows events that come earlier
 * than expected at once and later ones only slowly.</li>
 * <li>Before each frame, {@link #beforeFrame()} calls {@code glFinish()} so the previous frame is complete, picks
 * the next refresh that the frame can still make, and waits until {@link #lead} before it. The lead is the longest
 * time a frame took (until it was ready to be shown) in the last {@value #COST_FRAMES} frames, plus
 * {@value #SAFETY_MS} ms, plus what was added after missed refreshes (see below). The driver needs some time between
 * the GPU finishing a frame and the refresh (about 0.7 ms measured on an Intel Arc 140V). Frames that took longer
 * than a refresh (loading, a long pause) are left out, since they miss their refresh whatever the lead.</li>
 * <li>When the GPU finished a frame is read from an OpenGL timestamp query written right after the frame
 * ({@link GpuTimer}), not from when {@code glFinish()} returns, since that differs between drivers.</li>
 * <li>Some drivers make {@code glFinish()} wait until the previous frame is on screen (the GeForce GTX 1070 tested).
 * This is detected ({@link ShownDetector}), and then whether a frame was shown at its refresh is known: a frame that
 * missed it is seen directly. When now and then a frame missed its refresh although it was ready at least
 * {@value #LATE_MARGIN_MS} ms before it, the driver needs more time, and the lead is raised ({@link ExtraSafety}). It is
 * lowered again after a while without such frames. With such drivers, no frames can be queued, so a wait in
 * {@code glfwSwapBuffers} does not leave a refresh out, and the next refresh is tried even when {@code glFinish()}
 * returned too late for the lead: it returns a little after the refresh, and with a long lead the next frame would
 * otherwise miss every other refresh.</li>
 * <li>With drivers that do not wait (the Intel Arc 140V measured), a frame that was ready less than
 * {@value #LATE_MARGIN_MS} ms before its refresh counts as late, since it may be shown one refresh later.</li>
 * <li>When the window is not fullscreen, Windows' compositor builds an image of the desktop after each refresh and
 * shows it at the next one, so frames are shown one refresh after the refresh they are timed for. The previous
 * frame is waited for with a fence instead of {@code glFinish()}: with a driver whose {@code glFinish()} waits until
 * the frame is shown, that would be one refresh late, and the next frame could only aim for the refresh after.
 * In fullscreen with such a driver, frames that keep being shown one refresh late are taken as going through the
 * compositor too (an overlay, for example).</li>
 * <li>After a late or missed frame, the next frame skips that refresh. Otherwise two frames would be meant for the
 * same refresh and one would stay queued.</li>
 * <li>When pacing starts, {@value #DRAIN_REFRESHES} refreshes are skipped so that frames queued before are shown.
 * If {@code glfwSwapBuffers} has to wait, frames are still queued, and one refresh is skipped.</li>
 * </ul>
 * V-Sync stays on, so a frame that is late is shown one refresh later instead of tearing. While frames are held back,
 * libGDX's frame rate limit (Max FPS) is turned off. When the refresh times are not known (no refresh seen yet, or
 * none for a while), frames are not held back and Max FPS applies again, which is plain V-Sync.
 * <p>
 * Every {@value #SUMMARY_SECONDS} s while frames are held back, a summary is logged: at INFO when there were late,
 * missed or queued frames, otherwise at DEBUG.
 * <p>
 * Only for the render thread.
 */
final class LowLatencyVsync {

	private static final Logger logger = LoggerFactory.getLogger(LowLatencyVsync.class);

	/** number of frames whose cost is used for the lead (about 3 s at 165 Hz) */
	static final int COST_FRAMES = 512;
	/** time added to the longest frame cost */
	static final double SAFETY_MS = 2.0;
	private static final long SAFETY_NS = (long) (SAFETY_MS * 1_000_000);
	/**
	 * a frame that was ready less than this before its refresh counts as late, unless whether it was shown at its
	 * refresh is known
	 */
	static final double LATE_MARGIN_MS = 1.0;
	private static final long LATE_MARGIN_NS = (long) (LATE_MARGIN_MS * 1_000_000);
	/** how long before its refresh a frame has to be ready to tell whether glFinish() waited for it to be shown */
	private static final long READY_EARLY_NS = 500_000;
	/** glFinish() returning later than this before the refresh counts as returning at the refresh */
	private static final long AT_REFRESH_NS = 200_000;
	/** how often a summary is logged */
	static final int SUMMARY_SECONDS = 30;
	/** of the last {@value RecentMisses#SIZE} frames seen being shown, this many shown one refresh late: compositor */
	static final int COMPOSITED_MISSES = 24;
	/** of the last {@value RecentMisses#SIZE} frames seen being shown, at most this many missed to raise the lead */
	static final int SPORADIC_MISSES = 4;
	/** refreshes skipped when pacing starts */
	static final int DRAIN_REFRESHES = 3;
	private static final long MIN_LEAD_NS = 1_000_000;
	/** number of refresh intervals the period is the median of */
	private static final int PERIOD_SAMPLES = 15;
	/** how often the render thread checks which monitor the window is on */
	private static final long MONITOR_CHECK_NS = 500_000_000L;

	private final HWND hwnd;
	/** Max FPS, used while frames are not held back */
	private final int maxFps;
	private final Thread vblankThread;
	private volatile boolean running = true;
	/** GDI device name of the monitor the window is on, read by the refresh thread */
	private volatile String device;
	/** System.nanoTime() of the last refresh (smoothed), 0 when not known */
	private volatile long lastVblank;
	/** refresh period in ns, 0 when not known */
	private volatile long period;

	// render thread only
	private WinUser.HMONITOR monitor;
	private long monitorCheck;
	private long frameStart;
	private long renderEnd;
	/** refresh the current frame is meant for, 0 when the frame was not held back */
	private long target;
	private final long[] costs = new long[COST_FRAMES];
	private int costIndex;
	private int costCount;
	private boolean paced;
	/** null when the OpenGL context has no timestamp queries */
	private GpuTimer gpu;
	private final ShownDetector shown = new ShownDetector();
	private final ExtraSafety extraSafety = new ExtraSafety();
	private final RecentMisses recentMisses = new RecentMisses();
	/** GL 3.2 sync objects available */
	private boolean syncSupported;
	/** fence after the previous frame, 0 when none */
	private long fence;
	/** 1 when the window was fullscreen at the last frame, 0 when not, -1 before the first frame */
	private int wasFullscreen = -1;
	/** in fullscreen, frames kept being shown one refresh late: they go through the compositor */
	private boolean compositedFallback;
	/** whether the frame being rendered, and the one before it, went through the compositor */
	private boolean frameComposited;
	private boolean prevComposited;

	// summary since summaryStart
	private long summaryStart;
	private int summaryFrames;
	/** frames longer than a refresh, left out of summaryLongest and summaryLeast like they are of the lead */
	private int summarySlow;
	private int summaryLate;
	private int summaryMissed;
	private int summaryQueued;
	private long summaryLongest;
	private long summaryLeast = Long.MAX_VALUE;

	private LowLatencyVsync(HWND hwnd, int maxFps) {
		this.hwnd = hwnd;
		this.maxFps = maxFps;
		gpu = GpuTimer.create();
		if (gpu == null) {
			logger.info("Low-latency V-Sync: no OpenGL timestamp queries, the GPU time of a frame is taken from glFinish()");
		}
		try {
			final GLCapabilities caps = GL.getCapabilities();
			syncSupported = caps.glFenceSync != 0 && caps.glClientWaitSync != 0 && caps.glDeleteSync != 0;
		} catch (Throwable e) {
			syncSupported = false;
		}
		checkMonitor(System.nanoTime());
		vblankThread = new Thread(this::waitForVblanks, "Low-latency V-Sync");
		vblankThread.setDaemon(true);
		vblankThread.setPriority(Thread.MAX_PRIORITY);
		vblankThread.start();
	}

	/**
	 * @param glfwWindow GLFW window handle
	 * @param maxFps Max FPS, used while frames are not held back
	 * @return null when not available (not Windows, or setup failed)
	 */
	static LowLatencyVsync create(long glfwWindow, int maxFps) {
		if (!Platform.isWindows()) {
			return null;
		}
		try {
			final long h = GLFWNativeWin32.glfwGetWin32Window(glfwWindow);
			if (h == 0) {
				logger.warn("Low-latency V-Sync unavailable: no window handle");
				return null;
			}
			// loads gdi32.dll now, so a failure falls back to plain V-Sync here
			Kmt.INSTANCE.hashCode();
			return new LowLatencyVsync(new HWND(new Pointer(h)), maxFps);
		} catch (Throwable e) {
			logger.warn("Low-latency V-Sync unavailable: {}", e.toString());
			return null;
		}
	}

	/**
	 * Call right before the frame is rendered. May wait for up to about four refresh periods when frames start to
	 * be held back, otherwise up to about two.
	 */
	void beforeFrame() {
		final boolean fullscreen = Gdx.graphics.isFullscreen();
		if ((fullscreen ? 1 : 0) != wasFullscreen) {
			wasFullscreen = fullscreen ? 1 : 0;
			compositedFallback = false;
			recentMisses.clear();
			if (fullscreen) {
				logger.info("Low-latency V-Sync: fullscreen, frames are timed to be shown at the refresh they are ready before");
			} else {
				logger.info("Low-latency V-Sync: not fullscreen, so Windows composites the frames; they are shown one refresh after the refresh they are timed for");
			}
		}
		prevComposited = frameComposited;
		frameComposited = !fullscreen || compositedFallback;

		final long finishStart = System.nanoTime();
		// whether this wait was glFinish(), which some drivers make wait until the previous frame is shown
		final boolean usedFinish = fence == 0;
		if (fence != 0) {
			// the previous frame went through the compositor: wait for its GPU work only
			GL32C.glClientWaitSync(fence, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, 100_000_000L);
			GL32C.glDeleteSync(fence);
			fence = 0;
		} else {
			Gdx.gl.glFinish();
		}
		final long now = System.nanoTime();
		checkMonitor(now);
		final long gpuDone = gpu != null ? gpu.read(frameStart, now) : 0;

		final long p = period;
		final long v = lastVblank;
		final boolean known = p > 0 && v > 0 && now - v < 4 * p;
		// When the previous frame was ready to be shown: it was handed over in glfwSwapBuffers(), before finishStart,
		// and its GPU work was done (the timestamp after the frame). When the wait took time, it ended once the GPU
		// had also done what the driver adds after the frame (measured on the Arc 140V: up to 0.7 ms after the
		// timestamp); except when glFinish() waits until the frame is shown, which ends at the refresh.
		long ready = Math.max(finishStart, gpuDone);
		final boolean waitedForShown = usedFinish
				&& (shown.isKnown() || (target != 0 && returnedAtRefresh(now, target) && gpuDone != 0));
		if (now - finishStart > 200_000 && !waitedForShown) {
			ready = Math.max(ready, now);
		}
		// glfwSwapBuffers() waited: frames are queued
		final boolean queued = finishStart - renderEnd > Math.max(1_000_000, p / 4);
		final long cost = ready - frameStart;
		// Left out: frames that took longer than a refresh, which miss it whatever the lead, and frames whose cost
		// includes a wait in glfwSwapBuffers().
		if (frameStart != 0 && known && !queued && cost <= p) {
			costs[costIndex] = cost;
			costIndex = (costIndex + 1) % COST_FRAMES;
			costCount = Math.min(costCount + 1, COST_FRAMES);
		}
		if (!known) {
			if (paced) {
				logger.info("Low-latency V-Sync: refresh times not known, frames are not held back");
				paced = false;
				Gdx.graphics.setForegroundFPS(maxFps);
			}
			target = 0;
			frameStart = now;
			return;
		}
		int skip = 0;
		if (!paced) {
			logger.info("Low-latency V-Sync active ({} Hz)", String.format("%.2f", 1e9 / p));
			paced = true;
			// frames are timed by the refreshes now
			Gdx.graphics.setForegroundFPS(0);
			skip = DRAIN_REFRESHES;
		} else if (target != 0) {
			final boolean late;
			// glFinish() waited until the previous frame was shown
			final boolean seen = !prevComposited && usedFinish && shown.isKnown();
			if (!prevComposited) {
				// only frames ready well before their refresh tell whether glFinish() waited until they were shown
				if (usedFinish && gpuDone != 0 && ready < target - READY_EARLY_NS
						&& shown.update(returnedAtRefresh(now, target))) {
					if (shown.isKnown()) {
						logger.info("Low-latency V-Sync: glFinish() waits until a frame is shown, so missed refreshes are seen");
					} else {
						logger.info("Low-latency V-Sync: glFinish() does not wait until a frame is shown; frames ready less than {} ms before their refresh count as late",
								LATE_MARGIN_MS);
					}
				}
			}
			if (seen) {
				// glFinish() returned when the previous frame was shown
				late = missedRefresh(now, target, p);
				// only frames that were ready in time tell about the driver or the compositor; a slow frame misses
				// its refresh anyway
				recentMisses.add(late && target - ready >= LATE_MARGIN_NS);
				if (late) {
					summaryMissed++;
					missed(now, target - ready);
				}
			} else {
				// may not have been ready in time: then it is shown one refresh later
				late = ready > target - LATE_MARGIN_NS;
				if (late) {
					summaryLate++;
				}
			}
			if (queued) {
				summaryQueued++;
			}
			// When glFinish() waits until frames are shown, no frames can be queued, so a wait in glfwSwapBuffers()
			// (or in what runs between frames) is no reason to leave a refresh out.
			if (late || (queued && !seen)) {
				skip = 1;
			}
			summaryFrames++;
			if (cost <= p) {
				summaryLongest = Math.max(summaryLongest, cost);
				summaryLeast = Math.min(summaryLeast, target - ready);
			} else {
				summarySlow++;
			}
		}
		if (extraSafety.quiet(now)) {
			logger.info("Low-latency V-Sync: no missed refreshes for a while; the added lead is now {} ms",
					String.format("%.1f", extraSafety.get() / 1e6));
		}
		final long lead = lead(p);
		summary(now, p, lead);
		// When glFinish() waits until frames are shown, it returns a little after the refresh, which with a long lead
		// can already be past the lead before the next refresh; that refresh would be left out every time (half the
		// refresh rate on a GTX 1070 in the select screen). A missed refresh is seen with such drivers, so the next
		// refresh is tried as long as 1 ms (MIN_LEAD_NS) is left, starting the frame right away.
		final boolean tryLate = !frameComposited && shown.isKnown();
		target = targetVblank(now, v, p, tryLate ? Math.min(lead, MIN_LEAD_NS) : lead, target, skip);
		waitUntil(target - lead);
		frameStart = System.nanoTime();
	}

	/** A frame seen being shown missed its refresh; {@code margin}: how long before the refresh it was ready. */
	private void missed(long now, long margin) {
		if (recentMisses.count() >= COMPOSITED_MISSES) {
			// nearly every frame is shown a refresh late: they go through the compositor
			compositedFallback = true;
			recentMisses.clear();
			extraSafety.reset();
			logger.info("Low-latency V-Sync: frames keep being shown one refresh late, so Windows composites them; they are timed as when not fullscreen until the display mode changes");
		} else if (recentMisses.count() <= SPORADIC_MISSES && margin >= LATE_MARGIN_NS && extraSafety.missed(now)) {
			logger.info("Low-latency V-Sync: frames ready {} ms before their refresh were not shown at it; the added lead is now {} ms",
					String.format("%.2f", margin / 1e6), String.format("%.1f", extraSafety.get() / 1e6));
		}
	}

	/** Call right after the frame was rendered, before the buffers are swapped. */
	void afterFrame() {
		renderEnd = System.nanoTime();
		if (gpu != null) {
			gpu.mark();
		}
		if (frameComposited && syncSupported) {
			fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		}
	}

	/** Call on the render thread. */
	void dispose() {
		running = false;
		if (gpu != null) {
			gpu.dispose();
			gpu = null;
		}
		if (fence != 0) {
			GL32C.glDeleteSync(fence);
			fence = 0;
		}
	}

	/** time before the refresh at which a frame starts */
	long lead(long period) {
		long max = 0;
		for (int i = 0; i < costCount; i++) {
			max = Math.max(max, costs[i]);
		}
		return Math.max(MIN_LEAD_NS, Math.min(max + SAFETY_NS + extraSafety.get(), period - 500_000));
	}

	/** glFinish() returned at (or after) the refresh the previous frame was meant for */
	static boolean returnedAtRefresh(long returned, long target) {
		return returned > target - AT_REFRESH_NS;
	}

	/** glFinish(), which waits until the previous frame is shown, returned one refresh or more after its target */
	static boolean missedRefresh(long returned, long target, long period) {
		return returned > target + period / 2;
	}

	private void summary(long now, long p, long lead) {
		if (summaryStart == 0) {
			summaryStart = now;
			return;
		}
		if (now - summaryStart < SUMMARY_SECONDS * 1_000_000_000L) {
			return;
		}
		final boolean problems = summaryLate + summaryMissed + summaryQueued > 0;
		if (summaryFrames > 0 && (problems || logger.isDebugEnabled())) {
			final String text = String.format(
					"Low-latency V-Sync, last %d s: %d frames at %.2f Hz%s, lead %.2f ms; longest frame %.2f ms, least time from a frame being ready to its refresh %s ms (%d frames longer than a refresh left out); %d late, %d missed, %d queued; frames seen being shown: %s",
					(now - summaryStart) / 1_000_000_000L, summaryFrames, 1e9 / p, frameComposited ? " through the compositor" : "",
					lead / 1e6, summaryLongest / 1e6,
					summaryLeast == Long.MAX_VALUE ? "-" : String.format("%.2f", summaryLeast / 1e6), summarySlow,
					summaryLate, summaryMissed, summaryQueued, shown.isKnown() ? "yes" : "no");
			if (problems) {
				logger.info(text);
			} else {
				logger.debug(text);
			}
		}
		summaryStart = now;
		summaryFrames = summarySlow = summaryLate = summaryMissed = summaryQueued = 0;
		summaryLongest = 0;
		summaryLeast = Long.MAX_VALUE;
	}

	/**
	 * Returns the refresh the next frame is meant for: the first refresh after {@code vblank} that is at least
	 * {@code lead} after {@code now}, and at least {@code 1 + skip} refreshes after {@code previous} (or {@code skip}
	 * refreshes later than that when there is no previous frame).
	 *
	 * @param now current time
	 * @param vblank time of a recent refresh
	 * @param period refresh period
	 * @param lead how long before the refresh the frame has to start
	 * @param previous refresh the previous frame was meant for, 0 when none
	 * @param skip refreshes to leave out after {@code previous}
	 */
	static long targetVblank(long now, long vblank, long period, long lead, long previous, int skip) {
		long t = vblank + period;
		while (t - lead < now) {
			t += period;
		}
		if (previous != 0) {
			// refresh times are measured, so compare with half a period of tolerance
			final long earliest = previous + (1 + skip) * period - period / 2;
			while (t < earliest) {
				t += period;
			}
		} else {
			t += skip * period;
		}
		return t;
	}

	private static void waitUntil(long time) {
		// Thread.sleep(1) can take up to 2 ms on Windows, so spin for the rest
		while (time - System.nanoTime() > 2_000_000) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				return;
			}
		}
		while (time - System.nanoTime() > 0) {
			Thread.onSpinWait();
		}
	}

	private void checkMonitor(long now) {
		if (monitor != null && now - monitorCheck < MONITOR_CHECK_NS) {
			return;
		}
		monitorCheck = now;
		final WinUser.HMONITOR m = User32.INSTANCE.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST);
		if (m == null || (monitor != null && m.equals(monitor))) {
			return;
		}
		final WinUser.MONITORINFOEX info = new WinUser.MONITORINFOEX();
		if (!User32.INSTANCE.GetMonitorInfo(m, info).booleanValue()) {
			return;
		}
		monitor = m;
		device = Native.toString(info.szDevice);
	}

	/** refresh thread */
	private void waitForVblanks() {
		try {
			waitForVblanksLoop();
		} catch (Throwable e) {
			logger.warn("Low-latency V-Sync stopped: {}", e.toString());
		}
		lastVblank = 0;
		period = 0;
	}

	private void waitForVblanksLoop() {
		final long[] intervals = new long[PERIOD_SAMPLES];
		final long[] sorted = new long[PERIOD_SAMPLES];
		// device whose failure was logged, so that it is logged once
		String failed = null;
		while (running) {
			final String dev = device;
			if (dev == null) {
				sleep(100);
				continue;
			}
			final Kmt.OpenAdapter open = new Kmt.OpenAdapter();
			final char[] name = dev.toCharArray();
			System.arraycopy(name, 0, open.DeviceName, 0, Math.min(name.length, open.DeviceName.length - 1));
			int r = Kmt.INSTANCE.D3DKMTOpenAdapterFromGdiDisplayName(open);
			if (r != 0) {
				if (!dev.equals(failed)) {
					logger.warn("Low-latency V-Sync: cannot open the display adapter of {} (0x{})", dev, Integer.toHexString(r));
					failed = dev;
				}
				lastVblank = 0;
				sleep(1000);
				continue;
			}
			final Kmt.WaitForVblank wait = new Kmt.WaitForVblank();
			wait.hAdapter = open.hAdapter;
			wait.VidPnSourceId = open.VidPnSourceId;
			wait.write();
			long prev = 0;
			long phase = 0;
			int index = 0;
			int count = 0;
			while (running && dev.equals(device)) {
				r = Kmt.INSTANCE.D3DKMTWaitForVerticalBlankEvent(wait);
				final long now = System.nanoTime();
				if (r != 0) {
					if (!dev.equals(failed)) {
						logger.warn("Low-latency V-Sync: waiting for a refresh of {} failed (0x{})", dev, Integer.toHexString(r));
						failed = dev;
					}
					break;
				}
				if (prev != 0) {
					intervals[index] = now - prev;
					index = (index + 1) % PERIOD_SAMPLES;
					count = Math.min(count + 1, PERIOD_SAMPLES);
					if (count == PERIOD_SAMPLES) {
						System.arraycopy(intervals, 0, sorted, 0, PERIOD_SAMPLES);
						Arrays.sort(sorted);
						period = sorted[PERIOD_SAMPLES / 2];
					}
				}
				prev = now;
				phase = nextPhase(phase, now, period);
				lastVblank = phase;
			}
			lastVblank = 0;
			period = 0;
			final Kmt.CloseAdapter close = new Kmt.CloseAdapter();
			close.hAdapter = open.hAdapter;
			Kmt.INSTANCE.D3DKMTCloseAdapter(close);
			if (running && dev.equals(device)) {
				sleep(100);
			}
		}
	}

	/**
	 * Returns the time of the refresh that just happened.
	 *
	 * @param phase time of an earlier refresh, 0 when none
	 * @param event when the refresh thread woke up for this refresh
	 * @param period refresh period, 0 when not known yet
	 */
	static long nextPhase(long phase, long event, long period) {
		if (phase == 0 || period == 0) {
			return event;
		}
		final long predicted = phase + Math.max(1, Math.round((double) (event - phase) / period)) * period;
		final long error = event - predicted;
		return error < 0 ? event : predicted + error / 16;
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
		}
	}

	/**
	 * Reads when the GPU finished a frame, with an OpenGL timestamp query written right after the frame. The GPU time
	 * is turned into {@code System.nanoTime()} by reading both clocks together after {@code glFinish()}.
	 */
	static final class GpuTimer {
		/** timestamps outside their frame; after this many, and over 10 % of the frames, they are not used */
		private static final int MAX_BAD = 50;

		private int query;
		private boolean marked;
		/** System.nanoTime() minus GL time */
		private long offset;
		/** half the time the reading that offset is from took */
		private long offsetError = Long.MAX_VALUE;
		private long offsetTime;
		private int good;
		private int bad;

		private GpuTimer(int query) {
			this.query = query;
		}

		/** @return null when the current OpenGL context has no timestamp queries */
		static GpuTimer create() {
			try {
				final GLCapabilities caps = GL.getCapabilities();
				if (caps.glQueryCounter == 0 || caps.glGetQueryObjecti64v == 0 || caps.glGetInteger64v == 0) {
					return null;
				}
				return new GpuTimer(GL15C.glGenQueries());
			} catch (Throwable e) {
				logger.warn("Low-latency V-Sync: OpenGL timestamp queries unavailable: {}", e.toString());
				return null;
			}
		}

		/** Call right after the frame was rendered. */
		void mark() {
			if (query != 0) {
				GL33C.glQueryCounter(query, GL33C.GL_TIMESTAMP);
				marked = true;
			}
		}

		/**
		 * Call after {@code glFinish()}.
		 *
		 * @param frameStart when the marked frame started, 0 when not known
		 * @param now when {@code glFinish()} returned
		 * @return {@code System.nanoTime()} at which the GPU finished the marked frame, 0 when not known
		 */
		long read(long frameStart, long now) {
			if (query == 0) {
				return 0;
			}
			calibrate();
			if (!marked) {
				return 0;
			}
			marked = false;
			if (GL15C.glGetQueryObjecti(query, GL15C.GL_QUERY_RESULT_AVAILABLE) == 0) {
				return 0;
			}
			final long done = GL33C.glGetQueryObjecti64(query, GL15C.GL_QUERY_RESULT) + offset;
			// the frame started before the GPU finished it, and glFinish() returned after that
			if ((frameStart != 0 && done < frameStart - 200_000) || done > now + 200_000) {
				bad++;
				if (bad >= MAX_BAD && bad * 10 > good) {
					logger.warn("Low-latency V-Sync: OpenGL timestamps do not match the frames ({} of {}), the GPU time of a frame is taken from glFinish()",
							bad, bad + good);
					dispose();
				}
				return 0;
			}
			good++;
			return done;
		}

		private void calibrate() {
			final long t0 = System.nanoTime();
			final long gl = GL32C.glGetInteger64(GL33C.GL_TIMESTAMP);
			final long t1 = System.nanoTime();
			// Keep the reading that took the least time. Start over every second, so that a difference in the speed
			// of the two clocks does not add up.
			if (t1 - offsetTime > 1_000_000_000L) {
				offsetError = Long.MAX_VALUE;
			}
			final long error = (t1 - t0) / 2;
			if (error < offsetError) {
				offset = t0 + error - gl;
				offsetError = error;
				offsetTime = t1;
			}
		}

		void dispose() {
			if (query != 0) {
				GL15C.glDeleteQueries(query);
				query = 0;
			}
		}
	}

	/**
	 * Tells whether {@code glFinish()} waits until the previous frame is shown: then it keeps returning at the refresh
	 * the frame was meant for, although the frame was ready well before it.
	 */
	static final class ShownDetector {
		private double share;
		private boolean known;

		boolean isKnown() {
			return known;
		}

		/**
		 * @param atRefresh {@code glFinish()} returned at the refresh, for a frame that was ready well before it
		 * @return true when {@link #isKnown()} changed
		 */
		boolean update(boolean atRefresh) {
			// share of the recent frames (about the last 50) for which glFinish() returned at the refresh
			share = share * 0.98 + (atRefresh ? 0.02 : 0);
			if (!known && share > 0.9) {
				known = true;
				return true;
			}
			if (known && share < 0.5) {
				known = false;
				return true;
			}
			return false;
		}
	}

	/**
	 * Time added to the lead after frames were not shown at their refresh although they were ready
	 * {@value #LATE_MARGIN_MS} ms or more before it. One such frame can have another cause (another program, a switch
	 * of the display mode), so the lead is raised by {@value #STEP_MS} ms after two such frames within
	 * {@value #WINDOW_SECONDS} s, up to {@value #MAX_MS} ms. After {@value #QUIET_SECONDS} s without such a frame and
	 * without a change, it is lowered by {@value #STEP_MS} ms again.
	 */
	static final class ExtraSafety {
		static final double STEP_MS = 0.5;
		static final double MAX_MS = 4.0;
		static final int WINDOW_SECONDS = 30;
		static final int QUIET_SECONDS = 60;
		private static final long STEP_NS = (long) (STEP_MS * 1_000_000);
		private static final long MAX_NS = (long) (MAX_MS * 1_000_000);
		private static final long QUIET_NS = QUIET_SECONDS * 1_000_000_000L;

		private long value;
		/** one such frame was seen, and the next one within the window raises the lead */
		private boolean pending;
		private long lastMissed;
		private long lastChange;

		long get() {
			return value;
		}

		/** @return true when the lead was raised */
		boolean missed(long now) {
			final boolean again = pending && now - lastMissed < WINDOW_SECONDS * 1_000_000_000L;
			pending = true;
			lastMissed = now;
			if (!again || value >= MAX_NS) {
				return false;
			}
			value = Math.min(value + STEP_NS, MAX_NS);
			lastChange = now;
			// the next raise needs two more such frames
			pending = false;
			return true;
		}

		/** @return true when the lead was lowered */
		boolean quiet(long now) {
			if (value == 0 || now - lastMissed < QUIET_NS || now - lastChange < QUIET_NS) {
				return false;
			}
			value = Math.max(0, value - STEP_NS);
			lastChange = now;
			return true;
		}

		/** the misses had another cause: takes back what was added */
		void reset() {
			value = 0;
			pending = false;
		}
	}

	/** Which of the last {@value #SIZE} frames seen being shown missed their refresh. */
	static final class RecentMisses {
		static final int SIZE = 32;
		/** one bit per frame, the newest in the lowest bit */
		private int bits;

		void add(boolean missed) {
			bits = (bits << 1) | (missed ? 1 : 0);
		}

		int count() {
			return Integer.bitCount(bits);
		}

		void clear() {
			bits = 0;
		}
	}

	/** Display driver functions exported by gdi32.dll. They return an NTSTATUS, 0 on success. */
	interface Kmt extends Library {
		Kmt INSTANCE = Native.load("gdi32", Kmt.class);

		int D3DKMTOpenAdapterFromGdiDisplayName(OpenAdapter args);

		int D3DKMTWaitForVerticalBlankEvent(WaitForVblank args);

		int D3DKMTCloseAdapter(CloseAdapter args);

		/** D3DKMT_OPENADAPTERFROMGDIDISPLAYNAME */
		@Structure.FieldOrder({ "DeviceName", "hAdapter", "AdapterLuidLowPart", "AdapterLuidHighPart", "VidPnSourceId" })
		class OpenAdapter extends Structure {
			public char[] DeviceName = new char[32];
			public int hAdapter;
			public int AdapterLuidLowPart;
			public int AdapterLuidHighPart;
			public int VidPnSourceId;
		}

		/** D3DKMT_WAITFORVERTICALBLANKEVENT */
		@Structure.FieldOrder({ "hAdapter", "hDevice", "VidPnSourceId" })
		class WaitForVblank extends Structure {
			public int hAdapter;
			public int hDevice;
			public int VidPnSourceId;
		}

		/** D3DKMT_CLOSEADAPTER */
		@Structure.FieldOrder({ "hAdapter" })
		class CloseAdapter extends Structure {
			public int hAdapter;
		}
	}
}
