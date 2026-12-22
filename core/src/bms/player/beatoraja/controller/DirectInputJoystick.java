package bms.player.beatoraja.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.badlogic.gdx.controllers.Controller;
import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

/**
 * Reads a joystick with DirectInput on Windows.
 * <p>
 * {@link Lwjgl3ControllerManager} reads joysticks through GLFW from the main loop, once per frame (GLFW joystick
 * functions may only be called from the main thread), so the input polling thread sees a button or axis change up
 * to one frame late. This opens the same device with its own DirectInput object, set up the way GLFW 3.4 sets it up
 * in win32_joystick.c (same data format, axis range and object order), so the axes and buttons have the same
 * indices and values as in {@link Lwjgl3Controller}, and reads it on every poll.
 * <p>
 * The device is found by the name and GUID that GLFW reports for the joystick. When no device matches, or the axis
 * and button counts differ from GLFW's, the controller keeps using the GLFW state. XInput controllers are not matched
 * (GLFW reads them through XInput, not DirectInput). Like {@link Lwjgl3ControllerManager}, the state is not updated
 * while the game window does not have focus.
 * <p>
 * Controllers of the same model have the same name and GUID. When more than one device matches, all of them are read
 * and the GLFW state is used until button presses show which one is the joystick (see {@link IdenticalJoysticks}).
 * <p>
 * Right after DirectInput acquires the device, it reports an empty state (axes centered, no buttons pressed) until
 * the controller sends its next report. So until the DirectInput state has been the same as the GLFW state once,
 * {@link #getAxis(int)} and {@link #getButton(int)} return the GLFW state, and switching does not change any value.
 * The same applies again whenever the device has to be acquired again.
 * <p>
 * Finding the device can take more than a second (DirectInput lists all input devices), so it is set up on a
 * thread of its own; after that only the input polling thread uses it. Controllers are set up one at a time, since
 * they share one DirectInput object.
 */
public final class DirectInputJoystick {

	private static final Logger logger = LoggerFactory.getLogger(DirectInputJoystick.class);

	// IDirectInput8W methods
	private static final int DI_CREATE_DEVICE = 3;
	private static final int DI_ENUM_DEVICES = 4;
	// IDirectInputDevice8W methods
	private static final int DEVICE_RELEASE = 2;
	private static final int DEVICE_ENUM_OBJECTS = 4;
	private static final int DEVICE_SET_PROPERTY = 6;
	private static final int DEVICE_ACQUIRE = 7;
	private static final int DEVICE_UNACQUIRE = 8;
	private static final int DEVICE_GET_DEVICE_STATE = 9;
	private static final int DEVICE_SET_DATA_FORMAT = 11;
	private static final int DEVICE_POLL = 25;

	private static final int DIRECTINPUT_VERSION = 0x0800;
	private static final int DI8DEVCLASS_GAMECTRL = 4;
	private static final int DIEDFL_ALLDEVICES = 0;
	private static final int DIENUM_CONTINUE = 1;
	private static final int DIDFT_ABSAXIS = 0x2;
	private static final int DIDFT_AXIS = 0x3;
	private static final int DIDFT_BUTTON = 0xC;
	private static final int DIDFT_POV = 0x10;
	private static final int DIDFT_ANYINSTANCE = 0x00FFFF00;
	/** not in dinput.h; GLFW defines it */
	private static final int DIDFT_OPTIONAL = 0x80000000;
	private static final int DIDOI_ASPECTPOSITION = 0x100;
	private static final int DIPH_DEVICE = 0;
	private static final int DIPH_BYID = 2;
	/** DIPROP_AXISMODE and DIPROP_RANGE are MAKEDIPROP(2) and MAKEDIPROP(4): the GUID pointer is the number */
	private static final Pointer DIPROP_AXISMODE = Pointer.createConstant(2);
	private static final Pointer DIPROP_RANGE = Pointer.createConstant(4);
	private static final int DIPROPAXISMODE_ABS = 0;
	private static final int DIERR_INPUTLOST = 0x8007001E;
	private static final int DIERR_NOTACQUIRED = 0x8007000C;

