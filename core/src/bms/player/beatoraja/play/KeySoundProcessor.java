package bms.player.beatoraja.play;

import static bms.model.DecodeLog.State.WARNING;

import bms.model.DecodeLog;
import com.badlogic.gdx.utils.Array;

import bms.model.BMSModel;
import bms.model.Note;
import bms.model.TimeLine;
import bms.player.beatoraja.Config;
import bms.player.beatoraja.PreciseWait;
import bms.player.beatoraja.audio.AudioDriver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * キー音処理用クラス
 * 
 * @author exch
 */
public class KeySoundProcessor {

	private final BMSPlayer player;
	
	private final AudioDriver audio;
	/**
	 * BGレーン再生用スレッド
	 */
	private AutoplayThread autoThread;
	
	public KeySoundProcessor(BMSPlayer player) {
		this.player = player;
		audio = player.main.getAudioProcessor();
		// while the song loads: the judge and background-sound threads create their waits when play starts, and the
		// first one in the game takes about 25 ms (the first background note was that late)
		PreciseWait.prepare();
	}

	public void startBGPlay(BMSModel model, long starttime) {
		autoThread = new AutoplayThread(model, starttime);
		autoThread.start();
	}
	
	/**
	 * Stops the background sounds. Waits for the end of the sounds that are being started, at most 50 ms, so that none
	 * starts after this.
	 */
	public void stopBGPlay() {
		if (autoThread != null) {
			autoThread.stop = true;
			// it can be waiting for the next note
			autoThread.wait.wake();
			autoThread.interrupt();
			try {
				autoThread.join(50);
			} catch (InterruptedException e) {
			}
			autoThread = null;
		}
	}
	
	/**
	 * BGレーン再生用スレッド
	 *
	 * @author exch
	 */
	class AutoplayThread extends Thread {

		// set by the render thread (stopBGPlay)
		private volatile boolean stop = false;

		private final long starttime;
		final TimeLine[] timelines;
		/** waits for background notes (see run()); closed at the end of the thread */
		private final PreciseWait wait = PreciseWait.create();

		public AutoplayThread(BMSModel model, long starttime) {
			this.starttime = starttime;
			Array<TimeLine> tls = new Array<TimeLine>();
			for(TimeLine tl : model.getAllTimeLines()) {
				if(tl.getBackGroundNotes().length > 0) {
					tls.add(tl);
				}
			}
			timelines = tls.toArray(TimeLine.class);
		}

		@Override
		public void run() {
			final long lasttime = timelines.length > 0 ?
					timelines[timelines.length - 1].getMicroTime() : 0;
			final Config config = player.resource.getConfig();
			int p = 0;
			for (long time = starttime; p < timelines.length && timelines[p].getMicroTime() < time; p++)
				;

			long prevtime = Long.MIN_VALUE;
			try (wait) {
				while (!stop) {
					// Read the play clock now rather than the value from the start of the current frame,
					// so background sounds start on time instead of at the next frame.
					// It never goes backwards (see BMSPlayer.getLivePlayMicroTime()).
					final long time = Math.max(player.getLivePlayMicroTime(), prevtime);
					prevtime = time;
					float volume = player.getAdjustedVolume();
					if (volume < 0) {
						volume = config.getAudioConfig().getBgvolume();
					}
					// BGレーン再生
					while (!stop && p < timelines.length && timelines[p].getMicroTime() <= time) {
						for (Note n : timelines[p].getBackGroundNotes()) {
							audio.play(n, volume, 0);
						}
						p++;
					}
					if (p < timelines.length) {
						try {
							// play time passes at the play speed; wake up at least every 10 ms so that a change of
							// the play speed is picked up
							final long sleeptime = Math.min((timelines[p].getMicroTime() - time) * 100 / Math.max(1, player.getPlaySpeed()), 10_000);
							if (sleeptime > 1000 && wait.isPrecise()) {
								// Thread.sleep() waits whole milliseconds and often oversleeps by 1 ms or more, so wait
								// with the timer until 1 ms before the note instead; then as below
								wait.waitNanos((sleeptime - 1000) * 1000);
							} else if (sleeptime > 0) {
								sleep(sleeptime / 1000);
							}
						} catch (InterruptedException e) {
						}
					}
					if (time >= lasttime) {
						break;
					}
				}
			}
		}
	}
}
