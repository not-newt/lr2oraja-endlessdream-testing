package bms.player.beatoraja;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

import bms.model.BMSModel;
import bms.model.Mode;
import bms.player.beatoraja.PlayModeConfig.ControllerConfig;
import bms.player.beatoraja.PlayModeConfig.KeyboardConfig;
import bms.player.beatoraja.PlayModeConfig.MidiConfig;
import bms.player.beatoraja.exceptions.PlayerConfigException;
import bms.player.beatoraja.input.BMControllerInputProcessor;
import bms.player.beatoraja.input.BMSPlayerInputProcessor;
import bms.player.beatoraja.pattern.LaneShuffleModifier;
import bms.player.beatoraja.pattern.Random;
import bms.player.beatoraja.play.TwoPlayerSide;
import bms.player.beatoraja.select.MusicSelector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 2-player mode: two players play the same 5/7-key song side by side. Each side uses a profile, which gives it the key
 * config, hi-speed, lane cover, gauge and RANDOM the player also uses alone, and which gets the score. A side without a
 * profile is a guest: it starts with a copy of the current profile's settings, and nothing of it is saved.
 * <p>
 * The scores are saved with those the player made alone. But nothing is sent to an IR while the mode is on, also not for
 * charts that are played alone, because it is not certain that one player played them.
 * <p>
 * The settings are in {@link Config}, because they belong to this computer rather than to one of the players.
 */
public class TwoPlayerMode {
	private static final Logger logger = LoggerFactory.getLogger(TwoPlayerMode.class);

	/** 0: 1P side (left), 1: 2P side (right) */
	public static final int SIDES = 2;
	/** the profile of a player without a profile */
	public static final String GUEST = "";
	private static final String NO_NAME = "NO NAME";

	/** the names of the options, in the order of their values in the settings */
	public static final String[] RANDOM_NAMES = { "NORMAL", "MIRROR", "RANDOM", "R-RANDOM", "S-RANDOM", "SPIRAL", "H-RANDOM",
			"ALL-SCR", "RANDOM-EX", "S-RANDOM-EX" };
	public static final String[] GAUGE_NAMES = { "ASSIST EASY", "EASY", "NORMAL", "HARD", "EX-HARD", "HAZARD" };
	public static final String[] GAS_NAMES = { "OFF", "CONTINUE", "HARD TO GROOVE", "BEST CLEAR", "SELECT TO UNDER" };
	public static final String[] HSFIX_NAMES = { "OFF", "START BPM", "MAX BPM", "MAIN BPM", "MIN BPM" };

	private final MainController main;
	/** the profiles in use, except the current one */
	private final Profiles profiles = new Profiles();
	private final Map<String, PlayDataAccessor> playdata = new HashMap<>();
	private final PlayerConfig[] guests = new PlayerConfig[SIDES];

	public TwoPlayerMode(MainController main) {
		this.main = main;
	}

	public boolean isEnabled() {
		return main.getConfig().isTwoPlayer();
	}

	public void setEnabled(boolean enabled) {
		final String[] profile = main.getConfig().getTwoPlayerProfile();
		if (enabled && isGuest(0) && isGuest(1)) {
			// never set up: the current profile on the 1P side, and another one on the 2P side if there is one
			profile[0] = main.getConfig().getPlayername();
			profile[1] = Arrays.stream(PlayerConfig.readAllPlayerID(main.getConfig().getPlayerpath()))
					.filter(id -> !id.equals(profile[0])).findFirst().orElse(GUEST);
		}
		main.getConfig().setTwoPlayer(enabled);
		changed();
	}

	/** Both players also use the select screen, so it needs the new key config */
	private void changed() {
		profiles.lookUpAgain();
		if (main.getCurrentState() instanceof MusicSelector selector) {
			selector.updateKeyConfig();
		}
	}

	/** Whether a chart of this mode can be played in 2-player mode. */
	public static boolean supports(Mode mode) {
		return mode == Mode.BEAT_5K || mode == Mode.BEAT_7K;
	}

	/** The mode with the lanes of two players. */
	public static Mode getDoubleMode(Mode mode) {
		return mode == Mode.BEAT_5K ? Mode.BEAT_10K : Mode.BEAT_14K;
	}

	/** The profile of a side, or {@link #GUEST}. */
	public String getProfile(int side) {
		return main.getConfig().getTwoPlayerProfile()[side];
	}

