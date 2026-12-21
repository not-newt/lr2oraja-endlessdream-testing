package bms.player.beatoraja.input;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Tests for {@link Win32KeyState#isAltGr(short)}. */
class Win32KeyStateTest {

	@Test
	void ctrlAndAltIsAltGr() {
		// @ on the German layout, and an AltGr character with Shift
		assertTrue(Win32KeyState.isAltGr((short) 0x0651));
		assertTrue(Win32KeyState.isAltGr((short) 0x0732));
	}

	@Test
	void otherShiftStatesAreNotAltGr() {
		// not on the layout
		assertFalse(Win32KeyState.isAltGr((short) 0xFFFF));
		// Shift, Ctrl, none
		assertFalse(Win32KeyState.isAltGr((short) 0x0151));
		assertFalse(Win32KeyState.isAltGr((short) 0x0241));
		assertFalse(Win32KeyState.isAltGr((short) 0x0041));
	}
}
