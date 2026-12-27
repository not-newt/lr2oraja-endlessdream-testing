package bms.player.beatoraja.play;

import static bms.player.beatoraja.CourseData.CourseDataConstraint.*;
import static bms.player.beatoraja.skin.SkinProperty.*;
import static bms.player.beatoraja.SystemSoundManager.SoundType.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import bms.player.beatoraja.audio.BMSLoudnessAnalyzer;
import bms.player.beatoraja.modmenu.FreqTrainerMenu;
import bms.player.beatoraja.modmenu.ImGuiNotify;
import bms.player.beatoraja.modmenu.JudgeTrainer;
import bms.player.beatoraja.modmenu.RandomTrainer;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.FloatArray;

import bms.model.*;
import bms.player.beatoraja.*;
import bms.player.beatoraja.AudioConfig.FrequencyType;
import bms.player.beatoraja.input.*;
import bms.player.beatoraja.pattern.*;
import bms.player.beatoraja.pattern.LaneShuffleModifier.*;
import bms.player.beatoraja.play.PracticeConfiguration.PracticeProperty;
import bms.player.beatoraja.play.bga.BGAProcessor;
import bms.player.beatoraja.skin.SkinType;

/**
 * BMSプレイヤー本体
 *
 * @author exch
 */
public class BMSPlayer extends MainState {
	private static final Logger logger = LoggerFactory.getLogger(BMSPlayer.class);

	private BMSModel model;

	/**
	 * The players of 2-player mode (0: 1P side, 1: 2P side); null when there is one player. What there is one of for
	 * each player ({@link #lanerender}, {@link #control}, {@link #gauge}, ...) has one element when this is null.
	 */
	private TwoPlayerSide[] twoplayer = null;

	private LaneRenderer[] lanerender = new LaneRenderer[0];
	private LaneProperty laneProperty;
	private JudgeManager judge;

	private BGAProcessor bga;

	private final GrooveGauge[] gauge;

	private int playtime;

	/**
	 * キー入力用スレッド
	 */
	private KeyInputProccessor keyinput;
	private ControlInputProcessor[] control;

	private KeySoundProcessor keysound;

	private int assist = 0;

	private ReplayData playinfo = new ReplayData();
	/**
	 * リプレイデータ
	 */
	private ReplayData replay = null;

	private final FloatArray[][] gaugelog;

	// also read by the background-sound thread (KeySoundProcessor)
	private volatile int playspeed = 100;
	/** play time for the judge and background-sound threads (getLivePlayMicroTime) */
	private final LivePlayClock liveClock = new LivePlayClock();

	/**
	 * リプレイHS保存用 STATE READY時に保存
	 */
	private PlayConfig replayConfig;

	static final int TIME_MARGIN = 5000;

	private int state = STATE_PRELOAD;

	public static final int STATE_PRELOAD = 0;
	public static final int STATE_PRACTICE = 1;
	public static final int STATE_PRACTICE_FINISHED = 2;
	public static final int STATE_READY = 3;
	public static final int STATE_PLAY = 4;
	public static final int STATE_FAILED = 5;
	public static final int STATE_FINISHED = 6;
	public static final int STATE_ABORTED = 7;

	private long prevtime;

	private PracticeConfiguration practice = new PracticeConfiguration();
	private long starttimeoffset;

	private RhythmTimerProcessor rhythm;
	private long startpressedtime;

	private float adjustedVolume = -1.f;
	private boolean analysisChecked = false;
	private Future<BMSLoudnessAnalyzer.AnalysisResult> analysisTask;

