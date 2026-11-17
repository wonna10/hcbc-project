package com.hcbc.greyout

import android.content.Context
import android.content.SharedPreferences

/** All user-tunable settings, shared between the UI and the accessibility service. */
object Prefs {
    private const val FILE = "greyout"

    const val KEY_ENABLED = "enabled"
    const val KEY_FADE_SECONDS = "fade_seconds"
    const val KEY_TARGETS = "targets"
    const val KEY_SHOW_BADGE = "show_badge"
    const val KEY_FX_COLOUR = "fx_colour"
    const val KEY_FX_SOUND = "fx_sound"
    const val KEY_FX_FEED = "fx_feed"
    const val KEY_USED_SECONDS = "used_seconds"

    /** Apps the user can pick from (label to package). */
    val KNOWN_APPS = listOf(
        "TikTok" to "com.zhiliaoapp.musically",
        "TikTok (Asia build)" to "com.ss.android.ugc.trill",
        "Instagram" to "com.instagram.android",
        "YouTube" to "com.google.android.youtube",
        "Facebook" to "com.facebook.katana",
        "Chrome (handy for testing on an emulator)" to "com.android.chrome",
    )

    val DEFAULT_TARGETS = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.instagram.android",
        "com.google.android.youtube",
    )

    /** Choices for "time until fully grey", in seconds. Short ones are for live demos. */
    val FADE_CHOICES = intArrayOf(15, 30, 60, 120, 300, 600, 900, 1800, 3600)
    const val DEFAULT_FADE_SECONDS = 60

    fun of(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = of(ctx).getBoolean(KEY_ENABLED, true)
    fun fadeSeconds(ctx: Context) = of(ctx).getInt(KEY_FADE_SECONDS, DEFAULT_FADE_SECONDS)
    fun targets(ctx: Context): Set<String> =
        of(ctx).getStringSet(KEY_TARGETS, DEFAULT_TARGETS) ?: DEFAULT_TARGETS
    fun showBadge(ctx: Context) = of(ctx).getBoolean(KEY_SHOW_BADGE, true)
    fun fxColour(ctx: Context) = of(ctx).getBoolean(KEY_FX_COLOUR, true)
    fun fxSound(ctx: Context) = of(ctx).getBoolean(KEY_FX_SOUND, true)
    fun fxFeed(ctx: Context) = of(ctx).getBoolean(KEY_FX_FEED, true)

    fun formatSeconds(s: Int): String = when {
        s < 60 -> "${s}s"
        s % 60 == 0 -> "${s / 60} min"
        else -> "${s / 60}m ${s % 60}s"
    }
}