	/** DIJOYSTATE: 6 axes, 2 sliders, 4 POVs, 32 buttons */
	private static final int STATE_SIZE = 80;
	private static final int OFFSET_SLIDER = 24;
	private static final int OFFSET_POV = 32;
	private static final int OFFSET_BUTTON = 48;
	private static final int MAX_SLIDERS = 2;
	private static final int MAX_POVS = 4;
	private static final int MAX_BUTTONS = 32;

	/** order of GLFW's _GLFW_TYPE_* values, used for sorting */
	private static final int TYPE_AXIS = 0;
	private static final int TYPE_SLIDER = 1;
	private static final int TYPE_BUTTON = 2;
	private static final int TYPE_POV = 3;

	// GUID_XAxis, GUID_YAxis, GUID_ZAxis, GUID_RxAxis, GUID_RyAxis, GUID_RzAxis, GUID_Slider, GUID_POV (Data1)
	private static final int[] OBJECT_GUIDS = { 0xA36D02E0, 0xA36D02E1, 0xA36D02E2, 0xA36D02F4, 0xA36D02F5,
			0xA36D02E3, 0xA36D02E4, 0xA36D02F2 };
	private static final int GUID_SLIDER = 6;
	private static final int GUID_POV = 7;
	private static final int[] AXIS_OFFSETS = { 0, 4, 8, 12, 16, 20 };

	/** DirectInput object for the polling thread; never released */
	private static Pointer directInput;
	private static Memory guids;
	/** the DIOBJECTDATAFORMAT array dataFormat points to */
	private static Memory dataFormatObjects;
	private static Memory dataFormat;

	private final Lwjgl3ControllerManager manager;
	private final Lwjgl3Controller glfw;
	/** null while it is not known which of {@link #candidates} is the joystick */
	private Device device;
	/** the devices that can be the joystick, null for one that is gone; null once {@link #device} is known */
	private Device[] candidates;
	private boolean[][] candidateButtons;
	private IdenticalJoysticks identical;
	/** true once the DirectInput state has been the same as the GLFW state, see the class comment */
	private boolean synced;

	/** @param byPresses whether button presses have to show which device it is, also when only one is left */
	private DirectInputJoystick(Lwjgl3Controller controller, List<Device> devices, boolean byPresses) {
		this.manager = controller.manager;
		this.glfw = controller;
		if (byPresses) {
			candidates = devices.toArray(new Device[0]);
			candidateButtons = devices.stream().map(d -> d.buttons).toArray(boolean[][]::new);
			identical = new IdenticalJoysticks(candidates.length, controller.buttonState.length);
		} else {
			device = devices.get(0);
		}
	}

	/**
	 * Sets up a reader for the controller on a new thread and passes it to {@code done}, or null when it cannot be
	 * read with DirectInput. Does nothing when the controller is not a GLFW joystick on Windows. Until then, callers
	 * keep using the {@link Controller} state.
	 */
	public static void openInBackground(Controller controller, Consumer<DirectInputJoystick> done) {
		if (!(controller instanceof Lwjgl3Controller glfw) || !System.getProperty("os.name", "").startsWith("Windows")) {
			return;
		}
		final Thread thread = new Thread(() -> done.accept(open(glfw)), "DirectInput setup");
		thread.setDaemon(true);
		thread.start();
	}

