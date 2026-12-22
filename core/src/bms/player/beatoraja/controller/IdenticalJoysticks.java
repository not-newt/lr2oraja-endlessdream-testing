package bms.player.beatoraja.controller;

import java.util.Arrays;

/**
 * Finds out which of several identical DirectInput devices is a GLFW joystick, by its button presses.
 * <p>
 * GLFW reports the same name and GUID for two controllers of the same model, and their order can differ from
 * DirectInput's after one was plugged in again. So for every new press in the GLFW state, this looks at which of the
 * devices had that button down around that time. When only one had, that is a hit for this device, and after
 * {@link #PRESSES} hits in a row it is the joystick.
 * <p>
 * GLFW is read once per frame, so its state can be older than the devices' state. Comparing the two states at one
 * poll does not work: right after a press, the state from before the press is the same as that of the other, idle
 * device. For the same reason, and because switches bounce, a press is only looked at {@link #AFTER} ns after GLFW
 * showed it. Axes are not used: a turntable passes the position at which the one of the other device rests.
 */
final class IdenticalJoysticks {

	/** hits in a row needed */
	private static final int PRESSES = 2;
	/** a device had the press when the button was down in any poll from this long before GLFW showed it (ns) ... */
	private static final long BEFORE = 50_000_000;
	/** ... until this long after (ns) */
	private static final long AFTER = 10_000_000;
	/** when two polls in that time were further apart than this (ns), a press can have been missed: not looked at */
	private static final long MAX_GAP = 5_000_000;
	private static final long NEVER = Long.MIN_VALUE / 2;

	private final int[] hits;
	/** last time each button was down, by device */
	private final long[][] lastDown;
	private final boolean[] glfwState;
	/** when GLFW showed the press that is still to be looked at, or NEVER, by button */
	private final long[] shown;

	private long start;
	private long lastPoll;
	private long lastGap = NEVER;

	IdenticalJoysticks(int devices, int buttons) {
		hits = new int[devices];
		lastDown = new long[devices][buttons];
		for (long[] times : lastDown) {
			Arrays.fill(times, NEVER);
		}
		glfwState = new boolean[buttons];
		shown = new long[buttons];
		Arrays.fill(shown, NEVER);
	}

	/**
	 * Call once per poll.
	 *
	 * @param glfw the button state GLFW reports for the joystick
	 * @param devices the button state of each device, null for one that is gone
	 * @param nanoTime System.nanoTime()
	 * @return index of the device that is the joystick, or -1 while that is not known
	 */
	int update(boolean[] glfw, boolean[][] devices, long nanoTime) {
		if (lastGap == NEVER) {
			// nothing is known about the time before the first poll
			start = nanoTime;
			lastGap = 0;
		}
		final long now = nanoTime - start;
		if (now - lastPoll > MAX_GAP) {
			lastGap = now;
		}
		lastPoll = now;

		for (int i = 0; i < devices.length; i++) {
			for (int button = 0; devices[i] != null && button < glfwState.length; button++) {
				if (devices[i][button]) {
					lastDown[i][button] = now;
				}
			}
		}
		for (int button = 0; button < glfwState.length; button++) {
			final boolean pressed = glfw[button];
			if (pressed && !glfwState[button] && shown[button] == NEVER) {
				shown[button] = now;
			}
			glfwState[button] = pressed;
			if (shown[button] != NEVER && now - shown[button] >= AFTER) {
				final long from = shown[button] - BEFORE;
				shown[button] = NEVER;
				if (lastGap < from) {
					final int found = hit(devices, button, from);
					if (found >= 0) {
						return found;
					}
				}
			}
		}
		return -1;
	}

	/** @return the device that has enough hits now, or -1 */
	private int hit(boolean[][] devices, int button, long from) {
		int device = -1;
		int count = 0;
		for (int i = 0; i < devices.length; i++) {
			if (devices[i] != null && lastDown[i][button] >= from) {
				device = i;
				count++;
			}
		}
		if (count > 1) {
			// the same button on more than one of them: says nothing
			return -1;
		}
		for (int i = 0; i < hits.length; i++) {
			hits[i] = i == device ? hits[i] + 1 : 0;
		}
		return device >= 0 && hits[device] >= PRESSES ? device : -1;
	}
}