	public BMSPlayer(MainController main, PlayerResource resource) {
		super(main);
		this.model = resource.getBMSModel();
		BMSPlayerMode autoplay = resource.getPlayMode();
		PlayerConfig config = resource.getPlayerConfig();

		playinfo.randomoption = config.getRandom();
		playinfo.randomoption2 = config.getRandom2();
		playinfo.doubleoption = config.getDoubleoption();

		RandomTrainer randomtrainer = new RandomTrainer();
        Optional<GhostBattlePlay.Settings> ghostBattle = GhostBattlePlay.consume();

		ReplayData HSReplay = null;

        if(ghostBattle.isPresent()) {
			playinfo.randomoption = ghostBattle.get().random().ordinal();
            if (config.getRandom() == bms.player.beatoraja.pattern.Random.MIRROR.ordinal()) {
                ImGuiNotify.info(String.format("Ghost Battle: Mirroring pattern."));
                switch (ghostBattle.get().random()) {
                case IDENTITY:
                    playinfo.randomoption = bms.player.beatoraja.pattern.Random.MIRROR.ordinal();
                    break;
                case MIRROR:
                    playinfo.randomoption = bms.player.beatoraja.pattern.Random.IDENTITY.ordinal();
                    break;
                case RANDOM:
                    StringBuilder pattern =  new StringBuilder();
                    pattern.append(ghostBattle.get().lanes());
                    Integer reversed = Integer.parseInt(pattern.reverse().toString());
                    ghostBattle = Optional.of(
                        new GhostBattlePlay.Settings(ghostBattle.get().random(), reversed));
                    break;
                }
            }
        }
		else if(resource.getChartOption() != null) {
			ReplayData chartOption = resource.getChartOption();
			playinfo.randomoption = chartOption.randomoption;
			playinfo.randomoptionseed = chartOption.randomoptionseed;
			playinfo.randomoption2 = chartOption.randomoption2;
			playinfo.randomoption2seed = chartOption.randomoption2seed;
			playinfo.doubleoption = chartOption.doubleoption;
			playinfo.rand = chartOption.rand;
		}

		if (autoplay.mode == BMSPlayerMode.Mode.REPLAY) {
			if (resource.getCourseBMSModels() != null) {
				// コースモードのリプレイ読み込み
				if (resource.getCourseReplay().length == 0) {
					// コースモード1曲目の処理
					ReplayData[] replays = main.getPlayDataAccessor().readReplayData(resource.getCourseBMSModels(),
							config.getLnmode(), autoplay.id, resource.getConstraint());
					if (replays != null) {
						for (ReplayData rd : replays) {
							resource.addCourseReplay(rd);
						}
						replay = replays[0];
					} else {
						logger.info("リプレイデータを読み込めなかったため、通常プレイモードに移行");
						autoplay = BMSPlayerMode.PLAY;
						resource.setPlayMode(autoplay);
					}
				} else {
					// 2曲目以降の処理
					// by the position in the course, since a chart can be in it more than once
					replay = resource.getCourseReplay()[resource.getCourseIndex()];
				}
			} else {
				// 1曲モードのリプレイ読み込み
				replay = main.getPlayDataAccessor().readReplayData(model, config.getLnmode(), autoplay.id);
				if (replay != null) {
					boolean isReplayPatternPlay = false;
					if(main.getInputProcessor().getKeyState(1)) {
						//保存された譜面オプション/Random Seedから譜面再現
						logger.info("リプレイ再現モード : 譜面");
						playinfo.randomoption = replay.randomoption;
						playinfo.randomoptionseed = replay.randomoptionseed;
						playinfo.randomoption2 = replay.randomoption2;
						playinfo.randomoption2seed = replay.randomoption2seed;
						playinfo.doubleoption = replay.doubleoption;
						playinfo.rand = replay.rand;
						isReplayPatternPlay = true;
					} else if(main.getInputProcessor().getKeyState(2)) {
						//保存された譜面オプションログから譜面オプション再現
						logger.info("リプレイ再現モード : オプション");
						playinfo.randomoption = replay.randomoption;
						playinfo.randomoption2 = replay.randomoption2;
						playinfo.doubleoption = replay.doubleoption;
						isReplayPatternPlay = true;
					}
					if(main.getInputProcessor().getKeyState(4)) {
						//保存されたHSオプションログからHSオプション再現
						logger.info("リプレイ再現モード : ハイスピード");
						HSReplay = replay;
						isReplayPatternPlay = true;
					}
					if(isReplayPatternPlay) {
						replay = null;
						autoplay = BMSPlayerMode.PLAY;
						resource.setPlayMode(autoplay);
					}
				} else {
					logger.info("リプレイデータを読み込めなかったため、通常プレイモードに移行");
					autoplay = BMSPlayerMode.PLAY;
					resource.setPlayMode(autoplay);
				}
			}
		}

		final boolean isTwoPlayer = isTwoPlayer(main, resource, autoplay);
		if (isTwoPlayer) {
			// each player's own RANDOM
			ghostBattle = Optional.empty();
			HSReplay = null;
			playinfo.randomoption = main.getTwoPlayerMode().getPlayerConfig(0).getRandom();
			playinfo.randomoptionseed = -1;
			playinfo.randomoption2 = main.getTwoPlayerMode().getPlayerConfig(1).getRandom();
			playinfo.randomoption2seed = -1;
			playinfo.doubleoption = 2;
			playinfo.rand = null;
		}
		// assist options of one of two players
		final int[] sideAssist = new int[TwoPlayerMode.SIDES];
		final boolean[] constant = new boolean[TwoPlayerMode.SIDES];

		boolean score = true;
		boolean forceNoIRSend = false;

		// Allow osu score submission
		if (model.isFromOSU()) {
			forceNoIRSend = false;
		}

		// RANDOM構文処理
		if (model.getRandom() != null && model.getRandom().length > 0) {
			if (autoplay.mode == BMSPlayerMode.Mode.REPLAY) {
				playinfo.rand = replay.rand;
			} else if (resource.getReplayData().randomoptionseed != -1) {
				// この処理はMusicResult、QuickRetry時にのみ通る
				playinfo.rand = resource.getReplayData().rand;
			}

			if(playinfo.rand != null && playinfo.rand.length > 0) {
				model = resource.loadBMSModel(playinfo.rand);
				// 暫定処置
				BMSModelUtils.setStartNoteTime(model, 1000);
				BMSPlayerRule.validate(model);
			}
			playinfo.rand = model.getRandom();
			logger.info("譜面分岐 : {}", Arrays.toString(playinfo.rand));
		}
		// 通常プレイの場合は最後のノーツ、オートプレイの場合はBG/BGAを含めた最後のノーツ
		playtime = (autoplay.mode == BMSPlayerMode.Mode.AUTOPLAY ? model.getLastTime() : model.getLastNoteTime()) + TIME_MARGIN;

		resource.setFreqOn(false);
		resource.setFreqString("");
		if(FreqTrainerMenu.isFreqTrainerEnabled() && autoplay.mode == BMSPlayerMode.Mode.PLAY && resource.getCourseBMSModels() == null) {
			int freq = FreqTrainerMenu.getFreq();

			playtime = (model.getLastNoteTime() + 1000) * 100 / freq + TIME_MARGIN;

			// Chart render scale, note judge is handled by create()::judge.init() later
			BMSModelUtils.changeFrequency(model, freq / 100f);

			// Audio
			if (main.getConfig().getAudioConfig().getFreqOption() == FrequencyType.FREQUENCY) {
				main.getAudioProcessor().setGlobalPitch(freq / 100f);
			}

			// Whenever using freq mode, score is forced to not send to IR service
			forceNoIRSend = true;

			// "Persist" some states in resource
			resource.setFreqOn(true);
			resource.setFreqString(FreqTrainerMenu.getFreqString());
		}
		if (autoplay.mode == BMSPlayerMode.Mode.PLAY || autoplay.mode == BMSPlayerMode.Mode.AUTOPLAY) {
			if (isTwoPlayer) {
				for (int i = 0; i < sideAssist.length; i++) {
					sideAssist[i] = getAssist(main.getTwoPlayerMode().getPlayerConfig(i), model);
					if (main.getTwoPlayerMode().getPlayerConfig(i).getPlayConfig(model.getMode()).getPlayconfig().isEnableConstant()) {
						constant[i] = true;
					}
				}
			} else if (getAssist(config, model) > 0) {
				assist = getAssist(config, model);
				score = false;
			}

			// Override judge rank
			if (JudgeTrainer.isActive()) {
				// This could work since beatoraja would firstly convert the judge rank that is not defined as
				// the window rate to it and directly mark the model as BMSON type (see BMSPlayerRule::validate)
				int overridingJudgeWindowRate = JudgeTrainer.getJudgeWindowRate(model.getMode());
				int originalJudgeWindowRate = model.getJudgerank();
				logger.info("Overriding original judge window from {} to {}", originalJudgeWindowRate, overridingJudgeWindowRate);
				if (originalJudgeWindowRate < overridingJudgeWindowRate) {
					// Like expand judge treatment above if the original judge window is stricter than customized one
					assist = Math.max(assist, 2);
					score = false;
				}
				model.setJudgerank(overridingJudgeWindowRate);
			}

			// Constant considered as assist in Endless Dream
			// This is a community discussion result, see https://github.com/seraxis/lr2oraja-endlessdream/issues/42
			if (!isTwoPlayer && config.getPlayConfig(model.getMode()).getPlayconfig().isEnableConstant()) {
				assist = Math.max(assist, 2);
			}

			Array<PatternModifier> mods = new Array<PatternModifier>();

			if(config.getScrollMode() > 0) {
				mods.add(new ScrollSpeedModifier(config.getScrollMode() - 1, config.getScrollSection(), config.getScrollRate()));
			}
			if(config.getLongnoteMode() > 0) {
				mods.add(new LongNoteModifier(config.getLongnoteMode() - 1, config.getLongnoteRate()));
			}
			if(config.getMineMode() > 0) {
				mods.add(new MineNoteModifier(config.getMineMode() - 1));
			}
			if(config.getExtranoteDepth() > 0) {
				mods.add(new ExtraNoteModifier(config.getExtranoteType(), config.getExtranoteDepth(), config.isExtranoteScratch()));
			}

            // maybe we skip all that for gbattle
            if (ghostBattle.isPresent()){
                mods = new Array<PatternModifier>();
            }

			for(PatternModifier mod : mods) {
				mod.modify(model);
				if(mod.getAssistLevel() != PatternModifier.AssistLevel.NONE) {
					assist = Math.max(assist, mod.getAssistLevel() == PatternModifier.AssistLevel.ASSIST ? 2 : 1);
					score = false;
				}
			}

			if (playinfo.doubleoption >= 2) {
				if(model.getMode() == Mode.BEAT_5K || model.getMode() == Mode.BEAT_7K || model.getMode() == Mode.KEYBOARD_24K) {
					switch (model.getMode()) {
						case BEAT_5K -> model.setMode(Mode.BEAT_10K);
						case BEAT_7K -> model.setMode(Mode.BEAT_14K);
						case KEYBOARD_24K -> model.setMode(Mode.KEYBOARD_24K_DOUBLE);
					}
					LaneShuffleModifier mod = new PlayerBattleModifier();
					mod.modify(model);
					if(playinfo.doubleoption == 3) {
						PatternModifier as = new AutoplayModifier(model.getMode().scratchKey);
						as.modify(model);
					}
					if (isTwoPlayer) {
						// everybody plays the one-player chart
						logger.info("2-player mode");
					} else {
						assist = Math.max(assist, 1);
						score = false;
						logger.info("譜面オプション : BATTLE (L-ASSIST)");
					}
				} else {
					// SPでなければBATTLEは未適用
					playinfo.doubleoption = 0;
				}
			}
		}

		logger.info("譜面オプション設定");
		if (replay != null && replay.pattern != null) {
			// リプレイ譜面再現(PatternModifyLog使用。旧verとの互換性維持用)
			if(replay.sevenToNinePattern > 0 && model.getMode() == Mode.BEAT_7K) {
				model.setMode(Mode.POPN_9K);
			}
			PatternModifier.modify(model, Arrays.asList(replay.pattern));
			logger.info("リプレイデータから譜面再現 : PatternModifyLog");
		} else if (autoplay.mode != BMSPlayerMode.Mode.PRACTICE) {

			// リプレイデータからのoption/seed再現
			ReplayData rd = null;
			if(replay != null) {
				rd = replay;
				logger.info("リプレイデータから譜面再現 : option/seed");
			} else if(resource.getReplayData().randomoptionseed != -1) {
				rd = resource.getReplayData();
				logger.info("前回プレイ時の譜面再現");
			}
			if (rd != null) {
				if(rd.sevenToNinePattern > 0 && model.getMode() == Mode.BEAT_7K) {
					model.setMode(Mode.POPN_9K);
				}
				playinfo.randomoption = rd.randomoption;
				playinfo.randomoptionseed = rd.randomoptionseed;
				playinfo.randomoption2 = rd.randomoption2;
				playinfo.randomoption2seed = rd.randomoption2seed;
				playinfo.doubleoption = rd.doubleoption;
			}

			Array<PatternModifier> mods = new Array<PatternModifier>();
			PatternModifier side2 = null;
			// the 2P side gets the random of the 1P side below
			final boolean sameRandom = isTwoPlayer && TwoPlayerMode.isSameRandom(playinfo.randomoption, playinfo.randomoption2,
					resource.getOriginalMode());
			// DP譜面オプション
			if(model.getMode().player == 2 && !sameRandom) {
				if (playinfo.doubleoption == 1) {
					mods.add(new PlayerFlipModifier());
				}
				logger.info("譜面オプション(DP) :  {}", playinfo.doubleoption);

				PatternModifier pm = PatternModifier.create(playinfo.randomoption2, 1, model.getMode(),
						isTwoPlayer ? main.getTwoPlayerMode().getPlayerConfig(1) : config);
				if(playinfo.randomoption2seed != -1) {
					pm.setSeed(playinfo.randomoption2seed);
				} else {
					playinfo.randomoption2seed = pm.getSeed();
				}
				mods.add(pm);
				side2 = pm;
				logger.info("譜面オプション(2P) :  {}, Seed : {}", playinfo.randomoption2, playinfo.randomoption2seed);
			}

			// SP譜面オプション
			PatternModifier pm = PatternModifier.create(playinfo.randomoption, 0, model.getMode(),
					isTwoPlayer ? main.getTwoPlayerMode().getPlayerConfig(0) : config);
			if(playinfo.randomoptionseed != -1) {
				pm.setSeed(playinfo.randomoptionseed);
			} else {
                if (ghostBattle.isPresent()) {
					HashMap<Integer, Long> seedmap = RandomTrainer.getRandomSeedMap();
                    Integer pattern = ghostBattle.get().lanes();
					logger.info("Ghost battle - fixing lane pattern to {}", pattern);
					pm.setSeed(seedmap.get(pattern));
                }
                else if (RandomTrainer.isActive() && model.getMode() == Mode.BEAT_7K && RandomTrainer.getRandomSeedMap() != null) {
					HashMap<Integer, Long> seedmap = RandomTrainer.getRandomSeedMap();
					logger.info("RandomTrainer: Enabled, modifying random seed");
					pm.setSeed(seedmap.get(Integer.parseInt(RandomTrainer.getLaneOrder())));
				}
				playinfo.randomoptionseed = pm.getSeed();
			}
			mods.add(pm);
			logger.info("譜面オプション(1P) :  {}, Seed : {}", playinfo.randomoption, playinfo.randomoptionseed);

			if (config.getSevenToNinePattern() >= 1 && model.getMode() == Mode.BEAT_7K) {
				//7to9
				ModeModifier mod = new ModeModifier(Mode.BEAT_7K, Mode.POPN_9K, config);
				mods.add(mod);
			}

			int[][] patternArray = new int[model.getMode().player][];

			for(PatternModifier mod : mods) {
				mod.modify(model);
				if(mod.getAssistLevel() != PatternModifier.AssistLevel.NONE) {
					logger.info("アシスト譜面オプションが選択されました");
					final int level = mod.getAssistLevel() == PatternModifier.AssistLevel.ASSIST ? 2 : 1;
					if (isTwoPlayer) {
						// a random that both players have counts for both
						if (sameRandom || mod != side2) {
							sideAssist[0] = Math.max(sideAssist[0], level);
						}
						if (sameRandom || mod == side2) {
							sideAssist[1] = Math.max(sideAssist[1], level);
						}
					} else {
						assist = Math.max(assist, level);
						score = false;
					}
				}

				if (mod instanceof LaneShuffleModifier lmod){
					if(lmod.isToDisplay()){
						patternArray[lmod.player] = lmod.getRandomPattern(model.getMode());
					}
				}
			}
			if (sameRandom) {
				final boolean mirror = main.getConfig().isTwoPlayerMirrorRandom();
				TwoPlayerMode.shareRandom(model, mirror);
				playinfo.randomoption2seed = playinfo.randomoptionseed;
				patternArray[1] = TwoPlayerMode.shareRandomPattern(patternArray[0], resource.getOriginalMode(), mirror);
				logger.info("2-player mode: the 2P side has the random of the 1P side{}", mirror ? ", mirrored" : "");
			}
//			playinfo.pattern = pattern.toArray(new PatternModifyLog[pattern.size()]);
			playinfo.laneShufflePattern = patternArray;

		}

		if(HSReplay != null && HSReplay.config != null) {
			//保存されたHSオプションログからHSオプション再現
			config.getPlayConfig(model.getMode()).setPlayconfig(HSReplay.config);
		}

		logger.info("ゲージ設定");
		if(replay != null) {
			for(int count = (main.getInputProcessor().getKeyState(5) ? 1 : 0) + (main.getInputProcessor().getKeyState(3) ? 2 : 0);count > 0; count--) {
				if (replay.gauge != GrooveGauge.HAZARD || replay.gauge != GrooveGauge.EXHARDCLASS) {
					replay.gauge++;
				}
			}
		}
		if(replay != null && main.getInputProcessor().getKeyState(5)) {
		}
		// プレイゲージ、初期値設定
		if (isTwoPlayer) {
			twoplayer = main.getTwoPlayerMode().createSides(model, resource.getOriginalMode());
			gauge = new GrooveGauge[twoplayer.length];
			for (TwoPlayerSide side : twoplayer) {
				gauge[side.index] = GrooveGauge.create(side.model, side.config.getGauge(), resource);
			}
		} else {
			gauge = new GrooveGauge[] {
					GrooveGauge.create(model, replay != null ? replay.gauge : config.getGauge(), resource) };
		}
		// ゲージログ初期化
		gaugelog = new FloatArray[gauge.length][];
		for (int side = 0; side < gaugelog.length; side++) {
			gaugelog[side] = new FloatArray[gauge[side].getGaugeTypeLength()];
			for(int i = 0; i < gaugelog[side].length; i++) {
				gaugelog[side][i] = new FloatArray(playtime / 500 + 2);
			}
		}

		if (isTwoPlayer) {
			for (TwoPlayerSide side : twoplayer) {
				side.gauge = gauge[side.index];
				side.gaugelog = gaugelog[side.index];
				side.assist = Math.max(Math.max(assist, sideAssist[side.index]), constant[side.index] ? 2 : 0);
				side.updateScore = score && sideAssist[side.index] == 0;
				if (side.assist != 0) {
					ImGuiNotify.warning("Assist options enabled for " + side.name
							+ (side.updateScore ? ". This play will be an assist clear" : ". The score will not be saved"));
				}
			}
		} else if (assist != 0) {
			ImGuiNotify.warning("Assist options enabled. Next play will be saved as an assist clear");
		}
		if (!score) {
			ImGuiNotify.warning("Score nullifying options enabled. Next play will not be saved");
		}
		if (forceNoIRSend) {
			ImGuiNotify.error("Special mod options enabled. Next play will not be submitted to IR");
		}
		if (main.getTwoPlayerMode().isEnabled()) {
			// also for the charts that are played alone, because it is not certain that one player plays them
			if (!isTwoPlayer && !forceNoIRSend && autoplay.mode == BMSPlayerMode.Mode.PLAY && main.getIRStatus().length > 0) {
				ImGuiNotify.warning("2-player mode is on. This play will not be submitted to IR");
			}
			forceNoIRSend = true;
		}
		logger.info("アシストレベル : {} - スコア保存 : {} - no IR submit : {}", assist, score, forceNoIRSend);

		resource.setUpdateScore(score);
		resource.setUpdateCourseScore(resource.isUpdateCourseScore() && score);
		resource.setForceNoIRSend(forceNoIRSend);
		final int difficulty = resource.getSongdata() != null ? resource.getSongdata().getDifficulty() : 0;
		// two players play the one-player chart: its number of notes, mode and note graph
		resource.getSongdata().setBMSModel(isTwoPlayer ? twoplayer[0].model : model);
		resource.getSongdata().setDifficulty(difficulty);

		resource.setPlayInfo(playinfo);
		resource.setTwoPlayerSides(twoplayer);
	}

