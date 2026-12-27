package bms.player.beatoraja.play;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import bms.player.beatoraja.*;
import bms.player.beatoraja.play.SkinNote.SkinLane;

import bms.model.*;
import bms.player.beatoraja.skin.Skin.SkinObjectRenderer;
import bms.player.beatoraja.skin.SkinObject.SkinOffset;
import bms.player.beatoraja.skin.SkinImage;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.g2d.*;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator.FreeTypeFontParameter;
import com.badlogic.gdx.math.Rectangle;
import com.badlogic.gdx.utils.GdxRuntimeException;

import static bms.player.beatoraja.CourseData.CourseDataConstraint.*;
import static bms.player.beatoraja.skin.SkinProperty.*;

/**
 * レーン描画用クラス
 * 
 * @author exch
 */
public class LaneRenderer {
	private static final Logger logger = LoggerFactory.getLogger(LaneRenderer.class);
	
	private float basehispeed;

	private float hispeedmargin = 0.25f;

	private BMSModel model;
	private TimeLine[] timelines;

	private int pos;

	private final BMSPlayer main;

	private BitmapFont font;
	private final PlaySkin skin;

	private final PlayerConfig config;
	private PlayConfig playconfig;

	/**
	 * the player whose lanes are drawn. In 2-player mode 0: 1P side, 1: 2P side; otherwise 0, for all lanes
	 */
	private final int side;
	/** the number of players, and so of parts the lanes are divided into */
	private final int sides;
	/**
	 * In 2-player mode, the renderer of the 1P side when the skin has no separate lane cover (or lift and hidden
	 * cover) for the 2P side: both players then use the 1P side's, so that what is on the screen is true for both.
	 */
	private LaneRenderer coverowner = this;
	private LaneRenderer liftowner = this;

	private int currentduration;

	private double basebpm;
	private double nowbpm;
	private double mainbpm;
	private double minbpm;
	private double maxbpm;
	
	//PMSのリズムに合わせたノートの拡大用
	//4分から最大拡大までの時間
	private static final float noteExpansionTime = 9;
	//最大拡大から通常サイズに戻るまでの時間
	private static final float noteContractionTime = 150;

	public LaneRenderer(BMSPlayer main, BMSModel model) {
		this(main, model, 0, 1, main.resource.getPlayerConfig(),
				main.resource.getPlayerConfig().getPlayConfig(model.getMode()).getPlayconfig());
	}

	/**
	 * @param side the player whose lanes are drawn (0: 1P side, 1: 2P side)
	 * @param sides the number of players
	 * @param config the player's settings
	 * @param playconfig the player's hi-speed and lane cover. It is not changed.
	 */
	LaneRenderer(BMSPlayer main, BMSModel model, int side, int sides, PlayerConfig config, PlayConfig playconfig) {

		this.main = main;
		this.side = side;
		this.sides = sides;
		Pixmap hp = new Pixmap(1, 1, Pixmap.Format.RGBA8888);
		hp.drawPixel(0, 0, Color.toIntBits(255, 255, 255, 255));
		hp.dispose();

		try {
			FreeTypeFontGenerator generator = new FreeTypeFontGenerator(
					Gdx.files.internal(main.main.getConfig().getSystemfontpath()));
			FreeTypeFontParameter parameter = new FreeTypeFontParameter();
			parameter.size = 18;
			font = generator.generateFont(parameter);
			generator.dispose();
		} catch (GdxRuntimeException e) {
			logger.error("Practice Font読み込み失敗");
		}

		this.skin = (PlaySkin) main.getSkin();
		this.config = config;
		this.playconfig = playconfig.clone();

		init(model);

		for (CourseData.CourseDataConstraint i : main.resource.getConstraint()) {
			if (i == NO_SPEED) {
				playconfig.setHispeed(1.0f);
				playconfig.setLanecover(0);
				playconfig.setLift(0);
				playconfig.setHidden(0);
				playconfig.setEnableConstant(false);
			}
		}
	}

