package bms.player.beatoraja.input;

import bms.player.beatoraja.*;

import java.io.UnsupportedEncodingException;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicReference;

import bms.player.beatoraja.PlayModeConfig.*;
import bms.player.beatoraja.input.BMSPlayerInputDevice.Type;
import bms.player.beatoraja.input.KeyBoardInputProcesseor.ControlKeys;

import com.badlogic.gdx.controllers.Controller;
import com.badlogic.gdx.controllers.ControllerAdapter;
import com.badlogic.gdx.controllers.Controllers;
import com.badlogic.gdx.utils.Array;

import bms.player.beatoraja.modmenu.ImGuiNotify;

/**
 * キーボードやコントローラからの入力を管理するクラス
 *
 * @author exch
 */
public class BMSPlayerInputProcessor extends ControllerAdapter {
	private static final Logger logger = LoggerFactory.getLogger(BMSPlayerInputProcessor.class);
	
	private boolean enable = true;

	/**
	 * Player config for restoring controller bindings.
	 */
	private final PlayerConfig player;

	private KeyBoardInputProcesseor kbinput;

	private volatile BMControllerInputProcessor[] bminput;
	/** controllers taken out by removeController(), closed by the input polling thread in poll() */
	private final ConcurrentLinkedQueue<BMControllerInputProcessor> removedControllers = new ConcurrentLinkedQueue<>();

	private ControllerConfig[] currentControllerConfig;

	private MidiInputProcessor midiinput;
	
	private KeyLogger keylog = new KeyLogger();
	/** the judge thread's wait, woken when a key changes (see setKeyChangeWait) */
	private final AtomicReference<PreciseWait> keyChangeWait = new AtomicReference<>();

	public BMSPlayerInputProcessor(Config config, PlayerConfig player) {
		this.player = player;
		Resolution resolution = config.getResolution();
		kbinput = new KeyBoardInputProcesseor(this, player.getMode14().getKeyboardConfig(), resolution);
		// Gdx.input.setInputProcessor(kbinput);
		Controllers.preferredManager = "bms.player.beatoraja.controller.Lwjgl3ControllerManager";

		this.bminput = new BMControllerInputProcessor[0];
		midiinput = new MidiInputProcessor(this);
		midiinput.open();
		midiinput.setConfig(new MidiConfig());

		// Register controllers already connected at startup
		for (Controller controller : Controllers.getControllers()) {
			addController(controller);
		}

		// Attach this class to listen for connect/disconnect events
		Controllers.addListener(this);

		this.analogScroll = config.isAnalogScroll();
	}

	private void addController(Controller controller) {
		logger.info("コントローラーを検出 : " + controller.getName());
		// FIXME:前回終了時のModeからコントローラ設定を復元
		ControllerConfig controllerConfig = Stream.of(player.getMode7().getController())
			.filter(m -> {
			    try {
				return m.getName().equals(new String(controller.getName().getBytes("EUC_JP"), "UTF-8"));
			    } catch (UnsupportedEncodingException e) {
				return false;
			    }
			}).findFirst()
			.orElse(new ControllerConfig());
		// デバイス名のユニーク化
		int index = 1;
		String name = controller.getName();
		for(BMControllerInputProcessor bm : bminput) {
			if(bm.getName().equals(name)) {
				index++;
				name = controller.getName() + "-" + index;
			}
		}
		BMControllerInputProcessor bm = new BMControllerInputProcessor(this, name, controller, controllerConfig);

		final BMControllerInputProcessor[] updated = Arrays.copyOf(bminput, bminput.length + 1);
		updated[bminput.length] = bm;
		bminput = updated;
	}

	private void removeController(Controller controller) {
		BMControllerInputProcessor target = null;
		for (BMControllerInputProcessor bm : bminput) {
			if (bm.getController() == controller) {
				target = bm;
				break;
			}
		}
		if (target == null) {
			return;
		}

		final BMControllerInputProcessor[] updated = new BMControllerInputProcessor[bminput.length - 1];
		int j = 0;
		for (BMControllerInputProcessor bm : bminput) {
			if (bm != target) {
				updated[j++] = bm;
			}
		}
		bminput = updated;
		target.setSide(NO_SIDE);
		removedControllers.add(target);
	}

