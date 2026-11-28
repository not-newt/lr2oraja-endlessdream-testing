package bms.player.beatoraja;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