	public void init(BMSModel model) {
		pos = 0;
		this.model = model;
		List<TimeLine> tls = new ArrayList<TimeLine>();
		double cbpm = model.getBpm();
		double cscr = 1.0;
		for (TimeLine tl : model.getAllTimeLines()) {
			if (cbpm != tl.getBPM() || tl.getStop() > 0 || cscr != tl.getScroll() || tl.getSectionLine()) {
				tls.add(tl);
			} else if (tl.existNote() || tl.existHiddenNote()) {
				tls.add(tl);
			}
			cbpm = tl.getBPM();
			cscr = tl.getScroll();
		}
		this.timelines = tls.toArray(new TimeLine[tls.size()]);
		// logger.info("省略したTimeLine数:" +
		// (model.getAllTimeLines().length - timelines.length) + " / " +
		// model.getAllTimeLines().length);

		minbpm = model.getMinBPM();
		maxbpm = model.getMaxBPM();
		Map<Double, Integer> m = new HashMap<Double, Integer>();
		for (TimeLine tl : model.getAllTimeLines()) {
			Integer count = m.get(tl.getBPM());
			if (count == null) {
				count = 0;
			}
			m.put(tl.getBPM(), count + tl.getTotalNotes());
		}
		int maxcount = 0;
		for (double bpm : m.keySet()) {
			if (m.get(bpm) > maxcount) {
				maxcount = m.get(bpm);
				mainbpm = bpm;
			}
		}
		basebpm = switch (playconfig.getFixhispeed()) {
			case PlayConfig.FIX_HISPEED_OFF -> basebpm;
			case PlayConfig.FIX_HISPEED_STARTBPM -> model.getBpm();
			case PlayConfig.FIX_HISPEED_MINBPM -> minbpm;
			case PlayConfig.FIX_HISPEED_MAXBPM -> maxbpm;
			case PlayConfig.FIX_HISPEED_MAINBPM -> mainbpm;
			default -> basebpm;
		};

		this.setLanecover(getLanecover());
		if (playconfig.getFixhispeed() != PlayConfig.FIX_HISPEED_OFF) {
			basehispeed = playconfig.getHispeed();
		}
		this.hispeedmargin = playconfig.getHispeedMargin();
	}

	/**
	 * Uses the lane cover, and the lift and hidden cover, of another player when the skin has none for this player.
	 */
	void shareCovers(LaneRenderer owner, boolean cover, boolean lift) {
		coverowner = cover ? owner : this;
		liftowner = lift ? owner : this;
		resetHispeed(basebpm);
	}

	/** false when the lane cover is the other player's */
	boolean hasOwnLanecover() {
		return coverowner == this;
	}

	/** false when the lift and hidden cover are the other player's */
	boolean hasOwnLift() {
		return liftowner == this;
	}

	public float getHispeed() {
		return playconfig.getHispeed();
	}

	public int getDuration() {
		return playconfig.getDuration();
	}

	public void setDuration(int gvalue) {
		playconfig.setDuration(gvalue < 1 ? 1 : gvalue);
		setLanecover(getLanecover());
	}

	public int getCurrentDuration() {
		return currentduration;
	}

	public float getHispeedmargin() {
		return hispeedmargin;
	}

	public void setHispeedmargin(float hispeedmargin) {
		this.hispeedmargin = hispeedmargin;
	}

	public boolean isEnableLift() {
		return liftowner.playconfig.isEnablelift();
	}

	public float getLiftRegion() {
		return liftowner.playconfig.getLift();
	}

	public void setLiftRegion(float liftRegion) {
		liftowner.playconfig.setLift(liftRegion < 0 ? 0 : (liftRegion > 1 ? 1 : liftRegion));
	}

	public float getLanecover() {
		return coverowner.playconfig.getLanecover();
	}

	public void resetHispeed(double targetbpm) {
		if (playconfig.getFixhispeed() != PlayConfig.FIX_HISPEED_OFF) {
			playconfig.setHispeed((float) ((2400f / (targetbpm / 100) / playconfig.getDuration()) * (1 - (isEnableLanecover() ? getLanecover() : 0))));
		}
	}
	
	public void setLanecover(float lanecover) {
		coverowner.playconfig.setLanecover(lanecover < 0 ? 0 : (lanecover > 1 ? 1 : lanecover));
		for (LaneRenderer renderer : main.getLanerenders()) {
			if (renderer != this && renderer.coverowner == coverowner) {
				renderer.resetHispeed(renderer.basebpm);
			}
		}
		resetHispeed(basebpm);
	}

	public void setEnableLanecover(boolean b) {
		coverowner.playconfig.setEnablelanecover(b);
	}

	public boolean isEnableLanecover() {
		return coverowner.playconfig.isEnablelanecover();
	}

	public float getHiddenCover() {
		return liftowner.playconfig.getHidden();
	}

