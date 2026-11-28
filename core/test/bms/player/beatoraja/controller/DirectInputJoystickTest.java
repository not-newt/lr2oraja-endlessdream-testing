package bms.player.beatoraja.controller;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.sun.jna.Memory;

/** Tests for {@link DirectInputJoystick#matchesGuid(com.sun.jna.Pointer, String)}. */
class DirectInputJoystickTest {

	/** a DIDEVICEINSTANCEW with only guidProduct set: Data1 at 20, Data4[2..7] at 30 */
	private static Memory instance(int data1, String data4Tail) {
		final Memory m = new Memory(64);
		m.clear();
		m.setInt(20, data1);
		m.write(30, data4Tail.getBytes(StandardCharsets.US_ASCII), 0, 6);
		return m;
	}

	@Test
	void vendorAndProductIdAreInGlfwsOrder() {
		// vendor 0x1CCF, product 0x8048: Data1 is product << 16 | vendor
		final Memory m = instance(0x80481CCF, "PIDVID");
		assertTrue(DirectInputJoystick.matchesGuid(m, "03000000cf1c00004880000000000000"));
		// other product
		assertFalse(DirectInputJoystick.matchesGuid(m, "03000000cf1c00004980000000000000"));
		// vendor and product swapped
		assertFalse(DirectInputJoystick.matchesGuid(m, "030000004880000000cf1c0000000000"));
	}

	@Test
	void withoutVendorAndProductGlfwUsesTheName() {
		// GLFW builds this GUID from the device name, which is compared separately
		final Memory m = instance(0x12345678, "ABCDEF");
		assertTrue(DirectInputJoystick.matchesGuid(m, "05000000436f6e74726f6c6c65720000"));
		assertFalse(DirectInputJoystick.matchesGuid(m, "03000000cf1c00004880000000000000"));
	}

	@Test
	void noGlfwGuid() {
		assertFalse(DirectInputJoystick.matchesGuid(instance(0x80481CCF, "PIDVID"), null));
	}
}