	/**
	 * ControllerAdapter callbacks. Run on render thread at start of the frame with other postRunnables
	 */
	@Override
	public void connected(Controller controller) {
        String name = controller.getName();
		addController(controller);
		if (currentControllerConfig != null) {
			setControllerConfig(currentControllerConfig);
		}
        logger.info("Controller connected: {}", name);
		ImGuiNotify.info("Controller connected: " + name);
	}

	@Override
	public void disconnected(Controller controller) {
        String name = controller.getName();
		removeController(controller);
		if (currentControllerConfig != null) {
			setControllerConfig(currentControllerConfig);
		}
        logger.info("Controller disconnected: {}", name);
		ImGuiNotify.warning("Controller disconnected: " + name);
	}

	public  static final int KEYSTATE_SIZE = 256;
	/**
	 * 各キーのON/OFF状態
	 * 全モードの入力が収まる大きさにしておく
	 */
	private boolean[] keystate = new boolean[KEYSTATE_SIZE];
	/**
	 * 各キーの最終更新時間
	 */
	private long[] time = new long[KEYSTATE_SIZE];

    /**
     * 選曲バーとレーンカバーのアナログスクロール
     */
    private boolean analogScroll = true;
	/**
	 * 選曲バーのアナログスクロール
	 * (各キーのアナログ状態)
	 */
	private boolean[] isAnalog = new boolean[KEYSTATE_SIZE];
	private float[] lastAnalogValue = new float[KEYSTATE_SIZE];
	private float[] currentAnalogValue = new float[KEYSTATE_SIZE];
	private long[] analogLastResetTime = new long[KEYSTATE_SIZE];

	private BMSPlayerInputDevice lastKeyDevice;

	/** start of the song in microseconds, 0 outside of play. Set by the render thread, read by the input threads. */
	private volatile long starttime;
	private long microMarginTime;
	/** start time the key changes of the current poll are counted from; input polling thread only */
	private long pollStartTime;
	/** guards the key states, their times and the key log: the input threads change them, setStartTime() clears them */
	private final Object keyLock = new Object();

	int mousex;
	int mousey;
	int mousebutton;
	boolean mousepressed;
	boolean mousedragged;
	private boolean mouseMoved = false;

	float scrollX;
	float scrollY;

	/** START and SELECT of the controller on the 1P side, the one on the 2P side, and of all other devices */
	private final boolean[] startPressed = new boolean[3];
	private final boolean[] selectPressed = new boolean[3];
	/** for START and SELECT: a device that belongs to no side, such as the keyboard */
	static final int NO_SIDE = 2;
	/** the side START and SELECT of such a device belong to in 2-player mode, or -1 for both */
	private int noSideOwner = -1;

	private Type type = Type.KEYBOARD;

	public void setKeyboardConfig(KeyboardConfig config) {
		kbinput.setConfig(config);
	}

	public void setControllerConfig(ControllerConfig[] configs) {
		this.currentControllerConfig = configs;
		final BMControllerInputProcessor[] controllers = bminput;
		final int[] assigned = assignControllers(controllers, configs);
		for (int c = 0; c < controllers.length; c++) {
			final int side = assigned[c];
			controllers[c].setEnable(false);
			if (side != -1) {
				configs[side].setName(controllers[c].getName());
				controllers[c].setConfig(configs[side]);
			}
			controllers[c].setSide(side == 0 || side == 1 ? side : NO_SIDE);
			controllers[c].setEnable(side != -1);
		}
	}

	/**
	 * Finds the config of each controller: the one with its name, or else one without a name. The names go first, so
	 * that a config without a name does not take the controller of another config.
	 *
	 * @return for each controller the index of its config, or -1
	 */
	private static int[] assignControllers(BMControllerInputProcessor[] controllers, ControllerConfig[] configs) {
		final int[] assigned = new int[controllers.length];
		Arrays.fill(assigned, -1);
		final boolean[] used = new boolean[configs.length];
		for (boolean named : new boolean[] { true, false }) {
			for (int c = 0; c < controllers.length; c++) {
				for (int i = 0; i < configs.length && assigned[c] == -1; i++) {
					final String name = configs[i].getName();
					if (!used[i] && (named ? controllers[c].getName().equals(name) : name == null || name.isEmpty())) {
						assigned[c] = i;
						used[i] = true;
					}
				}
			}
		}
		return assigned;
	}

