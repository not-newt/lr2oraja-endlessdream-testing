package bms.player.beatoraja;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;

/**
 * A short wait that another thread can end early ({@link #wake()}).
 * <p>
 * On Windows, {@code Thread.sleep()} waits in steps of the system timer: a wait of 0.5 or 1 ms takes about 2 ms in the
 * game and sometimes 3 to 5 ms, and {@code LockSupport.parkNanos()} up to 15.6 ms. There this uses a high-resolution
 * waitable timer (Windows 10 version 1803 and later), which wakes up on a 0.5 ms grid: a wait of 0.25 ms takes about
 * 0.53 ms, one of 0.5 ms about 1 ms, and 99 % of waits end less than 1 ms after the time asked for.
 * <p>
 * Elsewhere (other systems, older Windows, a 32-bit JVM, or when the timer cannot be set up) it waits with
 * {@code Thread.sleep()}, and {@link #wake()} does nothing.
 * <p>
 * {@link #waitNanos(long)} and {@link #close()} are for the thread that uses the wait; {@link #wake()} can be called
 * from any thread.
 */
public final class PreciseWait implements AutoCloseable {

	private static final Logger logger = LoggerFactory.getLogger(PreciseWait.class);

	private static final int CREATE_WAITABLE_TIMER_HIGH_RESOLUTION = 0x2;
	private static final int TIMER_ALL_ACCESS = 0x1F0003;
	private static final int INFINITE = -1;
	private static final int WAIT_FAILED = -1;

	/** set up failure logged once */
	private static volatile boolean failureLogged;

	/** event and timer handles, in the order WaitForMultipleObjects() gets them; null without the timer */
	private final long[] handles;
	/** due time for SetWaitableTimer(), in 100 ns units, negative: relative */
	private final long[] due = new long[1];
	/** guarded by this */
	private boolean closed;

	private PreciseWait(long[] handles) {
		this.handles = handles;
	}

	/** @return a wait with the high-resolution timer when available, otherwise one that uses Thread.sleep() */
	public static PreciseWait create() {
		if (Platform.isWindows() && Native.POINTER_SIZE == 8) {
			try {
				final long timer = Kernel32.CreateWaitableTimerExW(0, 0, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
						TIMER_ALL_ACCESS);
				if (timer != 0) {
					// auto-reset: each wake() ends one wait
					final long event = Kernel32.CreateEventW(0, 0, 0, 0);
					if (event != 0) {
						return new PreciseWait(new long[] { event, timer });
					}
					Kernel32.CloseHandle(timer);
				}
				logFailure("no high-resolution timer");
			} catch (Throwable e) {
				logFailure(e.toString());
			}
		}
		return withSleep();
	}

	/**
	 * Binds the Windows functions now: the first {@link #create()} takes about 25 ms for that. For threads that have to
	 * start on time, such as the background-sound thread at the start of play.
	 */
	public static void prepare() {
		create().close();
	}

	/** A wait that uses Thread.sleep(), as on systems other than Windows. */
	static PreciseWait withSleep() {
		return new PreciseWait(null);
	}

	private static void logFailure(String reason) {
		if (!failureLogged) {
			failureLogged = true;
			logger.info("High-resolution waits unavailable, using Thread.sleep(): {}", reason);
		}
	}

	/** @return true with the high-resolution timer, false when this waits with Thread.sleep() */
	public boolean isPrecise() {
		return handles != null;
	}

	/**
	 * Waits for about {@code nanos}, or until {@link #wake()} is called (also when it was called before this, since
	 * the last wait). With Thread.sleep() it waits for {@code nanos} rounded as Thread.sleep(millis, nanos) does, and an
	 * interrupt only ends the wait early.
	 */
	public void waitNanos(long nanos) {
		if (nanos <= 0) {
			return;
		}
		if (handles != null && !closed) {
			due[0] = -Math.max(1, nanos / 100);
			if (Kernel32.SetWaitableTimer(handles[1], due, 0, 0, 0, 0) != 0
					&& Kernel32.WaitForMultipleObjects(2, handles, 0, INFINITE) != WAIT_FAILED) {
				return;
			}
		}
		try {
			Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000));
		} catch (InterruptedException e) {
			// like the loops that used Thread.sleep() before: the caller decides whether to go on
		}
	}

	/** Ends the current or the next wait. Does nothing without the high-resolution timer. */
	public void wake() {
		if (handles == null) {
			return;
		}
		synchronized (this) {
			if (!closed) {
				Kernel32.SetEvent(handles[0]);
			}
		}
	}

	@Override
	public void close() {
		if (handles == null) {
			return;
		}
		synchronized (this) {
			if (!closed) {
				closed = true;
				Kernel32.CloseHandle(handles[0]);
				Kernel32.CloseHandle(handles[1]);
			}
		}
	}

	/** kernel32.dll functions, bound only on 64-bit Windows (handles and pointers as long). BOOL is int. */
	private static final class Kernel32 {
		static native long CreateWaitableTimerExW(long attributes, long name, int flags, int access);

		static native long CreateEventW(long attributes, int manualReset, int initialState, long name);

		static native int SetWaitableTimer(long timer, long[] dueTime, int period, long completionRoutine,
				long argument, int resume);

		static native int WaitForMultipleObjects(int count, long[] handles, int waitAll, int milliseconds);

		static native int SetEvent(long event);

		static native int CloseHandle(long handle);

		static {
			Native.register(NativeLibrary.getInstance("kernel32"));
		}
	}
}
