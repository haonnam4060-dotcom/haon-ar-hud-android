package com.haon.arhud

import android.content.Context
import android.content.SharedPreferences

/** Shared preferences shared between MainActivity and HudNotificationListenerService. */
object HudPrefs {

    private const val FILE = "hud_prefs"

    private const val K_FORWARD = "forward_enabled"
    private const val K_IMPORTANT = "only_important"
    private const val K_ALL = "filter_all"
    private const val K_PICKLE = "filter_pickle"
    private const val K_KAKAO = "filter_kakao"
    private const val K_MAPS = "filter_maps"
    private const val K_KEYWORDS = "keywords"
    private const val K_MIRROR = "mirror"
    private const val K_BRIGHT = "bright"
    private const val K_NOTE = "note_text"

    const val DEFAULT_KEYWORDS = "블럭시,엄마,아빠,긴급"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---- notification forwarding ----
    fun forwardEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(K_FORWARD, false)
    fun setForwardEnabled(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_FORWARD, v).apply()

    fun onlyImportant(ctx: Context): Boolean = sp(ctx).getBoolean(K_IMPORTANT, false)
    fun setOnlyImportant(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_IMPORTANT, v).apply()

    // ---- app filters ----
    fun filterAll(ctx: Context): Boolean = sp(ctx).getBoolean(K_ALL, true)
    fun setFilterAll(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_ALL, v).apply()

    fun filterPickle(ctx: Context): Boolean = sp(ctx).getBoolean(K_PICKLE, true)
    fun setFilterPickle(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_PICKLE, v).apply()

    fun filterKakao(ctx: Context): Boolean = sp(ctx).getBoolean(K_KAKAO, true)
    fun setFilterKakao(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_KAKAO, v).apply()

    fun filterMaps(ctx: Context): Boolean = sp(ctx).getBoolean(K_MAPS, true)
    fun setFilterMaps(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_MAPS, v).apply()

    fun keywordsRaw(ctx: Context): String = sp(ctx).getString(K_KEYWORDS, DEFAULT_KEYWORDS) ?: DEFAULT_KEYWORDS
    fun setKeywordsRaw(ctx: Context, v: String) = sp(ctx).edit().putString(K_KEYWORDS, v).apply()

    fun keywords(ctx: Context): List<String> =
        keywordsRaw(ctx).split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun appAllowed(ctx: Context, pkg: String, label: String?): Boolean {
        val p = sp(ctx)
        if (p.getBoolean(K_ALL, true)) return true
        if (p.getBoolean(K_PICKLE, true) && AppTags.isPickle(pkg, label)) return true
        if (p.getBoolean(K_KAKAO, true) && AppTags.isKakao(pkg)) return true
        if (p.getBoolean(K_MAPS, true) && AppTags.isMap(pkg)) return true
        return false
    }

    // ---- screen settings ----
    fun mirror(ctx: Context): Boolean = sp(ctx).getBoolean(K_MIRROR, false)
    fun setMirror(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(K_MIRROR, v).apply()

    fun bright(ctx: Context): Int = sp(ctx).getInt(K_BRIGHT, 255).coerceIn(1, 255)
    fun setBright(ctx: Context, v: Int) = sp(ctx).edit().putInt(K_BRIGHT, v.coerceIn(1, 255)).apply()

    // ---- pinned note ----
    fun note(ctx: Context): String = sp(ctx).getString(K_NOTE, "") ?: ""
    fun setNote(ctx: Context, v: String) = sp(ctx).edit().putString(K_NOTE, v).apply()
}
