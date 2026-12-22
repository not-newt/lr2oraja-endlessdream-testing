package bms.player.beatoraja.play;

import bms.model.*;
import bms.player.beatoraja.PlayDataAccessor;
import bms.player.beatoraja.PlayerConfig;
import bms.player.beatoraja.ScoreData;

import com.badlogic.gdx.utils.FloatArray;

/**
 * One player of a song played in 2-player mode: who plays, with which chart, and the result.
 */
public final class TwoPlayerSide {

	/** 0: 1P side (left), 1: 2P side (right) */
	public final int index;
	public final String name;
	/** the settings of the player's profile */
	public final PlayerConfig config;
	/** the play data of the player's profile, null for a guest */
	public final PlayDataAccessor playdata;
	/**
	 * The player's half of the chart as a one-player chart ({@link #chart}). It shares the note objects with the
	 * chart that is played, so it also has the judges.
	 */
	public final BMSModel model;

	/** 0: no assist, 1: light assist, 2: assist */
	public int assist;
	/** whether the score may be saved (no assist options) */
	public boolean updateScore = true;
	public GrooveGauge gauge;
	public FloatArray[] gaugelog;
	/** the result, set when the song ends */
	public ScoreData score;
	/** false when the player did not hit a single note */
	public boolean played;

	public TwoPlayerSide(int index, String name, PlayerConfig config, PlayDataAccessor playdata, BMSModel model) {
		this.index = index;
		this.name = name;
		this.config = config;
		this.playdata = playdata;
		this.model = model;
	}

	/**
	 * Makes a one-player chart from one half of a chart with the lanes of two players. The notes are the same
	 * objects, not copies. Background notes are left out.
	 *
	 * @param model the chart with the lanes of two players
	 * @param side 0: the left half, 1: the right half
	 * @param mode the mode of the one-player chart
	 */
	public static BMSModel chart(BMSModel model, int side, Mode mode) {
		final int first = side * mode.key;
		final TimeLine[] org = model.getAllTimeLines();
		final TimeLine[] timelines = new TimeLine[org.length];
		for (int i = 0; i < org.length; i++) {
			final TimeLine tl = new TimeLine(org[i].getSection(), org[i].getMicroTime(), mode.key);
			tl.setBPM(org[i].getBPM());
			tl.setStop(org[i].getMicroStop());
			tl.setScroll(org[i].getScroll());
			tl.setSectionLine(org[i].getSectionLine());
			tl.setBGA(org[i].getBGA());
			tl.setLayer(org[i].getLayer());
			tl.setEventlayer(org[i].getEventlayer());
			for (int lane = 0; lane < mode.key; lane++) {
				tl.setNote(lane, org[i].getNote(first + lane));
				tl.setHiddenNote(lane, org[i].getHiddenNote(first + lane));
			}
			timelines[i] = tl;
		}

		final BMSModel result = new BMSModel();
		result.setPlayer(1);
		result.setTitle(model.getTitle());
		result.setSubTitle(model.getSubTitle());
		result.setGenre(model.getGenre());
		result.setArtist(model.getArtist());
		result.setSubArtist(model.getSubArtist());
		result.setBanner(model.getBanner());
		result.setStagefile(model.getStagefile());
		result.setBackbmp(model.getBackbmp());
		result.setPreview(model.getPreview());
		result.setBpm(model.getBpm());
		result.setPlaylevel(model.getPlaylevel());
		result.setDifficulty(model.getDifficulty());
		result.setJudgerank(model.getJudgerank());
		result.setJudgerankType(model.getJudgerankType());
		result.setTotal(model.getTotal());
		result.setTotalType(model.getTotalType());
		result.setVolwav(model.getVolwav());
		result.setMD5(model.getMD5());
		result.setSHA256(model.getSHA256());
		result.setWavList(model.getWavList());
		result.setBgaList(model.getBgaList());
		result.setBase(model.getBase());
		result.setLnmode(model.getLnmode());
		result.setLnobj(model.getLnobj());
		result.setFromOSU(model.isFromOSU());
		result.setChartInformation(model.getChartInformation());
		result.getValues().putAll(model.getValues());
		result.setAllTimeLine(timelines);
		result.setMode(mode);
		return result;
	}
}
