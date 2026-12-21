package bms.player.beatoraja.play;

import bms.player.beatoraja.TimerManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static bms.player.beatoraja.skin.SkinProperty.TIMER_PLAY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaneRendererTest {

    /** the chart preview's start timer */
    private static final int TIMER_PREVIEW = 141;

    private final TimerManager timer = new TimerManager();

    @BeforeEach
    void turnAllTimersOff() {
        timer.setMainState(null);
        timer.update();
    }

    @Test
    void noteTimeKeepsMicroseconds() {
        timer.setMicroTimer(TIMER_PLAY, 1_000_250);
        assertEquals(234_317, LaneRenderer.noteMicroTime(timer, 1_234_567, 0));
    }

    @Test
    void noteTimeAddsJudgeTiming() {
        timer.setMicroTimer(TIMER_PLAY, 1_000_250);
        assertEquals(234_317 - 15_000, LaneRenderer.noteMicroTime(timer, 1_234_567, -15));
        assertEquals(234_317 + 8_000, LaneRenderer.noteMicroTime(timer, 1_234_567, 8));
    }

    @Test
    void notesMoveEvenlyAt120Hz() {
        // frames 8333.33 us apart, from a play start in the middle of a millisecond
        final long start = 5_000_400;
        timer.setMicroTimer(TIMER_PLAY, start);
        long previous = LaneRenderer.noteMicroTime(timer, start, 0);
        for (int frame = 1; frame <= 120; frame++) {
            final long now = start + Math.round(frame * 1_000_000.0 / 120);
            final long noteTime = LaneRenderer.noteMicroTime(timer, now, 0);
            final long step = noteTime - previous;
            assertTrue(step == 8_333 || step == 8_334, "step " + step + " at frame " + frame);
            previous = noteTime;
        }
    }

    @Test
    void previewTimerIsUsedOnlyWhilePlayTimerIsOff() {
        timer.setMicroTimer(TIMER_PREVIEW, 200_100);
        assertEquals(1_034_467, LaneRenderer.noteMicroTime(timer, 1_234_567, 0));
        timer.setMicroTimer(TIMER_PLAY, 1_000_250);
        assertEquals(234_317, LaneRenderer.noteMicroTime(timer, 1_234_567, 0));
    }

    @Test
    void onlyTheJudgeTimingWhileNoStartTimerIsOn() {
        assertEquals(0, LaneRenderer.noteMicroTime(timer, 1_234_567, 0));
        assertEquals(-15_000, LaneRenderer.noteMicroTime(timer, 1_234_567, -15));
    }
}
