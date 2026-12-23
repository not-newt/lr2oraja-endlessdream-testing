package bms.player.beatoraja;

import bms.model.BMSModel;
import bms.model.LongNote;
import bms.model.Mode;
import bms.model.NormalNote;
import bms.model.Note;
import bms.model.TimeLine;
import bms.player.beatoraja.pattern.LaneShuffleModifier;
import bms.player.beatoraja.pattern.PatternModifier;
import bms.player.beatoraja.play.TwoPlayerSide;
import bms.player.beatoraja.skin.SkinType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for the parts of 2-player mode that need no game: profiles, controllers, key configs, charts and skin types. */
class TwoPlayerModeTest {

    private static final boolean[] BOTH = { true, true };

    @Test
    void profilesAreReadFromTheDiskOnce(@TempDir Path players) throws IOException {
        final TwoPlayerMode.Profiles profiles = new TwoPlayerMode.Profiles();
        final Path config = Files.createDirectory(players.resolve("friend")).resolve("config_player.json");
        Files.writeString(config, "{\"name\":\"FRIEND\"}");

        assertTrue(profiles.exists(players.toString(), "friend"));
        final PlayerConfig read = profiles.get(players.toString(), "friend");
        assertEquals("FRIEND", read.getName());

        // changes that are not saved yet stay, also after looking again
        read.setGauge(3);
        Files.writeString(config, "{\"name\":\"OTHER\"}");
        profiles.lookUpAgain();
        assertSame(read, profiles.get(players.toString(), "friend"));
        profiles.save(players.toString());
        assertEquals(3, readConfig(players, "friend").getGauge());
        assertEquals("FRIEND", readConfig(players, "friend").getName());
    }

    @Test
    void aProfileThatCannotBeReadIsTriedAgainOnlyWhenAsked(@TempDir Path players) throws IOException {
        final TwoPlayerMode.Profiles profiles = new TwoPlayerMode.Profiles();
        final Path config = Files.createDirectory(players.resolve("friend")).resolve("config_player.json");
        Files.writeString(config, "{\"name\":\"FRI");
        assertNull(profiles.get(players.toString(), "friend"));
        // it is not overwritten with other settings
        profiles.save(players.toString());
        assertEquals("{\"name\":\"FRI", Files.readString(config));

        Files.writeString(config, "{\"name\":\"FRIEND\"}");
        assertNull(profiles.get(players.toString(), "friend"));
        profiles.lookUpAgain();
        assertEquals("FRIEND", profiles.get(players.toString(), "friend").getName());
    }

    @Test
    void aProfileThatDoesNotExistIsLookedForAgainOnlyWhenAsked(@TempDir Path players) throws IOException {
        final TwoPlayerMode.Profiles profiles = new TwoPlayerMode.Profiles();
        assertFalse(profiles.exists(players.toString(), "friend"));
        Files.createDirectory(players.resolve("friend"));
        assertFalse(profiles.exists(players.toString(), "friend"));
        profiles.lookUpAgain();
        assertTrue(profiles.exists(players.toString(), "friend"));
    }

    private static PlayerConfig readConfig(Path players, String profile) {
        return new TwoPlayerMode.Profiles().get(players.toString(), profile);
    }

    @Test
    void eachSideGetsTheControllerOfItsProfile() {
        assertArrayEquals(new String[] { "A", "B" },
                TwoPlayerMode.assignControllers(new String[] { "A", "B" }, BOTH, 0, new String[] { "B", "A" }));
    }

    @Test
    void oneControllerIsNeverGivenToBothSides() {
        // both profiles were set up with the same controller: the current profile keeps it
        assertArrayEquals(new String[] { "A", "B" },
                TwoPlayerMode.assignControllers(new String[] { "A", "A" }, BOTH, 0, new String[] { "A", "B" }));
        assertArrayEquals(new String[] { "B", "A" },
                TwoPlayerMode.assignControllers(new String[] { "A", "A" }, BOTH, 1, new String[] { "A", "B" }));
        assertArrayEquals(new String[] { "", "A" },
                TwoPlayerMode.assignControllers(new String[] { "A", "A" }, BOTH, 1, new String[] { "A" }));
    }

    @Test
    void aSideWithoutItsControllerGetsAFreeOne() {
        assertArrayEquals(new String[] { "A", "B" },
                TwoPlayerMode.assignControllers(new String[] { "not connected", "B" }, BOTH, 0, new String[] { "A", "B" }));
        // but not one that plays with the keyboard only
        assertArrayEquals(new String[] { "", "B" },
                TwoPlayerMode.assignControllers(new String[] { "", "B" }, new boolean[] { false, true }, 0, new String[] { "A", "B" }));
    }

    @Test
    void startOfTheKeyboardBelongsToThePlayerWithoutAController() {
        assertEquals(0, TwoPlayerMode.getKeyboardPlayer(new String[] { "", "B" }));
        assertEquals(1, TwoPlayerMode.getKeyboardPlayer(new String[] { "A", "" }));
        assertEquals(-1, TwoPlayerMode.getKeyboardPlayer(new String[] { "A", "B" }));
        assertEquals(-1, TwoPlayerMode.getKeyboardPlayer(new String[] { "", "" }));
    }