	/**
	 * Whether two players play the song. When 2-player mode is on but cannot be used for it, it is played normally.
	 */
	private static boolean isTwoPlayer(MainController main, PlayerResource resource, BMSPlayerMode autoplay) {
		if (!main.getTwoPlayerMode().isEnabled()) {
			return false;
		}
		String reason = null;
		if (!TwoPlayerMode.supports(resource.getOriginalMode())) {
			reason = "songs with 5 or 7 keys";
		} else if (resource.getCourseBMSModels() != null) {
			reason = "single songs, not courses";
		} else if (autoplay.mode != BMSPlayerMode.Mode.PLAY && autoplay.mode != BMSPlayerMode.Mode.AUTOPLAY) {
			reason = "normal play, not practice or replays";
		}
		if (reason != null) {
			ImGuiNotify.info("2-player mode is only for " + reason + ". Playing alone");
		}
		return reason == null;
	}

	/**
	 * The assist level (0: none, 1: light assist, 2: assist) of a player's options, besides those that change the chart
	 */
	private static int getAssist(PlayerConfig config, BMSModel model) {
		int assist = 0;
		if (config.isBpmguide() && (model.getMinBPM() < model.getMaxBPM())) {
			// BPM変化がなければBPMガイドなし
			assist = 1;
		}
		if (config.isCustomJudge() &&
				(config.getKeyJudgeWindowRatePerfectGreat() > 100 || config.getKeyJudgeWindowRateGreat() > 100 || config.getKeyJudgeWindowRateGood() > 100
				|| config.getScratchJudgeWindowRatePerfectGreat() > 100 || config.getScratchJudgeWindowRateGreat() > 100 || config.getScratchJudgeWindowRateGood() > 100)) {
			assist = 2;
		}
		return assist;
	}

