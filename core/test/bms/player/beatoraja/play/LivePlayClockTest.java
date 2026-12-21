package bms.player.beatoraja.play;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Tests for {@link LivePlayClock}. */
class LivePlayClockTest {

    @Test
    void zeroWhilePlayTimerIsOff() {
        assertEquals(0, LivePlayClock.livePlayMicroTime(Long.MIN_VALUE, 5_000_000, 5_004_000, 100));
    }

    @Test
    void normalSpeedFollowsTheClockBetweenFrames() {
        // play started at 1.000 s, the frame started at 5.000 s, the clock now reads 5.004 s
        assertEquals(4_004_000, LivePlayClock.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 100));
    }

    @Test
    void onAFrameBoundaryItEqualsTheFrameTime() {
        assertEquals(4_000_000, LivePlayClock.livePlayMicroTime(1_000_000, 5_000_000, 5_000_000, 100));
    }

    @Test
    void clockBehindFrameTimeUsesTheFrameTime() {
        // e.g. while timers are frozen
        assertEquals(4_000_000, LivePlayClock.livePlayMicroTime(1_000_000, 5_000_000, 4_990_000, 100));
    }

    @Test
    void otherPlaySpeedsScaleTheTimeSinceTheFrame() {
        assertEquals(4_002_000, LivePlayClock.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 50));
        assertEquals(4_012_000, LivePlayClock.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 300));
    }

    @Test
    void meetsTheNextFrameExactlyWhenPlaySpeedIsNot100() {
        // BMSPlayer.render() moves TIMER_PLAY by deltatime * (100 - playspeed) / 100 each frame (movePlayTimer).
        // Just before the next frame, the live time must equal that frame's play time.
        for (int speed : new int[] { 25, 50, 100, 200, 300 }) {
            final long playStart = 1_000_000;
            final long frame1 = 5_000_000;
            final long frame2 = 5_008_000;
            final long nextPlayStart = playStart + (frame2 - frame1) * (100 - speed) / 100;

            final long liveJustBefore = LivePlayClock.livePlayMicroTime(playStart, frame1, frame2, speed);
            final long atNextFrame = LivePlayClock.livePlayMicroTime(nextPlayStart, frame2, frame2, speed);

            assertEquals(atNextFrame, liveJustBefore, "speed " + speed);
        }
    }

    @Test
    void readsTheStoredFrameNotANewerFrameTime() {
        // frame 1 at 5.000 s ends with TIMER_PLAY at 1.000 s, at 25 %
        final LivePlayClock clock = new LivePlayClock();
        clock.endFrame(5_000_000, 1_000_000, 25);
        final long beforeFrame2 = clock.now(5_016_000);
        // frame 2 starts at 5.016 s: until render() has moved TIMER_PLAY and stored the frame, the clock keeps
        // continuing from frame 1 and does not jump ahead
        assertEquals(beforeFrame2 + 250, clock.now(5_017_000));
        final long playStart2 = clock.movePlayTimer(1_000_000, 16_000);
        assertEquals(1_012_000, playStart2);
        clock.endFrame(5_016_000, playStart2, 25);
        assertEquals(beforeFrame2, clock.now(5_016_000));
        assertEquals(beforeFrame2 + 250, clock.now(5_017_000));
    }

    @Test
    void aSpeedChangeTakesEffectAtTheEndOfTheFrame() {
        final LivePlayClock clock = new LivePlayClock();
        clock.endFrame(5_000_000, 1_000_000, 25);
        // the speed is set to 100 % during frame 2: render() still moves TIMER_PLAY for 25 %, as the clock ran
        final long playStart2 = clock.movePlayTimer(1_000_000, 8_000);
        final long justBefore = clock.now(5_008_000);
        clock.endFrame(5_008_000, playStart2, 100);
        assertEquals(justBefore, clock.now(5_008_000));
        // from frame 2 on at 100 %
        assertEquals(justBefore + 4_000, clock.now(5_012_000));
        // and render() does not move TIMER_PLAY at 100 % at frame 3
        assertEquals(playStart2, clock.movePlayTimer(playStart2, 4_000));
    }

    @Test
    void startsAtTheStartPosition() {
        // practice mode from 60 s: stored before the threads start, and again at the end of that frame
        final LivePlayClock clock = new LivePlayClock();
        for (int i = 0; i < 2; i++) {
            clock.endFrame(5_000_000, 5_000_000 - 60_000_000, 100);
            assertEquals(60_000_000, clock.now(5_000_000));
            assertEquals(60_004_000, clock.now(5_004_000));
        }
    }

    @Test
    void zeroBeforeTheFirstFrameAndWhileThePlayTimerIsOff() {
        final LivePlayClock clock = new LivePlayClock();
        assertEquals(0, clock.now(5_000_000));
        clock.endFrame(5_000_000, Long.MIN_VALUE, 100);
        assertEquals(0, clock.now(5_004_000));
    }
}