	/**
	 * Sets the profile of a side. A profile can only play on one side, so the sides are swapped when the other side
	 * has it.
	 */
	public void setProfile(int side, String profile) {
		final String[] profiles = main.getConfig().getTwoPlayerProfile();
		if (!profile.equals(GUEST) && profile.equals(profiles[1 - side])) {
			swapSides();
			return;
		}
		save();
		profiles[side] = profile;
		changed();
	}

	/** Swaps the players. The controllers stay on their sides. */
	public void swapSides() {
		final String[] profiles = main.getConfig().getTwoPlayerProfile();
		final String profile = profiles[0];
		profiles[0] = profiles[1];
		profiles[1] = profile;
		final PlayerConfig guest = guests[0];
		guests[0] = guests[1];
		guests[1] = guest;
		changed();
	}

	public boolean isGuest(int side) {
		final String profile = getProfile(side);
		if (profile.equals(GUEST)) {
			return true;
		}
		// the same profile on both sides (only by editing the config file)
		if (side == 1 && profile.equals(getProfile(0))) {
			return true;
		}
		return !isCurrentProfile(side) && !profiles.exists(main.getConfig().getPlayerpath(), profile);
	}

	/** Whether the current profile, the one the song select screen belongs to, plays on this side. */
	public boolean isCurrentProfile(int side) {
		return getProfile(side).equals(main.getConfig().getPlayername());
	}

	/** The settings of the player on a side. Changes are saved by {@link #save()}, except those of a guest. */
	public PlayerConfig getPlayerConfig(int side) {
		if (!isGuest(side)) {
			if (isCurrentProfile(side)) {
				return main.getPlayerConfig();
			}
			final PlayerConfig config = profiles.get(main.getConfig().getPlayerpath(), getProfile(side));
			if (config != null) {
				return config;
			}
		}
		if (guests[side] == null) {
			guests[side] = PlayerConfig.copyOf(main.getPlayerConfig());
			guests[side].setName("GUEST");
		}
		return guests[side];
	}

	/** The name to show for the player on a side. */
	public String getPlayerName(int side) {
		return isGuest(side) ? "GUEST" : getDisplayName(getPlayerConfig(side), getProfile(side));
	}

	/** The name in the profile's settings, or the profile's folder when it has none. */
	public static String getDisplayName(PlayerConfig config, String profile) {
		final String name = config.getName();
		return name == null || name.isBlank() || name.equals(NO_NAME) ? profile : name;
	}

	/** The play data of the player on a side, or null for a guest. */
	public PlayDataAccessor getPlayDataAccessor(int side) {
		if (isGuest(side)) {
			return null;
		}
		if (isCurrentProfile(side)) {
			return main.getPlayDataAccessor();
		}
		return playdata.computeIfAbsent(getProfile(side),
				profile -> new PlayDataAccessor(main.getConfig().getPlayerpath(), profile));
	}

	/**
	 * Whether both players get the same random: they do when they use the same option. NORMAL and MIRROR are not random.
	 *
	 * @param mode the mode of one player's chart
	 */
	public static boolean isSameRandom(int option1p, int option2p, Mode mode) {
		final Random option = Random.getRandom(option1p, mode);
		return option == Random.getRandom(option2p, mode) && option != Random.IDENTITY && option != Random.MIRROR;
	}

	/**
	 * Gives the 2P side the chart of the 1P side, after RANDOM was applied to that. Copying the notes keeps them the same
	 * for every option, also for those that move each note on its own.
	 *
	 * @param model the chart with the lanes of both players
	 * @param mirror whether to mirror the keys of the 2P side. The scratch stays where it is.
	 */
	public static void shareRandom(BMSModel model, boolean mirror) {
		new LaneShuffleModifier.PlayerBattleModifier().modify(model);
		if (mirror) {
			new LaneShuffleModifier.LaneMirrorShuffleModifier(1, false).modify(model);
		}
	}

	/**
	 * The lane order of the 2P side after {@link #shareRandom}, for the skin.
	 *
	 * @param pattern the lane order of the 1P side, null when the option has none
	 * @param mode the mode of one player's chart
	 */
	public static int[] shareRandomPattern(int[] pattern, Mode mode, boolean mirror) {
		if (pattern == null) {
			return null;
		}
		final int[] result = new int[pattern.length];
		final int keys = mode.key - mode.scratchKey.length;
		for (int i = 0; i < result.length; i++) {
			result[i] = pattern[mirror && i < keys ? keys - 1 - i : i] + mode.key;
		}
		return result;
	}