	/**
	 * Loads the play skin. In 2-player mode one with two players if there is one, or else the DP skin.
	 */
	private void loadPlaySkin() {
		if (twoplayer != null) {
			final SkinType battle = SkinType.getPlaySkinType(resource.getOriginalMode(), true);
			final SkinConfig skin = resource.getPlayerConfig().getSkin()[battle.getId()];
			if (skin != null && skin.getPath() != null && !skin.getPath().isEmpty()) {
				loadSkin(battle);
				if (getSkin() != null) {
					return;
				}
				ImGuiNotify.warning("The " + battle.getName() + " skin could not be loaded. Using the DP skin");
			} else {
				ImGuiNotify.info("No " + battle.getName() + " skin is selected. Using the DP skin");
			}
		}
		loadSkin(getSkinType());
	}

	public SkinType getSkinType() {
		for(SkinType type : SkinType.values()) {
			if(type.getMode() == model.getMode()) {
				return type;
			}
		}
		return null;
	}

	public void create() {
		final BMSPlayerMode autoplay = resource.getPlayMode();
		laneProperty = new LaneProperty(model.getMode());
		keysound = new KeySoundProcessor(this);
		judge = new JudgeManager(this);
		keyinput = new KeyInputProccessor(this, laneProperty);
		PlayerConfig config = resource.getPlayerConfig();

		if (twoplayer != null) {
			// the arrow keys and the mouse wheel are for the player whose profile is the current one
			final int shared = main.getTwoPlayerMode().isCurrentProfile(1) ? 1 : 0;
			control = new ControlInputProcessor[twoplayer.length];
			for (TwoPlayerSide side : twoplayer) {
				control[side.index] = new ControlInputProcessor(this, autoplay, side.index, true, side.index == shared,
						side.config, side.config.getPlayConfig(resource.getOriginalMode()).getPlayconfig());
			}
		} else {
			control = new ControlInputProcessor[] { new ControlInputProcessor(this, autoplay) };
		}

		loadPlaySkin();

		final SystemSoundManager.SoundType[] guideses = {GUIDESE_PG,GUIDESE_GR,GUIDESE_GD,GUIDESE_BD,GUIDESE_PR,GUIDESE_MS};
		for(int i = 0;i < 6;i++) {
			if(config.isGuideSE()) {
				Path[] paths = main.getSoundManager().getSoundPaths(guideses[i]);
				if(paths.length > 0) {
					main.getAudioProcessor().setAdditionalKeySound(i, true, paths[0].toString());
					main.getAudioProcessor().setAdditionalKeySound(i, false, paths[0].toString());
				}
			} else {
				main.getAudioProcessor().setAdditionalKeySound(i, true, null);
				main.getAudioProcessor().setAdditionalKeySound(i, false, null);
			}
		}

		final BMSPlayerInputProcessor input = main.getInputProcessor();
		if(autoplay.mode == BMSPlayerMode.Mode.PLAY || autoplay.mode == BMSPlayerMode.Mode.PRACTICE) {
			input.setPlayConfig(twoplayer != null ? main.getTwoPlayerMode().createInputConfig(resource.getOriginalMode())
					: config.getPlayConfig(model.getMode()));
		} else if (autoplay.mode == BMSPlayerMode.Mode.AUTOPLAY || autoplay.mode == BMSPlayerMode.Mode.REPLAY) {
			input.setEnable(false);
		}
		if (twoplayer != null) {
			final LaneRenderer[] renderers = new LaneRenderer[twoplayer.length];
			for (TwoPlayerSide side : twoplayer) {
				renderers[side.index] = new LaneRenderer(this, model, side.index, twoplayer.length, side.config,
						side.config.getPlayConfig(resource.getOriginalMode()).getPlayconfig());
			}
			lanerender = renderers;
			if (getSkin() instanceof PlaySkin skin) {
				renderers[1].shareCovers(renderers[0], !skin.usesOffset(OFFSET_LANECOVER_2P), !skin.usesOffset(OFFSET_LIFT_2P));
			}
		} else {
			lanerender = new LaneRenderer[] { new LaneRenderer(this, model) };
		}
		for (CourseData.CourseDataConstraint i : resource.getConstraint()) {
			if (i == NO_SPEED) {
				setEnableControl(false);
				break;
			}
		}

		judge.init(model, resource);

		rhythm = createRhythmTimerProcessor();

		bga = resource.getBGAManager();

		if (twoplayer != null) {
			// the target of each player is the other one
			for (TwoPlayerSide side : twoplayer) {
				final ScoreData best = side.playdata != null ? side.playdata.readScoreData(side.model, config.getLnmode()) : null;
				getScoreDataProperty(side.index).setTargetScore(best != null ? best.getExscore() : 0,
						best != null ? best.decodeGhost() : null, 0, null, side.model.getTotalNotes());
			}
			resource.setTargetScoreData(judge.getScoreData(1));
			updateTwoPlayerScore();
			return;
		}

		ScoreData score = main.getPlayDataAccessor().readScoreData(model, config.getLnmode());
		logger.info("スコアデータベースからスコア取得");
		if (score == null) {
			score = new ScoreData();
		}

		if (autoplay.mode == BMSPlayerMode.Mode.PRACTICE) {
			getScoreDataProperty().setTargetScore(0, null, 0, null, model.getTotalNotes());
			practice.create(model, main.getConfig());
			state = STATE_PRACTICE;
		} else {
			
			if(resource.getRivalScoreData() == null || resource.getCourseBMSModels() != null) {
				ScoreData targetScore = TargetProperty.getTargetProperty(config.getTargetid()).getTarget(main);
				resource.setTargetScoreData(targetScore);
			} else {
				resource.setTargetScoreData(resource.getRivalScoreData());
			}
            ScoreData target = resource.getTargetScoreData();
            getScoreDataProperty().setTargetScore(
                score.getExscore(), score.decodeGhost(),
                target != null ? target.getExscore() : 0,
                target != null ? target.decodeGhost() : null,
                model.getTotalNotes());
        }
	}

	private RhythmTimerProcessor createRhythmTimerProcessor() {
		return new RhythmTimerProcessor(model,
				(getSkin() instanceof PlaySkin) ? ((PlaySkin) getSkin()).getNoteExpansionRate()[0] != 100 || ((PlaySkin) getSkin()).getNoteExpansionRate()[1] != 100 : false);
	}

