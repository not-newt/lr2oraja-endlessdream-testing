package bms.player.beatoraja.modmenu;

import bms.model.Mode;
import bms.player.beatoraja.Config;
import bms.player.beatoraja.MainController;
import bms.player.beatoraja.PlayConfig;
import bms.player.beatoraja.PlayerConfig;
import bms.player.beatoraja.SkinConfig;
import bms.player.beatoraja.TwoPlayerMode;
import bms.player.beatoraja.exceptions.PlayerConfigException;
import bms.player.beatoraja.input.BMControllerInputProcessor;
import bms.player.beatoraja.select.MusicSelector;
import bms.player.beatoraja.skin.SkinType;

import imgui.ImGui;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiTableFlags;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;
import imgui.type.ImFloat;
import imgui.type.ImInt;

import com.badlogic.gdx.math.MathUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static bms.player.beatoraja.modmenu.ImGuiRenderer.windowHeight;
import static bms.player.beatoraja.modmenu.ImGuiRenderer.windowWidth;

/**
 * The window for 2-player mode: who plays on which side, with which controller and options.
 */
public class TwoPlayerMenu {
    private static final Mode[] MODES = { Mode.BEAT_7K, Mode.BEAT_5K };
    private static final String[] MODE_NAMES = { "7 keys", "5 keys" };
    private static final String[] SIDE_NAMES = { "1P side (left)", "2P side (right)" };
    private static final String NO_CONTROLLER = "(keyboard)";
    private static final float WIDTH = 190;

    private static MainController main;
    /** the profile folders; the first one is the guest */
    private static String[] profiles = { TwoPlayerMode.GUEST };
    private static String[] profileNames = { "GUEST" };
    private static final ImInt MODE = new ImInt(0);

    // values for imgui, set from the settings in every frame
    private static final ImBoolean BOOLEAN = new ImBoolean();
    private static final ImInt INT = new ImInt();
    private static final ImFloat FLOAT = new ImFloat();

    public static void setMain(MainController main) {
        TwoPlayerMenu.main = main;
    }

    /** Reads the names of the profiles */
    public static void reload() {
        main.getTwoPlayerMode().reloadProfiles();
        final Config config = main.getConfig();
        final List<String> ids = new ArrayList<>(List.of(TwoPlayerMode.GUEST));
        final List<String> names = new ArrayList<>(List.of("GUEST (nothing is saved)"));
        for (String id : PlayerConfig.readAllPlayerID(config.getPlayerpath())) {
            String name = id;
            try {
                name = TwoPlayerMode.getDisplayName(id.equals(config.getPlayername()) ? main.getPlayerConfig()
                        : PlayerConfig.readPlayerConfig(config.getPlayerpath(), id), id);
            } catch (PlayerConfigException e) {
                // shown with the folder only
            }
            ids.add(id);
            names.add(name.equals(id) ? id : name + " (" + id + ")");
        }
        profiles = ids.toArray(String[]::new);
        profileNames = names.toArray(String[]::new);
    }

    public static void show(ImBoolean show) {
        ImGui.setNextWindowPos(windowWidth * 0.3f, windowHeight * 0.15f, ImGuiCond.FirstUseEver);
        if (ImGui.begin("2 Players", show, ImGuiWindowFlags.AlwaysAutoResize)) {
            final boolean select = main.getCurrentState() instanceof MusicSelector;
            if (!select) {
                ImGui.text("These settings can be changed on the song select screen.");
            }
            ImGui.beginDisabled(!select);
            showSettings(main.getTwoPlayerMode(), main.getConfig());
            ImGui.endDisabled();
        }
        ImGui.end();
    }

