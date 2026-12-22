package bms.player.beatoraja.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link IdenticalJoysticks}. GLFW's state is that of device 0, read once per 8 ms frame, and the devices
 * are polled once per ms.
 */
class IdenticalJoysticksTest {

	private static final int BUTTONS = 4;
	private static final int FRAME = 8;

	private final boolean[] glfw = new boolean[BUTTONS];
	private boolean[][] devices = new boolean[2][BUTTONS];
	/** negative, as System.nanoTime() can be */
	private long now = -5_000_000_000L;
	private int polls;
	private IdenticalJoysticks joysticks = new IdenticalJoysticks(2, BUTTONS);

	/** @return the result of the last poll, or the device as soon as it is known */
	private int poll(int millis) {
		for (int i = 0; i < millis; i++) {
			now += 1_000_000;
			if (polls++ % FRAME == 0 && devices[0] != null) {
				System.arraycopy(devices[0], 0, glfw, 0, BUTTONS);
			}
			final int found = joysticks.update(glfw, devices, now);
			if (found >= 0) {
				return found;
			}
		}
		return -1;
	}

	/** presses the button on the given devices for 40 ms, then releases it for 80 ms */
	private int press(int button, int... on) {
		for (int device : on) {
			devices[device][button] = true;
		}
		int found = poll(40);
		for (int device : on) {
			devices[device][button] = false;
		}
		return found >= 0 ? found : poll(80);
	}

	@Test
	void foundAfterTwoPresses() {
		assertEquals(-1, poll(100));
		assertEquals(-1, press(1, 0));
		assertEquals(0, press(1, 0));
	}

	@Test
	void theOrderOfTheDevicesDoesNotMatter() {
		// GLFW's joystick is device 0 in this test, so give the devices in the other order
		poll(100);
		int found = -1;
		for (int i = 0; i < 2 * 120 && found < 0; i++) {
			now += 1_000_000;
			devices[0][2] = i % 120 < 40;
			if (i % FRAME == 0) {
				System.arraycopy(devices[0], 0, glfw, 0, BUTTONS);
			}
			found = joysticks.update(glfw, new boolean[][] { devices[1], devices[0] }, now);
		}
		assertEquals(1, found);
	}

	@Test
	void pressesOnTheOtherDeviceDoNotCount() {
		poll(100);
		for (int i = 0; i < 10; i++) {
			assertEquals(-1, press(i % BUTTONS, 1));
		}
		press(0, 0);
		assertEquals(0, press(0, 0));
	}

	@Test
	void sameButtonOnBothIsSkipped() {
		poll(100);
		for (int i = 0; i < 10; i++) {
			assertEquals(-1, press(0, 0, 1));
		}
		// a different button on each side does count
		devices[1][3] = true;
		assertEquals(-1, press(1, 0));
		assertEquals(0, press(2, 0));
	}

	@Test
	void bounceWhileTheOtherHoldsTheButtonIsNoHit() {
		poll(100);
		for (int i = 0; i < 4; i++) {
			// GLFW reads the press; in the next poll the switch is open again, and the other device has the button down
			while (polls % FRAME != 0) {
				assertEquals(-1, poll(1));
			}
			devices[0][0] = true;
			devices[1][0] = true;
			assertEquals(-1, poll(1));
			devices[0][0] = false;
			assertEquals(-1, poll(2));
			assertEquals(-1, press(0, 0, 1));
		}
	}

	@Test
	void pressesAroundAPauseAreSkipped() {
		poll(100);
		for (int i = 0; i < 4; i++) {
			devices[0][1] = true;
			assertEquals(-1, poll(FRAME));
			now += 20_000_000;
			assertEquals(-1, poll(40));
			devices[0][1] = false;
			assertEquals(-1, poll(80));
		}
	}

	@Test
	void buttonHeldFromTheStartIsSkipped() {
		devices[0][1] = true;
		assertEquals(-1, poll(200));
		devices[0][1] = false;
		assertEquals(-1, poll(80));
		assertEquals(-1, press(1, 0));
		assertEquals(0, press(1, 0));
	}

	@Test
	void hitsHaveToBeInARow() {
		// GLFW's state set by hand: one press that only device 1 had, between presses of device 0
		poll(100);
		assertEquals(-1, press(1, 0));
		polls = 1;
		glfw[2] = true;
		devices[1][2] = true;
		assertEquals(-1, poll(FRAME - 1));
		glfw[2] = false;
		devices[1][2] = false;
		assertEquals(-1, poll(80));
		assertEquals(-1, press(1, 0));
		assertEquals(0, press(1, 0));
	}

	@Test
	void threeDevices() {
		devices = new boolean[3][BUTTONS];
		joysticks = new IdenticalJoysticks(3, BUTTONS);
		poll(100);
		assertEquals(-1, press(0, 0, 2));
		assertEquals(-1, press(1, 0));
		assertEquals(-1, press(2, 1, 2));
		assertEquals(0, press(3, 0));
	}

	@Test
	void lastDeviceLeftStillNeedsItsPresses() {
		poll(100);
		devices[1] = null;
		assertEquals(-1, poll(200));
		assertEquals(-1, press(1, 0));
		assertEquals(0, press(1, 0));
	}

	@Test
	void notTheOtherDeviceWhenTheJoystickIsGone() {
		poll(100);
		final boolean[] other = devices[1];
		devices[0] = null;
		for (int i = 0; i < 10; i++) {
			other[1] = true;
			assertEquals(-1, poll(40));
			other[1] = false;
			assertEquals(-1, poll(80));
		}
	}
}