    @Test
    void keyConfigsAreSideBySide() {
        final PlayModeConfig left = config(100, 1);
        final PlayModeConfig right = config(200, 11);
        final PlayModeConfig both = TwoPlayerMode.combine(left, right, Mode.BEAT_7K);

        final int[] keyboard = both.getKeyboardConfig().getKeyAssign();
        final int keys = left.getKeyboardConfig().getKeyAssign().length;
        assertEquals(keys * 2, keyboard.length);
        assertEquals(100, keyboard[0]);
        assertEquals(200, keyboard[keys]);

        final int[] controller1 = both.getController()[0].getKeyAssign();
        final int[] controller2 = both.getController()[1].getKeyAssign();
        assertArrayEquals(left.getController()[0].getKeyAssign(), Arrays.copyOf(controller1, keys));
        assertTrue(Arrays.stream(controller1, keys, keys * 2).allMatch(key -> key == -1));
        assertTrue(Arrays.stream(controller2, 0, keys).allMatch(key -> key == -1));
        assertArrayEquals(right.getController()[0].getKeyAssign(), Arrays.copyOfRange(controller2, keys, keys * 2));
        assertEquals(right.getController()[0].getStart(), both.getController()[1].getStart());
    }

    @Test
    void profilesWithTheSameKeysDoNotShareAKey() {
        final PlayModeConfig both = TwoPlayerMode.combine(new PlayModeConfig(Mode.BEAT_7K), new PlayModeConfig(Mode.BEAT_7K),
                Mode.BEAT_7K);
        final int[] keys = Arrays.stream(both.getKeyboardConfig().getKeyAssign()).filter(key -> key != -1).toArray();
        assertEquals(keys.length, Arrays.stream(keys).distinct().count());
    }

    /** a key config with keyboard keys from the given one, and controller buttons */
    private static PlayModeConfig config(int firstKey, int firstButton) {
        final PlayModeConfig config = new PlayModeConfig(Mode.BEAT_7K);
        final int keys = config.getKeyboardConfig().getKeyAssign().length;
        final int[] keyboard = new int[keys];
        final int[] buttons = new int[keys];
        for (int i = 0; i < keys; i++) {
            keyboard[i] = firstKey + i;
            buttons[i] = firstButton + i;
        }
        config.getKeyboardConfig().setKeyAssign(keyboard);
        config.getController()[0].setKeyAssign(buttons);
        config.getController()[0].setStart(firstButton + 50);
        return config;
    }

    @Test
    void halfAChartIsAOnePlayerChart() {
        final BMSModel model = new BMSModel();
        final TimeLine tl = new TimeLine(0, 0, Mode.BEAT_14K.key);
        final TimeLine tl2 = new TimeLine(1, 1000000, Mode.BEAT_14K.key);
        tl.setBPM(120);
        tl2.setBPM(120);
        for (int lane = 0; lane < Mode.BEAT_14K.key; lane += 2) {
            tl.setNote(lane, new NormalNote(1));
        }
        final LongNote start = new LongNote(1);
        final LongNote end = new LongNote(-2);
        tl.setNote(9, start);
        tl2.setNote(9, end);
        start.setPair(end);
        model.setAllTimeLine(new TimeLine[] { tl, tl2 });
        model.setMode(Mode.BEAT_14K);

        final BMSModel left = TwoPlayerSide.chart(model, 0, Mode.BEAT_7K);
        final BMSModel right = TwoPlayerSide.chart(model, 1, Mode.BEAT_7K);
        assertEquals(Mode.BEAT_7K, left.getMode());
        assertEquals(model.getTotalNotes(), left.getTotalNotes() + right.getTotalNotes());
        for (int lane = 0; lane < Mode.BEAT_7K.key; lane++) {
            // the same objects, so that they have the judges
            assertSame(tl.getNote(lane), left.getAllTimeLines()[0].getNote(lane));
            assertSame(tl.getNote(lane + Mode.BEAT_7K.key), right.getAllTimeLines()[0].getNote(lane));
        }
        assertFalse(left.containsUndefinedLongNote());
        assertTrue(right.containsUndefinedLongNote());
        assertEquals(model.getLntype(), right.getLntype());
    }

    @Test
    void onlyTheSameRandomOptionIsShared() {
        assertTrue(TwoPlayerMode.isSameRandom(2, 2, Mode.BEAT_7K));
        assertTrue(TwoPlayerMode.isSameRandom(4, 4, Mode.BEAT_5K));
        assertFalse(TwoPlayerMode.isSameRandom(2, 3, Mode.BEAT_7K));
        assertFalse(TwoPlayerMode.isSameRandom(0, 0, Mode.BEAT_7K));
        assertFalse(TwoPlayerMode.isSameRandom(1, 1, Mode.BEAT_7K));
    }