	@Override
	public void render() {
		final PlaySkin skin = (PlaySkin) getSkin();
		if(skin == null) {
			main.changeState(MainStateType.MUSICSELECT);
			return;
		}
		final BMSPlayerMode autoplay = resource.getPlayMode();
		final BMSPlayerInputProcessor input = main.getInputProcessor();
		final PlayerConfig config = resource.getPlayerConfig();

		final long micronow = timer.getNowMicroTime();

		if(micronow > skin.getInput() * 1000){
			timer.switchTimer(TIMER_STARTINPUT, true);
		}
		if(input.startPressed() || input.isSelectPressed()){
			startpressedtime = micronow;
		}
		

		switch (state) {
		// 楽曲ロード
			case STATE_PRELOAD -> {
				if(config.isChartPreview()) {
					if(timer.isTimerOn(141) && micronow > startpressedtime) {
						timer.setTimerOff(141);
						initLanerender();
					} else if(!timer.isTimerOn(141) && micronow == startpressedtime){
						timer.setMicroTimer(141, micronow - starttimeoffset * 1000);
					}
				}

				if (resource.mediaLoadFinished() && micronow > (skin.getLoadstart() + skin.getLoadend()) * 1000
						&& micronow - startpressedtime > 1000000) {
					if(config.isChartPreview()) {
						timer.setTimerOff(141);
						initLanerender();
					}
					
					// Wait for the analysis to complete
					if (!analysisChecked) {
						adjustedVolume = -1.f;
						analysisChecked = true;
						analysisTask = resource.getAnalysisTask();
						
						if (analysisTask != null) {
							try {
								BMSLoudnessAnalyzer.AnalysisResult result = analysisTask.get(15, TimeUnit.SECONDS);
								if (result.success) {
									float configVolume = main.getConfig().getAudioConfig().getKeyvolume();
									adjustedVolume = result.calculateAdjustedVolume(configVolume);
									logger.info("Volume set to {} ({} LUFS)",
										adjustedVolume, result.loudnessLUFS);
								} else {
									logger.warn("Analysis failed: {}", result.errorMessage);
									ImGuiNotify.warning("Loudness analysis failed");
								}
							} catch (TimeoutException e) {
								ImGuiNotify.warning("Chart volume analysis timed out");
								logger.warn("Loudness analysis timed out after 15 seconds");
								analysisTask.cancel(true);
							} catch (Exception e) {
								ImGuiNotify.warning("Failed to analyze chart volume");
								logger.warn("Loudness analysis error: {}", e.getMessage());
							}
						}
					}
					
					bga.prepare(this);
					final long mem = Runtime.getRuntime().freeMemory();
					System.gc();
					final long cmem = Runtime.getRuntime().freeMemory();
					logger.info("current free memory : {}MB , disposed : {}MB", cmem / (1024 * 1024), (cmem - mem) / (1024 * 1024));
					state = STATE_READY;
					timer.setTimerOn(TIMER_READY);
					play(PLAY_READY);
					logger.info("STATE_READYに移行");
				}
				if(!timer.isTimerOn(TIMER_PM_CHARA_1P_NEUTRAL) || !timer.isTimerOn(TIMER_PM_CHARA_2P_NEUTRAL)){
					timer.setTimerOn(TIMER_PM_CHARA_1P_NEUTRAL);
					timer.setTimerOn(TIMER_PM_CHARA_2P_NEUTRAL);
				}
			}
			// practice mode
			case STATE_PRACTICE -> {
				if (timer.isTimerOn(TIMER_PLAY)) {
					resource.reloadBMSFile();
					model = resource.getBMSModel();
					resource.getSongdata().setBMSModel(model);
					initLanerender();
					keyinput.setKeyBeamStop(false);
					timer.setTimerOff(TIMER_PLAY);
					timer.setTimerOff(TIMER_RHYTHM);
					timer.setTimerOff(TIMER_FAILED);
					timer.setTimerOff(TIMER_FADEOUT);
					timer.setTimerOff(TIMER_ENDOFNOTE_1P);

					for(int i = TIMER_PM_CHARA_1P_NEUTRAL; i <= TIMER_PM_CHARA_DANCE; i++) timer.setTimerOff(i);
				}
				if(!timer.isTimerOn(TIMER_PM_CHARA_1P_NEUTRAL) || !timer.isTimerOn(TIMER_PM_CHARA_2P_NEUTRAL)){
					timer.setTimerOn(TIMER_PM_CHARA_1P_NEUTRAL);
					timer.setTimerOn(TIMER_PM_CHARA_2P_NEUTRAL);
				}
				setEnableControl(false);
				setEnableCursor(false);
				practice.processInput(input);

				if (input.getKeyState(0) && resource.mediaLoadFinished() &&  micronow > (skin.getLoadstart() + skin.getLoadend()) * 1000
						&& micronow - startpressedtime > 1000000) {
					PracticeProperty property = practice.getPracticeProperty();
					setEnableControl(true);
					setEnableCursor(true);
					if (property.freq != 100) {
						BMSModelUtils.changeFrequency(model, property.freq / 100f);
						if (main.getConfig().getAudioConfig().getFreqOption() == FrequencyType.FREQUENCY) {
							main.getAudioProcessor().setGlobalPitch(property.freq / 100f);
						}
					}
					model.setTotal(property.total);
					PracticeModifier pm = new PracticeModifier(property.starttime * 100 / property.freq,
							property.endtime * 100 / property.freq);
					pm.modify(model);
					if (model.getMode().player == 2) {
						if (property.doubleop == 1) {
							new PlayerFlipModifier().modify(model);
						}
						PatternModifier.create(property.random2, 1, model.getMode(), config).modify(model);
					}
					// We need to create a random pattern modifier for the below process because the PM doesn't have the ability to randomize patterns.
					PatternModifier randomModifier = PatternModifier.create(property.random, 0, model.getMode(), config);
                    if (RandomTrainer.isActive() && model.getMode() == Mode.BEAT_7K && RandomTrainer.getRandomSeedMap() != null) {
                        HashMap<Integer, Long> seedmap = RandomTrainer.getRandomSeedMap();
                        logger.info("RandomTrainer: Enabled, modifying random seed");
						randomModifier.setSeed(seedmap.get(Integer.parseInt(RandomTrainer.getLaneOrder())));
                    }
					randomModifier.modify(model);

					gauge[0] = practice.getGauge(model);
					model.setJudgerank(property.judgerank);
					initLanerender();
					judge.init(model, resource);
					// from the start again, and for the speed that was just applied to the model
					rhythm = createRhythmTimerProcessor();
					skin.pomyu.init();
					starttimeoffset = (property.starttime > 1000 ? property.starttime - 1000 : 0) * 100 / property.freq;
					playtime = (property.endtime + 1000) * 100 / property.freq + TIME_MARGIN;
					bga.prepare(this);
					state = STATE_READY;
					timer.setTimerOn(TIMER_READY);
					play(PLAY_READY);
					logger.info("STATE_READYに移行");
				}
			}
			// practice終了
			case STATE_PRACTICE_FINISHED -> {
				if (timer.getNowTime(TIMER_FADEOUT) > skin.getFadeout()) {
					input.setEnable(true);
					input.setStartTime(0);
					main.changeState(MainStateType.MUSICSELECT);
				}
			}
			// GET READY
			case STATE_READY -> {
				if (timer.getNowTime(TIMER_READY) > skin.getPlaystart()) {
					replayConfig = lanerender[0].getPlayConfig().clone();
					state = STATE_PLAY;
					timer.setMicroTimer(TIMER_PLAY, micronow - starttimeoffset * 1000);
					timer.setMicroTimer(TIMER_RHYTHM, micronow - starttimeoffset * 1000);

					input.setStartTime(micronow + timer.getStartMicroTime() - starttimeoffset * 1000);
					input.setKeyLogMarginTime(resource.getMarginTime());
					// the threads read the play clock right away, before the end of this frame
					liveClock.endFrame(micronow, timer.getMicroTimer(TIMER_PLAY), playspeed);
					keyinput.startJudge(model, replay != null ? replay.keylog : null, resource.getMarginTime());
					keysound.startBGPlay(model, starttimeoffset * 1000);
					logger.info("STATE_PLAYに移行");
				}
			}
			// プレイ
			case STATE_PLAY -> {
				final long deltatime = micronow - prevtime;
				timer.setMicroTimer(TIMER_PLAY, liveClock.movePlayTimer(timer.getMicroTimer(TIMER_PLAY), deltatime));

				rhythm.update(this, deltatime, lanerender[0].getNowBPM());

				final long ptime = timer.getNowTime(TIMER_PLAY);
				for (int side = 0; side < gauge.length; side++) {
					for(int i = 0; i < gaugelog[side].length; i++) {
						if (gaugelog[side][i].size <= ptime / 500) {
							gaugelog[side][i].add(gauge[side].getValue(i));
						}
					}
					timer.switchTimer(side == 0 ? TIMER_GAUGE_MAX_1P : TIMER_GAUGE_MAX_2P, gauge[side].getGauge().isMax());
				}

				skin.pomyu.updateTimer(this);

				// System.out.println("playing time : " + time);
				if (playtime < ptime) {
					state = STATE_FINISHED;
					timer.setTimerOn(TIMER_MUSIC_END);
					for(int i = TIMER_PM_CHARA_1P_NEUTRAL; i <= TIMER_PM_CHARA_2P_BAD; i++) {
						timer.setTimerOff(i);
					}
					timer.setTimerOff(TIMER_PM_CHARA_DANCE);

					logger.info("STATE_FINISHEDに移行");
				} else if(playtime - TIME_MARGIN < ptime) {
					timer.switchTimer(TIMER_ENDOFNOTE_1P, true);
					if (twoplayer != null) {
						timer.switchTimer(TIMER_ENDOFNOTE_2P, true);
					}
				}
				// stage failed判定。2人プレイでは両者のゲージが空になるまで続ける
				boolean failed = true;
				for (int side = 0; side < gauge.length; side++) {
					failed &= updateGaugeType(gauge[side], twoplayer != null ? twoplayer[side].config : config);
				}
				if (failed) {
					// FAILED移行
					state = STATE_FAILED;
					timer.setTimerOn(TIMER_FAILED);
					// before the sounds are stopped: these threads would start new ones until the next frame
					keyinput.stopJudge();
					keysound.stopBGPlay();
					if (resource.mediaLoadFinished()) {
						main.getAudioProcessor().stop((Note) null);
					}
					play(PLAY_STOP);
					logger.info("STATE_FAILEDに移行");
				}
			}
			// 閉店処理
			case STATE_FAILED -> {
                setEnableControl(false);
                setEnableCursor(false);
				keyinput.stopJudge();
				keysound.stopBGPlay();
				if ((input.startPressed() ^ input.isSelectPressed()) && resource.getCourseBMSModels() == null
						&& autoplay.mode == BMSPlayerMode.Mode.PLAY) {
                    main.getAudioProcessor().setGlobalPitch(1f);
					if (!resource.isUpdateScore() && twoplayer == null) {
						resource.getReplayData().randomoptionseed = -1;
						logger.info("アシストモード時は同じ譜面でリプレイできません");
					} else if (input.startPressed()) {
						resource.getReplayData().randomoptionseed = -1;
						logger.info("オプションを変更せずリプレイ");
					} else {
						storeScoreData();
						logger.info("同じ譜面でリプレイ");
					}
					saveConfig();
					resource.reloadBMSFile();
					main.changeState(MainStateType.PLAY);
				} else if (timer.getNowTime(TIMER_FAILED) > skin.getClose()) {
					main.getAudioProcessor().setGlobalPitch(1f);
					if (resource.mediaLoadFinished()) {
						resource.getBGAManager().stop();
					}
					if (autoplay.mode == BMSPlayerMode.Mode.PLAY || autoplay.mode == BMSPlayerMode.Mode.REPLAY) {
						storeScoreData();
					}
					resource.setCombo(judge.getCourseCombo());
					resource.setMaxcombo(judge.getCourseMaxcombo());
					saveConfig();
					if (timer.isTimerOn(TIMER_PLAY)) {
						for (long l = timer.getTimer(TIMER_FAILED) - timer.getTimer(TIMER_PLAY); l < playtime + 500; l += 500) {
							for (FloatArray[] log : gaugelog) {
								for (FloatArray l1 : log) {
									l1.add(0f);
								}
							}
						}
					}
					resource.setGauge(gaugelog[0]);
					resource.setGrooveGauge(gauge[0]);
					resource.setAssist(assist);
					input.setEnable(true);
					input.setStartTime(0);
					if (autoplay.mode == BMSPlayerMode.Mode.PRACTICE) {
						state = STATE_PRACTICE;
					} else if (resource.getScoreData() != null) {
						main.changeState(MainStateType.RESULT);
					} else {
						main.changeState(MainStateType.MUSICSELECT);
					}
				}
			}
			// 完奏処理
			case STATE_FINISHED -> {
                setEnableControl(false);
                setEnableCursor(false);
                keyinput.stopJudge();
				keysound.stopBGPlay();
				if (timer.getNowTime(TIMER_MUSIC_END) > skin.getFinishMargin()) {
					timer.switchTimer(TIMER_FADEOUT, true);
				}
				if (timer.getNowTime(TIMER_FADEOUT) > skin.getFadeout()) {
					main.getAudioProcessor().setGlobalPitch(1f);
					resource.getBGAManager().stop();

					if (autoplay.mode == BMSPlayerMode.Mode.PLAY || autoplay.mode == BMSPlayerMode.Mode.REPLAY) {
						storeScoreData();
					}
					resource.setCombo(judge.getCourseCombo());
					resource.setMaxcombo(judge.getCourseMaxcombo());
					saveConfig();
					resource.setGauge(gaugelog[0]);
					resource.setGrooveGauge(gauge[0]);
					resource.setAssist(assist);
					input.setEnable(true);
					input.setStartTime(0);
					if (autoplay.mode == BMSPlayerMode.Mode.PRACTICE) {
						state = STATE_PRACTICE;
					} else if (resource.getScoreData() != null) {
						logger.info("\"score\": {}", resource.getScoreData());
						main.changeState(MainStateType.RESULT);
					} else {
						if (resource.mediaLoadFinished()) {
							main.getAudioProcessor().stop((Note) null);
						}
						if (resource.getCourseBMSModels() != null && resource.nextCourse()) {
							main.changeState(MainStateType.PLAY);
						} else if(resource.nextSong()){
							main.changeState(MainStateType.DECIDE);
						} else {
							main.changeState(MainStateType.MUSICSELECT);
						}
					}
				}
			}
			case STATE_ABORTED -> {
				if ((resource.getPlayMode().mode == BMSPlayerMode.Mode.PLAY
						&& input.startPressed() ^ input.isSelectPressed()) && resource.getCourseBMSModels() == null) {
					main.getAudioProcessor().setGlobalPitch(1f);
					if (!resource.isUpdateScore() && twoplayer == null) {
						resource.getReplayData().randomoptionseed = -1;
						logger.info("アシストモード時は同じ譜面でリプレイできません");
					} else if (input.startPressed()) {
						resource.getReplayData().randomoptionseed = -1;
						logger.info("オプションを変更せずリプレイ");
					} else {
						storeScoreData();
						logger.info("同じ譜面でリプレイ");
					}
					saveConfig();
					resource.reloadBMSFile();
					main.changeState(MainStateType.PLAY);
				}
				if (timer.getNowTime(TIMER_FADEOUT) > skin.getFadeout()) {
					input.setEnable(true);
					input.setStartTime(0);
					main.changeState(MainStateType.MUSICSELECT);
				}
			}
		}

		prevtime = micronow;
		liveClock.endFrame(micronow, timer.getMicroTimer(TIMER_PLAY), playspeed);
	}