	private static synchronized DirectInputJoystick open(Lwjgl3Controller glfw) {
		final long start = System.nanoTime();
		final List<Device> devices = new ArrayList<>();
		try {
			final Pointer di = directInput();
			final List<byte[]> matches = findDevices(di, glfw);
			if (matches.isEmpty()) {
				logger.info("Controller {} ({}): no DirectInput device matches; using the GLFW state", label(glfw), glfw.guid);
				return null;
			}
			for (byte[] instance : matches) {
				final Device device = openDevice(di, instance, glfw);
				if (device != null) {
					devices.add(device);
				}
			}
			if (devices.isEmpty()) {
				logger.info("Controller {}: using the GLFW state", label(glfw));
				return null;
			}
			final long millis = (System.nanoTime() - start) / 1000000;
			// when more than one matched, the one left does not have to be the right one: another one can have failed
			if (matches.size() == 1) {
				logger.info("Controller {} is read with DirectInput ({}, set up in {} ms)", label(glfw),
						devices.get(0).description, millis);
				return new DirectInputJoystick(glfw, devices, false);
			}
			logger.info("Controller {}: {} DirectInput devices have this name and ID; using the GLFW state until button presses show which one it is (set up in {} ms)",
					label(glfw), matches.size(), millis);
			return new DirectInputJoystick(glfw, devices, true);
		} catch (Throwable e) {
			logger.warn("Controller {}: DirectInput unavailable, using the GLFW state: {}", label(glfw), e.toString());
			devices.forEach(Device::close);
			return null;
		}
	}

	/** Name and number of the joystick for the log: identical controllers have the same name */
	private static String label(Lwjgl3Controller glfw) {
		return glfw.name + " (joystick " + (glfw.index + 1) + ")";
	}

	/** @return the device, or null when its axes and buttons are not the ones GLFW reports */
	private static Device openDevice(Pointer di, byte[] instance, Lwjgl3Controller glfw) {
		final Memory instanceGuid = new Memory(16);
		instanceGuid.write(0, instance, 0, 16);
		final PointerByReference created = new PointerByReference();
		check(method(di, DI_CREATE_DEVICE).invokeInt(new Object[] { di, instanceGuid, created, null }), "CreateDevice");
		final Pointer device = created.getValue();
		try {
			// from here on the same steps as GLFW's deviceCallback()
			check(method(device, DEVICE_SET_DATA_FORMAT).invokeInt(new Object[] { device, dataFormat }), "SetDataFormat");
			final Memory axisMode = property(20, DIPH_DEVICE, 0);
			axisMode.setInt(16, DIPROPAXISMODE_ABS);
			check(method(device, DEVICE_SET_PROPERTY).invokeInt(new Object[] { device, DIPROP_AXISMODE, axisMode }), "SetProperty(AXISMODE)");

			final List<int[]> objects = new ArrayList<>();
			final int[] counts = new int[4];
			final Function setProperty = method(device, DEVICE_SET_PROPERTY);
			final EnumCallback objectCallback = new EnumCallback() {
				@Override
				public int invoke(Pointer object, Pointer ref) {
					final int type = object.getInt(24) & 0xFF;
					if ((type & DIDFT_AXIS) != 0) {
						final int guid = guidIndex(object.getByteArray(4, 16));
						final int offset;
						if (guid == GUID_SLIDER) {
							offset = OFFSET_SLIDER + 4 * counts[TYPE_SLIDER];
						} else if (guid >= 0 && guid < AXIS_OFFSETS.length) {
							offset = AXIS_OFFSETS[guid];
						} else {
							return DIENUM_CONTINUE;
						}
						final Memory range = property(24, DIPH_BYID, object.getInt(24));
						range.setInt(16, -32768);
						range.setInt(20, 32767);
						if (setProperty.invokeInt(new Object[] { device, DIPROP_RANGE, range }) < 0) {
							return DIENUM_CONTINUE;
						}
						final int objectType = guid == GUID_SLIDER ? TYPE_SLIDER : TYPE_AXIS;
						objects.add(new int[] { objectType, offset });
						counts[objectType]++;
					} else if ((type & DIDFT_BUTTON) != 0) {
						objects.add(new int[] { TYPE_BUTTON, OFFSET_BUTTON + counts[TYPE_BUTTON] });
						counts[TYPE_BUTTON]++;
					} else if ((type & DIDFT_POV) != 0) {
						// only for the log: GLFW does not report hats as buttons, and the game does not use them
						counts[TYPE_POV]++;
					}
					return DIENUM_CONTINUE;
				}
			};
			check(method(device, DEVICE_ENUM_OBJECTS).invokeInt(
					new Object[] { device, objectCallback, null, DIDFT_AXIS | DIDFT_BUTTON | DIDFT_POV }), "EnumObjects");
			objects.sort(Comparator.<int[]>comparingInt(o -> o[0]).thenComparingInt(o -> o[1]));

			final int axisCount = counts[TYPE_AXIS] + counts[TYPE_SLIDER];
			if (!sameCountsAsGlfw(counts, glfw.axisState.length, glfw.buttonState.length)) {
				logger.info("Controller {}: DirectInput reports {} axes, {} buttons and {} hats, GLFW {} axes and {} buttons; not using this device",
						label(glfw), axisCount, counts[TYPE_BUTTON], counts[TYPE_POV], glfw.axisState.length, glfw.buttonState.length);
				release(device);
				return null;
			}
			return new Device(device, objects, axisCount, counts[TYPE_BUTTON],
					axisCount + " axes, " + counts[TYPE_BUTTON] + " buttons, " + counts[TYPE_POV] + " hats");
		} catch (Throwable e) {
			release(device);
			throw e;
		}
	}