	public void setMidiConfig(MidiConfig config) {
		midiinput.setConfig(config);
	}

	public void setStartTime(long starttime) {
		synchronized (keyLock) {
			this.starttime = starttime;
			if (starttime != 0) {
				resetAllKeyChangedTime();
				keylog.clear();
			}
		}
		if (starttime != 0) {
			kbinput.clear();
			// The controllers are only cleared by the next poll(): cleared during one, they could lose a change that
			// was read and not handled yet.
		}
		midiinput.setStartTime(starttime);
	}
	
	public void setKeyLogMarginTime(long milliMarginTime) {
		microMarginTime = milliMarginTime * 1000;
	}

	public long getStartTime() {
		return starttime;
	}

	/**
	 * 指定のキーIDのキー状態を返す
	 * @param id キーID
	 * @return 押されていればtrue
	 */
	public boolean getKeyState(int id) {
		return id >= 0 && id < keystate.length ? keystate[id] : false;
	}
	
	/**
	 * 指定のキーIDのキー状態を設定する
	 * @param id キーID
	 * @param pressed キー状態
	 * @param time キー状態の変更時間
	 */
	public void setKeyState(int id, boolean pressed, long time) {
		if(id >= 0 && id < keystate.length) {
			keystate[id] = pressed;
			this.time[id] = time;
		}
	}
	
	/**
	 * 指定のキーIDのキー状態変更時間を返す
	 * @param id キーID
	 * @return キー状態の変更時間。変更されていない場合はLong.MIN_VALUE
	 */
	public long getKeyChangedTime(int id) {
		return id >= 0 && id < time.length ? time[id] : Long.MIN_VALUE;		
	}

	/**
	 * 指定のキーIDのキー状態変更時間をリセットする
	 * @param id キーID
	 * @return キー状態の変更時間が設定されていればtrue
	 */
	public boolean resetKeyChangedTime(int id) {
		if(id >= 0 && id < time.length) {
			boolean result = time[id] != Long.MIN_VALUE;
			time[id] = Long.MIN_VALUE;
			return result;
		}
		return false;
	}
	
	/**
	 * 全てのキー状態をリセットする
	 */
	public void resetAllKeyState() {
		Arrays.fill(keystate, false);
		Arrays.fill(time, Long.MIN_VALUE);
	}

	/**
	 * 全てのキー状態変更時間をリセットする
	 */
	public void resetAllKeyChangedTime() {
		Arrays.fill(time, Long.MIN_VALUE);
	}

	public BMSPlayerInputDevice getLastKeyChangedDevice() {
		return lastKeyDevice;
	}

	public int getNumberOfDevice() {
		return bminput.length + 1;
	}

	public void setPlayConfig(PlayModeConfig playconfig) {
		// KB, コントローラー, Midiの各ボタンについて排他的処理を実施
		int[] kbkeys = playconfig.getKeyboardConfig().getKeyAssign();
		boolean[] exclusive = new boolean[kbkeys.length];
		for(int i = kbkeys.length;i < keystate.length;i++) {
			keystate[i] = false;
			time[i] = Long.MIN_VALUE;
		}
		
		int kbcount = setPlayConfig0(kbkeys,  exclusive);
		
		int[][] cokeys = new int[playconfig.getController().length][];
		int cocount = 0;
		for(int i = 0;i < cokeys.length;i++) {
			cokeys[i] = playconfig.getController()[i].getKeyAssign();
			cocount += setPlayConfig0(cokeys[i],  exclusive);
		}
				
		MidiConfig.Input[] mikeys  = playconfig.getMidiConfig().getKeys();
		int micount = 0;
		for(int i = 0;i < mikeys.length;i++) {
			if(exclusive[i]) {
				mikeys[i] = null;
			} else {
				exclusive[i] = true;
				micount++;
			}
		}
		
		// 各デバイスにキーコンフィグをセット
		kbinput.setConfig(playconfig.getKeyboardConfig());
		setControllerConfig(playconfig.getController());
		midiinput.setConfig(playconfig.getMidiConfig());
		
		if(kbcount >= cocount && kbcount >= micount) {
			type = Type.KEYBOARD;
		} else if(cocount >= kbcount && cocount >= micount) {
			type = Type.BM_CONTROLLER;
		} else {
			type = Type.MIDI;			
		}
	}
	
