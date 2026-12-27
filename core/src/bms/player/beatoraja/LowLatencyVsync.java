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
import com.badlogic.gdx.graphics.GL20;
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
 * {@value #SAFETY_MS} ms, plus what was added after missed refreshes (see below). It changes gradually
 * ({@link #nextLead}), since the notes are placed by the time a frame starts. The driver needs some time between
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
 * {@value #LATE_MARGIN_MS} ms (above 250 Hz, a quarter of the refresh period) before its refresh counts as late, since
 * it may be shown one refresh later. Once it is seen that {@code glFinish()} does not wait, it returning at or after
 * the refresh also means the frame was late (otherwise that could be a wait until the frame was shown). A late frame
 * that was not counted as late would leave one frame more in the queue, and every frame after it would be shown one
 * refresh late.</li>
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
 * <li>Before frames are held back, they run freely for a moment to check that V-Sync is in effect: a graphics driver
 * can turn it off whatever the game asks for. If frames come clearly faster than the refreshes, they are not held
 * back ({@link #checkVsync}). A minimized window tells nothing about V-Sync, so the check waits until it is back, and
 * the second check does not run during a song, where frames running freely would make the notes jump.</li>
 * <li>With a variable refresh rate (G-Sync, FreeSync), the monitor refreshes when a frame arrives, so the refresh
 * times follow the frames and there is nothing to time frames to. This is seen as a refresh rate that stays below the
 * display mode's ({@link VrrDetector}). Frames are then capped a little below the monitor's refresh rate instead
 * ({@link #capInterval}), so V-Sync never has to hold one back, and they still wait for the previous frame, so none
 * queue up.</li>
 * </ul>
 * V-Sync stays on, so a frame that is late is shown one refresh later instead of tearing. While frames are held back
 * or capped, libGDX's frame rate limit (Max FPS) is turned off. When the refresh times are not known (no refresh seen
 * yet, or none for a while) and frames are not capped, or V-Sync is not in effect, frames are not held back and Max
 * FPS applies again, which is plain V-Sync.
 * <p>
 * Every {@value #SUMMARY_SECONDS} s while frames are held back or capped, a summary is logged: at INFO when there were
 * late, missed or queued frames (while capped: frames that took longer than the cap), otherwise at DEBUG.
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
	/** the lead changes by at most this share of a refresh period per frame, which cannot be seen in the notes */
	static final int LEAD_STEP_DIVISOR = 256;
	/** when the longest frame leaves less than this before its refresh, the lead is raised at once */
	static final double SAFETY_NOW_MS = 1.25;
	private static final long SAFETY_NOW_NS = (long) (SAFETY_NOW_MS * 1_000_000);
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
	/** how often the render thread checks which monitor the window is on, and its refresh rate */
	private static final long MONITOR_CHECK_NS = 500_000_000L;
	/** how long frames run freely to check that V-Sync is in effect */
	static final long VSYNC_CHECK_NS = 500_000_000L;
	/** V-Sync checks at most: one after startup, and one once frames are fast (see checkVsync) */
	static final int VSYNC_CHECKS = 2;
	/** time from one V-Sync check to the next at least */
	static final long VSYNC_RECHECK_NS = 5_000_000_000L;
	/** no V-Sync check until the window was back for this long after it was minimized */
	static final long VSYNC_RESTORED_NS = 1_000_000_000L;
	/** with a variable refresh rate, added to the refresh period to get the time between frame starts (1/3600 s) */
	static final long CAP_MARGIN_NS = 277_778;
	/** with the high-resolution timer, the last part of a wait before a frame that is spun */
	private static final long SPIN_NS = 1_000_000;
	/** while capped, frames that start more than this after the cap allows count in the summary */
	private static final long CAP_LATE_NS = 500_000;

	/** V-Sync check: not done yet */
	private static final int VSYNC_UNCHECKED = 0;
	/** V-Sync check: frames run freely and are counted */
	private static final int VSYNC_CHECKING = 1;
	/** V-Sync check: V-Sync is in effect (or it could not be told) */
	private static final int VSYNC_ON = 2;
	/** V-Sync check: frames came faster than the refreshes, V-Sync is not in effect */
	private static final int VSYNC_OFF = 3;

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
	/** waits before frames (see waitUntil) */
	private final PreciseWait wait = PreciseWait.create();
	private WinUser.HMONITOR monitor;
	private long monitorCheck;
	/** refresh rate of the monitor's display mode in Hz, 0 when not known */
	private int monitorHz;
	/** Max FPS is turned off (frames are timed here, or run freely for the V-Sync check) */
	private boolean maxFpsOff;
	private int vsyncCheck = VSYNC_UNCHECKED;
	private long vsyncCheckStart;
	private int vsyncCheckFrames;
	/** V-Sync checks done since the game last switched between fullscreen and a window */
	private int vsyncChecks;
	/** check again once frames take less than half a refresh period */
	private boolean vsyncRecheck;
	private long vsyncRecheckLooked;
	/** time of the last frame while the window was minimized, 0 when none */
	private long lastMinimized;
	private final long[] sortedCosts = new long[COST_FRAMES];
	private final VrrDetector vrr = new VrrDetector();
	/** the refreshes follow the frames (variable refresh rate): frames are capped instead of timed to refreshes */
	private boolean capped;
	private long frameStart;
	private long renderEnd;
	/** refresh the current frame is meant for, 0 when the frame was not held back */
	private long target;
	private final long[] costs = new long[COST_FRAMES];
	private int costIndex;
	private int costCount;
	private boolean paced;
	/** lead of the last frame, 0 when pacing starts */
	private long currentLead;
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

	// summary since summaryStart (see summary and cappedSummary)
	private long summaryStart;
	private int summaryFrames;
	/** frames longer than a refresh, left out of summaryLongest and summaryLeast like they are of the lead */
	private int summarySlow;
	/** frames that may have been shown late; while capped: frames that started later than the cap allows */
	private int summaryLate;
	private int summaryMissed;
	private int summaryQueued;
	/** the longest frame; while capped: the longest time between frame starts */
	private long summaryLongest;
	private long summaryLeast = Long.MAX_VALUE;

	private LowLatencyVsync(HWND hwnd, int maxFps) {
		this.hwnd = hwnd;
		this.maxFps = maxFps;
		try {
			logger.info("Low-latency V-Sync: {} ({}, OpenGL {})", Gdx.gl.glGetString(GL20.GL_RENDERER),
					Gdx.gl.glGetString(GL20.GL_VENDOR), Gdx.gl.glGetString(GL20.GL_VERSION));
		} catch (Throwable e) {
			// only for the log
		}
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
	 *
	 * @param minimized the window is minimized
	 * @param playing a song is about to start or running, so frames must stay even
	 */
	void beforeFrame(boolean minimized, boolean playing) {
		final boolean fullscreen = Gdx.graphics.isFullscreen();
		if ((fullscreen ? 1 : 0) != wasFullscreen) {
			wasFullscreen = fullscreen ? 1 : 0;
			compositedFallback = false;
			recentMisses.clear();
			// whether V-Sync is in effect and whether the refresh rate is variable can differ between fullscreen and
			// a window (driver settings), so both are checked again, and pacing starts over
			vsyncCheck = VSYNC_UNCHECKED;
			vsyncChecks = 0;
			vsyncRecheck = false;
			capped = false;
			vrr.reset();
			paced = false;
			target = 0;
			resetSummary();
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
		// not while V-Sync is not in effect: not needed then, and at a high frame rate the timestamps can be taken as
		// not matching the frames, which turns them off for good
		final long gpuDone = gpu != null && vsyncCheck != VSYNC_OFF ? gpu.read(frameStart, now) : 0;

		final long p = period;
		final long v = lastVblank;
		final boolean known = p > 0 && v > 0 && now - v < 4 * p;
		if (minimized) {
			lastMinimized = now;
		}
		// V-Sync often does not hold back the frames of a minimized window, and they cost next to nothing, so they tell
		// neither whether V-Sync is in effect nor how long frames take
		final boolean telling = lastMinimized == 0 || now - lastMinimized >= VSYNC_RESTORED_NS;
		// When the previous frame was ready to be shown: it was handed over in glfwSwapBuffers(), before finishStart,
		// and its GPU work was done (the timestamp after the frame). When the wait took time, it ended once the GPU
		// had also done what the driver adds after the frame (measured on the Arc 140V: up to 0.7 ms after the
		// timestamp); except when glFinish() waits until the frame is shown, which ends at the refresh. Until that is
		// known, glFinish() returning at the refresh is taken as such a wait, unless it is known that glFinish() does
		// not wait: then the frame was not ready before the refresh.
		long ready = Math.max(finishStart, gpuDone);
		final boolean waitedForShown = usedFinish && (shown.isKnown()
				|| (!shown.isRuledOut() && target != 0 && returnedAtRefresh(now, target) && gpuDone != 0));
		if (now - finishStart > 200_000 && !waitedForShown) {
			ready = Math.max(ready, now);
		}
		// glfwSwapBuffers() waited: frames are queued
		final boolean queued = finishStart - renderEnd > Math.max(1_000_000, p / 4);
		final long cost = ready - frameStart;
		// Left out: frames that took longer than a refresh, which miss it whatever the lead, frames whose cost
		// includes a wait in glfwSwapBuffers(), and frames of a minimized window.
		if (frameStart != 0 && known && !queued && cost <= p && !minimized) {
			costs[costIndex] = cost;
			costIndex = (costIndex + 1) % COST_FRAMES;
			costCount = Math.min(costCount + 1, COST_FRAMES);
		}
		if (vsyncCheck == VSYNC_OFF) {
			// frames are not held back, Max FPS applies (see checkVsync)
			target = 0;
			frameStart = now;
			return;
		}
		// Without refresh times (a gap), update() starts over: a variable refresh rate, and the end of one, have to be
		// seen for a second without a gap, also while frames are capped.
		if (vsyncCheck == VSYNC_ON && vrr.update(now, known ? p : 0, monitorHz, capped)) {
			capped = !capped;
			resetSummary();
			if (capped) {
				logger.info("Low-latency V-Sync: the refreshes follow the frames ({} Hz measured, the monitor runs at {} Hz), so the monitor has a variable refresh rate (G-Sync, FreeSync); frames are capped at {} fps instead of timed to refreshes",
						String.format("%.2f", 1e9 / p), monitorHz, String.format("%.1f", 1e9 / capInterval(monitorHz, maxFps)));
				paced = false;
			} else {
				logger.info("Low-latency V-Sync: the refreshes are at the monitor's rate again ({} Hz measured, monitor {} Hz); frames are timed to refreshes",
						String.format("%.2f", 1e9 / p), monitorHz);
			}
		}
		if (capped) {
			// The monitor shows a frame as soon as it is ready, so there is nothing to time. Frames start at most once
			// per refresh period plus CAP_MARGIN_NS, so V-Sync never has to hold one back (or a lower Max FPS).
			target = 0;
			final long cap = monitorHz > 0 ? capInterval(monitorHz, maxFps) : 0;
			if (cap > 0) {
				setMaxFpsOff(true);
				waitUntil(frameStart + cap);
			} else {
				// the monitor's refresh rate is not known (for now): Max FPS
				setMaxFpsOff(false);
			}
			final long start = System.nanoTime();
			cappedSummary(start, frameStart != 0 ? start - frameStart : 0, cap, known ? p : 0);
			frameStart = start;
			return;
		}
		if (!known) {
			if (paced) {
				logger.info("Low-latency V-Sync: refresh times not known, frames are not held back");
				paced = false;
				resetSummary();
			}
			if (vsyncCheck == VSYNC_CHECKING) {
				// starts again when the refresh times are known
				vsyncCheck = VSYNC_UNCHECKED;
			}
			setMaxFpsOff(false);
			target = 0;
			frameStart = now;
			return;
		}
		if (vsyncCheck != VSYNC_ON && vsyncChecks > 0 && (playing || !telling)) {
			// the second check was interrupted: V-Sync counts as in effect, as before it, and it is done later
			vsyncCheck = VSYNC_ON;
			vsyncRecheck = true;
		}
		if (paced && telling && !playing && recheckVsync(now, p)) {
			logger.info("Low-latency V-Sync: frames are faster now, checking again whether V-Sync is in effect");
			paced = false;
			resetSummary();
		}
		if (vsyncCheck != VSYNC_ON) {
			if (telling) {
				checkVsync(now, p);
			} else {
				// starts (again) once the window is back
				vsyncCheck = VSYNC_UNCHECKED;
				setMaxFpsOff(false);
			}
			if (vsyncCheck != VSYNC_ON) {
				target = 0;
				frameStart = now;
				return;
			}
		}
		int skip = 0;
		if (!paced) {
			logger.info("Low-latency V-Sync active ({} Hz, the monitor runs at {} Hz)", String.format("%.2f", 1e9 / p),
					monitorHz);
			paced = true;
			// frames are timed by the refreshes now
			setMaxFpsOff(true);
			skip = DRAIN_REFRESHES;
			currentLead = 0;
		} else if (target != 0) {
			final boolean late;
			// glFinish() waited until the previous frame was shown
			final boolean seen = !prevComposited && usedFinish && shown.isKnown();
			if (!prevComposited) {
				// only frames ready well before their refresh tell whether glFinish() waited until they were shown
				// (ready by the GPU timestamp: when glFinish() returned is what is looked at)
				if (usedFinish && gpuDone != 0 && Math.max(finishStart, gpuDone) < target - READY_EARLY_NS) {
					final boolean ruledOut = shown.isRuledOut();
					if (shown.update(returnedAtRefresh(now, target))) {
						if (shown.isKnown()) {
							logger.info("Low-latency V-Sync: glFinish() waits until a frame is shown, so missed refreshes are seen");
						} else {
							logger.info("Low-latency V-Sync: glFinish() does not wait until a frame is shown; frames ready less than {} ms before their refresh count as late",
									String.format("%.2f", lateMargin(p) / 1e6));
						}
					}
					if (shown.isRuledOut() != ruledOut) {
						logger.info(shown.isRuledOut()
								? "Low-latency V-Sync: glFinish() does not wait until a frame is shown, so a frame for which it returns at the refresh was not ready before it"
								: "Low-latency V-Sync: glFinish() returns at the refresh again for frames ready well before it");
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
				late = ready > target - lateMargin(p);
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

	/**
	 * With V-Sync in effect, frames cannot come faster than the refreshes. Before frames are held back, they run freely
	 * (Max FPS off) for {@value #VSYNC_CHECK_NS} ns and are counted. When there are clearly more frames than refreshes,
	 * V-Sync is not in effect, for example because the graphics driver turns it off (NVIDIA Control Panel: Vertical
	 * sync Off, or Fast Sync): holding frames back would then only lower the frame rate, so they are not held back and
	 * Max FPS applies, until the game switches between fullscreen and a window. Otherwise the frames may just have been
	 * as slow as the refreshes: the first check runs right after startup, when the select screen may still be loading
	 * (at 165 Hz with V-Sync off, 49 frames came in 82 refreshes once, 84 another time). So frames are held back, and
	 * the check runs once more when they take less than half a refresh period ({@link #recheckVsync}): then without
	 * V-Sync they come at least twice as fast as the refreshes, and the count tells. How long single frames took does
	 * not tell: with V-Sync, the Intel driver makes glFinish() wait for about a refresh. A PC whose frames do not get
	 * that fast is taken as V-Sync on, as before this check.
	 */
	private void checkVsync(long now, long p) {
		if (vsyncCheck == VSYNC_UNCHECKED) {
			vsyncCheck = VSYNC_CHECKING;
			vsyncCheckStart = now;
			vsyncCheckFrames = 0;
			vrr.reset();
			setMaxFpsOff(true);
			return;
		}
		vsyncCheckFrames++;
		if (now - vsyncCheckStart < VSYNC_CHECK_NS) {
			return;
		}
		vsyncChecks++;
		// from the time and the period rather than by counting refreshes, which the refresh thread can miss
		final int refreshes = (int) ((now - vsyncCheckStart) / p);
		if (vsyncNotInEffect(vsyncCheckFrames, refreshes)) {
			vsyncCheck = VSYNC_OFF;
			setMaxFpsOff(false);
			logger.warn("Low-latency V-Sync: V-Sync is not in effect ({} frames in {} refreshes); the graphics driver may turn it off (NVIDIA Control Panel: Vertical sync). Frames are not timed to refreshes and Max FPS applies (each frame still waits until the previous one is done on the GPU)",
					vsyncCheckFrames, refreshes);
			return;
		}
		vsyncCheck = VSYNC_ON;
		vsyncRecheck = vsyncChecks < VSYNC_CHECKS;
		if (vsyncRecheck) {
			logger.info("Low-latency V-Sync: V-Sync seems to be in effect ({} frames in {} refreshes); checked again once frames take less than half a refresh",
					vsyncCheckFrames, refreshes);
		} else {
			logger.info("Low-latency V-Sync: V-Sync is in effect ({} frames in {} refreshes)", vsyncCheckFrames, refreshes);
		}
	}

	/**
	 * After the first V-Sync check, checks again once the frames take less than half a refresh period (the median of
	 * the last {@value #COST_FRAMES}), so that without V-Sync they would come at least twice as fast as the refreshes.
	 * Looked at once a second, at least {@value #VSYNC_RECHECK_NS} ns after the last check. Not during a song: the
	 * frames run freely for the check, and refreshes are left out after it, which would make the notes jump. When a
	 * song starts during the check, it is broken off and done later.
	 *
	 * @return true when a check starts with the next frame
	 */
	private boolean recheckVsync(long now, long p) {
		if (!vsyncRecheck || costCount < COST_FRAMES || now - vsyncCheckStart < VSYNC_RECHECK_NS
				|| now - vsyncRecheckLooked < 1_000_000_000L) {
			return false;
		}
		vsyncRecheckLooked = now;
		System.arraycopy(costs, 0, sortedCosts, 0, COST_FRAMES);
		Arrays.sort(sortedCosts);
		if (sortedCosts[COST_FRAMES / 2] >= p / 2) {
			return false;
		}
		vsyncRecheck = false;
		vsyncCheck = VSYNC_UNCHECKED;
		return true;
	}

	/**
	 * @param frames frames started in a time
	 * @param refreshes refreshes in that time
	 * @return true when there were clearly more frames than refreshes: V-Sync is not in effect
	 */
	static boolean vsyncNotInEffect(int frames, int refreshes) {
		// with V-Sync, a few more frames than refreshes when the driver queues some
		return refreshes > 0 && frames > refreshes + refreshes / 10 + 8;
	}

	/** Turns libGDX's frame rate limit (Max FPS) off while frames are timed here, and on again. */
	private void setMaxFpsOff(boolean off) {
		if (off != maxFpsOff) {
			maxFpsOff = off;
			Gdx.graphics.setForegroundFPS(off ? 0 : maxFps);
		}
	}

	/**
	 * Time between frame starts when the monitor has a variable refresh rate: its refresh period plus
	 * {@value #CAP_MARGIN_NS} ns, so a frame never comes faster than the monitor can show it, which would make V-Sync
	 * hold it back. This is the frame rate limit NVIDIA Reflex is reported to use with G-Sync and V-Sync (Hz * 3600 /
	 * (Hz + 3600), 439 fps at 500 Hz, 138 fps at 144 Hz). Max FPS when that is lower.
	 */
	static long capInterval(int monitorHz, int maxFps) {
		final long interval = 1_000_000_000L / monitorHz + CAP_MARGIN_NS;
		return maxFps > 0 ? Math.max(interval, 1_000_000_000L / maxFps) : interval;
	}

	/**
	 * How long before its refresh a frame has to be ready not to count as late, when whether it was shown is not known:
	 * {@value #LATE_MARGIN_MS} ms, and a quarter of the period above 250 Hz (0.5 ms at 500 Hz). The lead is at most
	 * the period minus 0.5 ms, so with the full margin a frame would have 0.5 ms at 500 Hz, and nearly every frame
	 * would count as late and leave the next refresh out.
	 */
	static long lateMargin(long period) {
		return Math.min(LATE_MARGIN_NS, period / 4);
	}

	private void resetSummary() {
		summaryStart = 0;
		summaryFrames = summarySlow = summaryLate = summaryMissed = summaryQueued = 0;
		summaryLongest = 0;
		summaryLeast = Long.MAX_VALUE;
	}

	/** A frame seen being shown missed its refresh; {@code margin}: how long before the refresh it was ready. */
	private void missed(long now, long margin) {
		if (recentMisses.count() >= COMPOSITED_MISSES) {
			// nearly every frame is shown a refresh late: they go through the compositor
			compositedFallback = true;
			recentMisses.clear();
			extraSafety.reset();
			logger.info("Low-latency V-Sync: frames keep being shown one refresh late, so Windows composites them; they are timed as when not fullscreen until the game switches between fullscreen and a window");
		} else if (recentMisses.count() <= SPORADIC_MISSES && margin >= LATE_MARGIN_NS && extraSafety.missed(now)) {
			logger.info("Low-latency V-Sync: frames ready {} ms before their refresh were not shown at it; the added lead is now {} ms",
					String.format("%.2f", margin / 1e6), String.format("%.1f", extraSafety.get() / 1e6));
		}
	}

	/** Call right after the frame was rendered, before the buffers are swapped. */
	void afterFrame() {
		renderEnd = System.nanoTime();
		if (gpu != null && vsyncCheck != VSYNC_OFF) {
			gpu.mark();
		}
		if (frameComposited && syncSupported) {
			fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		}
	}

	/** Call on the render thread. */
	void dispose() {
		running = false;
		wait.close();
		if (gpu != null) {
			gpu.dispose();
			gpu = null;
		}
		if (fence != 0) {
			GL32C.glDeleteSync(fence);
			fence = 0;
		}
	}

	/** time before the refresh at which a frame starts; call once per frame that is held back (see nextLead) */
	long lead(long period) {
		long max = 0;
		for (int i = 0; i < costCount; i++) {
			max = Math.max(max, costs[i]);
		}
		final long wanted = clampLead(max + SAFETY_NS + extraSafety.get(), period);
		final long atLeast = clampLead(max + SAFETY_NOW_NS + extraSafety.get(), period);
		currentLead = nextLead(currentLead, wanted, atLeast, period);
		return currentLead;
	}

	private static long clampLead(long lead, long period) {
		return Math.max(MIN_LEAD_NS, Math.min(lead, period - 500_000));
	}

	/**
	 * The lead of the next frame. The notes are placed by the time a frame starts, so when the lead changes, they move
	 * by the same time. The longest frame changes at once when a slow frame comes or is no longer among the last
	 * {@value #COST_FRAMES}, so the lead follows it by at most 1/{@value #LEAD_STEP_DIVISOR} of a refresh period per
	 * frame. A raise that is needed for the next frame to be ready in time is made at once.
	 *
	 * @param previous lead of the last frame, 0 when pacing starts
	 * @param wanted lead with the full {@value #SAFETY_MS} ms added to the longest frame
	 * @param atLeast lead with only {@value #SAFETY_NOW_MS} ms added
	 */
	static long nextLead(long previous, long wanted, long atLeast, long period) {
		if (previous == 0) {
			return wanted;
		}
		// the period measured varies a little and the refresh rate can change, so the last lead can be too long for it now
		final long from = clampLead(previous, period);
		final long step = period / LEAD_STEP_DIVISOR;
		if (wanted <= from) {
			return Math.max(wanted, from - step);
		}
		return Math.max(Math.min(wanted, from + step), atLeast);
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
	 * While frames are capped: counts the frame, and every {@value #SUMMARY_SECONDS} s logs a summary, at INFO when
	 * some frames started later than the cap allows (they took longer than the cap), otherwise at DEBUG.
	 *
	 * @param interval time since the previous frame started, 0 when not known
	 * @param cap time between frame starts, 0 when Max FPS applies instead
	 * @param period refresh period measured, 0 when not known
	 */
	private void cappedSummary(long now, long interval, long cap, long period) {
		if (summaryStart == 0) {
			summaryStart = now;
			return;
		}
		summaryFrames++;
		summaryLongest = Math.max(summaryLongest, interval);
		if (cap > 0 && interval > cap + CAP_LATE_NS) {
			summaryLate++;
		}
		if (now - summaryStart < SUMMARY_SECONDS * 1_000_000_000L) {
			return;
		}
		if (summaryLate > 0 || logger.isDebugEnabled()) {
			final String text = String.format(
					"Low-latency V-Sync, last %d s: %d frames at %.1f fps, %s; refreshes measured at %s Hz; longest time between frames %.2f ms, %d frames started later than the cap allows",
					(now - summaryStart) / 1_000_000_000L, summaryFrames, summaryFrames * 1e9 / (now - summaryStart),
					cap > 0 ? String.format("capped at %.1f fps", 1e9 / cap) : "capped by Max FPS",
					period > 0 ? String.format("%.2f", 1e9 / period) : "-", summaryLongest / 1e6, summaryLate);
			if (summaryLate > 0) {
				logger.info(text);
			} else {
				logger.debug(text);
			}
		}
		resetSummary();
		summaryStart = now;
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

	private void waitUntil(long time) {
		if (wait.isPrecise()) {
			// The high-resolution timer wakes up less than 1 ms after the time asked for in 99 % of waits (measured),
			// so it is asked for SPIN_NS early, and the rest is spun.
			for (long left; (left = time - System.nanoTime()) > SPIN_NS;) {
				wait.waitNanos(left - SPIN_NS);
			}
		} else {
			// Thread.sleep(1) takes 1 to 2 ms on Windows, sometimes more, so spin for the last 2 ms
			while (time - System.nanoTime() > 2_000_000) {
				try {
					Thread.sleep(1);
				} catch (InterruptedException e) {
					return;
				}
			}
		}
		while (time - System.nanoTime() > 0) {
			Thread.onSpinWait();
		}
	}

	private void checkMonitor(long now) {
		// also when no monitor was found, so that a failing lookup is not repeated on every frame
		if (monitorCheck != 0 && now - monitorCheck < MONITOR_CHECK_NS) {
			return;
		}
		monitorCheck = now;
		int hz = 0;
		try {
			hz = Gdx.graphics.getDisplayMode().refreshRate;
		} catch (Throwable e) {
			// not known: a variable refresh rate is not looked for
		}
		if (hz != monitorHz) {
			monitorHz = hz;
			if (hz > 0) {
				logger.info("Low-latency V-Sync: the monitor runs at {} Hz", hz);
			} else {
				logger.info("Low-latency V-Sync: the monitor's refresh rate is not known");
			}
		}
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
		// the waits returned without a refresh, which was logged
		boolean asleep = false;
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
			final NoRefreshDetector noRefresh = new NoRefreshDetector();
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
				if (prev != 0 && noRefresh.add(now - prev)) {
					if (!asleep) {
						asleep = true;
						logger.info("Low-latency V-Sync: waiting for a refresh of {} returns at once, so it is probably turned off; looking for refreshes ten times a second", dev);
					}
					// without refresh times, frames are not held back and Max FPS applies (or the cap)
					lastVblank = 0;
					period = 0;
					prev = phase = 0;
					index = count = 0;
					sleep(100);
					continue;
				}
				if (asleep && count == PERIOD_SAMPLES) {
					asleep = false;
					logger.info("Low-latency V-Sync: {} refreshes again", dev);
				}
				if (prev != 0) {
					intervals[index] = now - prev;
					index = (index + 1) % PERIOD_SAMPLES;
					count = Math.min(count + 1, PERIOD_SAMPLES);
					if (count == PERIOD_SAMPLES) {
						period = medianPeriod(intervals, sorted);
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
	 * The refresh period: the median of the last refresh intervals, so that a refresh the thread missed now and then
	 * (an interval of two periods) does not change it.
	 *
	 * @param intervals the last {@value #PERIOD_SAMPLES} intervals
	 * @param sorted scratch array of the same length
	 */
	static long medianPeriod(long[] intervals, long[] sorted) {
		System.arraycopy(intervals, 0, sorted, 0, intervals.length);
		Arrays.sort(sorted);
		return sorted[sorted.length / 2];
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

	/**
	 * Tells when the waits for a refresh return without one, which can happen while the monitor is turned off. A single
	 * wait can be short although there was a refresh, when the thread woke up late for the one before. Several in a row
	 * cannot: {@value #WAITS} waits span at least {@value #WAITS} - 1 refresh periods.
	 */
	static final class NoRefreshDetector {
		/** waits in a row */
		static final int WAITS = 5;
		/** shorter than half a refresh period at 1000 Hz */
		static final long SHORT_NS = 400_000;
		private int count;

		/**
		 * @param interval time since the wait before returned
		 * @return true when the last {@value #WAITS} waits were too short for refreshes
		 */
		boolean add(long interval) {
			count = interval < SHORT_NS ? count + 1 : 0;
			if (count < WAITS) {
				return false;
			}
			count = 0;
			return true;
		}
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
	 * the frame was meant for, although the frame was ready well before it. When it hardly ever does that, it does not
	 * wait ({@link #isRuledOut()}).
	 */
	static final class ShownDetector {
		/** frames looked at before {@link #isRuledOut()} can be true */
		static final int RULE_OUT_FRAMES = 100;
		private double share;
		private int frames;
		private boolean known;

		boolean isKnown() {
			return known;
		}

		/**
		 * @return true when {@code glFinish()} does not wait until a frame is shown: of the recent frames that were
		 *         ready well before their refresh, it returned at the refresh for less than a tenth (and at least
		 *         {@value #RULE_OUT_FRAMES} frames were looked at)
		 */
		boolean isRuledOut() {
			return frames >= RULE_OUT_FRAMES && share < 0.1;
		}

		/**
		 * @param atRefresh {@code glFinish()} returned at the refresh, for a frame that was ready well before it
		 * @return true when {@link #isKnown()} changed
		 */
		boolean update(boolean atRefresh) {
			// share of the recent frames (about the last 50) for which glFinish() returned at the refresh
			share = share * 0.98 + (atRefresh ? 0.02 : 0);
			if (frames < RULE_OUT_FRAMES) {
				frames++;
			}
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

	/**
	 * Tells whether the monitor refreshes when a frame arrives (a variable refresh rate: G-Sync, FreeSync) rather than
	 * at its own rate. With a fixed refresh rate, the refresh rate measured is the one of the display mode (164.74 to
	 * 164.91 Hz measured at 165 Hz), whatever the frames do. With a variable one, the refreshes follow the frames, so
	 * once frames are held back or capped, the rate measured stays below the display mode's. The measured rate is the
	 * median of several refresh intervals, so a refresh the refresh thread misses now and then does not lower it.
	 */
	static final class VrrDetector {
		/** measured below this share of the display mode's rate: variable */
		static final double BELOW = 0.97;
		/** while capped, measured at least this share: fixed (capped frames come at most at 0.98 of it, at 60 Hz) */
		static final double MATCH = 0.995;
		/** for how long it has to stay so */
		static final long HOLD_NS = 1_000_000_000L;

		private boolean pending;
		private long since;

		/**
		 * @param period refresh period measured, 0 when the refresh times are not known (a gap): then it starts over
		 * @param monitorHz refresh rate of the display mode, 0 when not known
		 * @param variable whether the refresh rate is taken as variable now
		 * @return true when that should change
		 */
		boolean update(long now, long period, int monitorHz, boolean variable) {
			if (monitorHz <= 0 || period <= 0) {
				pending = false;
				return false;
			}
			final double ratio = 1e9 / period / monitorHz;
			if (variable ? ratio < MATCH : ratio >= BELOW) {
				pending = false;
				return false;
			}
			if (!pending) {
				pending = true;
				since = now;
				return false;
			}
			if (now - since < HOLD_NS) {
				return false;
			}
			pending = false;
			return true;
		}

		void reset() {
			pending = false;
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
