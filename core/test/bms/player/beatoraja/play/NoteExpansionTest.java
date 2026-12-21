package bms.player.beatoraja.play;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for {@link LaneRenderer#noteExpansion}. */
class NoteExpansionTest {

    @Test
    void growsToTheFullRateAndShrinksBack() {
        for (int rate : new int[] { 80, 110, 150 }) {
            assertEquals(1f, LaneRenderer.noteExpansion(0, rate));
            assertEquals(rate / 100f, LaneRenderer.noteExpansion(9, rate), 1e-6f);
            assertEquals(1f, LaneRenderer.noteExpansion(159, rate));
            assertEquals(1f, LaneRenderer.noteExpansion(159.001f, rate));
            assertEquals(1f, LaneRenderer.noteExpansion(10_000, rate));
        }
    }

    @Test
    void shrinksEvenlyAt120Hz() {
        // 10 % over 150 ms, in frames 8.333 ms apart
        final float frame = 1000f / 120;
        final float expected = 0.1f * frame / 150;
        for (float elapsed = 10; elapsed + frame <= 159; elapsed += frame) {
            final float step = LaneRenderer.noteExpansion(elapsed, 110) - LaneRenderer.noteExpansion(elapsed + frame, 110);
            assertEquals(expected, step, 0.0001f, "at " + elapsed + " ms");
        }
    }

    @Test
    void sameSizeAsBeforeAtWholeMilliseconds() {
        for (int rate : new int[] { 80, 110, 150 }) {
            for (long elapsed = 0; elapsed <= 200; elapsed++) {
                assertEquals(wholeMillisecondFormula(elapsed, rate), LaneRenderer.noteExpansion(elapsed, rate), 1e-6f,
                        "at " + elapsed + " ms, rate " + rate);
            }
        }
    }

    /** the calculation used while the time since the quarter note was in whole milliseconds */
    private static float wholeMillisecondFormula(long elapsed, int rate) {
        if (elapsed < 9) {
            return 1 + (rate / 100.0f - 1) * elapsed / 9f;
        } else if (elapsed <= 159) {
            return 1 + (rate / 100.0f - 1) * (150f - (elapsed - 9f)) / 150f;
        }
        return 1;
    }
}
