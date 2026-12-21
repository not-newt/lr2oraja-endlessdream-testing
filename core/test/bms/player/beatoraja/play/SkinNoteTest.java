package bms.player.beatoraja.play;

import bms.player.beatoraja.TimerManager;
import bms.player.beatoraja.skin.SkinSource;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SkinNoteTest {

    @Test
    void keepsTheFrameClockInMicroseconds() {
        final TimerManager timer = new TimerManager();
        timer.setMainState(null);
        // a time that whole milliseconds cannot give
        do {
            timer.update();
        } while (timer.getNowMicroTime() % 1000 == 0);

        final SkinNote note = new SkinNote(new SkinSource[0], new SkinSource[0][], new SkinSource[0]);
        note.readClock(timer);
        assertEquals(timer.getNowMicroTime(), note.microtime);
    }
}