	/**
	 * Reads the current state. Call once per poll, before {@link #getAxis(int)} and {@link #getButton(int)}.
	 *
	 * @return false when the device cannot be read anymore (for example unplugged); then call {@link #close()}
	 */
	public boolean update() {
		if (!manager.isFocused()) {
			// Lwjgl3ControllerManager does not poll without focus either
			return true;
		}
		if (device == null) {
			if (!readCandidates()) {
				return false;
			}
			final int found = identical.update(glfw.buttonState, candidateButtons, System.nanoTime());
			if (found < 0) {
				return true;
			}
			device = candidates[found];
			candidates[found] = null;
			// not on this thread: it reads the keys, and this can be in the middle of a song
			final Thread thread = new Thread(takeCandidates(), "DirectInput close");
			thread.setDaemon(true);
			thread.start();
			logger.info("Controller {} is read with DirectInput ({}, found by its button presses)", label(glfw), device.description);
		} else {
			final int result = device.read();
			if (result < 0) {
				logger.info("Controller {}: DirectInput read failed (0x{}), using the GLFW state", label(glfw), Integer.toHexString(result));
				return false;
			}
			if (device.reacquired) {
				// the state can be empty until the controller sends its next report
				synced = false;
			}
		}
		if (!synced) {
			synced = sameAsGlfw();
		}
		return true;
	}

	/** @return false when none of the devices can be read anymore */
	private boolean readCandidates() {
		boolean any = false;
		for (int i = 0; i < candidates.length; i++) {
			if (candidates[i] == null) {
				continue;
			}
			final int result = candidates[i].read();
			if (result < 0) {
				logger.info("Controller {}: DirectInput read failed (0x{}) for one of the devices that match", label(glfw), Integer.toHexString(result));
				candidates[i].close();
				candidates[i] = null;
				candidateButtons[i] = null;
			} else {
				any = true;
			}
		}
		return any;
	}

	/** @return closes the devices that are left in {@link #candidates}, which this method sets to null */
	private Runnable takeCandidates() {
		final Device[] left = candidates;
		candidates = null;
		candidateButtons = null;
		identical = null;
		return () -> {
			for (Device candidate : left) {
				if (candidate != null) {
					candidate.close();
				}
			}
		};
	}

	private boolean sameAsGlfw() {
		final float[] axes = device.axes;
		final boolean[] buttons = device.buttons;
		for (int i = 0; i < axes.length; i++) {
			if (axes[i] != glfw.getAxis(i)) {
				return false;
			}
		}
		for (int i = 0; i < buttons.length; i++) {
			if (buttons[i] != glfw.getButton(i)) {
				return false;
			}
		}
		return true;
	}

	/** Same as {@link Lwjgl3Controller#getAxis(int)}, from the last {@link #update()} */
	public float getAxis(int axisCode) {
		if (!synced) {
			return glfw.getAxis(axisCode);
		}
		return axisCode >= 0 && axisCode < device.axes.length ? device.axes[axisCode] : 0;
	}

