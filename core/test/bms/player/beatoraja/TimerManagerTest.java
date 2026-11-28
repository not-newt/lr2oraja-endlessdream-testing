package bms.player.beatoraja;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TimerManagerTest {

    private static void waitMicros(long micros) {
        final long end = System.nanoTime() + micros * 1000;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    @Test
    void liveTimeAdvancesBetweenFrames() {
        TimerManager timer = new TimerManager();
        timer.setMainState(null);
        timer.update();
        final long frame = timer.getNowMicroTime();
        final long before = timer.getLiveMicroTime();

        waitMicros(3000);

        assertEquals(frame, timer.getNowMicroTime(), "frame time only changes in update()");
        assertTrue(timer.getLiveMicroTime() - before >= 3000, "live time follows the clock without update()");
    }

    @Test
    void liveTimeNeverBehindFrameTime() {
        TimerManager timer = new TimerManager();
        timer.setMainState(null);
        for (int i = 0; i < 1000; i++) {
            timer.update();
            assertTrue(timer.getLiveMicroTime() >= timer.getNowMicroTime());
        }
    }

    @Test
    void liveTimeStopsWhileFrozen() {
        TimerManager timer = new TimerManager();
        timer.setMainState(null);
        waitMicros(1000);
        timer.update();
        timer.setFrozen(true);
        final long frozenAt = timer.getNowMicroTime();

        waitMicros(3000);
        timer.update();

        assertEquals(frozenAt, timer.getNowMicroTime());
        assertEquals(frozenAt, timer.getLiveMicroTime());

        timer.setFrozen(false);
        assertTrue(timer.getLiveMicroTime() >= frozenAt + 3000, "after unfreezing, live time is the real time again");
    }
}
