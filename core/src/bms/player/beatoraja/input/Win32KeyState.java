package bms.player.beatoraja.input;

import java.util.Arrays;
import java.util.Objects;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.DefaultLwjgl3Input;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HKL;
import com.sun.jna.platform.win32.WinDef.HWND;

/**
 * Reads keyboard state with GetAsyncKeyState on Windows.
 * <p>
 * {@code Gdx.input.isKeyPressed()} only changes when the main loop calls {@code glfwPollEvents()},
 * once per frame, so the input polling thread sees a key change up to one frame late. GetAsyncKeyState
 * changes as soon as Windows processes the key, so the polling thread sees it on its next poll.
 * <p>
 * Keys are matched by physical position like GLFW does: libGDX key -> GLFW key -> scancode -> virtual key
 * of the game window's keyboard layout. Keys whose virtual key is shared with another physical key keep
 * using GLFW: numpad keys, Enter, Pause, and keys that do not map back to the same scancode (arrows, Home, ...).
 * So does left Ctrl on layouts with AltGr (German, French, ...): Windows sends left Ctrl down with every AltGr
 * press, which GLFW leaves out but GetAsyncKeyState reports.
 * Focus is handled like GLFW: keys only read as pressed while the game window is in the foreground (GLFW
 * releases all keys when the window loses focus), and a key that is already held when the window gets
 * focus is not reported until it is pressed again. GLFW can also report such a key once Windows starts
 * auto-repeating it; that is not reproduced.
 * <p>
 * Only for the input polling thread.
 */
final class Win32KeyState {

	private static final Logger logger = LoggerFactory.getLogger(Win32KeyState.class);

	private static final int MAPVK_VSC_TO_VK_EX = 3;
	private static final int MAPVK_VK_TO_VSC_EX = 4;
	private static final int UNRESOLVED = 0;
	private static final int USE_GLFW = -1;

	private final long hwnd;
	private final int windowThread;
	/** libGDX key code -> GLFW key code, 0 if none */
	private final int[] gdxToGlfw = new int[256];
	/** libGDX key code -> virtual key, or UNRESOLVED / USE_GLFW */
	private final int[] virtualKey = new int[256];

	/** keys that were already held when the window got focus; not reported until released */
	private final boolean[] heldAtFocus = new boolean[256];

	private Pointer layout;
	private boolean foreground;

	private Win32KeyState(long hwnd, int windowThread, DefaultLwjgl3Input input) {
		this.hwnd = hwnd;
		this.windowThread = windowThread;
		for (int glfwKey = GLFW.GLFW_KEY_SPACE; glfwKey <= GLFW.GLFW_KEY_LAST; glfwKey++) {
			final int gdxKey = input.getGdxKeyCode(glfwKey);
			if (gdxKey > 0 && gdxKey < gdxToGlfw.length && gdxToGlfw[gdxKey] == 0) {
				gdxToGlfw[gdxKey] = glfwKey;
			}
		}
	}

	/**
	 * @return a reader for the game window, or null when not on Windows or it cannot be set up
	 *         (callers then keep using {@code Gdx.input})
	 */
	static Win32KeyState create() {
		if (!System.getProperty("os.name", "").startsWith("Windows")) {
			return null;
		}
		try {
			if (!(Gdx.graphics instanceof Lwjgl3Graphics graphics) || !(Gdx.input instanceof DefaultLwjgl3Input input)) {
				return null;
			}
			final long hwnd = GLFWNativeWin32.glfwGetWin32Window(graphics.getWindow().getWindowHandle());
			if (hwnd == 0) {
				return null;
			}
			final int thread = User32.INSTANCE.GetWindowThreadProcessId(new HWND(new Pointer(hwnd)), null);
			final Win32KeyState state = new Win32KeyState(hwnd, thread, input);
			state.update();
			logger.info("Lane keys are read with GetAsyncKeyState");
			return state;
		} catch (Throwable e) {
			logger.warn("GetAsyncKeyState keyboard input unavailable, using GLFW key state: {}", e.toString());
			return null;
		}
	}