	/** Same as {@link Lwjgl3Controller#getButton(int)}, from the last {@link #update()} */
	public boolean getButton(int buttonCode) {
		if (!synced) {
			return glfw.getButton(buttonCode);
		}
		return buttonCode >= 0 && buttonCode < device.buttons.length && device.buttons[buttonCode];
	}

	public void close() {
		if (candidates != null) {
			takeCandidates().run();
		}
		if (device != null) {
			device.close();
			device = null;
		}
		synced = false;
	}

	/** @return the DIDEVICEINSTANCE.guidInstance of every DirectInput device that matches the GLFW joystick */
	private static List<byte[]> findDevices(Pointer di, Lwjgl3Controller glfw) {
		final List<byte[]> matches = new ArrayList<>();
		final EnumCallback deviceCallback = new EnumCallback() {
			@Override
			public int invoke(Pointer instance, Pointer ref) {
				// DIDEVICEINSTANCEW: guidInstance at 4, guidProduct at 20, tszInstanceName at 40
				if (glfw.name.equals(instance.getWideString(40)) && matchesGuid(instance, glfw.guid)) {
					matches.add(instance.getByteArray(4, 16));
				}
				return DIENUM_CONTINUE;
			}
		};
		check(method(di, DI_ENUM_DEVICES).invokeInt(
				new Object[] { di, DI8DEVCLASS_GAMECTRL, deviceCallback, null, DIEDFL_ALLDEVICES }), "EnumDevices");
		return matches;
	}

	/**
	 * Whether the axes and buttons found are the ones GLFW reports, so that they have the same indices. Hats are left
	 * out: libGDX turns GLFW_JOYSTICK_HAT_BUTTONS off, so GLFW does not report them as buttons.
	 *
	 * @param counts number of axes, sliders, buttons and hats, by TYPE_*
	 */
	static boolean sameCountsAsGlfw(int[] counts, int glfwAxes, int glfwButtons) {
		return counts[TYPE_SLIDER] <= MAX_SLIDERS && counts[TYPE_BUTTON] <= MAX_BUTTONS
				&& counts[TYPE_AXIS] + counts[TYPE_SLIDER] == glfwAxes && counts[TYPE_BUTTON] == glfwButtons;
	}

	/**
	 * Compares with the joystick GUID that GLFW generates in deviceCallback().
	 *
	 * @param instance a DIDEVICEINSTANCEW (only guidProduct, at 20, is read)
	 */
	static boolean matchesGuid(Pointer instance, String glfwGuid) {
		if (glfwGuid == null) {
			return false;
		}
		// guidProduct.Data4[2..7]
		if (!Arrays.equals(instance.getByteArray(30, 6), "PIDVID".getBytes(StandardCharsets.US_ASCII))) {
			// GLFW builds this one from the bytes of the name, which is compared separately
			return glfwGuid.startsWith("05000000");
		}
		// guidProduct.Data1: vendor ID and product ID
		final int vidpid = instance.getInt(20);
		return glfwGuid.equals(String.format(Locale.ROOT, "03000000%02x%02x0000%02x%02x000000000000", vidpid & 0xFF,
				(vidpid >> 8) & 0xFF, (vidpid >> 16) & 0xFF, (vidpid >>> 24) & 0xFF));
	}

