package bms.player.beatoraja;

import org.junit.jupiter.api.Test;

import bms.player.beatoraja.input.KeyInputLog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayDataTest {

    /** Packs the log like a saved replay and reads it back like a loaded one. */
    private static ReplayData saveAndLoad(KeyInputLog... keylog) {
        var replay = new ReplayData();
        replay.keylog = keylog;
        replay.shrink();
        assertEquals(0, replay.keylog.length);
        replay.validate();
        return replay;
    }

    @Test
    void keepsPressesFromBeforeTheOriginalStartOfTheSong() {
        // The first note is at 857 ms, so the song starts 143 ms later. A press 60 ms into the play is at -83 ms.
        var keylog = saveAndLoad(
                new KeyInputLog(-83_000, 0, true),
                new KeyInputLog(-40_000, 0, false),
                new KeyInputLog(857_000, 2, true)).keylog;

        assertEquals(3, keylog.length);
        assertEquals(-83_000, keylog[0].getTime());
        assertEquals(0, keylog[0].getKeycode());
        assertTrue(keylog[0].isPressed());
        assertEquals(-40_000, keylog[1].getTime());
        assertFalse(keylog[1].isPressed());
        assertEquals(857_000, keylog[2].getTime());
        assertEquals(2, keylog[2].getKeycode());
    }

    @Test
    void dropsEntriesWithoutAKey() {
        var replay = new ReplayData();
        replay.keylog = new KeyInputLog[] { new KeyInputLog(1_000, -1, true), null, new KeyInputLog(2_000, 1, true) };

        assertTrue(replay.validate());
        assertEquals(1, replay.keylog.length);
        assertEquals(1, replay.keylog[0].getKeycode());
    }

    @Test
    void isInvalidWithoutAnyKeyInput() {
        assertFalse(new ReplayData().validate());
    }
}
