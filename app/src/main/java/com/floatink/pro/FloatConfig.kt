package com.floatink.pro

import android.content.Context

object FloatConfig {
    private const val PREF = "floatink_v5_prefs"
    private const val KEY_INK = "show_ink"
    private const val KEY_GOOGLE = "show_google"
    private const val KEY_NOTES = "show_notes"
    private const val KEY_LENS = "show_lens"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isInkOn(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_INK, false)
    fun setInkOn(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_INK, v).apply()

    fun isGoogleOn(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_GOOGLE, true)
    fun setGoogleOn(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_GOOGLE, v).apply()

    fun isNotesOn(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_NOTES, true)
    fun setNotesOn(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_NOTES, v).apply()

    fun isLensOn(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LENS, true)
    fun setLensOn(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_LENS, v).apply()
}