	public BMSPlayerInputDevice.Type getDeviceType() {
		return type;
	}
	
	private int setPlayConfig0(int[] keys, boolean[] exclusive) {
		int count = 0;
		for(int i = 0;i < keys.length;i++) {
			if(exclusive[i]) {
				keys[i] = -1;
			} else if(keys[i] != -1){
				exclusive[i] = true;
				count++;
			}
		}
		return count;
	}
	
	public void setEnable(boolean enable) {
		this.enable = enable;
		if(!enable) {
			resetAllKeyState();
			kbinput.clear();
			for (BMControllerInputProcessor bm : bminput) {
				bm.clear();
			}
			midiinput.clear();
		}
	}
	
	public boolean getControlKeyState(ControlKeys key) {
		return kbinput.getKeyState(key.keycode);
	}

	public boolean isControlKeyPressed(ControlKeys key) {
		return kbinput.isKeyPressed(key.keycode);
	}

	public boolean isControlKeyPressed(ControlKeys key, int heldModifiers, int... notHeldModifiers) {
		return kbinput.isKeyPressed(key.keycode, heldModifiers, notHeldModifiers);
	}
	
	/**
	 * For the devices read in {@link #poll()}.
	 *
	 * @param presstime time of the change in microseconds, as given to the device's poll()
	 */
	protected void keyChanged(BMSPlayerInputDevice device, long presstime, int i, boolean pressed) {
		keyChanged(device, presstime, pollStartTime, i, pressed);
	}

	/**
	 * @param presstime time of the change in microseconds, counted from {@code presstimeStart}
	 * @param presstimeStart the start time when presstime was read. The song can start (or end) between that and this
	 *            call; presstime is then changed to count from the new start.
	 */
	protected void keyChanged(BMSPlayerInputDevice device, long presstime, long presstimeStart, int i, boolean pressed) {
		if (!enable) {
			return;
		}
		synchronized (keyLock) {
			if (keystate[i] == pressed) {
				return;
			}
			presstime += presstimeStart - starttime;
			keystate[i] = pressed;
			time[i] = presstime;
			lastKeyDevice = device;
			if (starttime != 0) {
				keylog.add(presstime - microMarginTime, i, pressed);
			}
		}
		// the judge thread handles the change right away instead of at its next pass
		final PreciseWait wait = keyChangeWait.get();
		if (wait != null) {
			wait.wake();
		}
	}

	/**
	 * Sets the wait that is woken whenever a key changes, so that the judge thread waiting on it handles the change
	 * right away. Pass null to remove it.
	 */
	public void setKeyChangeWait(PreciseWait wait) {
		keyChangeWait.set(wait);
	}

	/** Removes the wait set with {@link #setKeyChangeWait(PreciseWait)}, unless another one was set since. */
	public void removeKeyChangeWait(PreciseWait wait) {
		keyChangeWait.compareAndSet(wait, null);
	}

	public void setAnalogState(int i, boolean _isAnalog, float _analogValue) {
		if (!enable) {
			return;
		}
		if (analogScroll) {
			isAnalog[i] = _isAnalog;
			currentAnalogValue[i] = _analogValue;
		} else {
			isAnalog[i] = false;
			currentAnalogValue[i] = 0;
		}
	}

	public void resetAnalogInput(int i) {
		lastAnalogValue[i] = currentAnalogValue[i];
		analogLastResetTime[i] = System.currentTimeMillis();
	}

	public long getTimeSinceLastAnalogReset(int i) {
		return System.currentTimeMillis() - analogLastResetTime[i];
	}

	public int getAnalogDiff(int i) {
		return BMControllerInputProcessor.computeAnalogDiff(lastAnalogValue[i], currentAnalogValue[i]);
	}

	public boolean isAnalogInput(int i) {
		return isAnalog[i];
	}

