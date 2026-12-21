package bms.player.beatoraja.play;

/**
 * The play time for the judge and background-sound threads, which run between frames
 * ({@link BMSPlayer#getLivePlayMicroTime()}).
 * <p>
 * {@code BMSPlayer.render()} applies the play speed by moving TIMER_PLAY once per frame ({@link #movePlayTimer}). At
 * the end of each frame it stores the frame time, TIMER_PLAY and the play speed together ({@link #endFrame}), and
 * {@link #now} continues from them. Reading the frame time and TIMER_PLAY separately would pair a new frame time with
 * the TIMER_PLAY of the frame before while render() has not moved it yet. A change of the play speed takes effect from
 * the end of the frame it was made in, for render() and {@link #now} alike.
 * <p>
 * {@link #now} can step back by a microsecond at a frame boundary (rounding), or by more when the play speed was
 * changed (only possible in autoplay and replay), so callers keep the largest value they have seen.
 */
final class LivePlayClock {

	/** frame time, TIMER_PLAY and the play speed until the next frame, stored together at the end of a frame */
	private record Frame(long time, long playStart, int playspeed) {
	}

	/** play speed TIMER_PLAY moves at until the next frame; render thread only */
	private int framePlaySpeed = 100;
	/** read by the judge and background-sound threads */
	private volatile Frame frame;

	/**
	 * For render(): TIMER_PLAY after {@code deltatime} passed at the play speed of the frame before.
	 *
	 * @param playStart TIMER_PLAY
	 * @param deltatime time since the frame before
	 */
	long movePlayTimer(long playStart, long deltatime) {
		return playStart + deltatime * (100 - framePlaySpeed) / 100;
	}

	/**
	 * For the end of render(): stores this frame, and the play speed TIMER_PLAY moves at until the next frame.
	 * Also called right before the judge and background-sound threads start, so that their first pass already reads the
	 * start position; the call at the end of that frame then stores the same values again.
	 *
	 * @param frameTime the frame time ({@code TimerManager.getNowMicroTime()})
	 * @param playStart TIMER_PLAY, {@code Long.MIN_VALUE} while it is off
	 */
	void endFrame(long frameTime, long playStart, int playspeed) {
		framePlaySpeed = playspeed;
		frame = new Frame(frameTime, playStart, playspeed);
	}

	/**
	 * @param liveNow time since the state started, read now ({@code TimerManager.getLiveMicroTime()})
	 * @return microseconds since TIMER_PLAY started, 0 while it is off or before the first frame
	 */
	long now(long liveNow) {
		final Frame f = frame;
		return f == null ? 0 : livePlayMicroTime(f.playStart, f.time, liveNow, f.playspeed);
	}

	static long livePlayMicroTime(long playStart, long frameNow, long liveNow, int playspeed) {
		if (playStart == Long.MIN_VALUE) {
			return 0;
		}
		final long sinceFrame = Math.max(0, liveNow - frameNow);
		return frameNow - playStart + sinceFrame * playspeed / 100;
	}
}
