package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.abs

/**
 * NetEase Cloud Music (music.163.com) — a Chinese catalogue with strong
 * coverage of Japanese and Chinese tracks the Apple-derived sources miss.
 *
 * Two unauthenticated calls: cloudsearch for the song id, then the lyric
 * endpoint, which answers with both the word-timed YRC and the plain line
 * LRC; the YRC is preferred where it exists.
 *
 * The `X-Real-IP` header carries a Chinese address because NetEase hides
 * part of its catalogue from foreign IPs — from Japan a search simply does
 * not return those songs, so without it this source would miss exactly the
 * tracks it was added for.
 */
object NetEase {

    private const val DURATION_TOLERANCE_MS = 8_000L

    private val HEADERS = mapOf(
        "X-Real-IP" to "116.25.146.177",
        "Referer" to "https://music.163.com/",
    )

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val keyword = listOfNotNull(title, artist, album?.takeIf { it.isNotBlank() })
            .joinToString(" ")
        val id = search(keyword, durationMs) ?: return@withContext null
        val body = lyricsGet(
            "https://music.163.com/api/song/lyric/v1".toHttpUrl().newBuilder()
                .addQueryParameter("id", id.toString())
                .addQueryParameter("lv", "-1")
                .addQueryParameter("kv", "-1")
                .addQueryParameter("tv", "-1")
                .addQueryParameter("yv", "-1")
                .addQueryParameter("ytv", "-1")
                .addQueryParameter("yrv", "-1")
                .build().toString(),
            HEADERS,
        ) ?: return@withContext null
        val response = runCatching { lyricsJson.decodeFromString<LyricResponse>(body) }
            .getOrNull() ?: return@withContext null
        if (response.nolyric == true || response.uncollected == true) return@withContext null

        val yrc = response.yrc?.lyric?.takeIf { it.isNotBlank() }
        if (yrc != null && KaraokeLrc.looksLike(yrc)) {
            KaraokeLrc.parse(yrc).takeIf { it.isNotEmpty() }?.let { return@withContext it }
        }
        val lrc = response.lrc?.lyric?.takeIf { it.isNotBlank() } ?: return@withContext null
        LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
    }

    /**
     * The closest-duration hit's id. Duration is the only disambiguation a
     * name search gets, and a cover or a live cut sharing the title is the
     * usual wrong answer; hits far from the playing length are dropped
     * rather than risked, the same bargain [KuGou] makes.
     */
    private fun search(keyword: String, durationMs: Long): Long? {
        val url = "https://music.163.com/api/cloudsearch/pc".toHttpUrl().newBuilder()
            .addQueryParameter("s", keyword)
            .addQueryParameter("type", "1")
            .addQueryParameter("limit", "20")
            .build()
        val body = lyricsGet(url.toString(), HEADERS) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchResponse>(body) }
            .getOrNull() ?: return null
        val songs = response.result?.songs.orEmpty()
        if (songs.isEmpty()) return null
        if (durationMs <= 0) return songs.first().id
        return songs
            .filter { it.dt <= 0 || abs(it.dt - durationMs) <= DURATION_TOLERANCE_MS }
            .minByOrNull { if (it.dt > 0) abs(it.dt - durationMs) else Long.MAX_VALUE }
            ?.id
    }

    @Serializable
    private data class SearchResponse(val result: Result? = null) {
        @Serializable
        data class Result(val songs: List<Song> = emptyList())

        @Serializable
        data class Song(val id: Long, val dt: Long = 0)
    }

    @Serializable
    private data class LyricResponse(
        val lrc: Part? = null,
        val yrc: Part? = null,
        val nolyric: Boolean? = null,
        val uncollected: Boolean? = null,
    ) {
        @Serializable
        data class Part(val lyric: String? = null)
    }
}
