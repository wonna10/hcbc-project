package com.hcbc.greyout

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log
import kotlin.math.roundToInt

/**
 * "Sound fades": as the level rises the audio first gets muffled (the high frequencies are
 * cut, like hearing it through a wall), then quiet.
 *
 * Preferred method: a [DynamicsProcessing] effect on the global output mix (audio session 0),
 * which gives a smooth low-pass sweep and a smooth gain drop for every app's sound.
 * If the device refuses that, fall back to turning the media volume down in steps (no muffle).
 */
class SoundEffects(private val context: Context) {

    companion object {
        private const val TAG = "GreyOut"
        private const val KEY_SAVED_VOLUME = "saved_media_volume"

        /** The first part of the range muffles, the last part turns the volume down. */
        private const val MUFFLE_END = 0.6f
        private const val QUIET_START = 0.4f
        private const val MAX_CUT_DB = 36f
        private const val MAX_QUIET_DB = 48f

        /** Band upper edges in Hz, and how strongly the muffle cuts each band (0..1). */
        private val BAND_EDGES = floatArrayOf(200f, 500f, 1000f, 2000f, 4000f, 8000f, 20000f)
        private val BAND_WEIGHT = floatArrayOf(0f, 0.1f, 0.3f, 0.55f, 0.8f, 1f, 1f)

        /** "dsp" = smooth muffle + gain, "volume" = media volume steps, "" = not active. */
        @Volatile var method = ""
            private set
    }

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var dsp: DynamicsProcessing? = null
    private var dspFailed = false
    private var lastLevel = -1f

    /** Media volume before we touched it; kept in prefs so a crash can't leave it turned down. */
    private var savedVolume = Prefs.of(context).getInt(KEY_SAVED_VOLUME, -1)
        set(value) {
            field = value
            Prefs.of(context).edit().putInt(KEY_SAVED_VOLUME, value).apply()
        }

    init {
        // If the app was killed while the volume was turned down, put it back.
        restoreVolume()
    }

    fun setLevel(level: Float) {
        val l = level.coerceIn(0f, 1f)
        if (l == lastLevel) return
        lastLevel = l
        if (l < 0.005f) {
            release()
            return
        }
        val muffle = (l / MUFFLE_END).coerceIn(0f, 1f)
        val quiet = ((l - QUIET_START) / (1f - QUIET_START)).coerceIn(0f, 1f)

        val effect = ensureDsp()
        if (effect != null) {
            try {
                for (i in BAND_EDGES.indices) {
                    val gain = -muffle * MAX_CUT_DB * BAND_WEIGHT[i]
                    effect.setPreEqBandAllChannelsTo(
                        i, DynamicsProcessing.EqBand(true, BAND_EDGES[i], gain))
                }
                effect.setInputGainAllChannelsTo(-quiet * MAX_QUIET_DB)
                method = "dsp"
                return
            } catch (e: Exception) {
                Log.w(TAG, "DynamicsProcessing update failed, using media volume", e)
                releaseDsp()
                dspFailed = true
            }
        }
        applyVolume(quiet)
    }

    fun release() {
        releaseDsp()
        restoreVolume()
        method = ""
        lastLevel = -1f
    }

    // ---- Smooth method: DynamicsProcessing on the global mix ---------------------------------

    private fun ensureDsp(): DynamicsProcessing? {
        dsp?.let { return it }
        if (dspFailed || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                /* channelCount = */ 2,
                /* preEqInUse = */ true, BAND_EDGES.size,
                /* mbcInUse = */ false, 0,
                /* postEqInUse = */ false, 0,
                /* limiterInUse = */ false,
            ).build()
            DynamicsProcessing(0, /* audioSession = */ 0, config).also {
                it.enabled = true
                dsp = it
            }
        } catch (e: Exception) {
            Log.w(TAG, "Global DynamicsProcessing not available, using media volume", e)
            dspFailed = true
            null
        }
    }

    private fun releaseDsp() {
        dsp?.let { runCatching { it.enabled = false; it.release() } }
        dsp = null
    }

    // ---- Fallback: media volume ----------------------------------------------------------------

    private fun applyVolume(quiet: Float) {
        method = "volume"
        if (savedVolume < 0) {
            if (quiet <= 0f) return
            savedVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        }
        val target = (savedVolume * (1f - quiet)).roundToInt()
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != target) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        }
    }

    private fun restoreVolume() {
        if (savedVolume < 0) return
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0) }
        savedVolume = -1
    }
}
