package bms.player.beatoraja.input;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.badlogic.gdx.Input.Keys;

import bms.player.beatoraja.input.KeyBoardInputProcesseor.ControlKeys;

/** Tests for the lane key table that keeps lane keys out of the control key checks. */
class KeyBoardInputProcesseorTest {

	@Test
	void laneKeysAreInTheTable() {
		final boolean[] table = KeyBoardInputProcesseor.laneKeyTable(new int[] { Keys.Z, -1, Keys.NUM_1, Keys.SHIFT_LEFT });
		assertTrue(KeyBoardInputProcesseor.isLaneKey(table, Keys.Z));
		assertTrue(KeyBoardInputProcesseor.isLaneKey(table, Keys.SHIFT_LEFT));
		assertFalse(KeyBoardInputProcesseor.isLaneKey(table, Keys.X));
		// -1 means not assigned
		assertFalse(KeyBoardInputProcesseor.isLaneKey(table, -1));
		assertFalse(KeyBoardInputProcesseor.isLaneKey(table, 256));
	}

	@Test
	void aControlKeyOnALaneIsALaneKey() {
		final boolean[] table = KeyBoardInputProcesseor.laneKeyTable(new int[] { Keys.Z, Keys.NUM_1, Keys.F1 });
		assertTrue(KeyBoardInputProcesseor.isLaneKey(table, ControlKeys.NUM1.keycode));
		assertTrue(KeyBoardInputProcesseor.isLaneKey(table, ControlKeys.F1.keycode));
		assertFalse(KeyBoardInputProcesseor.isLaneKey(table, ControlKeys.NUM2.keycode));
		assertFalse(KeyBoardInputProcesseor.isLaneKey(table, ControlKeys.ESCAPE.keycode));
	}

	@Test
	void keyCodesOutsideTheTableAreIgnored() {
		final boolean[] table = KeyBoardInputProcesseor.laneKeyTable(new int[] { 300, -5 });
		for (int key = 0; key < 256; key++) {
			assertFalse(KeyBoardInputProcesseor.isLaneKey(table, key));
		}
	}
}
