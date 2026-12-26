package bms.player.beatoraja;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

class PreciseWaitTest {

	private static long waitMillis(PreciseWait wait, long nanos) {
		final long start = System.nanoTime();
		wait.waitNanos(nanos);
		return (System.nanoTime() - start) / 1_000_000;
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void usesTheHighResolutionTimerOnWindows() {
		try (PreciseWait wait = PreciseWait.create()) {
			assertTrue(wait.isPrecise());
		}
	}

	@Test
	void afterPrepareCreatingAWaitIsQuick() {
		PreciseWait.prepare();
		// the shortest of several tries, since a busy computer can hold up a single one
		long took = Long.MAX_VALUE;
		for (int i = 0; i < 20; i++) {
			final long start = System.nanoTime();
			PreciseWait.create().close();
			took = Math.min(took, System.nanoTime() - start);
		}
		assertTrue(took < 5_000_000, "took " + took + " ns");
	}

	@Test
	void waitsAboutTheTimeAskedFor() {
		try (PreciseWait wait = PreciseWait.create()) {
			final long start = System.nanoTime();
			wait.waitNanos(3_000_000);
			final long took = System.nanoTime() - start;
			assertTrue(took >= 2_900_000, "took " + took + " ns");
			assertTrue(took < 100_000_000, "took " + took + " ns");
		}
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void aWakeBeforeTheWaitEndsItAtOnce() {
		try (PreciseWait wait = PreciseWait.create()) {
			wait.wake();
			assertTrue(waitMillis(wait, 2_000_000_000L) < 500);
			// one wake ends one wait
			assertTrue(waitMillis(wait, 20_000_000L) >= 15);
		}
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void aWakeFromAnotherThreadEndsTheWait() throws InterruptedException {
		try (PreciseWait wait = PreciseWait.create()) {
			final Thread waker = new Thread(() -> {
				try {
					Thread.sleep(50);
				} catch (InterruptedException e) {
				}
				wait.wake();
			});
			waker.start();
			assertTrue(waitMillis(wait, 5_000_000_000L) < 2000);
			waker.join();
		}
	}

	@Test
	void aWakeAfterCloseDoesNothing() {
		final PreciseWait wait = PreciseWait.create();
		wait.close();
		wait.wake();
		wait.close();
		// waits with Thread.sleep() after close
		assertTrue(waitMillis(wait, 20_000_000L) >= 15);
	}

	@Test
	void withSleepAWakeDoesNotEndTheWait() {
		try (PreciseWait wait = PreciseWait.withSleep()) {
			assertFalse(wait.isPrecise());
			wait.wake();
			assertTrue(waitMillis(wait, 20_000_000L) >= 15);
		}
	}
}
