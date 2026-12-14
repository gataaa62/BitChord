package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * LRCHub2 (lrchub.coreone.work) — a community database strong on Japanese
 * tracks, including word-timed TTML with background vocals that the
 * Apple-derived sources do not carry for this catalogue.
 *
 * One call by title and artist. The answer holds several shapes of the same
 * lyrics; the TTML (`animated_lyrics`) is preferred, then the dynamic
 * (word-tagged) LRC, then the line LRC, then plain text.
 *
 * The service answers 503 SERVER_BUSY intermittently under load, so a miss
 * is retried a few times before giving up — bounded, because this source
 * races the others and a long retry chain would hold the panel open.
 */
object LrcHub2 {

    private const val BASE = "https://lrchub.coreone.work/api/lyrics"
    private const val ATTEMPTS = 3

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val url = BASE.toHttpUrl().newBuilder()
            .addQueryParameter("track", title)
            .addQueryParameter("artist", artist)
            .build().toString()

        var response: Response? = null
        for (attempt in 0 until ATTEMPTS) {
            val body = lyricsGet(url)
            response = body?.let {
                runCatching { lyricsJson.decodeFromString<Response>(it) }.getOrNull()
            }
            if (response != null) break
            if (attempt < ATTEMPTS - 1) delay(1_200L * (attempt + 1))
        }
        val found = response ?: return@withContext null
        if (found.instrumental == true) return@withContext null

        found.animatedLyrics?.takeIf { it.isNotBlank() }?.let { ttml ->
            val lines = TtmlLyrics.parse(ttml)
            if (lines.isNotEmpty()) return@withContext alignToDynamic(lines, found)
        }
        val dynamic = found.dynamicLrc ?: found.dynamicLyrics
        dynamic?.takeIf { it.isNotBlank() }?.let { lrc ->
            val lines = EnhancedLrc.parse(lrc)
            if (lines.isNotEmpty()) return@withContext lines
        }
        val synced = found.syncedLyrics ?: found.lyrics
        synced?.takeIf { it.isNotBlank() }?.let { lrc ->
            val lines = LrcLib.parseLrc(lrc)
            if (lines.isNotEmpty()) return@withContext lines
        }
        found.plainLyrics?.takeIf { it.isNotBlank() }?.let { plain ->
            ProviderLyrics.parse(plain)?.let { return@withContext it }
        }
        null
    }

    /**
     * The TTML's stamps can sit a beat after the dynamic LRC's for the same
     * song. Where both are present, the TTML is shifted so its first line
     * starts where the LRC's does — the LRC is the one timed against the
     * recording these lyrics were submitted for.
     */
    private fun alignToDynamic(lines: List<LyricLine>, found: Response): List<LyricLine> {
        val dynamic = found.dynamicLrc ?: found.dynamicLyrics ?: found.syncedLyrics ?: return lines
        val first = STAMP.find(dynamic) ?: return lines
        val dynamicFirst = first.groupValues[1].toLong() * 60_000 +
            first.groupValues[2].toLong() * 1_000 +
            first.groupValues[3].padEnd(3, '0').toLong()
        val shift = dynamicFirst - lines.first().timeMs
        if (shift !in -5_000..5_000 || shift in -50..50) return lines
        return lines.map { line -> line.shifted(shift) }
    }

    private fun LyricLine.shifted(shift: Long): LyricLine = copy(
        timeMs = timeMs + shift,
        words = words.map { word ->
            word.copy(
                startMs = word.startMs + shift,
                endMs = word.endMs + shift,
                syllables = word.syllables.map {
                    it.copy(startMs = it.startMs + shift, endMs = it.endMs + shift)
                },
            )
        },
        sungUntilMs = sungUntilMs?.plus(shift),
        background = background?.shifted(shift),
    )

    private val STAMP = Regex("""\[(\d+):(\d{2})(?:\.(\d{1,3}))?]""")

    @Serializable
    private data class Response(
        @kotlinx.serialization.SerialName("animated_lyrics") val animatedLyrics: String? = null,
        @kotlinx.serialization.SerialName("dynamic_lrc") val dynamicLrc: String? = null,
        @kotlinx.serialization.SerialName("dynamic_lyrics") val dynamicLyrics: String? = null,
        @kotlinx.serialization.SerialName("synced_lyrics") val syncedLyrics: String? = null,
        val lyrics: String? = null,
        @kotlinx.serialization.SerialName("plain_lyrics") val plainLyrics: String? = null,
        val instrumental: Boolean? = null,
    )
}