	/** Call once per poll, before {@link #isPressed(int)}. */
	void update() {
		final HWND fg = User32.INSTANCE.GetForegroundWindow();
		final boolean wasForeground = foreground;
		foreground = fg != null && Pointer.nativeValue(fg.getPointer()) == hwnd;
		if (foreground && !wasForeground) {
			Arrays.fill(heldAtFocus, true);
		}
		final HKL hkl = User32.INSTANCE.GetKeyboardLayout(windowThread);
		final Pointer current = hkl != null ? hkl.getPointer() : null;
		if (!Objects.equals(current, layout)) {
			layout = current;
			Arrays.fill(virtualKey, UNRESOLVED);
		}
	}

	boolean isPressed(int gdxKey) {
		if (gdxKey < 0 || gdxKey >= virtualKey.length) {
			return Gdx.input.isKeyPressed(gdxKey);
		}
		int vk = virtualKey[gdxKey];
		if (vk == UNRESOLVED) {
			vk = virtualKey[gdxKey] = resolve(gdxKey);
		}
		if (vk == USE_GLFW) {
			return Gdx.input.isKeyPressed(gdxKey);
		}
		if (!foreground) {
			return false;
		}
		// LWJGL's binding: called for every lane key on every poll, and cheaper per call than JNA
		final boolean down = (org.lwjgl.system.windows.User32.GetAsyncKeyState(vk) & 0x8000) != 0;
		if (heldAtFocus[gdxKey]) {
			if (down) {
				return false;
			}
			heldAtFocus[gdxKey] = false;
		}
		return down;
	}

	private int resolve(int gdxKey) {
		final int glfwKey = gdxToGlfw[gdxKey];
		if (glfwKey == 0) {
			return USE_GLFW;
		}
		// Numpad keys send different virtual keys depending on NumLock (e.g. numpad 7 is VK_NUMPAD7 or VK_HOME),
		// and Enter shares VK_RETURN with numpad Enter, so GetAsyncKeyState cannot tell them apart. Pause has the
		// scancode that Windows maps to NumLock, in both directions, so it would read NumLock instead.
		if ((glfwKey >= GLFW.GLFW_KEY_KP_0 && glfwKey <= GLFW.GLFW_KEY_KP_EQUAL) || glfwKey == GLFW.GLFW_KEY_ENTER
				|| glfwKey == GLFW.GLFW_KEY_PAUSE) {
			return USE_GLFW;
		}
		final HKL hkl = layout != null ? new HKL(layout) : null;
		// AltGr also presses left Ctrl, and while it is held, GetAsyncKeyState cannot tell whether left Ctrl is too.
		if (glfwKey == GLFW.GLFW_KEY_LEFT_CONTROL && hasAltGr(hkl)) {
			return USE_GLFW;
		}
		final int scancode = GLFW.glfwGetKeyScancode(glfwKey);
		if (scancode <= 0) {
			return USE_GLFW;
		}
		// GLFW marks extended keys with 0x100; MapVirtualKeyEx expects an 0xE0 prefix
		final int sc = (scancode & 0x100) != 0 ? 0xE000 | (scancode & 0xFF) : scancode & 0xFF;
		final int vk = User32.INSTANCE.MapVirtualKeyEx(sc, MAPVK_VSC_TO_VK_EX, hkl);
		if (vk == 0 || User32.INSTANCE.MapVirtualKeyEx(vk, MAPVK_VK_TO_VSC_EX, hkl) != sc) {
			return USE_GLFW;
		}
		return vk;
	}

	/** whether the layout has characters typed with AltGr, which Windows reports as Ctrl + Alt */
	private static boolean hasAltGr(HKL hkl) {
		if (hkl == null) {
			return false;
		}
		// Latin, Greek, Cyrillic, Hebrew and Arabic characters
		for (char c = 0x20; c <= 0x5FF; c++) {
			if (isAltGr(User32.INSTANCE.VkKeyScanExW(c, hkl))) {
				return true;
			}
		}
		// currency signs
		for (char c = 0x20A0; c <= 0x20BF; c++) {
			if (isAltGr(User32.INSTANCE.VkKeyScanExW(c, hkl))) {
				return true;
			}
		}
		return false;
	}

	/** @param scan result of VkKeyScanEx: the shift state in the high byte (2: Ctrl, 4: Alt), -1 when not on the layout */
	static boolean isAltGr(short scan) {
		return scan != -1 && ((scan >> 8) & 6) == 6;
	}
}
