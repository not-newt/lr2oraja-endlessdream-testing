package bms.player.beatoraja;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LowLatencyVsyncTest {

	private static final long MS = 1_000_000;
	private static final long P = 6 * MS;

	@Test
	void targetsNextRefreshThatLeavesTheLead() {
		// refresh at 100 ms, now 101 ms, lead 2 ms: the refresh at 106 ms leaves enough time
		assertEquals(106 * MS, LowLatencyVsync.targetVblank(101 * MS, 100 * MS, P, 2 * MS, 0, 0));
		// now 104.5 ms: 106 - 2 is already past, so the refresh after that
		assertEquals(112 * MS, LowLatencyVsync.targetVblank(104_500_000, 100 * MS, P, 2 * MS, 0, 0));
	}

	@Test
	void targetsAtMostOneFramePerRefresh() {
		// the previous frame was meant for 106 ms; even if the refresh time read is old, the next one is 112 ms
		assertEquals(112 * MS, LowLatencyVsync.targetVblank(101 * MS, 94 * MS, P, 2 * MS, 106 * MS, 0));
		// the refresh times are measured, so a previous target a little off still counts as the same refresh
		assertEquals(112 * MS, LowLatencyVsync.targetVblank(101 * MS, 100 * MS, P, 2 * MS, 106_200_000, 0));
	}

	@Test
	void triesTheNextRefreshWhenLittleTimeIsNeeded() {
		// 120 Hz; the previous frame was shown at 100 ms, glFinish() returned at 101.5 ms
		final long p = 8_333_333;
		// with a 7 ms lead, the next refresh would have needed the frame to start at 101.33 ms: left out
		assertEquals(100 * MS + 2 * p, LowLatencyVsync.targetVblank(101_500_000, 100 * MS, p, 7 * MS, 100 * MS, 0));
		// with only 1 ms needed, it is tried
		assertEquals(100 * MS + p, LowLatencyVsync.targetVblank(101_500_000, 100 * MS, p, 1 * MS, 100 * MS, 0));
	}

	@Test
	void skipsRefreshes() {
		// previous frame meant for 106 ms was late: it is shown at 112 ms, so the next frame is meant for 118 ms
		assertEquals(118 * MS, LowLatencyVsync.targetVblank(107 * MS, 106 * MS, P, 2 * MS, 106 * MS, 1));
		// when pacing starts, 3 refreshes are left out
		assertEquals(124 * MS, LowLatencyVsync.targetVblank(101 * MS, 100 * MS, P, 2 * MS, 0, 3));
	}

	@Test
	void refreshTimeFollowsEarlyEventsAtOnce() {
		assertEquals(100 * MS, LowLatencyVsync.nextPhase(0, 100 * MS, 0));
		assertEquals(100 * MS, LowLatencyVsync.nextPhase(94 * MS, 100 * MS, 0));
		// expected at 106 ms, came at 105.9 ms
		assertEquals(105_900_000, LowLatencyVsync.nextPhase(100 * MS, 105_900_000, P));
	}

	@Test
	void refreshTimeFollowsLateEventsSlowly() {
		// expected at 106 ms, the thread woke up 1.6 ms late: moves 0.1 ms
		assertEquals(106_100_000, LowLatencyVsync.nextPhase(100 * MS, 107_600_000, P));
		// two refreshes were missed: expected at 118 ms
		assertEquals(118 * MS, LowLatencyVsync.nextPhase(100 * MS, 118 * MS, P));
	}

	@Test
	void glFinishReturningAtTheRefresh() {
		// frame meant for 106 ms
		assertFalse(LowLatencyVsync.returnedAtRefresh(104 * MS, 106 * MS));
		assertTrue(LowLatencyVsync.returnedAtRefresh(105_900_000, 106 * MS));
		assertTrue(LowLatencyVsync.returnedAtRefresh(106_300_000, 106 * MS));
		// shown at 106 ms, glFinish() returned a little after it
		assertFalse(LowLatencyVsync.missedRefresh(106_300_000, 106 * MS, P));
		// shown one refresh later
		assertTrue(LowLatencyVsync.missedRefresh(112_100_000, 106 * MS, P));
	}

	@Test
	void shownIsKnownWhenGlFinishKeepsWaitingForTheRefresh() {
		final LowLatencyVsync.ShownDetector shown = new LowLatencyVsync.ShownDetector();
		int changedAt = -1;
		for (int i = 0; i < 200 && changedAt < 0; i++) {
			if (shown.update(true)) {
				changedAt = i;
			}
		}
		assertTrue(shown.isKnown());
		// about 2/3 s at 165 Hz
		assertTrue(changedAt > 100 && changedAt < 120, "changed at " + changedAt);
		// a few frames where glFinish() returned early do not change it
		for (int i = 0; i < 5; i++) {
			assertFalse(shown.update(false));
		}
		assertTrue(shown.isKnown());
		for (int i = 0; i < 100; i++) {
			shown.update(false);
		}
		assertFalse(shown.isKnown());
	}

	@Test
	void shownIsNotKnownWhenGlFinishOnlySometimesReturnsAtTheRefresh() {
		final LowLatencyVsync.ShownDetector shown = new LowLatencyVsync.ShownDetector();
		for (int i = 0; i < 1000; i++) {
			shown.update(i % 5 == 0);
		}
		assertFalse(shown.isKnown());
	}

	@Test
	void leadIsRaisedAfterTwoMissedRefreshesWithin30Seconds() {
		final LowLatencyVsync.ExtraSafety extra = new LowLatencyVsync.ExtraSafety();
		final long s = 1_000_000_000L;
		assertFalse(extra.missed(10 * s));
		// 31 s later: not raised
		assertFalse(extra.missed(41 * s));
		assertEquals(0, extra.get());
		assertTrue(extra.missed(50 * s));
		assertEquals(500_000, extra.get());
		// the next raise needs two more
		assertFalse(extra.missed(51 * s));
		assertTrue(extra.missed(52 * s));
		assertEquals(1_000_000, extra.get());
		for (int i = 0; i < 20; i++) {
			extra.missed((53 + i) * s);
		}
		assertEquals(4_000_000, extra.get());
	}

	@Test
	void leadIsLoweredAfter60QuietSeconds() {
		final LowLatencyVsync.ExtraSafety extra = new LowLatencyVsync.ExtraSafety();
		final long s = 1_000_000_000L;
		extra.missed(10 * s);
		extra.missed(11 * s);
		extra.missed(12 * s);
		extra.missed(13 * s);
		assertEquals(1_000_000, extra.get());
		// 59 s after the last such frame: not yet
		assertFalse(extra.quiet(72 * s));
		assertTrue(extra.quiet(73 * s));
		assertEquals(500_000, extra.get());
		// the next step down needs another 60 s
		assertFalse(extra.quiet(100 * s));
		assertTrue(extra.quiet(133 * s));
		assertEquals(0, extra.get());
		assertFalse(extra.quiet(300 * s));
	}

	@Test
	void resetTakesBackTheAddedLead() {
		final LowLatencyVsync.ExtraSafety extra = new LowLatencyVsync.ExtraSafety();
		final long s = 1_000_000_000L;
		extra.missed(10 * s);
		extra.missed(11 * s);
		extra.reset();
		assertEquals(0, extra.get());
		// one more such frame does not raise it again right away
		assertFalse(extra.missed(12 * s));
	}

	@Test
	void recentMissesCountsTheLast32Frames() {
		final LowLatencyVsync.RecentMisses misses = new LowLatencyVsync.RecentMisses();
		for (int i = 0; i < 40; i++) {
			misses.add(true);
		}
		assertEquals(32, misses.count());
		for (int i = 0; i < 10; i++) {
			misses.add(false);
		}
		assertEquals(22, misses.count());
		misses.clear();
		assertEquals(0, misses.count());
	}

}
