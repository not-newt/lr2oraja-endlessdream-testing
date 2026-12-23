package bms.player.beatoraja;

import bms.model.BMSModel;
import bms.player.beatoraja.SkinConfig.Offset;
import bms.player.beatoraja.modmenu.SkinWidgetManager;
import bms.player.beatoraja.play.TwoPlayerSide;
import bms.player.beatoraja.skin.*;
import bms.player.beatoraja.skin.SkinObject.SkinOffset;
import bms.player.beatoraja.skin.property.EventFactory.EventType;
import bms.player.beatoraja.song.SongData;

import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.utils.IntMap;

import static bms.player.beatoraja.skin.SkinProperty.*;

import java.util.Optional;

/**
 * プレイヤー内の各状態の抽象クラス
 *
 * @author exch
 */
public abstract class MainState {

	public final MainController main;

	/**
	 * スキン
	 */
	private Skin skin;

	private Stage stage;
	
	public final TimerManager timer;
	
	public final PlayerResource resource;

	private final ScoreDataProperty score = new ScoreDataProperty();
	/** see {@link #getViewSide()} */
	private int viewside = 0;
	/** the score of the 2P side in 2-player mode */
	private final ScoreDataProperty score2P = new ScoreDataProperty();

	public MainState(MainController main) {
		this.main = main;
		timer = main.getTimer();
		resource = main.getPlayerResource();
	}

	public abstract void create();

	public void prepare() {

	}

	public void shutdown() {

	}

	public abstract void render();

	public void input() {

	}

	public void pause() {

	}

	public void resume() {

	}

	public void resize(int width, int height) {

	}

	public void dispose() {
		Optional.ofNullable(skin).ifPresent(skin -> skin.dispose());
		skin = null;
		Optional.ofNullable(stage).ifPresent(skin -> skin.dispose());
		stage = null;
	}

	public void executeEvent(int id) {
		executeEvent(id, 0, 0);
	}

	public void executeEvent(int id, int arg) {
		executeEvent(id, arg, 0);
	}

	public void executeEvent(int id, int arg1, int arg2) {
		if (SkinPropertyMapper.isCustomEventId(id)) {
			skin.executeCustomEvent(this, id, arg1, arg2);
		}
	}

	public void executeEvent(EventType e) {
		executeEvent(e, 0, 0);
	}

	public void executeEvent(EventType e, int arg) {
		executeEvent(e, arg, 0);
	}

	public void executeEvent(EventType e, int arg1, int arg2) {
		e.event.exec(this, arg1, arg2);
	}
	
	/**
	 * The player whose values are read: 0: 1P side or the only player, 1: 2P side in 2-player mode. A skin object of
	 * the 2P side ({@link SkinObject#getPlayer()}) sets it while it is prepared and drawn, so that every number, gauge,
	 * graph and condition works for either player. On the select screen it is the player whose options are shown. Only for
	 * the render thread.
	 */
	public final int getViewSide() {
		return viewside != 0 && isTwoPlayer() ? viewside : 0;
	}

	public final void setViewSide(int side) {
		viewside = side;
	}

	/** The score of the player that is viewed ({@link #getViewSide()}) */
	public ScoreDataProperty getScoreDataProperty() {
		return getScoreDataProperty(getViewSide());
	}

	/**
	 * @param side 0: 1P side or the only player, 1: 2P side in 2-player mode
	 */
	public ScoreDataProperty getScoreDataProperty(int side) {
		return side == 1 ? score2P : score;
	}

	/** Whether two players play: the song that is played or whose result is shown, or else the 2-player mode is on */
	public boolean isTwoPlayer() {
		return main.getTwoPlayerMode().isEnabled();
	}

	/**
	 * The settings of a player
	 *
	 * @param side in 2-player mode 0: 1P side, 1: 2P side; otherwise always the current profile
	 */
	public PlayerConfig getPlayerConfig(int side) {
		return isTwoPlayer() ? main.getTwoPlayerMode().getPlayerConfig(side) : resource.getPlayerConfig();
	}

	/** The settings of the player that is viewed ({@link #getViewSide()}) */
	public final PlayerConfig getPlayerConfig() {
		return getPlayerConfig(getViewSide());
	}

	/** The players of the song that is played or whose result is shown, or null when there is one player */
	private TwoPlayerSide[] getSides() {
		return isTwoPlayer() ? resource.getTwoPlayerSides() : null;
	}

	/** The chart of the player that is viewed ({@link #getViewSide()}), with the judges; null when it is not loaded */
	public final BMSModel getChart() {
		final TwoPlayerSide[] sides = getSides();
		if (sides != null) {
			return sides[getViewSide()].model;
		}
		final SongData song = resource.getSongdata();
		return song != null ? song.getBMSModel() : null;
	}

	/** The name of the player that is viewed, or of the other one */
	public String getPlayerName(boolean other) {
		final TwoPlayerSide[] sides = getSides();
		if (sides != null) {
			return sides[other ? 1 - getViewSide() : getViewSide()].name;
		}
		final ScoreData target = resource.getTargetScoreData();
		return !other ? resource.getPlayerConfig().getName() : target != null ? target.getPlayer() : "";
	}

	public Skin getSkin() {
		return skin;
	}

	public void setSkin(Skin skin) {
		if (this.skin != null) {
			this.skin.dispose();
		}
		this.skin = skin;
		if (skin != null) {
			SkinWidgetManager.changeSkin(skin);
			for (IntMap.Entry<Offset> e : skin.getOffset().entries()) {
				SkinOffset offset = main.getOffset(e.key);
				if(offset == null || e.value == null) {
					continue;
				}
				offset.x = e.value.x;
				offset.y = e.value.y;
				offset.w = e.value.w;
				offset.h = e.value.h;
				offset.r = e.value.r;
				offset.a = e.value.a;
			}
		}
	}

	public void loadSkin(SkinType skinType) {
        try (var perf = PerformanceMetrics.get().Event("Load skin: " + skinType)) {
            setSkin(SkinLoader.load(this, skinType));
        }
    }

	public int getJudgeCount(int judge, boolean fast) {
		ScoreData sd = score.getScoreData();
		return sd != null ? sd.getJudgeCount(judge, fast) : 0;
	}

	public SkinOffset getOffsetValue(int id) {
		return main.getOffset(id);
	}

	public TextureRegion getImage(int imageid) {
		switch (imageid) {
		case IMAGE_BACKBMP:
			return resource.getBMSResource().getBackbmp();
		case IMAGE_STAGEFILE:
			return resource.getBMSResource().getStagefile();
		case IMAGE_BANNER:
			return resource.getBMSResource().getBanner();
		case IMAGE_BLACK:
			return main.black;
		case IMAGE_WHITE:
			return main.white;
		}
		return null;
	}

	public Stage getStage() {
		return stage;
	}

	public void setStage(Stage stage) {
		this.stage = stage;
	}

	public String getSound(SystemSoundManager.SoundType sound) {
		return main.getSoundManager().getSound(sound);
	}
	
	public void play(SystemSoundManager.SoundType sound) {
		play(sound, false);
	}
	
	public void play(SystemSoundManager.SoundType sound, boolean loop) {
		main.getSoundManager().play(sound, loop);
	}
	
	public void stop(SystemSoundManager.SoundType sound) {
		main.getSoundManager().stop(sound);
	}
	
	public enum MainStateType {
		MUSICSELECT,DECIDE,PLAY,RESULT,COURSERESULT,CONFIG,SKINCONFIG;
	}
}