	private static synchronized Pointer directInput() {
		if (directInput == null) {
			guids = new Memory(16L * OBJECT_GUIDS.length);
			for (int i = 0; i < OBJECT_GUIDS.length; i++) {
				// {xxxxxxxx-C9F3-11CF-BFC7-444553540000}
				guids.setInt(16L * i, OBJECT_GUIDS[i]);
				guids.setShort(16L * i + 4, (short) 0xC9F3);
				guids.setShort(16L * i + 6, (short) 0x11CF);
				guids.write(16L * i + 8, new byte[] { (byte) 0xBF, (byte) 0xC7, 0x44, 0x45, 0x53, 0x54, 0x00, 0x00 }, 0, 8);
			}
			dataFormat = createDataFormat(guids);

			// IID_IDirectInput8W {BF798031-483A-4DA2-AA99-5D64ED369700}
			final Memory iid = new Memory(16);
			iid.setInt(0, 0xBF798031);
			iid.setShort(4, (short) 0x483A);
			iid.setShort(6, (short) 0x4DA2);
			iid.write(8, new byte[] { (byte) 0xAA, (byte) 0x99, 0x5D, 0x64, (byte) 0xED, 0x36, (byte) 0x97, 0x00 }, 0, 8);
			final PointerByReference created = new PointerByReference();
			final Function create = NativeLibrary.getInstance("dinput8").getFunction("DirectInput8Create", Function.ALT_CONVENTION);
			check(create.invokeInt(new Object[] { Kernel32.INSTANCE.GetModuleHandle(null).getPointer(), DIRECTINPUT_VERSION,
					iid, created, null }), "DirectInput8Create");
			directInput = created.getValue();
		}
		return directInput;
	}

	/** GLFW's _glfwDataFormat: X, Y, Z, Rx, Ry, Rz, 2 sliders, 4 POVs and 32 buttons, all optional */
	private static Memory createDataFormat(Memory guids) {
		final int pointer = Native.POINTER_SIZE;
		// DIOBJECTDATAFORMAT { const GUID *pguid; DWORD dwOfs; DWORD dwType; DWORD dwFlags; }
		final int objectSize = pointer == 8 ? 24 : 16;
		final int objectCount = 6 + MAX_SLIDERS + MAX_POVS + MAX_BUTTONS;
		final Memory objects = new Memory((long) objectSize * objectCount);
		objects.clear();
		int n = 0;
		for (int i = 0; i < 6; i++) {
			setObject(objects, objectSize * n++, guids.share(16L * i), AXIS_OFFSETS[i], DIDFT_AXIS, DIDOI_ASPECTPOSITION);
		}
		for (int i = 0; i < MAX_SLIDERS; i++) {
			setObject(objects, objectSize * n++, guids.share(16L * GUID_SLIDER), OFFSET_SLIDER + 4 * i, DIDFT_AXIS, DIDOI_ASPECTPOSITION);
		}
		for (int i = 0; i < MAX_POVS; i++) {
			setObject(objects, objectSize * n++, guids.share(16L * GUID_POV), OFFSET_POV + 4 * i, DIDFT_POV, 0);
		}
		for (int i = 0; i < MAX_BUTTONS; i++) {
			setObject(objects, objectSize * n++, null, OFFSET_BUTTON + i, DIDFT_BUTTON, 0);
		}
		// DIDATAFORMAT { DWORD dwSize; DWORD dwObjSize; DWORD dwFlags; DWORD dwDataSize; DWORD dwNumObjs; LPDIOBJECTDATAFORMAT rgodf; }
		final int formatSize = pointer == 8 ? 32 : 24;
		final Memory format = new Memory(formatSize);
		format.clear();
		format.setInt(0, formatSize);
		format.setInt(4, objectSize);
		// GLFW passes DIDFT_ABSAXIS here and sets DIPROP_AXISMODE to absolute afterwards
		format.setInt(8, DIDFT_ABSAXIS);
		format.setInt(12, STATE_SIZE);
		format.setInt(16, objectCount);
		format.setPointer(formatSize - pointer, objects);
		dataFormatObjects = objects;
		return format;
	}

	private static void setObject(Memory objects, int at, Pointer guid, int offset, int type, int flags) {
		final int pointer = Native.POINTER_SIZE;
		objects.setPointer(at, guid);
		objects.setInt(at + pointer, offset);
		objects.setInt(at + pointer + 4, type | DIDFT_OPTIONAL | DIDFT_ANYINSTANCE);
		objects.setInt(at + pointer + 8, flags);
	}

