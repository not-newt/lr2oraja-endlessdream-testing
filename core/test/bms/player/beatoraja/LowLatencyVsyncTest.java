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
	void glFinishThatDoesNotWaitIsRuledOutAfter100Frames() {
		final LowLatencyVsync.ShownDetector shown = new LowLatencyVsync.ShownDetector();
		for (int i = 0; i < LowLatencyVsync.ShownDetector.RULE_OUT_FRAMES - 1; i++) {
			shown.update(false);
			assertFalse(shown.isRuledOut());
		}
		shown.update(false);
		assertTrue(shown.isRuledOut());
		assertFalse(shown.isKnown());
		// now and then returning at the refresh (a frame that was not ready before it) does not change it
		for (int i = 0; i < 200; i++) {
			shown.update(i % 50 == 0);
			assertTrue(shown.isRuledOut());
		}
	}

	@Test
	void ruledOutIsTakenBackWhenGlFinishReturnsAtTheRefreshAgain() {
		final LowLatencyVsync.ShownDetector shown = new LowLatencyVsync.ShownDetector();
		for (int i = 0; i < 200; i++) {
			shown.update(false);
		}
		assertTrue(shown.isRuledOut());
		// a driver that does wait, taken as one that does not: after a few frames it is no longer ruled out, later known
		int frames = 0;
		while (shown.isRuledOut()) {
			shown.update(true);
			frames++;
		}
		assertTrue(frames <= 6, "after " + frames + " frames");
		for (int i = 0; i < 200; i++) {
			shown.update(true);
		}
		assertTrue(shown.isKnown());
		assertFalse(shown.isRuledOut());
	}

	@Test
	void waitingOrSometimesReturningAtTheRefreshIsNotRuledOut() {
		final LowLatencyVsync.ShownDetector waits = new LowLatencyVsync.ShownDetector();
		final LowLatencyVsync.ShownDetector sometimes = new LowLatencyVsync.ShownDetector();
		for (int i = 0; i < 1000; i++) {
			waits.update(true);
			sometimes.update(i % 5 == 0);
			assertFalse(waits.isRuledOut());
			assertFalse(sometimes.isRuledOut());
		}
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
	void vsyncIsInEffectWhenFramesDoNotOutrunTheRefreshes() {
		// 165 Hz, 0.5 s: 82 refreshes
		assertFalse(LowLatencyVsync.vsyncNotInEffect(82, 82));
		// a few frames the driver queues
		assertFalse(LowLatencyVsync.vsyncNotInEffect(86, 82));
		// a PC that cannot keep up with the refresh rate cannot be told apart: taken as V-Sync on
		assertFalse(LowLatencyVsync.vsyncNotInEffect(60, 82));
		// 500 Hz: 250 refreshes
		assertFalse(LowLatencyVsync.vsyncNotInEffect(253, 250));
		assertFalse(LowLatencyVsync.vsyncNotInEffect(283, 250));
		// no refreshes: nothing to compare with
		assertFalse(LowLatencyVsync.vsyncNotInEffect(500, 0));
	}

	@Test
	void vsyncIsNotInEffectWhenFramesOutrunTheRefreshes() {
		// 165 Hz, a 1000 fps cap: 500 frames in 0.5 s
		assertTrue(LowLatencyVsync.vsyncNotInEffect(500, 82));
		// 500 Hz, a PC that renders 600 fps
		assertTrue(LowLatencyVsync.vsyncNotInEffect(300, 250));
		assertTrue(LowLatencyVsync.vsyncNotInEffect(284, 250));
	}

	@Test
	void lateMarginIsAQuarterOfThePeriodAbove250Hz() {
		// 250 Hz and below: 1 ms, as before
		assertEquals(1 * MS, LowLatencyVsync.lateMargin(1_000_000_000L / 60));
		assertEquals(1 * MS, LowLatencyVsync.lateMargin(1_000_000_000L / 165));
		assertEquals(1 * MS, LowLatencyVsync.lateMargin(1_000_000_000L / 240));
		assertEquals(1 * MS, LowLatencyVsync.lateMargin(4 * MS));
		// 360 Hz: 0.69 ms; 500 Hz: 0.5 ms
		assertEquals(694_444, LowLatencyVsync.lateMargin(1_000_000_000L / 360));
		assertEquals(500_000, LowLatencyVsync.lateMargin(2 * MS));
	}

	@Test
	void capIsARefreshPeriodPlusAMargin() {
		// 500 Hz: 2.28 ms, 439 fps
		assertEquals(2_277_778, LowLatencyVsync.capInterval(500, 1000));
		assertEquals(2_277_778, LowLatencyVsync.capInterval(500, 0));
		assertEquals(439, (int) (1e9 / LowLatencyVsync.capInterval(500, 0)));
		// 144 Hz: 138 fps
		assertEquals(138, (int) (1e9 / LowLatencyVsync.capInterval(144, 0)));
		// a lower Max FPS
		assertEquals(8_333_333, LowLatencyVsync.capInterval(144, 120));
	}

	@Test
	void periodIsTheMedianSoMissedRefreshesDoNotChangeIt() {
		final long[] intervals = new long[15];
		final long[] sorted = new long[15];
		// 500 Hz, the refresh thread missed 7 of 15 refreshes (each one makes an interval of two periods)
		for (int i = 0; i < intervals.length; i++) {
			intervals[i] = i % 2 == 0 ? 2 * MS + 10_000 : 4 * MS;
		}
		assertEquals(2 * MS + 10_000, LowLatencyVsync.medianPeriod(intervals, sorted));
		// the intervals are left as they are
		assertEquals(4 * MS, intervals[1]);
	}

	@Test
	void fixedRefreshRateIsNotTakenAsVariable() {
		final LowLatencyVsync.VrrDetector vrr = new LowLatencyVsync.VrrDetector();
		// 165 Hz measured as 164.74 Hz for 10 s
		for (long t = 0; t < 10_000 * MS; t += 6 * MS) {
			assertFalse(vrr.update(t, 6_070_000, 165, false));
		}
		// display mode not known
		for (long t = 0; t < 10_000 * MS; t += 6 * MS) {
			assertFalse(vrr.update(t, 3 * MS, 0, false));
		}
	}

	@Test
	void variableRefreshRateIsSeenWhenTheRateStaysLowForASecond() {
		final LowLatencyVsync.VrrDetector vrr = new LowLatencyVsync.VrrDetector();
		// 500 Hz monitor, 420 Hz measured for 0.9 s, then 500 Hz again: not taken as variable
		long t = 0;
		for (; t < 900 * MS; t += 2 * MS) {
			assertFalse(vrr.update(t, 2_380_952, 500, false));
		}
		assertFalse(vrr.update(t, 2 * MS, 500, false));
		// 420 Hz for a second
		final long start = t + 2 * MS;
		boolean changed = false;
		for (t = start; t < start + 1_100 * MS && !changed; t += 2 * MS) {
			changed = vrr.update(t, 2_380_952, 500, false);
		}
		assertTrue(changed);
		assertTrue(t - start >= 1_000 * MS, "after " + (t - start) / MS + " ms");
	}

	@Test
	void cappedFramesStayCappedUntilTheRateMatchesTheMonitor() {
		final LowLatencyVsync.VrrDetector vrr = new LowLatencyVsync.VrrDetector();
		// capped at 439 fps on a 500 Hz monitor: the refreshes follow the frames
		for (long t = 0; t < 10_000 * MS; t += 2 * MS) {
			assertFalse(vrr.update(t, 2_277_778, 500, true));
		}
		// 60 Hz monitor capped at 59 fps
		for (long t = 0; t < 10_000 * MS; t += 17 * MS) {
			assertFalse(vrr.update(t, LowLatencyVsync.capInterval(60, 0), 60, true));
		}
		// the monitor refreshes at its own rate again (G-Sync turned off): back to fixed after a second
		boolean changed = false;
		long t = 0;
		for (; t < 1_100 * MS && !changed; t += 2 * MS) {
			changed = vrr.update(t, 2_001_000, 500, true);
		}
		assertTrue(changed);
		assertTrue(t >= 1_000 * MS);
	}

	@Test
	void aGapInTheRefreshTimesStartsTheSecondOverAlsoWhileCapped() {
		final LowLatencyVsync.VrrDetector vrr = new LowLatencyVsync.VrrDetector();
		// capped on a 500 Hz monitor, refreshes at the monitor's rate for 0.5 s
		long t = 0;
		for (; t < 500 * MS; t += 2 * MS) {
			assertFalse(vrr.update(t, 2_001_000, 500, true));
		}
		// no refresh times for 0.6 s (beforeFrame() passes 0 then)
		for (; t < 1_100 * MS; t += 2 * MS) {
			assertFalse(vrr.update(t, 0, 500, true));
		}
		// at the monitor's rate again: the cap ends a full second after the gap, not right away
		final long start = t;
		boolean changed = false;
		for (; t < start + 1_100 * MS && !changed; t += 2 * MS) {
			changed = vrr.update(t, 2_001_000, 500, true);
		}
		assertTrue(changed);
		assertTrue(t - start >= 1_000 * MS, "after " + (t - start) / MS + " ms");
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

	/** 120 Hz */
	private static final long P120 = 8_333_333;

	/**
	 * Changes the lead until it is the wanted one.
	 *
	 * @return the number of frames that took; no step is over 1/256 of the period, and it never goes past wanted
	 */
	private static int framesUntilWanted(long lead, long wanted, long atLeast) {
		final boolean up = wanted > lead;
		int frames = 0;
		while (lead != wanted) {
			final long next = LowLatencyVsync.nextLead(lead, wanted, atLeast, P120);
			assertTrue(up ? next > lead && next <= wanted : next < lead && next >= wanted, lead + " to " + next);
			assertTrue(Math.abs(next - lead) <= P120 / 256, lead + " to " + next);
			lead = next;
			frames++;
		}
		// and it stays there
		assertEquals(wanted, LowLatencyVsync.nextLead(lead, wanted, atLeast, P120));
		return frames;
	}

	@Test
	void firstFrameGetsTheWantedLead() {
		assertEquals(2_900_000, LowLatencyVsync.nextLead(0, 2_900_000, 2_150_000, P120));
	}

	@Test
	void leadIsLoweredGradually() {
		// a frame of 4.67 ms is no longer among the last 512: about a second at 120 Hz
		final int frames = framesUntilWanted(6_670_000, 2_900_000, 2_150_000);
		assertTrue(frames > 100 && frames < 130, "after " + frames + " frames");
	}

	@Test
	void smallRaiseOfTheLeadIsGradual() {
		// 0.6 ms more, and the lead is still enough for the longest frame
		final int frames = framesUntilWanted(4_000_000, 4_600_000, 3_850_000);
		assertTrue(frames > 15 && frames < 25, "after " + frames + " frames");
	}

	@Test
	void raiseOfTheLeadThatIsNeededIsMadeAtOnce() {
		// a frame of 4.67 ms came: it needs at least 5.92 ms, the rest is gradual
		final long lead = LowLatencyVsync.nextLead(2_900_000, 6_670_000, 5_920_000, P120);
		assertEquals(5_920_000, lead);
		final int frames = framesUntilWanted(lead, 6_670_000, 5_920_000);
		assertTrue(frames > 15 && frames < 30, "after " + frames + " frames");
	}

	@Test
	void leadTooLongForANewRefreshRateIsCutToTheLongestAllowed() {
		// 7 ms at 120 Hz, then 240 Hz: at most 3.67 ms, and gradually on from there
		final long p = 1_000_000_000L / 240;
		assertEquals(p - 500_000 - p / 256, LowLatencyVsync.nextLead(7 * MS, 3_000_000, 2_250_000, p));
	}

	@Test
	void longestLeadIsLoweredGraduallyWhenThePeriodVaries() {
		// at the limit for one period measured, and the next one is 5 us shorter
		final long next = LowLatencyVsync.nextLead(P120 - 500_000, 2_900_000, 2_150_000, P120 - 5_000);
		assertTrue(P120 - 500_000 - next <= 5_000 + P120 / 256, "to " + next);
	}

	/** @return how many of the intervals were reported as waits without a refresh */
	private static int withoutRefresh(int rounds, long... intervals) {
		final LowLatencyVsync.NoRefreshDetector detector = new LowLatencyVsync.NoRefreshDetector();
		int reported = 0;
		for (int i = 0; i < rounds; i++) {
			for (long interval : intervals) {
				if (detector.add(interval)) {
					reported++;
				}
			}
		}
		return reported;
	}

	@Test
	void refreshesAreNotTakenAsWaitsWithoutARefresh() {
		// 60, 165, 500 and 1000 Hz
		assertEquals(0, withoutRefresh(1000, 16_666_667));
		assertEquals(0, withoutRefresh(1000, 6_060_606));
		assertEquals(0, withoutRefresh(1000, 2 * MS));
		assertEquals(0, withoutRefresh(1000, 1 * MS));
	}

	@Test
	void aLateWakeUpIsNotTakenAsAWaitWithoutARefresh() {
		// woke up 1.9 ms late at 500 Hz: the next wait takes 0.1 ms, again and again
		assertEquals(0, withoutRefresh(1000, 3_900_000, 100_000));
		// 0.7 ms late at 1000 Hz
		assertEquals(0, withoutRefresh(1000, 1_700_000, 300_000));
	}

	@Test
	void waitsThatReturnAtOnceAreSeenAfterAFew() {
		final LowLatencyVsync.NoRefreshDetector detector = new LowLatencyVsync.NoRefreshDetector();
		detector.add(6 * MS);
		for (int i = 1; i < LowLatencyVsync.NoRefreshDetector.WAITS; i++) {
			assertFalse(detector.add(2_000));
		}
		assertTrue(detector.add(2_000));
		// starts over
		assertFalse(detector.add(2_000));
	}
}