	public void setPlaySpeed(int playspeed) {
		this.playspeed = playspeed;
		if (main.getConfig().getAudioConfig().getFastForward() == FrequencyType.FREQUENCY) {
			main.getAudioProcessor().setGlobalPitch(playspeed / 100f);
		}
	}

	public int getPlaySpeed() {
		return playspeed;
	}

	/**
	 * Microseconds since TIMER_PLAY started, read from the clock now rather than from the start
	 * of the current frame, for the judge and background-sound threads. Returns 0 while
	 * TIMER_PLAY is off, like {@code timer.getNowMicroTime(TIMER_PLAY)}.
	 * <p>
	 * It continues from the frame time and TIMER_PLAY that render() stored at the end of the last
	 * frame (see {@link LivePlayClock}). Callers should keep the largest value they have seen: at a
	 * frame boundary it can step back by a microsecond (rounding), or by more when the play speed
	 * was changed (only possible in autoplay and replay).
	 */
	public long getLivePlayMicroTime() {
		return liveClock.now(timer.getLiveMicroTime());
	}

	public void input() {
		for (ControlInputProcessor control : this.control) {
			control.input();
		}
		keyinput.input();
	}

	private void setEnableControl(boolean enable) {
		for (ControlInputProcessor control : this.control) {
			control.setEnableControl(enable);
		}
	}