	public void setHiddenCover(float hiddenCover) {
		liftowner.playconfig.setHidden(hiddenCover < 0 ? 0 : (hiddenCover > 1 ? 1 : hiddenCover));
	}

	public void setEnableHidden(boolean b) {
		liftowner.playconfig.setEnablehidden(b);
	}

	public boolean isEnableHidden() {
		return liftowner.playconfig.isEnablehidden();
	}

	public void changeHispeed(boolean b) {
		float f = 0;
		if (playconfig.getFixhispeed() != PlayConfig.FIX_HISPEED_OFF) {
			f = basehispeed * hispeedmargin * (b ? 1 : -1);
		} else {
			f = hispeedmargin * (b ? 1 : -1);
		}
		if (playconfig.getHispeed() + f > 0 && playconfig.getHispeed() + f < 20) {
			playconfig.setHispeed(playconfig.getHispeed() + f);
		}
	}
	
	public PlayConfig getPlayConfig() {
		return playconfig;
	}

	/**
	 * How far a line across the lanes is drawn above its place at the judge line, in whole pixels, so that it moves to
	 * the next pixel in the same frame as a note at the same position. A note at y fills the pixel rows from the first
	 * one whose center is above y. Whole pixels, since a line whose height is not a whole number of pixels (a skin made
	 * for another resolution) would otherwise change its thickness while it moves, or disappear now and then.
	 *
	 * @param y position of the line
	 * @param hl position of the judge line
	 */
	static int lineOffset(double y, double hl) {
		return firstRow(y) - firstRow(hl);
	}

	/** the lowest pixel row an image drawn at y fills; 0.49, since SkinObjectRenderer draws images 0.01 higher */
	private static int firstRow(double y) {
		return (int) Math.ceil(y - 0.49);
	}

	/**
	 * The time in the chart the notes are placed at: the frame's clock in microseconds, from the start timer
	 * ({@link #startTimer}), plus the judge timing; only the judge timing while no start timer is on.
	 * In whole milliseconds, notes would move unevenly: frames 8.33 ms apart (120 Hz) would move them 8, 8 and 9 ms.
	 *
	 * @param nowmicrotime the frame's clock in microseconds (TimerManager.getNowMicroTime())
	 * @param judgetiming the judge timing in milliseconds
	 */
	static long noteMicroTime(TimerManager timer, long nowmicrotime, int judgetiming) {
		final int start = startTimer(timer);
		return (start != -1 ? nowmicrotime - timer.getMicroTimer(start) : 0) + judgetiming * 1000L;
	}

	/** the timer the chart runs from: TIMER_PLAY, or the chart preview's (141) before play; -1 when both are off */
	private static int startTimer(TimerManager timer) {
		return timer.isTimerOn(TIMER_PLAY) ? TIMER_PLAY : (timer.isTimerOn(141) ? 141 : -1);
	}

	/** the part of this player, of skin objects that are there once for each lane group */
	private <T> T[] own(T[] groups) {
		if (sides == 1 || groups == null) {
			return groups;
		}
		return groups.length > side ? Arrays.copyOfRange(groups, side, side + 1) : Arrays.copyOf(groups, 0);
	}

