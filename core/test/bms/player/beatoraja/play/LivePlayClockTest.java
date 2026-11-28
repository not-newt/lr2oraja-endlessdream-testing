package bms.player.beatoraja.play;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Tests for {@link BMSPlayer#livePlayMicroTime(long, long, long, int)}. */
class LivePlayClockTest {

    @Test
    void zeroWhilePlayTimerIsOff() {
        assertEquals(0, BMSPlayer.livePlayMicroTime(Long.MIN_VALUE, 5_000_000, 5_004_000, 100));
    }

    @Test
    void normalSpeedFollowsTheClockBetweenFrames() {
        // play started at 1.000 s, the frame started at 5.000 s, the clock now reads 5.004 s
        assertEquals(4_004_000, BMSPlayer.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 100));
    }

    @Test
    void onAFrameBoundaryItEqualsTheFrameTime() {
        assertEquals(4_000_000, BMSPlayer.livePlayMicroTime(1_000_000, 5_000_000, 5_000_000, 100));
    }

    @Test
    void clockBehindFrameTimeUsesTheFrameTime() {
        // e.g. while timers are frozen
        assertEquals(4_000_000, BMSPlayer.livePlayMicroTime(1_000_000, 5_000_000, 4_990_000, 100));
    }

    @Test
    void otherPlaySpeedsScaleTheTimeSinceTheFrame() {
        assertEquals(4_002_000, BMSPlayer.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 50));
        assertEquals(4_012_000, BMSPlayer.livePlayMicroTime(1_000_000, 5_000_000, 5_004_000, 300));
    }

    @Test
    void meetsTheNextFrameExactlyWhenPlaySpeedIsNot100() {
        // BMSPlayer.render() moves TIMER_PLAY by deltatime * (100 - playspeed) / 100 each frame.
        // Just before the next frame, the live time must equal that frame's play time.
        for (int speed : new int[] { 25, 50, 100, 200, 300 }) {
            final long playStart = 1_000_000;
            final long frame1 = 5_000_000;
            final long frame2 = 5_008_000;
            final long nextPlayStart = playStart + (frame2 - frame1) * (100 - speed) / 100;

            final long liveJustBefore = BMSPlayer.livePlayMicroTime(playStart, frame1, frame2, speed);
            final long atNextFrame = BMSPlayer.livePlayMicroTime(nextPlayStart, frame2, frame2, speed);

            assertEquals(atNextFrame, liveJustBefore, "speed " + speed);
        }
    }
}
