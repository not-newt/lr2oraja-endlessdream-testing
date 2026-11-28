package bms.player.beatoraja;

import java.util.Arrays;

import org.lwjgl.glfw.GLFWNativeWin32;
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
 * time a frame took (until the GPU finished it) in the last {@value #COST_FRAMES} frames, plus
 * {@value #SAFETY_MS} ms. The driver needs some time between the GPU finishing a frame and the refresh (about
 * 0.7 ms measured on an Intel Arc 140V). Frames that took longer than a refresh (loading, a long pause) are left
 * out, since they miss their refresh whatever the lead.</li>
 * <li>A frame whose GPU work finished less than {@value #LATE_MARGIN_MS} ms before its refresh counts as late: it
 * may be shown one refresh later, so the next frame skips that refresh. Otherwise two frames would be meant for the
 * same refresh and one would stay queued.</li>
 * <li>When pacing starts, {@value #DRAIN_REFRESHES} refreshes are skipped so that frames queued before are shown.
 * If {@code glfwSwapBuffers} has to wait, frames are still queued, and one refresh is skipped.</li>
 * </ul>
 * V-Sync stays on, so a frame that is late is shown one refresh later instead of tearing. While frames are held back,
 * libGDX's frame rate limit (Max FPS) is turned off. When the refresh times are not known (no refresh seen yet, or
 * none for a while), frames are not held back and Max FPS applies again, which is plain V-Sync.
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
	/** a frame whose GPU work finished less than this before its refresh counts as late */
	static final double LATE_MARGIN_MS = 1.0;
	private static final long LATE_MARGIN_NS = (long) (LATE_MARGIN_MS * 1_000_000);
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

	private LowLatencyVsync(HWND hwnd, int maxFps) {
		this.hwnd = hwnd;
		this.maxFps = maxFps;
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
		final long finishStart = System.nanoTime();
		Gdx.gl.glFinish();
		final long now = System.nanoTime();
		checkMonitor(now);

		final long p = period;
		final long v = lastVblank;
		final boolean known = p > 0 && v > 0 && now - v < 4 * p;
		// The previous frame is complete now. If glFinish() did not wait, it was complete at some point before
		// finishStart, so finishStart is used: the latest time it can have finished.
		final long done = now - finishStart > 200_000 ? now : finishStart;
		// glfwSwapBuffers() waited: frames are queued
		final boolean queued = finishStart - renderEnd > Math.max(1_000_000, p / 4);
		final long cost = done - frameStart;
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
			// may not have been ready in time: then it is shown one refresh later
			final boolean late = done > target - LATE_MARGIN_NS;
			if (late || queued) {
				skip = 1;
			}
		}
		final long lead = lead(p);
		target = targetVblank(now, v, p, lead, target, skip);
		waitUntil(target - lead);
		frameStart = System.nanoTime();
	}

	/** Call right after the frame was rendered, before the buffers are swapped. */
	void afterFrame() {
		renderEnd = System.nanoTime();
	}

	void dispose() {
		running = false;
	}

	/** time before the refresh at which a frame starts */
	long lead(long period) {
		long max = 0;
		for (int i = 0; i < costCount; i++) {
			max = Math.max(max, costs[i]);
		}
		return Math.max(MIN_LEAD_NS, Math.min(max + SAFETY_NS, period - 500_000));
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
