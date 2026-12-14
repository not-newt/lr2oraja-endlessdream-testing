package bms.player.beatoraja.play;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaneRendererTest {

    @Test
    void noteTimeKeepsMicroseconds() {
        assertEquals(234_317, LaneRenderer.noteMicroTime(1_234_567, 1_000_250, 0));
    }

    @Test
    void noteTimeAddsJudgeTiming() {
        assertEquals(234_317 - 15_000, LaneRenderer.noteMicroTime(1_234_567, 1_000_250, -15));
        assertEquals(234_317 + 8_000, LaneRenderer.noteMicroTime(1_234_567, 1_000_250, 8));
    }

    @Test
    void notesMoveEvenlyAt120Hz() {
        // frames 8333.33 us apart, from a play start in the middle of a millisecond
        final long start = 5_000_400;
        long previous = LaneRenderer.noteMicroTime(start, start, 0);
        for (int frame = 1; frame <= 120; frame++) {
            final long now = start + Math.round(frame * 1_000_000.0 / 120);
            final long noteTime = LaneRenderer.noteMicroTime(now, start, 0);
            final long step = noteTime - previous;
            assertTrue(step == 8_333 || step == 8_334, "step " + step + " at frame " + frame);
            previous = noteTime;
        }
    }
}