	public int getAnalogDiffAndReset(int i, int msTolerance) {
		int dTicks = 0;
        if (getTimeSinceLastAnalogReset(i) <= msTolerance) {
            dTicks = Math.max(0,getAnalogDiff(i));
        }
        resetAnalogInput(i);
        return dTicks;
	}

	public KeyInputLog[] getKeyInputLog() {
		synchronized (keyLock) {
			return keylog.toArray();
		}
	}

	/** START of a device that belongs to no side, such as the keyboard */
	public void startChanged(boolean pressed) {
		startChanged(pressed, NO_SIDE);
	}

	/** START of the controller on a side */
	void startChanged(boolean pressed, int side) {
		startPressed[side] = pressed;
	}

	public boolean startPressed() {
		return startPressed[0] || startPressed[1] || startPressed[NO_SIDE];
	}

	/**
	 * Whether START of a side is pressed, for two players: that of the controller on the side. The keyboard has one
	 * START, for the player without a controller ({@link #setKeyboardPlayer(int)}).
	 *
	 * @param side 0: 1P side, 1: 2P side
	 */
	public boolean startPressed(int side) {
		return startPressed[side] || startPressed[NO_SIDE] && isKeyboardPlayer(side);
	}

	/**
	 * Sets who START and SELECT of the keyboard belong to in 2-player mode
	 *
	 * @param side 0: 1P side, 1: 2P side, -1: both
	 */
	public void setKeyboardPlayer(int side) {
		noSideOwner = side;
	}

	private boolean isKeyboardPlayer(int side) {
		return noSideOwner == -1 || noSideOwner == side;
	}

	/** Whether a START or SELECT is pressed that belongs to both players */
	public boolean isSharedStartSelectPressed() {
		return noSideOwner == -1 && (startPressed[NO_SIDE] || selectPressed[NO_SIDE]);
	}

	/** Releases START and SELECT, until they are pressed again */
	public void resetStartSelect() {
		Arrays.fill(startPressed, false);
		Arrays.fill(selectPressed, false);
	}

	public boolean isActivated(KeyCommand key) {
		final int MASK_CTRL = KeyBoardInputProcesseor.MASK_CTRL;
		final int MASK_CTRL_SHIFT = KeyBoardInputProcesseor.MASK_CTRL|KeyBoardInputProcesseor.MASK_SHIFT;

		switch(key) {
		case SHOW_FPS:
			return isControlKeyPressed(ControlKeys.F1);
		case UPDATE_FOLDER:
			return isControlKeyPressed(ControlKeys.F2);
		case OPEN_EXPLORER:
			return isControlKeyPressed(ControlKeys.F3, 0, MASK_CTRL, MASK_CTRL_SHIFT);
		case COPY_SONG_MD5_HASH:
			return isControlKeyPressed(ControlKeys.F3, MASK_CTRL, MASK_CTRL_SHIFT);
		case COPY_SONG_SHA256_HASH:
			return isControlKeyPressed(ControlKeys.F3, MASK_CTRL_SHIFT);
		case SWITCH_SCREEN_MODE:
			return isControlKeyPressed(ControlKeys.F4);
		case SAVE_SCREENSHOT:
			return isControlKeyPressed(ControlKeys.F6);
		case POST_TWITTER:
			return isControlKeyPressed(ControlKeys.F7);
		case ADD_FAVORITE_SONG:
			return isControlKeyPressed(ControlKeys.F8);
		case ADD_FAVORITE_CHART:
			return isControlKeyPressed(ControlKeys.F9);
		case AUTOPLAY_FOLDER:
			return isControlKeyPressed(ControlKeys.F10);
		case OPEN_IR:
			return isControlKeyPressed(ControlKeys.F11);
		case OPEN_SKIN_CONFIGURATION:
			return isControlKeyPressed(ControlKeys.F12);
		case TOGGLE_MOD_MENU:
			return isControlKeyPressed(ControlKeys.F5) || isControlKeyPressed(ControlKeys.INSERT);
		}
		return false;
	}
	
	public boolean isSelectPressed() {
		return selectPressed[0] || selectPressed[1] || selectPressed[NO_SIDE];
	}

