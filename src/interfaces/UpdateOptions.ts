import type { AndroidOptions } from './AndroidOptions';
import type { FeedbackOptions } from './FeedbackOptions';
import type { ResourceObject } from './ResourceObject';
import type { RatingType, Capability } from '../constants';

export interface UpdateOptions {
  android?: AndroidOptions;
  ratingType?: RatingType;
  forwardJumpInterval?: number;
  backwardJumpInterval?: number;
  progressUpdateEventInterval?: number; // in seconds

  // ios
  likeOptions?: FeedbackOptions;
  dislikeOptions?: FeedbackOptions;
  bookmarkOptions?: FeedbackOptions;

  capabilities?: Capability[];

  /**
   * Crossfade backend: how long, in milliseconds, a track may take to become ready before the load
   * fails. Android bounds the whole load and every seek (`crossfade_prepare_timeout`,
   * `crossfade_seek_timeout`); iOS bounds the load from its start until the item is ready (not the seek that follows), and a
   * backend switch and the play used to resume after an interruption wait at least this long plus 5 s (at
   * least 10 s). Defaults to 5000. A value that is not
   * a number from 1 to 2147483646 is ignored.
   */
  prepareTimeoutMs?: number;
  /**
   * Crossfade backend (iOS and Android): how long in all, in milliseconds, playback may take to
   * start (after `play`, a load that plays at once, or the incoming song of a crossfade) before it
   * fails (Android: `crossfade_play_start_timeout`). Defaults to 8000. On iOS, a backend switch and
   * the play used to resume after an interruption wait at least this long plus 2 s; on Android, a
   * backend switch does not wait for playback to start. Same bounds and rules as
   * `prepareTimeoutMs`.
   */
  playStartTimeoutMs?: number;
  /**
   * iOS and Android, every backend: the longest, in milliseconds, a play the fan wants may go
   * without moving (loading, buffering, a failed play, or a stalled engine still shown as
   * playing) before the player pauses and sends a `playback-error` with code
   * `playback_stalled`. Sampled natively (every quarter of the delay, 250 ms to 1 s), so it also works in the background, where JS
   * timers stop. A pause, seek or skip starts the count again. Off by default; once set, it can be
   * changed but not turned back off, and a new value applies at once. Same bounds as
   * `prepareTimeoutMs`.
   */
  stallStopMs?: number;
  /**
   * Android, every backend: the longest, in milliseconds, a short audio interruption (a call, an
   * alarm: `remote-duck` with `paused` and not `permanent`) that came while the player was
   * playing keeps the media service in the foreground while it is paused, so the resume at its
   * end may play with the app in the background (Android 12+ refuses to start a foreground service
   * from the background). The focus coming back keeps it `stopForegroundGracePeriod` more (at
   * least 2 s), for the resume; a play, a stop or a loss for good ends it. Read when a call
   * starts. Defaults
   * to 600000 (10 minutes, Android's bound for a transient interruption). Same bounds as
   * `prepareTimeoutMs`. iOS needs no such hold and ignores it.
   */
  interruptionForegroundHoldMs?: number;
  /**
   * iOS and Android, crossfade player: how early, in milliseconds, the next song (already loaded
   * on the second engine) is told to play before the current song ends when no fade is armed
   * (the standard and gapless modes on this player, or a fade that could not be armed), so the
   * two sounds meet with no gap and no reload. Defaults to 40 (a ready player takes a few tens of
   * ms to make sound); an overlap is heard less than a gap. At most 500 is used. Read at every
   * advance. Same bounds as
   * `prepareTimeoutMs`.
   */
  seamlessStartLeadMs?: number;
  /**
   * iOS and Android: the longest, in milliseconds, the output stays warm after
   * `setOutputWarm(true)` when nobody ends it (no play, no `setOutputWarm(false)`). Defaults to
   * 10000. Same bounds and rules as `prepareTimeoutMs`.
   */
  outputWarmUpMaxMs?: number;
  /**
   * Standard backend (iOS and Android): how long, in milliseconds, a track restored by a backend
   * switch may take to be ready. Defaults to 5000. Same bounds and rules as `prepareTimeoutMs`.
   */
  standardReadyTimeoutMs?: number;
  /**
   * Standard backend (iOS and Android): how long in all, in milliseconds, a seek may take before it
   * fails (`standard_seek_timeout`), the time spent behind earlier seeks included. A seek ends when
   * AVPlayer says it is done (iOS) or once enough audio is buffered at the target (Android).
   * Defaults to 25000. Same bounds and rules as `prepareTimeoutMs`.
   */
  standardSeekTimeoutMs?: number;

  // android
  /**
   * @deprecated Use `android` options and `appKilledPlaybackMode` instead.
   * @example
   * ```
   * await TrackPlayer.updateOptions({
   *   android: {
   *     appKilledPlaybackMode: AppKilledPlaybackMode.PausePlayback
   *  },
   * });
   *  ```
   */
  stoppingAppPausesPlayback?: boolean;
  /**
   * @deprecated use `TrackPlayer.updateOptions({ android: { alwaysPauseOnInterruption: boolean }})` instead
   */
  alwaysPauseOnInterruption?: boolean;
  notificationCapabilities?: Capability[];
  compactCapabilities?: Capability[];

  icon?: ResourceObject;
  playIcon?: ResourceObject;
  pauseIcon?: ResourceObject;
  stopIcon?: ResourceObject;
  previousIcon?: ResourceObject;
  nextIcon?: ResourceObject;
  rewindIcon?: ResourceObject;
  forwardIcon?: ResourceObject;
  color?: number;
}
