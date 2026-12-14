package com.music.bitchord.data.lyrics

import android.content.Context

/**
 * Lyrics the listener pasted in themselves, kept per track.
 *
 * Stored as the raw text they pasted — TTML, LRC or plain — rather than as
 * parsed lines, so editing starts from exactly what they wrote and a parser
 * improvement later re-reads the same document. Keyed by video id, the same
 * identity the rest of the lyrics lookup uses.
 */
object CustomLyricsStore {

    private const val PREFS = "custom_lyrics"

    fun get(context: Context, videoId: String): String? {
        if (videoId.isEmpty()) return null
        return prefs(context).getString(videoId, null)?.takeIf { it.isNotBlank() }
    }

    fun put(context: Context, videoId: String, text: String) {
        if (videoId.isEmpty()) return
        prefs(context).edit().putString(videoId, text).apply()
    }

    fun remove(context: Context, videoId: String) {
        if (videoId.isEmpty()) return
        prefs(context).edit().remove(videoId).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