	/** Whether SELECT of a side is pressed (see {@link #startPressed(int)}) */
	public boolean isSelectPressed(int side) {
		return selectPressed[side] || selectPressed[NO_SIDE] && isKeyboardPlayer(side);
	}

	public void setSelectPressed(boolean selectPressed) {
		setSelectPressed(selectPressed, NO_SIDE);
	}

	void setSelectPressed(boolean pressed, int side) {
		selectPressed[side] = pressed;
	}

	public KeyBoardInputProcesseor getKeyBoardInputProcesseor() {
		return kbinput;
	}

	public BMControllerInputProcessor[] getBMInputProcessor() {
		return bminput;
	}

	public MidiInputProcessor getMidiInputProcessor() {
		return midiinput;
	}

	public int getMouseX() {
		return mousex;
	}

	public int getMouseY() {
		return mousey;
	}

	public int getMouseButton() {
		return mousebutton;
	}

	public boolean isMousePressed() {
		return mousepressed;
	}

	public void setMousePressed() {
		mousepressed = false;
	}

	public boolean isMouseDragged() {
		return mousedragged;
	}

	public void setMouseDragged() {
		mousedragged = false;
	}

	public boolean isMouseMoved() {
		return mouseMoved;
	}

	public void setMouseMoved(boolean mouseMoved) {
		this.mouseMoved = mouseMoved;
	}

	public int getScroll() {
		return (int) -scrollY;
	}

	public float getScrollX() {
		return scrollX;
	}

	public float getScrollY() {
		return scrollY;
	}

	public void resetScroll() {
		scrollX = scrollY = 0;
	}

	public void poll() {
		final long start = starttime;
		if (start != pollStartTime) {
			pollStartTime = start;
			if (start != 0) {
				// The times of the last changes count from another start. This also covers a song that starts during a
				// poll: a change in that poll is handled with the old start by the device.
				kbinput.clear();
				for (BMControllerInputProcessor controller : bminput) {
					controller.clear();
				}
			}
		}
		final long now = System.nanoTime() / 1000 - start;
		kbinput.poll(now);
		for (BMControllerInputProcessor controller : bminput) {
			controller.poll(now);
		}
		// closed here, after their last poll, since only this thread uses their DirectInput reader
		for (BMControllerInputProcessor removed; (removed = removedControllers.poll()) != null;) {
			removed.close();
		}
	}

	/** whether a controller that is in use has an analog scratch */
	public boolean isAnalogScratchUsed() {
		for (BMControllerInputProcessor controller : bminput) {
			if (controller.isAnalogScratchUsed()) {
				return true;
			}
		}
		return false;
	}

	public void disableMouseScratch() {
		this.getKeyBoardInputProcesseor().getMouseScratchInput().setMouseScratchEnabled(false);
	};

	public void dispose() {
		midiinput.close();
	}
	
	/**
	 * キーロガー
	 * 
	 * @author exch
	 */
	private static class KeyLogger {
		
		public static final int INITIAL_LOG_COUNT = 10000;
		
		private final Array<KeyInputLog> keylog;
		
		private final KeyInputLog[] logpool;
		private int poolindex;

		public KeyLogger() {
			keylog = new Array<KeyInputLog>(INITIAL_LOG_COUNT);
			logpool = new KeyInputLog[INITIAL_LOG_COUNT];
			clear();
		}
		
		/**
		 * キー入力ログを追加する
		 * 
		 * @param presstime キー入力時間(us)
		 * @param keycode キーコード
		 * @param pressed 押されたかどうか
		 */
		public void add(long presstime, int keycode, boolean pressed) {
			final KeyInputLog log = poolindex < logpool.length ? logpool[poolindex] : new KeyInputLog();
			poolindex++;
			log.setData(presstime, keycode, pressed);
			keylog.add(log);
		}
		
		/**
		 * キーログをクリアする
		 */
		public void clear() {
			keylog.clear();
			poolindex = 0;
			for(int i = 0;i < logpool.length;i++) {
				logpool[i] = new KeyInputLog();
			}
		}
		
		/**
		 * 
		 * @return
		 */
		public KeyInputLog[] toArray() {
			return keylog.toArray(KeyInputLog.class);
		}
	}
}