    /** every random option, 5 and 7 keys, mirrored and not: the 2P side has the notes of the 1P side */
    @Test
    void bothPlayersGetTheSameRandom() {
        for (Mode mode : new Mode[] { Mode.BEAT_5K, Mode.BEAT_7K }) {
            for (int option = 2; option < TwoPlayerMode.RANDOM_NAMES.length; option++) {
                for (boolean mirror : new boolean[] { false, true }) {
                    final BMSModel model = doubled(mode);
                    final PatternModifier random = PatternModifier.create(option, 0, model.getMode(), new PlayerConfig());
                    random.modify(model);
                    TwoPlayerMode.shareRandom(model, mirror);
                    assertSameNotes(model, mode, mirror, TwoPlayerMode.RANDOM_NAMES[option] + " " + mode + " mirror " + mirror);
                }
            }
        }
    }

    @Test
    void theLaneOrderOfTheSharedRandomMatchesTheChart() {
        for (boolean mirror : new boolean[] { false, true }) {
            final Mode mode = Mode.BEAT_7K;
            final BMSModel original = doubled(mode);
            final BMSModel model = doubled(mode);
            final LaneShuffleModifier random = (LaneShuffleModifier) PatternModifier.create(2, 0, model.getMode(), new PlayerConfig());
            random.modify(model);
            TwoPlayerMode.shareRandom(model, mirror);
            final int[] pattern = TwoPlayerMode.shareRandomPattern(random.getRandomPattern(model.getMode()), mode, mirror);
            for (int lane = 0; lane < mode.key; lane++) {
                for (int i = 0; i < model.getAllTimeLines().length; i++) {
                    assertEquals(wav(original.getAllTimeLines()[i].getNote(pattern[lane])),
                            wav(model.getAllTimeLines()[i].getNote(mode.key + lane)));
                }
            }
        }
        assertNull(TwoPlayerMode.shareRandomPattern(null, Mode.BEAT_7K, true));
    }

    private static int wav(Note note) {
        return note == null ? -1 : note.getWav();
    }

    private static void assertSameNotes(BMSModel model, Mode mode, boolean mirror, String message) {
        final int keys = mode.key - 1;
        int notes = 0;
        for (TimeLine tl : model.getAllTimeLines()) {
            for (int lane = 0; lane < mode.key; lane++) {
                final Note left = tl.getNote(lane);
                final Note right = tl.getNote(mode.key + (mirror && lane < keys ? keys - 1 - lane : lane));
                assertEquals(wav(left), wav(right), message);
                if (left == null) {
                    continue;
                }
                notes++;
                assertNotSame(left, right, message);
                assertSame(left.getClass(), right.getClass(), message);
                if (left instanceof LongNote start && !start.isEnd()) {
                    // the end of the 2P side's long note is in the same lane as its start
                    final LongNote end = ((LongNote) right).getPair();
                    final int endLane = mode.key + (mirror && lane < keys ? keys - 1 - lane : lane);
                    assertTrue(Arrays.stream(model.getAllTimeLines()).anyMatch(t -> t.getNote(endLane) == end), message);
                    assertNotSame(start.getPair(), end, message);
                }
            }
        }
        assertTrue(notes > 30, message);
    }

    /** a chart with the same notes for both players: chords, scratches and long notes, each note with its own sound */
    private static BMSModel doubled(Mode mode) {
        final Mode both = TwoPlayerMode.getDoubleMode(mode);
        final TimeLine[] timelines = new TimeLine[40];
        int wav = 1;
        for (int i = 0; i < timelines.length; i++) {
            timelines[i] = new TimeLine(i / 16.0, i * 100000L, both.key);
            timelines[i].setBPM(150);
        }
        for (int i = 0; i < timelines.length; i++) {
            for (int lane = 0; lane < mode.key; lane++) {
                if (lane == 2 && i % 10 < 6) {
                    // a long note, from 0 to 5
                    if (i % 10 == 0) {
                        final LongNote start = new LongNote(wav++);
                        final LongNote end = new LongNote(-2);
                        timelines[i].setNote(lane, start);
                        timelines[i + 5].setNote(lane, end);
                        // last: which of them is the end depends on their position
                        start.setPair(end);
                    }
                } else if ((i * 3 + lane) % 4 == 0) {
                    timelines[i].setNote(lane, new NormalNote(wav++));
                }
            }
        }
        final BMSModel model = new BMSModel();
        model.setAllTimeLine(timelines);
        model.setMode(both);
        new LaneShuffleModifier.PlayerBattleModifier().modify(model);
        return model;
    }

    @Test
    void battleSkinsHaveTheLanesOfBothPlayers() {
        assertEquals(SkinType.PLAY_7KEYS_BATTLE, SkinType.getPlaySkinType(Mode.BEAT_7K, true));
        assertEquals(SkinType.PLAY_5KEYS_BATTLE, SkinType.getPlaySkinType(Mode.BEAT_5K, true));
        assertEquals(SkinType.PLAY_7KEYS, SkinType.getPlaySkinType(Mode.BEAT_7K, false));
        assertEquals(Mode.BEAT_14K, SkinType.PLAY_7KEYS_BATTLE.getLaneMode());
        assertEquals(Mode.BEAT_7K, SkinType.PLAY_7KEYS.getLaneMode());
    }
}