	/** @return a DIPROPHEADER of the given size (DIPROPDWORD: 20, DIPROPRANGE: 24), followed by zeros */
	private static Memory property(int size, int how, int object) {
		final Memory property = new Memory(size);
		property.clear();
		property.setInt(0, size);
		property.setInt(4, 16);
		property.setInt(8, object);
		property.setInt(12, how);
		return property;
	}

	/** @return the index in OBJECT_GUIDS, or -1 */
	private static int guidIndex(byte[] guid) {
		for (int i = 0; i < OBJECT_GUIDS.length; i++) {
			if (Arrays.equals(guid, guids.getByteArray(16L * i, 16))) {
				return i;
			}
		}
		return -1;
	}

	private static Function method(Pointer object, int index) {
		final Pointer vtable = object.getPointer(0);
		return Function.getFunction(vtable.getPointer((long) index * Native.POINTER_SIZE), Function.ALT_CONVENTION);
	}

	private static void release(Pointer object) {
		method(object, DEVICE_RELEASE).invokeInt(new Object[] { object });
	}

	private static void check(int result, String call) {
		if (result < 0) {
			throw new IllegalStateException(call + " failed: 0x" + Integer.toHexString(result));
		}
	}

	/** An opened DirectInput device and its last state */
	private static final class Device {

		private final Pointer pointer;
		private final int[] objectType;
		private final int[] objectOffset;
		/** axis, button and hat counts for the log */
		final String description;
		final float[] axes;
		final boolean[] buttons;
		/** whether the last {@link #read()} had to acquire the device */
		boolean reacquired;

		private final Memory state = new Memory(STATE_SIZE);
		private final Function poll;
		private final Function getDeviceState;
		private final Function acquire;
		private final Object[] deviceArgs;
		private final Object[] stateArgs;

		Device(Pointer pointer, List<int[]> objects, int axisCount, int buttonCount, String description) {
			this.pointer = pointer;
			this.description = description;
			objectType = new int[objects.size()];
			objectOffset = new int[objects.size()];
			for (int i = 0; i < objects.size(); i++) {
				objectType[i] = objects.get(i)[0];
				objectOffset[i] = objects.get(i)[1];
			}
			axes = new float[axisCount];
			buttons = new boolean[buttonCount];
			poll = method(pointer, DEVICE_POLL);
			getDeviceState = method(pointer, DEVICE_GET_DEVICE_STATE);
			acquire = method(pointer, DEVICE_ACQUIRE);
			deviceArgs = new Object[] { pointer };
			stateArgs = new Object[] { pointer, STATE_SIZE, state };
		}

		/** Same as GLFW's _glfwPollJoystickWin32(). @return the HRESULT, negative when the device cannot be read */
		int read() {
			poll.invokeInt(deviceArgs);
			int result = getDeviceState.invokeInt(stateArgs);
			reacquired = result == DIERR_NOTACQUIRED || result == DIERR_INPUTLOST;
			if (reacquired) {
				acquire.invokeInt(deviceArgs);
				poll.invokeInt(deviceArgs);
				result = getDeviceState.invokeInt(stateArgs);
			}
			if (result < 0) {
				return result;
			}
			int ai = 0;
			int bi = 0;
			for (int i = 0; i < objectType.length; i++) {
				final int offset = objectOffset[i];
				switch (objectType[i]) {
				case TYPE_AXIS, TYPE_SLIDER -> axes[ai++] = (state.getInt(offset) + 0.5f) / 32767.5f;
				case TYPE_BUTTON -> buttons[bi++] = (state.getByte(offset) & 0x80) != 0;
				}
			}
			return result;
		}

		void close() {
			method(pointer, DEVICE_UNACQUIRE).invokeInt(deviceArgs);
			release(pointer);
		}
	}

	/** DIENUMDEVICESCALLBACKW and DIENUMDEVICEOBJECTSCALLBACKW */
	interface EnumCallback extends StdCallLibrary.StdCallCallback {
		int invoke(Pointer instance, Pointer ref);
	}
}