	/** Makes the two players of a song, from the chart with the lanes of both. */
	public TwoPlayerSide[] createSides(BMSModel model, Mode mode) {
		final TwoPlayerSide[] sides = new TwoPlayerSide[SIDES];
		for (int i = 0; i < SIDES; i++) {
			sides[i] = new TwoPlayerSide(i, getPlayerName(i), getPlayerConfig(i), getPlayDataAccessor(i),
					TwoPlayerSide.chart(model, i, mode));
		}
		return sides;
	}

	/** Saves the settings of the profiles in use. The current one is saved by the MainController. */
	public void save() {
		profiles.save(main.getConfig().getPlayerpath());
	}

	/** Looks on the disk again for profiles that did not exist or could not be read */
	public void reloadProfiles() {
		profiles.lookUpAgain();
	}

	/** Call when the current profile was changed: it is then read and saved by the MainController. */
	public void profileChanged() {
		profiles.remove(main.getConfig().getPlayername());
		profiles.lookUpAgain();
		playdata.remove(main.getConfig().getPlayername());
		Arrays.fill(guests, null);
	}

	// ---- input

	/**
	 * The key config for two players: each side's own key config for the mode, next to each other.
	 *
	 * @param mode the mode of one player's chart
	 */
	public PlayModeConfig createInputConfig(Mode mode) {
		final PlayModeConfig[] sides = { getPlayerConfig(0).getPlayConfig(mode), getPlayerConfig(1).getPlayConfig(mode) };
		final PlayModeConfig result = combine(sides[0], sides[1], mode);
		final String[] controllers = getControllers(mode);
		for (int i = 0; i < SIDES; i++) {
			result.getController()[i].setName(controllers[i]);
		}
		main.getInputProcessor().setKeyboardPlayer(getKeyboardPlayer(controllers));
		return result;
	}

	/** The controller of each side: a name of a connected controller, or empty when there is none for it. */
	public String[] getControllers(Mode mode) {
		final BMSPlayerInputProcessor input = main.getInputProcessor();
		final String[] connected = Arrays.stream(input.getBMInputProcessor())
				.map(BMControllerInputProcessor::getName).toArray(String[]::new);
		final String[] wanted = new String[SIDES];
		final boolean[] used = new boolean[SIDES];
		for (int i = 0; i < SIDES; i++) {
			final ControllerConfig controller = getPlayerConfig(i).getPlayConfig(mode).getController()[0];
			final String chosen = main.getConfig().getTwoPlayerController()[i];
			wanted[i] = !chosen.isEmpty() && Arrays.asList(connected).contains(chosen) ? chosen : controller.getName();
			used[i] = Arrays.stream(controller.getKeyAssign()).anyMatch(key -> key != -1);
		}
		return assignControllers(wanted, used, isCurrentProfile(1) ? 1 : 0, connected);
	}

	/**
	 * The side that START and SELECT of the keyboard belong to: the only one without a controller, or -1 for both.
	 *
	 * @param controllers the controller of each side, or empty
	 */
	static int getKeyboardPlayer(String[] controllers) {
		return controllers[0].isEmpty() == controllers[1].isEmpty() ? -1 : controllers[0].isEmpty() ? 0 : 1;
	}

	public void setController(int side, String controller) {
		main.getConfig().getTwoPlayerController()[side] = controller;
		changed();
	}

	/** Swaps the controllers of the sides. */
	public void swapControllers(Mode mode) {
		final String[] controllers = getControllers(mode);
		setController(0, controllers[1]);
		setController(1, controllers[0]);
	}

	/**
	 * Gives each side a controller of its own.
	 *
	 * @param wanted the controller each side wants
	 * @param used whether the side plays with a controller
	 * @param first the side that gets it when both want the same one
	 * @param connected the connected controllers
	 * @return the controller of each side, or empty when there is none for it
	 */
	static String[] assignControllers(String[] wanted, boolean[] used, int first, String[] connected) {
		final List<String> free = new ArrayList<>(Arrays.asList(connected));
		final String[] result = {"", ""};
		final int[] order = { first, 1 - first };
		for (int side : order) {
			if (used[side] && free.remove(wanted[side])) {
				result[side] = wanted[side];
			}
		}
		for (int side : order) {
			if (used[side] && result[side].isEmpty() && !free.isEmpty()) {
				result[side] = free.remove(0);
			}
		}
		return result;
	}

