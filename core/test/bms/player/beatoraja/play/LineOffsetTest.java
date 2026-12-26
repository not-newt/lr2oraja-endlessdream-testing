package bms.player.beatoraja.play;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for {@link LaneRenderer#lineOffset}. */
class LineOffsetTest {

    /** the lowest pixel row whose center is covered by an image drawn at y, as SkinObjectRenderer draws it */
    private static int lowestRow(double y) {
        int row = (int) Math.floor(y) - 1;
        while (row + 0.5 < y + 0.01) {
            row++;
        }
        return row;
    }

    @Test
    void isZeroAtTheJudgeLine() {
        assertEquals(0, LaneRenderer.lineOffset(200, 200));
        assertEquals(0, LaneRenderer.lineOffset(200.4, 200.4));
        assertEquals(0, LaneRenderer.lineOffset(200.7, 200.7));
    }

    @Test
    void lineAndNoteMoveInTheSameFrames() {
        // the judge line at a whole pixel, and with a lift that puts it between two
        for (double hl : new double[] { 200, 200.25, 200.4, 200.6, 200.9 }) {
            for (double y = hl; y < hl + 1000; y += 3.37) {
                assertEquals(lowestRow(y), lowestRow(hl + LaneRenderer.lineOffset(y, hl)), "at " + y + ", judge line " + hl);
            }
        }
    }
}