	private void setEnableCursor(boolean enable) {
		for (ControlInputProcessor control : this.control) {
			control.setEnableCursor(enable);
		}
	}

	private void initLanerender() {
		for (LaneRenderer renderer : lanerender) {
			renderer.init(model);
		}
	}

	/**
	 * Changes the gauge type for the auto shift option.
	 *
	 * @return true when the player has failed: the gauge is empty and there is no auto shift
	 */
	private static boolean updateGaugeType(GrooveGauge gauge, PlayerConfig config) {
		if (config.getGaugeAutoShift() == PlayerConfig.GAUGEAUTOSHIFT_BESTCLEAR || config.getGaugeAutoShift() == PlayerConfig.GAUGEAUTOSHIFT_SELECT_TO_UNDER) {
			final int len = config.getGaugeAutoShift() == PlayerConfig.GAUGEAUTOSHIFT_BESTCLEAR
					? (gauge.getType() >= GrooveGauge.CLASS ? GrooveGauge.EXHARDCLASS + 1 : GrooveGauge.HAZARD + 1)
					: (gauge.isCourseGauge() ? Math.min(Math.max(config.getGauge(), GrooveGauge.NORMAL) + GrooveGauge.CLASS - GrooveGauge.NORMAL, GrooveGauge.EXHARDCLASS) + 1 : config.getGauge() + 1);
			int type = gauge.isCourseGauge() ? GrooveGauge.CLASS
					: gauge.getType() < config.getBottomShiftableGauge() ? gauge.getType() : config.getBottomShiftableGauge();
			for (int i = type; i < len; i++) {
				if (gauge.getGauge(i).getValue() > 0f && gauge.getGauge(i).isQualified()) {
					type = i;
				}
			}
			gauge.setType(type);
		} else if (gauge.getValue() == 0) {
			switch(config.getGaugeAutoShift()) {
			case PlayerConfig.GAUGEAUTOSHIFT_NONE:
				return true;
			case PlayerConfig.GAUGEAUTOSHIFT_CONTINUE:
				break;
			case PlayerConfig.GAUGEAUTOSHIFT_SURVIVAL_TO_GROOVE:
				if(!gauge.isCourseGauge()) {
					// GAS処理
					gauge.setType(GrooveGauge.NORMAL);
				}
				break;
			}
		}
		return false;
	}

	public KeyInputProccessor getKeyinput() {
		return keyinput;
	}

	public int getState() {
		return state;
	}
	
	public float getAdjustedVolume() {
		return adjustedVolume;
	}

	/** The lanes of the player that is viewed ({@link #getViewSide()}) */
	public LaneRenderer getLanerender() {
		return getLanerender(getViewSide());
	}

	/**
	 * @param side in 2-player mode 0: 1P side, 1: 2P side; otherwise always the only player
	 */
	public LaneRenderer getLanerender(int side) {
		final LaneRenderer[] lanerender = this.lanerender;
		return lanerender.length == 0 ? null : lanerender[side < lanerender.length ? side : 0];
	}

	/** The lane renderer of each player, empty before {@link #create()} */
	LaneRenderer[] getLanerenders() {
		return lanerender;
	}

	/** The players of 2-player mode, or null when there is one player */
	public TwoPlayerSide[] getTwoPlayerSides() {
		return twoplayer;
	}

	public LaneProperty getLaneProperty() {
		return laneProperty;
	}

	private void saveConfig() {
		for (CourseData.CourseDataConstraint c : resource.getConstraint()) {
			if (c == NO_SPEED) {
				return;
			}
		}
		if (twoplayer != null) {
			for (TwoPlayerSide side : twoplayer) {
				saveConfig(side.config.getPlayConfig(resource.getOriginalMode()).getPlayconfig(), lanerender[side.index]);
			}
			main.getTwoPlayerMode().save();
		} else {
			saveConfig(resource.getPlayerConfig().getPlayConfig(model.getMode()).getPlayconfig(), lanerender[0]);
		}
	}

	private static void saveConfig(PlayConfig pc, LaneRenderer lanerender) {
		if (pc.getFixhispeed() != PlayConfig.FIX_HISPEED_OFF) {
			pc.setDuration(lanerender.getDuration());
		} else {
			pc.setHispeed(lanerender.getHispeed());
		}
		if (lanerender.hasOwnLanecover()) {
			pc.setLanecover(lanerender.getLanecover());
		}
		if (lanerender.hasOwnLift()) {
			pc.setLift(lanerender.getLiftRegion());
			pc.setHidden(lanerender.getHiddenCover());
		}
	}

	/**
	 * Stores the result for the result screen, which is not shown when nobody hit a note.
	 */
	private void storeScoreData() {
		if (twoplayer == null) {
			resource.setScoreData(isPlayed(0) ? createScoreData(0) : null);
			return;
		}
		boolean played = false;
		for (TwoPlayerSide side : twoplayer) {
			side.played = isPlayed(side.index);
			side.score = createScoreData(side.index);
			played |= side.played;
		}
		resource.setScoreData(played ? twoplayer[0].score : null);
		resource.setTargetScoreData(twoplayer[1].score);
	}

	/** false when the player did not hit a single note, so that there is no result */
	private boolean isPlayed(int side) {
		final ScoreData score = judge.getScoreData(side);
		return resource.getCourseBMSModels() != null
				|| state == STATE_ABORTED
				|| (score.getEpg() + score.getLpg() + score.getEgr() + score.getLgr() + score.getEgd() + score.getLgd() + score.getEbd() + score.getLbd() != 0);
	}

	private ScoreData createScoreData(int side) {
		final PlayerConfig config = resource.getPlayerConfig();
		final ScoreData score = judge.getScoreData(side);
		// what the player played
		final BMSModel model = twoplayer != null ? twoplayer[side].model : this.model;
		final GrooveGauge gauge = this.gauge[side];
		final int assist = twoplayer != null ? twoplayer[side].assist : this.assist;

		ClearType clear = ClearType.Failed;
		if (state != STATE_FAILED && gauge.isQualified()) {
			if (assist > 0) {
				if(resource.getCourseBMSModels() == null) clear = assist == 1 ? ClearType.LightAssistEasy : ClearType.AssistEasy;
			} else {
				if (judge.getPastNotes(side) == judge.getCombo(side)) {
					if (score.getJudgeCount(2) == 0) {
						if (score.getJudgeCount(1) == 0) {
							clear = ClearType.Max;
						} else {
							clear = ClearType.Perfect;
						}
					} else {
						clear = ClearType.FullCombo;
					}
				} else if (resource.getCourseBMSModels() == null) {
					clear = gauge.getClearType();
				}
			}
		}
		score.setClear(clear.id);
		score.setGauge(gauge.isTypeChanged() ? -1 : gauge.getType());
		score.setGaugelog(gaugelog[side]);
		score.setOption(side == 1 ? playinfo.randomoption2 : playinfo.randomoption + (model.getMode().player == 2
				? (playinfo.randomoption2 * 10 + playinfo.doubleoption * 100) : 0));
		score.setSeed(side == 1 ? playinfo.randomoption2seed : (model.getMode().player == 2 ? playinfo.randomoption2seed * 65536 * 256 : 0) + playinfo.randomoptionseed);
		score.encodeGhost(judge.getGhost(side));
		// リプレイデータ保存。スコア保存されない場合はリプレイ保存しない
		final ReplayData replay = resource.getReplayData();
		replay.player = main.getPlayerConfig().getName();
		replay.sha256 = model.getSHA256();
		replay.mode = config.getLnmode();
		replay.date = Calendar.getInstance().getTimeInMillis() / 1000;
		replay.keylog = main.getInputProcessor().getKeyInputLog();
//		replay.pattern = playinfo.pattern;
		replay.laneShufflePattern = playinfo.laneShufflePattern;
		replay.rand = playinfo.rand;
		replay.gauge = config.getGauge();
		replay.sevenToNinePattern = config.getSevenToNinePattern();
		replay.randomoption = playinfo.randomoption;
		replay.randomoptionseed = playinfo.randomoptionseed;
		replay.randomoption2 = playinfo.randomoption2;
		replay.randomoption2seed = playinfo.randomoption2seed;
		replay.doubleoption = playinfo.doubleoption;
		replay.config = replayConfig;

		score.setPassnotes(judge.getPastNotes(side));
		score.setMinbp(score.getEbd() + score.getLbd() + score.getEpr() + score.getLpr() + score.getEms() + score.getLms() + resource.getSongdata().getNotes() - judge.getPastNotes(side));

		long avgduration = 0;
		long average = 0;
		long stddev = 0;
		ArrayList<Long> playTimes = new ArrayList<Long>();
		final int lanes = model.getMode().key;
		for (TimeLine tl : model.getAllTimeLines()) {
			for (int i = 0; i < lanes; i++) {
				Note n = tl.getNote(i);
				if (n != null && (n instanceof NormalNote || (n instanceof LongNote ln &&
						!(((model.getLntype() == BMSModel.LNTYPE_LONGNOTE && ln.getType() == LongNote.TYPE_UNDEFINED)
								|| ln.getType() == LongNote.TYPE_LONGNOTE)
								&& ((LongNote) n).isEnd())))) {
					int state = n.getState();
					long time = n.getMicroPlayTime();
					if (state >= 1 && state <= 4) {
						playTimes.add(time);
						avgduration += Math.abs(time);
						average += time;
					}
				}
			}
		}
		score.setTotalDuration(avgduration);
		score.setTotalAvg(average);
		if (!playTimes.isEmpty()) {
			score.setAvgjudge(avgduration / playTimes.size());
			score.setAvg(average / playTimes.size());
		}

		for (long time : playTimes) {
			long meanOffset = time - score.getAvg();
			stddev += meanOffset * meanOffset;
		}
		if (!playTimes.isEmpty()) {
			stddev = (long)Math.sqrt((double)(stddev / playTimes.size()));
		}
		score.setStddev(stddev);

		score.setDeviceType(main.getInputProcessor().getDeviceType());
		score.setSkin(getSkin().header.getName());
		return score;
	}