	/**
	 * Puts the key configs of two players next to each other, as a key config for both. The key configs of the players
	 * are not changed.
	 */
	static PlayModeConfig combine(PlayModeConfig left, PlayModeConfig right, Mode mode) {
		final PlayModeConfig[] sides = { left, right };
		final Mode doublemode = getDoubleMode(mode);
		final int keys = left.getKeyboardConfig().getKeyAssign().length;

		// keyboard. When the players use the same keys, use the default keys for DP, which has both on one keyboard
		final KeyboardConfig keyboard = new KeyboardConfig(doublemode, true);
		if (!sharesKeys(left.getKeyboardConfig().getKeyAssign(), right.getKeyboardConfig().getKeyAssign())) {
			final int[] assign = new int[keys * SIDES];
			for (int i = 0; i < SIDES; i++) {
				System.arraycopy(sides[i].getKeyboardConfig().getKeyAssign(), 0, assign, i * keys, keys);
			}
			keyboard.setKeyAssign(assign);
			keyboard.setStart(left.getKeyboardConfig().getStart());
			keyboard.setSelect(left.getKeyboardConfig().getSelect());
			keyboard.setDuration(left.getKeyboardConfig().getDuration());
		}

		final ControllerConfig[] controllers = new ControllerConfig[SIDES];
		for (int i = 0; i < SIDES; i++) {
			final ControllerConfig side = sides[i].getController()[0];
			final int[] assign = new int[keys * SIDES];
			Arrays.fill(assign, -1);
			System.arraycopy(side.getKeyAssign(), 0, assign, i * keys, keys);
			final ControllerConfig controller = new ControllerConfig(assign, side.getStart(), side.getSelect());
			controller.setName(side.getName());
			controller.setDuration(side.getDuration());
			controller.setJKOC(side.getJKOC());
			controller.setAnalogScratch(side.isAnalogScratch());
			controller.setAnalogScratchMode(side.getAnalogScratchMode());
			controller.setAnalogScratchThreshold(side.getAnalogScratchThreshold());
			controllers[i] = controller;
		}

		// MIDI: one device. A key both players use belongs to the 1P side
		final MidiConfig midi = new MidiConfig(doublemode, false);
		final Set<String> assigned = new HashSet<>();
		for (int i = 0; i < SIDES; i++) {
			for (int key = 0; key < keys; key++) {
				final MidiConfig.Input input = sides[i].getMidiConfig().getKeyAssign(key);
				if (input != null && assigned.add(input.toString())) {
					midi.setKeyAssign(i * keys + key, new MidiConfig.Input(input));
				}
			}
		}
		midi.setStart(left.getMidiConfig().getStart());
		midi.setSelect(left.getMidiConfig().getSelect());

		return new PlayModeConfig(keyboard, controllers, midi);
	}

	private static boolean sharesKeys(int[] left, int[] right) {
		return Arrays.stream(left).anyMatch(key -> key != -1 && Arrays.stream(right).anyMatch(k -> k == key));
	}

	/**
	 * The settings of profiles. Skins ask for them many times in every frame, so the disk is used once for each profile,
	 * also when it does not exist or cannot be read.
	 */
	static final class Profiles {

		private final Map<String, PlayerConfig> configs = new HashMap<>();
		/** the profiles that were looked for, and whether they exist */
		private final Map<String, Boolean> exists = new HashMap<>();
		private final Set<String> unreadable = new HashSet<>();

		boolean exists(String playerpath, String profile) {
			return exists.computeIfAbsent(profile, id -> Files.isDirectory(Paths.get(playerpath + File.separatorChar + id)));
		}

		/** The settings of a profile, or null when they cannot be read */
		PlayerConfig get(String playerpath, String profile) {
			PlayerConfig config = configs.get(profile);
			if (config == null && !unreadable.contains(profile)) {
				try {
					config = PlayerConfig.readPlayerConfig(playerpath, profile);
					configs.put(profile, config);
				} catch (PlayerConfigException e) {
					unreadable.add(profile);
					logger.error("2-player mode: the profile {} could not be read: {}", profile, e.getLocalizedMessage());
				}
			}
			return config;
		}

		/** Forgets which profiles do not exist or cannot be read. Settings that were read stay, with their changes. */
		void lookUpAgain() {
			exists.clear();
			unreadable.clear();
		}

		void remove(String profile) {
			configs.remove(profile);
		}

		void save(String playerpath) {
			for (PlayerConfig config : configs.values()) {
				PlayerConfig.write(playerpath, config);
			}
		}
	}
}