    private static void showSettings(TwoPlayerMode twoplayer, Config config) {
        checkbox("2-player mode (songs with 5 or 7 keys)", twoplayer.isEnabled(), twoplayer::setEnabled);
        ImGui.separator();

        final Mode mode = MODES[MODE.get()];
        if (ImGui.beginTable("players", TwoPlayerMode.SIDES + 1, ImGuiTableFlags.SizingFixedFit)) {
            ImGui.tableNextRow();
            for (int side = 0; side < TwoPlayerMode.SIDES; side++) {
                ImGui.tableSetColumnIndex(side + 1);
                ImGui.text(SIDE_NAMES[side]);
            }
            row("Profile", side -> {
                final int selected = Math.max(0, Arrays.asList(profiles).indexOf(twoplayer.getProfile(side)));
                combo("##profile" + side, selected, profileNames, index -> twoplayer.setProfile(side, profiles[index]));
            });
            final String[] controllers = getControllers();
            final String[] used = twoplayer.getControllers(mode);
            row("Controller", side -> {
                final int selected = Math.max(0, Arrays.asList(controllers).indexOf(used[side]));
                combo("##controller" + side, selected, controllers, index -> selectController(twoplayer, side, used, controllers[index]));
            });
            row("RANDOM", side -> {
                final PlayerConfig player = twoplayer.getPlayerConfig(side);
                combo("##random" + side, player.getRandom(), TwoPlayerMode.RANDOM_NAMES, player::setRandom);
            });
            row("Gauge", side -> {
                final PlayerConfig player = twoplayer.getPlayerConfig(side);
                combo("##gauge" + side, player.getGauge(), TwoPlayerMode.GAUGE_NAMES, player::setGauge);
            });
            row("Gauge auto shift", side -> {
                final PlayerConfig player = twoplayer.getPlayerConfig(side);
                combo("##gas" + side, player.getGaugeAutoShift(), TwoPlayerMode.GAS_NAMES, player::setGaugeAutoShift);
            });
            row("Offset (ms)", side -> {
                final PlayerConfig player = twoplayer.getPlayerConfig(side);
                number("##offset" + side, player.getJudgetiming(), 1, value -> player.setJudgetiming(
                        MathUtils.clamp(value, PlayerConfig.JUDGETIMING_MIN, PlayerConfig.JUDGETIMING_MAX)));
            });
            row("Offset auto adjust", side -> {
                final PlayerConfig player = twoplayer.getPlayerConfig(side);
                checkbox("##offsetauto" + side, player.isNotesDisplayTimingAutoAdjust(), player::setNotesDisplayTimingAutoAdjust);
            });

            ImGui.tableNextRow();
            ImGui.tableSetColumnIndex(0);
            ImGui.setNextItemWidth(90);
            ImGui.combo("##mode", MODE, MODE_NAMES);
            ImGui.tableSetColumnIndex(1);
            ImGui.text("The settings below are for this number of keys");

            row("Hi-speed fix", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                combo("##hsfix" + side, play.getFixhispeed(), TwoPlayerMode.HSFIX_NAMES, play::setFixhispeed);
            });
            row("Green number", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                // rounded down like in the skins, so that both show the same
                number("##green" + side, play.getDuration() * 3 / 5, 10, value -> play.setDuration(
                        MathUtils.clamp((value * 5 + 2) / 3, PlayConfig.DURATION_MIN, PlayConfig.DURATION_MAX)));
            });
            row("Hi-speed", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                ImGui.setNextItemWidth(WIDTH);
                FLOAT.set(play.getHispeed());
                if (ImGui.inputFloat("##hispeed" + side, FLOAT, 0.25f, 1, "%.2f")) {
                    play.setHispeed(MathUtils.clamp(FLOAT.get(), PlayConfig.HISPEED_MIN, PlayConfig.HISPEED_MAX));
                }
            });
            row("SUDDEN+", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                cover("##cover" + side, play.isEnablelanecover(), play::setEnablelanecover, play.getLanecover(), play::setLanecover);
            });
            row("LIFT", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                cover("##lift" + side, play.isEnablelift(), play::setEnablelift, play.getLift(), play::setLift);
            });
            row("HIDDEN+", side -> {
                final PlayConfig play = getPlayConfig(twoplayer, side, mode);
                cover("##hidden" + side, play.isEnablehidden(), play::setEnablehidden, play.getHidden(), play::setHidden);
            });
            ImGui.endTable();
        }

        if (ImGui.button("Swap players")) {
            twoplayer.swapSides();
        }
        ImGui.sameLine();
        if (ImGui.button("Swap controllers")) {
            twoplayer.swapControllers(mode);
        }
        ImGui.sameLine();
        if (ImGui.button("Reload profiles")) {
            reload();
        }

        ImGui.separator();
        checkbox("Mirror the RANDOM of the 2P side", config.isTwoPlayerMirrorRandom(), config::setTwoPlayerMirrorRandom);
        if (ImGui.isItemHovered()) {
            ImGui.setTooltip("Players who choose the same RANDOM option always get the same random.\n"
                    + "On: mirrored, so both have the same notes counted from the scratch.\n"
                    + "Off: the same lanes from left to right.");
        }
        checkbox("Save each score in the player's profile", config.isTwoPlayerSaveScore(), config::setTwoPlayerSaveScore);
        ImGui.text("No score is sent to IR while 2-player mode is on.");

        final SkinType type = SkinType.getPlaySkinType(mode, true);
        final SkinConfig skin = main.getPlayerConfig().getSkin()[type.getId()];
        final boolean chosen = skin != null && skin.getPath() != null && !skin.getPath().isEmpty();
        ImGui.text("Skin for " + MODE_NAMES[MODE.get()] + ": " + (chosen ? skin.getPath()
                : "none chosen, so the " + type.getLaneMode().key / 9 * 7 + "-key skin is used"));
        if (!chosen) {
            ImGui.text("Choose one for \"" + type.getName() + "\" in the skin settings.");
        }
    }

    /** a row of the table: the name of the setting, and its control for each player */
    private static void row(String name, IntConsumer control) {
        ImGui.tableNextRow();
        ImGui.tableSetColumnIndex(0);
        ImGui.text(name);
        for (int side = 0; side < TwoPlayerMode.SIDES; side++) {
            ImGui.tableSetColumnIndex(side + 1);
            control.accept(side);
        }
    }

    private static void checkbox(String label, boolean value, Consumer<Boolean> setter) {
        BOOLEAN.set(value);
        if (ImGui.checkbox(label, BOOLEAN)) {
            setter.accept(BOOLEAN.get());
        }
    }

    private static void combo(String label, int value, String[] names, IntConsumer setter) {
        INT.set(value);
        ImGui.setNextItemWidth(WIDTH);
        if (ImGui.combo(label, INT, names) && INT.get() != value) {
            setter.accept(INT.get());
        }
    }

    private static void number(String label, int value, int step, IntConsumer setter) {
        INT.set(value);
        ImGui.setNextItemWidth(WIDTH);
        if (ImGui.inputInt(label, INT, step) && INT.get() != value) {
            setter.accept(INT.get());
        }
    }

    /** a cover: on or off, and its size in 1/1000 of the lanes */
    private static void cover(String label, boolean enabled, Consumer<Boolean> enabledSetter, float value, Consumer<Float> setter) {
        checkbox(label + "on", enabled, enabledSetter);
        ImGui.sameLine();
        INT.set(Math.round(value * 1000));
        ImGui.setNextItemWidth(WIDTH - ImGui.getFrameHeight() - ImGui.getStyle().getItemSpacingX());
        if (ImGui.inputInt(label, INT, 10)) {
            setter.accept(MathUtils.clamp(INT.get(), 0, 1000) / 1000f);
        }
    }

    private static PlayConfig getPlayConfig(TwoPlayerMode twoplayer, int side, Mode mode) {
        return twoplayer.getPlayerConfig(side).getPlayConfig(mode).getPlayconfig();
    }

    /** the connected controllers; the first entry is for none */
    private static String[] getControllers() {
        final List<String> names = new ArrayList<>(List.of(NO_CONTROLLER));
        for (BMControllerInputProcessor controller : main.getInputProcessor().getBMInputProcessor()) {
            names.add(controller.getName());
        }
        return names.toArray(String[]::new);
    }

    /** Chooses the controller of a side. When the other side uses it, the sides swap controllers. */
    private static void selectController(TwoPlayerMode twoplayer, int side, String[] used, String controller) {
        if (controller.equals(NO_CONTROLLER)) {
            return;
        }
        if (controller.equals(used[1 - side])) {
            twoplayer.setController(1 - side, used[side]);
        }
        twoplayer.setController(side, controller);
    }
}
