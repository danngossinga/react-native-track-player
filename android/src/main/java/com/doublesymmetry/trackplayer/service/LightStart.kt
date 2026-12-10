// Android starts an adaptive (HLS) track on its lightest quality, as AVPlayer does on iOS, then
// climbs once it has measured the network (DJE-268, owner's choice of 2026-12-10).
//
// Why: AVPlayer starts on the first quality its master lists (Djeeloo lists the lightest first)
// and moves up after the first sound. ExoPlayer instead picks its first quality from a bandwidth
// estimate it has not measured yet (a table by country and network type), so on Wi-Fi it threw
// away the light start the proxy had prepared during the press and waited for a heavy segment:
// about +410 ms to the first sound on a weak link (emulator, three-quality title, 2026-12-10).
//
// How: one DefaultBandwidthMeter whose estimate starts at 1 bit/s. No quality fits it, so
// ExoPlayer's AdaptiveTrackSelection takes the lowest one; the meter replaces the guess with
// measured throughput as data arrives, and ExoPlayer climbs at its usual pace (it also falls back
// to the light start after a network type change, its `resetOnNetworkTypeChange` default).
//
// Choices a reader could not guess:
// - The same meter serves both playback modes. The crossfade engines take it through
//   `ExoPlayer.Builder.setBandwidthMeter`. The standard mode's ExoPlayer is built inside
//   KotlinAudio, which uses `DefaultBandwidthMeter.getSingletonInstance`, so the meter is also put
//   in that singleton's slot before any player is built. The slot is found by its type, not its
//   name, so a release build that renames fields still finds it; if it cannot be set, a log line
//   says so (the bench checks for it) and the standard mode keeps ExoPlayer's own guess.
// - Not a quality cap: toggling `forceLowestBitrate` after the start would make ExoPlayer's HLS
//   period drop its buffer when the quality changes (HlsSampleStreamWrapper's reset), an audible
//   gap; a low first estimate switches at segment boundaries like any adaptive step.
package com.doublesymmetry.trackplayer.service

import android.content.Context
import android.util.Log
import com.google.android.exoplayer2.upstream.DefaultBandwidthMeter
import java.lang.reflect.Modifier

internal object LightStart {
    /** Below every quality, so ExoPlayer's first choice is the lowest one, as on iOS. */
    const val INITIAL_BITRATE_ESTIMATE = 1L

    private const val TAG = "RNTP-LightStart"

    @Volatile
    private var meter: DefaultBandwidthMeter? = null

    /**
     * The process's meter, made on first use and also installed as ExoPlayer's singleton so the
     * standard mode uses it. Call before building any player.
     */
    @Synchronized
    fun bandwidthMeter(context: Context): DefaultBandwidthMeter {
        meter?.let { return it }
        val made = DefaultBandwidthMeter.Builder(context.applicationContext)
            .setInitialBitrateEstimate(INITIAL_BITRATE_ESTIMATE)
            .build()
        meter = made
        val installed = installStaticOfType(DefaultBandwidthMeter::class.java, made)
        Log.i(TAG, if (installed) "light_start installed" else "light_start singleton_unavailable")
        return made
    }

    /**
     * Puts [value] in the one static field of [owner] whose type is [owner] itself (the
     * singleton slot). Returns false when there is not exactly one such field or it cannot be set.
     */
    fun <T : Any> installStaticOfType(owner: Class<T>, value: T): Boolean {
        val slots = owner.declaredFields.filter { field ->
            Modifier.isStatic(field.modifiers) && field.type == owner
        }
        val slot = slots.singleOrNull() ?: return false
        return runCatching {
            slot.isAccessible = true
            slot.set(null, value)
            slot.get(null) === value
        }.getOrDefault(false)
    }
}
