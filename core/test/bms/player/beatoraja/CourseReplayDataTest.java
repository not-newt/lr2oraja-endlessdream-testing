package bms.player.beatoraja;

import org.junit.jupiter.api.Test;

import bms.player.beatoraja.input.KeyInputLog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for {@link ReplayData#validateForCourse()}. */
class CourseReplayDataTest {

    @Test
    void acceptsASongWithoutAKeyPress() {
        var replay = new ReplayData();
        replay.shrink();

        assertTrue(replay.validateForCourse());
        assertEquals(0, replay.keylog.length);
    }

    @Test
    void acceptsAMissingKeyLog() {
        var replay = new ReplayData();
        replay.keylog = null;

        assertTrue(replay.validateForCourse());
        assertEquals(0, replay.keylog.length);
    }

    @Test
    void readsTheKeyLog() {
        var replay = new ReplayData();
        replay.keylog = new KeyInputLog[] { new KeyInputLog(1_000, 0, true), new KeyInputLog(2_000, 0, false) };
        replay.shrink();

        assertTrue(replay.validateForCourse());
        assertEquals(2, replay.keylog.length);
        assertEquals(1_000, replay.keylog[0].getTime());
    }

    @Test
    void rejectsAKeyLogThatCannotBeRead() {
        var replay = new ReplayData();
        replay.keyinput = "bm90IGEga2V5IGxvZw==";

        assertFalse(replay.validateForCourse());
    }

    @Test
    void rejectsAKeyLogWithoutAValidEntry() {
        var replay = new ReplayData();
        replay.keylog = new KeyInputLog[] { new KeyInputLog(1_000, -1, true) };

        assertFalse(replay.validateForCourse());
    }
}