	public void stopPlay() {
		if (main.hasObsListener()) {
			main.getObsListener().triggerPlayEnded();
		}
		if (state == STATE_PRACTICE) {
			practice.saveProperty();
			timer.setTimerOn(TIMER_FADEOUT);
			state = STATE_PRACTICE_FINISHED;
			return;
		}
		if (state == STATE_PRELOAD || state == STATE_READY) {
			main.getAudioProcessor().setGlobalPitch(1f);
			timer.setTimerOn(TIMER_FADEOUT);
			if (resource.getPlayMode().mode == BMSPlayerMode.Mode.PLAY) {
				state = STATE_ABORTED;
			} else {
				state = STATE_PRACTICE_FINISHED;
			}
			return;
		}
		if (timer.isTimerOn(TIMER_FAILED) || timer.isTimerOn(TIMER_FADEOUT)) {
			return;
		}
		if (state != STATE_FINISHED && resource.getCourseBMSModels() == null &&
				!isAnyNoteHit()) {
			keyinput.stopJudge();
			keysound.stopBGPlay();
			if (resource.mediaLoadFinished()) {
				main.getAudioProcessor().stop((Note) null);
			}
			state = STATE_ABORTED;
			timer.setTimerOn(TIMER_FADEOUT);
			return;
		}
		if (state != STATE_FINISHED && 
				(isNoteEnd()
				|| resource.getPlayMode().mode == BMSPlayerMode.Mode.AUTOPLAY)) {
			state = STATE_FINISHED;
			timer.setTimerOn(TIMER_FADEOUT);
			logger.info("STATE_FINISHEDに移行");
		} else if(state == STATE_FINISHED && !timer.isTimerOn(TIMER_FADEOUT)) {
			timer.setTimerOn(TIMER_FADEOUT);
		} else if(state != STATE_FINISHED) {
			main.getAudioProcessor().setGlobalPitch(1f);
			state = STATE_FAILED;
			timer.setTimerOn(TIMER_FAILED);
			// before the sounds are stopped: these threads would start new ones until the next frame
			keyinput.stopJudge();
			keysound.stopBGPlay();
			if (resource.mediaLoadFinished()) {
				main.getAudioProcessor().stop((Note) null);
			}
			play(PLAY_STOP);
			logger.info("STATE_FAILEDに移行");
		}
	}

	private boolean isAnyNoteHit() {
		for (int side = 0; side < gauge.length; side++) {
			if (judge.getJudgeCount(side, 0) + judge.getJudgeCount(side, 1) + judge.getJudgeCount(side, 2) + judge.getJudgeCount(side, 3) != 0) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void dispose() {
		super.dispose();
		for (LaneRenderer renderer : lanerender) {
			renderer.dispose();
		}
		practice.dispose();
		logger.info("システム描画のリソース解放");
	}

	public PracticeConfiguration getPracticeConfiguration() {
		return practice;
	}

	public int getJudgeCount(int judge, boolean fast) {
		return this.judge.getJudgeCount(getViewSide(), judge, fast);
	}

	@Override
	public boolean isTwoPlayer() {
		return twoplayer != null;
	}

	public JudgeManager getJudgeManager() {
		return judge;
	}
	
	public ReplayData getOptionInformation() {
		return playinfo;
	}

	/**
	 * @param side the player who got the judge (in 2-player mode 0: 1P side, 1: 2P side; otherwise 0)
	 */
	public void update(int side, int judge, long time) {
		if (this.judge.getCombo(side) == 0) {
			// The frame's time, not the judge's: the BGA is drawn for the frame's time and does not show the miss layer
			// before its start, so with a later time, a miss while the layer is shown would hide it for a frame.
			bga.setMisslayerTme(timer.getNowTime(TIMER_PLAY));
		}
		gauge[side].update(judge);
		// System.out.println("Now count : " + notes + " - " + totalnotes);

		// not getScoreDataProperty(): this is the judge thread, and the viewed player is for the render thread
		final ScoreDataProperty score = getScoreDataProperty(0);

		//フルコン判定
		timer.switchTimer(side == 0 ? TIMER_FULLCOMBO_1P : TIMER_FULLCOMBO_2P,
				this.judge.getPastNotes(side) == resource.getSongdata().getNotes()
				&& this.judge.getPastNotes(side) == this.judge.getCombo(side));

		if (twoplayer != null) {
			updateTwoPlayerScore();
			if (side != 0) {
				return;
			}
		} else {
			score.update(this.judge.getScoreData(), this.judge.getPastNotes());
		}

		timer.switchTimer(TIMER_SCORE_A, score.qualifyRank(18));
		timer.switchTimer(TIMER_SCORE_AA, score.qualifyRank(21));
		timer.switchTimer(TIMER_SCORE_AAA, score.qualifyRank(24));
		timer.switchTimer(TIMER_SCORE_BEST, this.judge.getScoreData().getExscore() >= score.getBestScore());
		timer.switchTimer(TIMER_SCORE_TARGET, this.judge.getScoreData().getExscore() >= score.getRivalScore());

		((PlaySkin)getSkin()).pomyu.PMcharaJudge = judge + 1;
	}

	/** Updates the scores of two players, who are each other's target */
	private void updateTwoPlayerScore() {
		for (int side = 0; side < twoplayer.length; side++) {
			getScoreDataProperty(side).update(judge.getScoreData(side), judge.getPastNotes(side));
			getScoreDataProperty(side).updateNowRival(judge.getScoreData(1 - side));
		}
	}

	/** The gauge of the player that is viewed ({@link #getViewSide()}) */
	public GrooveGauge getGauge() {
		return getGauge(getViewSide());
	}

	/**
	 * @param side in 2-player mode 0: 1P side, 1: 2P side; otherwise always the only player
	 */
	public GrooveGauge getGauge(int side) {
		return gauge[side >= 0 && side < gauge.length ? side : 0];
	}

	public boolean isNoteEnd() {
		for (int side = 0; side < gauge.length; side++) {
			if (judge.getPastNotes(side) != resource.getSongdata().getNotes()) {
				return false;
			}
		}
		return true;
	}

	public int getPastNotes() {
		return judge.getPastNotes(getViewSide());
	}

	public int getPlaytime() {
		return playtime;
	}

	public Mode getMode() {
		return model.getMode();
	}

	public long getNowQuarterNoteMicroTime() {
		return rhythm != null ? rhythm.getNowQuarterNoteMicroTime() : 0;
	}
}
