import type {
  AndroidAudioContentType,
  IOSCategory,
  IOSCategoryMode,
  IOSCategoryOptions,
} from '../constants';

export interface PlayerOptions {
  /**
   * Minimum duration of media that the player will attempt to buffer in seconds.
   *
   * Supported on Android & iOS.
   *
   * @throws Will throw on Android if min buffer is higher than max buffer.
   * @default 50
   */
  minBuffer?: number;
  /**
   * Maximum duration of media that the player will attempt to buffer in seconds.
   * Max buffer may not be lower than min buffer.
   *
   * Supported on Android only.
   *
   * @throws Will throw if max buffer is lower than min buffer.
   * @default 50
   */
  maxBuffer?: number;
  /**
   * Duration in seconds that should be kept in the buffer behind the current
   * playhead time.
   *
   * Supported on Android only.
   *
   * @default 0
   */
  backBuffer?: number;
  /**
   * Duration of media in seconds that must be buffered for playback to start or
   * resume following a user action such as a seek.
   *
   * Standard backend: Android only. Crossfade backend (iOS and Android, setup
   * only): a track starts once this much audio has arrived (with 4 s segments,
   * the first segment); then it fills its usual buffer, and once it plays the
   * stall protection is back.
   *
   * @default 2.5
   */
  playBuffer?: number;
  /**
   * How many start segments of every new adaptive (HLS) track come in its
   * lightest quality, before the player chooses by the measured network. A
   * track stays light until it plays or has loaded this many segments, so the
   * start segments prepared during a press are used and the first sound comes
   * sooner; the player then climbs at its own pace.
   *
   * iOS and Android, both backends, setup only. A whole number of at least 1;
   * any other value keeps the default.
   *
   * @default 2
   */
  lightStartSegments?: number;
  /**
   * Maximum cache size in kilobytes.
   *
   * Supported on Android only.
   *
   * @default 0
   */
  maxCacheSize?: number;
  /**
   * [AVAudioSession.Category](https://developer.apple.com/documentation/avfoundation/avaudiosession/1616615-category)
   * for iOS. Sets on `play()`.
   */
  iosCategory?: IOSCategory;
  /**
   * (iOS only) The audio session mode, together with the audio session category,
   * indicates to the system how you intend to use audio in your app. You can use
   * a mode to configure the audio system for specific use cases such as video
   * recording, voice or video chat, or audio analysis.
   * Sets on `play()`.
   *
   * See https://developer.apple.com/documentation/avfoundation/avaudiosession/1616508-mode
   */
  iosCategoryMode?: IOSCategoryMode;
  /**
   * [AVAudioSession.CategoryOptions](https://developer.apple.com/documentation/avfoundation/avaudiosession/1616503-categoryoptions) for iOS.
   * Sets on `play()`.
   */
  iosCategoryOptions?: IOSCategoryOptions[];
  /**
   * (Android only) The audio content type indicates to the android system how
   * you intend to use audio in your app.
   *
   * With `autoHandleInterruptions: true` and
   * `androidAudioContentType: AndroidAudioContentType.Speech`, the audio will be
   * paused during short interruptions, such as when a message arrives.
   * Otherwise the playback volume is reduced while the notification is playing.
   *
   * @default AndroidAudioContentType.Music
   */
  androidAudioContentType?: AndroidAudioContentType;
  /**
   * Indicates whether the player should automatically delay playback in order to minimize stalling.
   * Defaults to `true`.
   * @deprecated This option has been nominated for removal in a future version
   * of RNTP. If you have this set to `true`, you can safely remove this from
   * the options. If you are setting this to `false` and have a reason for that,
   * please post a comment in the following discussion: https://github.com/doublesymmetry/react-native-track-player/pull/1695
   * and describe why you are doing so.
   */
  waitForBuffer?: boolean;
  /**
   * Indicates whether the player should automatically update now playing metadata data in control center / notification.
   * Defaults to `true`.
   */
  autoUpdateMetadata?: boolean;
  /**
   * Indicates whether the player should automatically handle audio interruptions.
   * Defaults to `false`. When `false`, interruptions are only reported with `remote-duck`
   * (iOS, and on Android both backends: the crossfade backend takes one audio focus for its two
   * engines and reports its losses and returns, `CrossfadeAudioFocus.kt`); the app pauses.
   */
  autoHandleInterruptions?: boolean;
  /**
   * Enables native two-player crossfade support when available.
   * Currently implemented on Android and iOS in this fork.
   * Defaults to `false`.
   */
  crossfade?: boolean;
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
  /**
   * Compatibility alias for selecting the iOS crossfade engine.
   * Both values now use the RNTP-owned orchestrated dual engine.
   * @deprecated RNTP owns a single crossfade engine; omit this option.
   */
  crossfadeEngineMode?: 'orchestratedDualEngine' | 'legacyHybrid';
}