	/**
	 * @param nowmicrotime the frame's clock in microseconds (TimerManager.getNowMicroTime())
	 */
	public void drawLaneMicro(SkinObjectRenderer sprite, long nowmicrotime, SkinLane[] lanes, SkinOffset[] offsets) {
		float offsetX = 0;
		float offsetY = 0;
		float offsetW = 0;
		float offsetH= 0;
		for(SkinOffset offset : offsets) {
			offsetX += offset.x;
			offsetY += offset.y;
			offsetW += offset.w;
			offsetH += offset.h;
		}
		
		// time: in milliseconds, for the line images as before. microtime: places the notes and lines.
		final long time;
		final long microtime;
		if (main.getState() == BMSPlayer.STATE_PRACTICE) {
			time = main.getPracticeConfiguration().getPracticeProperty().starttime;
			microtime = time * 1000;
			pos = 0;
		} else {
			final int start = startTimer(main.timer);
			time = (start != -1 ? nowmicrotime / 1000 - main.timer.getTimer(start) : 0) + config.getJudgetiming();
			microtime = noteMicroTime(main.timer, nowmicrotime, config.getJudgetiming());
		}
		final boolean showTimeline = (main.getState() == BMSPlayer.STATE_PRACTICE);

		final float hispeed = main.getState() != BMSPlayer.STATE_PRACTICE ? playconfig.getHispeed() : 1.0f;
		// the lanes and lane groups of this player
		final int firstLane = lanes.length / sides * side;
		final int laneLimit = lanes.length / sides * (side + 1);
		final Rectangle[] playerr = own(skin.getLaneGroupRegion());
		double bpm = model.getBpm();
		double nbpm = bpm;
		double nscroll = 1.0;
		for (int i = (pos > 5 ? pos - 5 : 0); i < timelines.length && timelines[i].getMicroTime() <= microtime; i++) {
			nbpm = timelines[i].getBPM();
			nscroll = timelines[i].getScroll();
		}
		nowbpm = nbpm;
		final double region = nscroll > 0 ? (240000 / nbpm / hispeed) / nscroll : 0;
		// double sect = (bpm / 60) * 4 * 1000;
		// TODO hu,hlをレーン毎に変更
		final Rectangle laneRegion = lanes[firstLane].region;
		final double hu = laneRegion.y + laneRegion.height;
		final double hl = isEnableLift() ? laneRegion.y + laneRegion.height * getLiftRegion() : laneRegion.y;
		final double rxhs = (hu - hl) * hispeed;
		double y = hl;

		final float lanecover = isEnableLanecover() ? getLanecover() : 0;
		currentduration = (int) Math.round(region * (1 - lanecover));
		
		main.main.getOffset(side == 0 ? OFFSET_LIFT : OFFSET_LIFT_2P).y = (float) (hl - laneRegion.y);
		main.main.getOffset(side == 0 ? OFFSET_LANECOVER : OFFSET_LANECOVER_2P).y = (float) ((hl - hu) * lanecover);
		// TODO HIDDENとLIFT混在の必要性とHIDDENの必要性
		final SkinOffset hidden = main.main.getOffset(side == 0 ? OFFSET_HIDDEN_COVER : OFFSET_HIDDEN_COVER_2P);
		if (isEnableHidden()) {
			hidden.a = 0;
			if (isEnableLift()) {
				hidden.y =  (1 - getLiftRegion()) * getHiddenCover()
						* skin.getLaneRegion()[firstLane].height;
			} else {
				hidden.y = getHiddenCover() * skin.getLaneRegion()[firstLane].height;
			}
		} else {
			hidden.a = -255;
		}

		// 判定エリア表示
		if (config.isShowjudgearea()) {
			final Color[] color = { Color.valueOf("0000ff20"), Color.valueOf("00ff0020"), Color.valueOf("ffff0020"),
					Color.valueOf("ff800020"), Color.valueOf("ff000020") };
			for (int lane = firstLane; lane < laneLimit; lane++) {
				final long[][] judgetime = main.getJudgeManager().getJudgeTimeRegion(lane);
				for (int i = pos; i < timelines.length; i++) {
					final TimeLine tl = timelines[i];
					if (tl.getMicroTime() >= microtime) {
						double rate = (tl.getSection() - (i > 0 ? timelines[i - 1].getSection() : 0)) * (i > 0 ? timelines[i - 1].getScroll() : 1.0) * rxhs
								/ (tl.getMicroTime() - (i > 0
										? timelines[i - 1].getMicroTime() + timelines[i - 1].getMicroStop() : 0));
						for (int j = color.length - 1; j >= 0; j--) {
							sprite.setColor(color[j]);
							long nj = j > 0 ? judgetime[j - 1][1] : 0;
							sprite.draw(main.getImage(IMAGE_WHITE), lanes[lane].region.x, (float) (hl + nj * rate), lanes[lane].region.width,
									(float) ((judgetime[j][1] - nj) * rate));
						}
						break;
					}
				}
			}
		}

		// draw section line
		final double orgy = y;
		final boolean enableConstant = playconfig.isEnableConstant() && (main.getState() != BMSPlayer.STATE_PRACTICE);
		final int baseduration = playconfig.getDuration();
		final float alphaLimit =  playconfig.getConstantFadeinTime() * 1000;
		for (int i = pos; i < timelines.length && y <= hu; i++) {
			final TimeLine tl = timelines[i];
			if (tl.getMicroTime() >= microtime) {
				if (enableConstant) {
					final long targetTime = microtime + (baseduration * 1000);
					final long timeDifference = tl.getMicroTime() - targetTime;
					if(alphaLimit >= 0) {
						if (tl.getMicroTime() >= targetTime) {
						    if (timeDifference < alphaLimit) {
						    	// フェードイン処理
						        sprite.setColor(1f, 1f, 1f, (alphaLimit - timeDifference) / alphaLimit);
						    } else {
						    	// ノーツ非表示
						        continue;
						    }
						} else {
						    sprite.setColor(Color.WHITE);
						}
					} else {
						if (tl.getMicroTime() >= targetTime) {
					    	// ノーツ非表示
							continue;
						} else {
						    if (timeDifference > alphaLimit) {
						    	// フェードイン処理
						        sprite.setColor(1f, 1f, 1f, 1f - (alphaLimit - timeDifference) / alphaLimit);
						    } else {
							    sprite.setColor(Color.WHITE);
						    }
						}						
					}
				}

				if (i > 0) {
					final TimeLine prevtl = timelines[i - 1];
					if (prevtl.getMicroTime() + prevtl.getMicroStop() > microtime) {
						y += (tl.getSection() - prevtl.getSection()) * prevtl.getScroll() * rxhs;
					} else {
						y += (tl.getSection() - prevtl.getSection()) * prevtl.getScroll() * (tl.getMicroTime() - microtime)
								/ (tl.getMicroTime() - prevtl.getMicroTime() - prevtl.getMicroStop()) * rxhs;
					}
				} else {
					y += tl.getSection() * (tl.getMicroTime() - microtime) / tl.getMicroTime() * rxhs;
				}
				if (showTimeline && (i > 0 && (tl.getTime() / 1000) > (timelines[i - 1].getTime() / 1000))) {
					for (SkinImage line : own(skin.getTimeLine())) {
						line.draw(sprite, time, main, 0, lineOffset(y, hl));
					}
					for (Rectangle r : playerr) {
						// TODO 数値もスキンベースへ移行
						if(font != null) {
							sprite.draw(font, String.format("%2d:%02d.%1d", tl.getTime() / 60000,
									(tl.getTime() / 1000) % 60, (tl.getTime() / 100) % 10), r.x + 4, (float) (y + 20), Color.valueOf("40c0c0"));							
						}
					}
				}

				if (config.isBpmguide() || showTimeline) {
					if (tl.getBPM() != nbpm) {
						for (SkinImage line : own(skin.getBPMLine())) {
							line.draw(sprite, time, main, 0, lineOffset(y, hl));
						}
						for (Rectangle r : playerr) {
							// TODO 数値もスキンベースへ移行
							if(font != null) {
								sprite.draw(font, "BPM" + ((int) tl.getBPM()), r.x + r.width / 2, (float) (y + 20), Color.valueOf("00c000"));
							}
							
						}

					}
					if (tl.getStop() > 0) {
						for (SkinImage line : own(skin.getStopLine())) {
							line.draw(sprite, time, main, 0, lineOffset(y, hl));
						}
						for (Rectangle r : playerr) {
							// TODO 数値もスキンベースへ移行
							if(font != null) {
								sprite.draw(font, "STOP " + ((int) tl.getStop()) + "ms", r.x + r.width / 2, (float) (y + 20), Color.valueOf("c0c000"));								
							}
						}
					}

				}
				// 小節線描画
				if (tl.getSectionLine()) {
					for (SkinImage line : own(skin.getLine())) {
						line.draw(sprite, time, main, 0, lineOffset(y, hl));
					}
				}
				nbpm = tl.getBPM();
			} else if (pos == i - 1) {
				boolean b = true;
				for (int lane = firstLane; lane < laneLimit; lane++) {
					final Note note = tl.getNote(lane);
					if (note != null && ((note instanceof LongNote ln && (ln.isEnd() ? ln : ln.getPair()).getMicroTime() >= microtime)
							|| (config.isShowpastnote() && note instanceof NormalNote && note.getState() == 0))) {
						b = false;
						break;
					}
				}
				if (b) {
					pos = i;
				}
			}
		}

		sprite.setColor(Color.WHITE);
		sprite.setBlend(0);
		sprite.setType(SkinObjectRenderer.TYPE_NORMAL);
		y = orgy;
		// milliseconds with fractions: in whole milliseconds, the size would change unevenly
		final float quarterNoteElapsed = (main.timer.getNowMicroTime() - main.getNowQuarterNoteMicroTime()) / 1000f;
		
		for (int i = pos; i < timelines.length && y <= hu; i++) {
			final TimeLine tl = timelines[i];
			if (enableConstant) {
				final long targetTime = microtime + (baseduration * 1000);
				final long timeDifference = tl.getMicroTime() - targetTime;
				if(alphaLimit >= 0) {
					if (tl.getMicroTime() >= targetTime) {
					    if (timeDifference < alphaLimit) {
					    	// フェードイン処理
					        sprite.setColor(1f, 1f, 1f, (alphaLimit - timeDifference) / alphaLimit);
					    } else {
					    	// ノーツ非表示
					        continue;
					    }
					} else {
					    sprite.setColor(Color.WHITE);
					}
				} else {
					if (tl.getMicroTime() >= targetTime) {
				    	// ノーツ非表示
						continue;
					} else {
					    if (timeDifference > alphaLimit) {
					    	// フェードイン処理
					        sprite.setColor(1f, 1f, 1f, 1f - (alphaLimit - timeDifference) / alphaLimit);
					    } else {
						    sprite.setColor(Color.WHITE);
					    }
					}						
				}
			}

			if (tl.getMicroTime() >= microtime) {
				if (i > 0) {
					final TimeLine prevtl = timelines[i - 1];
					if (prevtl.getMicroTime() + prevtl.getMicroStop() > microtime) {
						y += (tl.getSection() - prevtl.getSection()) * prevtl.getScroll() * rxhs;
					} else {
						y += (tl.getSection() - prevtl.getSection()) * prevtl.getScroll() * (tl.getMicroTime() - microtime)
								/ (tl.getMicroTime() - prevtl.getMicroTime() - prevtl.getMicroStop()) * rxhs;
					}
				} else {
					y += tl.getSection() * (tl.getMicroTime() - microtime) / tl.getMicroTime() * rxhs;
				}
			}
			// ノート描画
			for (int lane = firstLane; lane < laneLimit; lane++) {
				final float scale = lanes[lane].scale;
				final Note note = tl.getNote(lane);
				if (note != null) {
					//4分のタイミングでノートを拡大する
					float dstx = lanes[lane].region.x + offsetX;
					float dsty = (float) y + offsetY - offsetH / 2;
					float dstw = lanes[lane].region.width + offsetW;
					float dsth = scale + offsetH;
					if(skin.getNoteExpansionRate()[0] != 100 || skin.getNoteExpansionRate()[1] != 100) {
						if(quarterNoteElapsed <= noteExpansionTime + noteContractionTime) {
							dstw *= noteExpansion(quarterNoteElapsed, skin.getNoteExpansionRate()[0]);
							dsth *= noteExpansion(quarterNoteElapsed, skin.getNoteExpansionRate()[1]);
							dstx -= (dstw - lanes[lane].region.width) / 2;
							dsty -= (dsth - scale) / 2;
						}
					}
					if (note instanceof NormalNote) {
						// draw normal note
						if (lanes[lane].dstnote2 != Integer.MIN_VALUE) {
							if (tl.getMicroTime() >= microtime && (note.getState() == 0 || note.getState() >= 4)) {
								final TextureRegion s = config.isMarkprocessednote() && note.getState() != 0
								? lanes[lane].processedImage : lanes[lane].noteImage;
								sprite.draw(s, dstx, dsty, dstw, dsth);
							}
						} else if (tl.getMicroTime() >= microtime || (config.isShowpastnote() && note.getState() == 0)) {
							final TextureRegion s = config.isMarkprocessednote() && note.getState() != 0
									? lanes[lane].processedImage : lanes[lane].noteImage;
							sprite.draw(s, dstx, dsty, dstw, dsth);
						}
					} else if (note instanceof LongNote ln) {
						if (!ln.isEnd() && ln.getPair().getMicroTime() >= microtime) {
							// if (((LongNote) note).getEnd() == null) {
							// logger.warn(
							// "LN終端がなく、モデルが正常に表示されません。LN開始時間:"
							// + ((LongNote) note)
							// .getStart()
							// .getTime());
							// } else {
							double dy = 0;
							TimeLine prevtl = tl;
							for (int j = i + 1; j < timelines.length
									&& prevtl.getSection() != ln.getPair().getSection(); j++) {
								final TimeLine nowtl = timelines[j];
								if (nowtl.getMicroTime() >= microtime) {
									if (prevtl.getMicroTime() + prevtl.getMicroStop() > microtime) {
										dy += (nowtl.getSection() - prevtl.getSection()) * prevtl.getScroll() * rxhs;
									} else {
										dy += (nowtl.getSection() - prevtl.getSection()) * prevtl.getScroll()
												* (nowtl.getMicroTime() - microtime)
												/ (nowtl.getMicroTime() - prevtl.getMicroTime() - prevtl.getMicroStop())
												* rxhs;
									}
								}
								prevtl = nowtl;
							}
							if (dy > 0) {
								final float dscale = dsth > scale ? (dsth - scale) / 2 : 0;
								this.drawLongNote(sprite, lanes[lane].longImage, dstx, (float) (dsty + dy), dstw,
										(float) (dsty < (lanes[lane].region.y - dscale) ? dsty - (lanes[lane].region.y -dscale) : dy), dsth, lane,
										ln);
							}
							// System.out.println(dy);
						}
					} else if (note instanceof MineNote) {
						// draw mine note
						if (tl.getMicroTime() >= microtime) {
							sprite.draw(lanes[lane].mineImage, dstx, dsty, dstw, dsth);
						}
					}
				}
				// hidden note
				if (config.isShowhiddennote() && tl.getMicroTime() >= microtime) {
					final Note hnote = tl.getHiddenNote(lane);
					if (hnote != null) {
						sprite.draw(lanes[lane].hiddenImage, lanes[lane].region.x, (float) y, lanes[lane].region.width, scale);
					}
				}
			}
		}
		// System.out.println("time :" + ltime + " y :" + yy + " real time : "
		// + (ltime * (hu - hl) / yy));
		
		//PMS見逃しPOOR描画
		// TODO dstnote2をレーン毎に変更
		if (lanes[firstLane].dstnote2 != Integer.MIN_VALUE) {
			//遅BADからノースピの速度で落下
			final long badTime = Math.abs( main.getJudgeManager().getJudgeTable(side, false)[2][0] );
			double stopTime;
			double orgy2 = lanes[firstLane].dstnote2;
			if(orgy2 < -laneRegion.height) orgy2 = -laneRegion.height;
			if(orgy2 > orgy) orgy2 = orgy;
			final double rxhs2 = (hu - hl);
			int nowPos = timelines.length - 1;
			for (int i = pos; i < timelines.length; i++) {
				final TimeLine tl = timelines[i];
				if (tl.getMicroTime() >= microtime) {
					nowPos = i;
					break;
				}
			}
			for (int i = nowPos; i >= 0 && y >= orgy2; i--) {
				final TimeLine tl = timelines[i];
				y = orgy;
				if (i + 1 < timelines.length) {
					int j;
					for (j = i; j + 1 < timelines.length && timelines[j + 1].getMicroTime() < microtime; j++) {
						if(timelines[j + 1].getMicroTime() > tl.getMicroTime() + tl.getMicroStop() + badTime) {
							stopTime = Math.max(tl.getMicroTime() + tl.getMicroStop() + badTime - timelines[j].getMicroTime() - timelines[j].getMicroStop(), 0);
							y -= (timelines[j + 1].getMicroTime() - timelines[j].getMicroTime() - timelines[j].getMicroStop() - stopTime) * rxhs2 * timelines[j].getBPM() / 240000000;
							//4分の画面上での長さ rxhs2 / 4 [pixel] 4分の時間 60 / BPM [second] 落下速度 rxhs2 * BPM / 240 [pixel/second]
						}
					}
					if(timelines[j].getMicroTime() + timelines[j].getMicroStop() < microtime) {
						if(microtime > tl.getMicroTime() + tl.getMicroStop() + badTime) {
							stopTime = Math.max(tl.getMicroTime() + tl.getMicroStop() + badTime - timelines[j].getMicroTime() - timelines[j].getMicroStop(), 0);
							y -= (microtime - timelines[j].getMicroTime() - timelines[j].getMicroStop() - stopTime) * rxhs2 * timelines[j].getBPM() / 240000000;
						}
					}
				} else {
					if(tl.getMicroTime() + tl.getMicroStop() < microtime) {
						if(microtime > tl.getMicroTime() + tl.getMicroStop() + badTime) {
							stopTime = Math.max(tl.getMicroTime() + tl.getMicroStop() + badTime - tl.getMicroTime() - tl.getMicroStop(), 0);
							y -= (microtime - tl.getMicroTime() - tl.getMicroStop() - stopTime) * rxhs2 * tl.getBPM() / 240000000;
						}
					}
				}
				// ノート描画
				for (int lane = firstLane; lane < laneLimit; lane++) {
					final float scale = lanes[lane].scale;
					final Note note = tl.getNote(lane);
					if (note != null) {
						if (note instanceof NormalNote) {
							// draw normal note
							//4分のタイミングでノートを拡大する
							float dstx = lanes[lane].region.x;
							float dsty = (float) y;
							float dstw = lanes[lane].region.width;
							float dsth = scale;
							if(skin.getNoteExpansionRate()[0] != 100 || skin.getNoteExpansionRate()[1] != 100) {
								if(quarterNoteElapsed <= noteExpansionTime + noteContractionTime) {
									dstw *= noteExpansion(quarterNoteElapsed, skin.getNoteExpansionRate()[0]);
									dsth *= noteExpansion(quarterNoteElapsed, skin.getNoteExpansionRate()[1]);
									dstx -= (dstw - lanes[lane].region.width) / 2;
									dsty -= (dsth - scale) / 2;
								}
							}
							if ( ((note.getState() == 0 || note.getState() >= 4) && tl.getMicroTime() <= microtime) && y >= orgy2) {
								final TextureRegion s = lanes[lane].noteImage;
								if(y > orgy) sprite.draw(s, dstx, (float) (orgy - (dsth - scale) / 2), dstw, dsth);
								else sprite.draw(s, dstx, dsty, dstw, dsth);
							}
						}
					}
				}
			}
		}
	}

	/**
	 * The size of a note relative to its normal size, elapsed ms after a quarter note: it grows to rate for
	 * noteExpansionTime ms and shrinks back for noteContractionTime ms.
	 *
	 * @param rate the full size in percent
	 */
	static float noteExpansion(float elapsed, int rate) {
		if(elapsed < noteExpansionTime) {
			return 1 + (rate/100.0f - 1) * elapsed / noteExpansionTime;
		}
		if(elapsed <= noteExpansionTime + noteContractionTime) {
			return 1 + (rate/100.0f - 1) * (noteContractionTime - (elapsed - noteExpansionTime)) / noteContractionTime;
		}
		return 1;
	}

	public double getNowBPM() {
		return nowbpm;
	}

	public double getMinBPM() {
		return minbpm;
	}

	public double getMaxBPM() {
		return maxbpm;
	}

	public double getMainBPM() {
		return mainbpm;
	}

	final private void drawLongNote(SkinObjectRenderer sprite, TextureRegion[] longImage, float x, float y, float width, float height, float scale,
			int lane, LongNote ln) {
		if ((model.getLntype() == BMSModel.LNTYPE_HELLCHARGENOTE && ln.getType() == LongNote.TYPE_UNDEFINED)
				|| ln.getType() == LongNote.TYPE_HELLCHARGENOTE) {
			// HCN
			final JudgeManager judge = main.getJudgeManager();
			sprite.draw(
					longImage[judge.getProcessingLongNote(lane) == ln.getPair() ? 6
							: (judge.getPassingLongNote(lane) == ln && ln.getState() != 0
									? (judge.getHellChargeJudge(lane) ? 8 : 9) : 7)],
					x, y - height + scale, width, height - scale);
			sprite.draw(longImage[4], x, y, width, scale);
			sprite.draw(longImage[5], x, y - height, width, scale);
		} else if ((model.getLntype() == BMSModel.LNTYPE_CHARGENOTE && ln.getType() == LongNote.TYPE_UNDEFINED)
				|| ln.getType() == LongNote.TYPE_CHARGENOTE) {
			// CN
			sprite.draw(longImage[main.getJudgeManager().getProcessingLongNote(lane) == ln.getPair() ? 2 : 3], x,
					y - height + scale, width, height - scale);
			sprite.draw(longImage[0], x, y, width, scale);
			sprite.draw(longImage[1], x, y - height, width, scale);
		} else if ((model.getLntype() == BMSModel.LNTYPE_LONGNOTE && ln.getType() == LongNote.TYPE_UNDEFINED)
				|| ln.getType() == LongNote.TYPE_LONGNOTE) {
			// LN
			sprite.draw(longImage[main.getJudgeManager().getProcessingLongNote(lane) == ln.getPair() ? 2 : 3], x,
					y - height + scale, width, height - scale);
            if (config.isForcedCNEndings()) { sprite.draw(longImage[0], x, y, width, scale); }
			sprite.draw(longImage[1], x, y - height, width, scale);
		}
	}

	public void dispose() {
		if (font != null) {
			font.dispose();
			font = null;
		}
	}
}
