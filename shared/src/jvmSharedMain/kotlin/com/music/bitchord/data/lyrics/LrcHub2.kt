package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.roundToLong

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
 *
 * The stamps are timed against the recording. The answer also links the
 * videos the lyrics were matched to (`video_links`, each with an
 * `offset_ms`): a music video often carries an intro the recording does
 * not, so the same lyric lands later in the video than its stamp says.
 * Where the track actually playing *is* one of those videos, every stamp
 * is moved by that link's offset before the lines are handed back, so the
 * panel follows the video. The sign follows the LRCHub2 player's own
 * conversion (lyric time = video time − offset), which is the same thing
 * as adding the offset to each stamp. No matching link, no shift — the
 * lyrics stay on the recording's clock, which is also what a companion
 * music video wants: there the audio is the recording and only the
 * picture follows, so an audio-version track matches no video link and
 * is left alone. The listener's own per-track offset still applies on
 * top of this in the player.
 */
object LrcHub2 {

    private const val BASE = "https://lrchub.coreone.work/api/lyrics"
    private const val ATTEMPTS = 3

    /** The player's own bound on a link offset; past this it is a bad row, not an intro. */
    private const val MAX_OFFSET_MS = 3_600_000L

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        videoId: String? = null,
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

        // The video link offset for the track actually playing, applied to
        // whichever timed shape wins below. Plain text has no stamps to move
        // — shifting it would invent a timing it never claimed.
        val offsetMs = linkOffsetMs(found, videoId)

        found.animatedLyrics?.takeIf { it.isNotBlank() }?.let { ttml ->
            val lines = TtmlLyrics.parse(ttml)
            if (lines.isNotEmpty()) {
                return@withContext alignToDynamic(lines, found).shiftedBy(offsetMs)
            }
        }
        val dynamic = found.dynamicLrc ?: found.dynamicLyrics
        dynamic?.takeIf { it.isNotBlank() }?.let { lrc ->
            val lines = EnhancedLrc.parse(lrc)
            if (lines.isNotEmpty()) return@withContext lines.shiftedBy(offsetMs)
        }
        val synced = found.syncedLyrics ?: found.lyrics
        synced?.takeIf { it.isNotBlank() }?.let { lrc ->
            val lines = LrcLib.parseLrc(lrc)
            if (lines.isNotEmpty()) return@withContext lines.shiftedBy(offsetMs)
        }
        found.plainLyrics?.takeIf { it.isNotBlank() }?.let { plain ->
            ProviderLyrics.parse(plain)?.let { return@withContext it }
        }
        null
    }

    /**
     * The `offset_ms` of the video link naming [videoId], or 0 where the
     * playing track is none of the linked videos. The top-level
     * `video_id`/`offset_ms` pair is the older spelling of a single link
     * and is honoured the same way when no entry in `video_links` matches.
     */
    private fun linkOffsetMs(found: Response, videoId: String?): Long {
        val playing = videoId?.takeIf { it.isNotBlank() } ?: return 0L
        val link = found.videoLinks.orEmpty().firstOrNull { it.resolvedId() == playing }
        val raw = when {
            link != null -> link.offsetMs
            found.videoId == playing -> found.offsetMs
            else -> return 0L
        }
        return raw.asOffsetMs()
    }

    /**
     * An offset as the service sent it — a number in every answer seen, but
     * read through [JsonElement] so a stringly-typed or missing one costs
     * the offset, not the whole response. Non-finite or absurd values are
     * dropped/clamped to the player's bound rather than trusted.
     */
    private fun JsonElement?.asOffsetMs(): Long {
        val primitive = this as? JsonPrimitive ?: return 0L
        val value = primitive.doubleOrNull
            ?: primitive.content.toDoubleOrNull()
            ?: return 0L
        if (!value.isFinite()) return 0L
        return value.roundToLong().coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
    }

    private fun List<LyricLine>.shiftedBy(shift: Long): List<LyricLine> =
        if (shift == 0L) this else map { it.shifted(shift) }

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
        timeMs = (timeMs + shift).coerceAtLeast(0L),
        words = words.map { word ->
            word.copy(
                startMs = (word.startMs + shift).coerceAtLeast(0L),
                endMs = (word.endMs + shift).coerceAtLeast(0L),
                syllables = word.syllables.map {
                    it.copy(
                        startMs = (it.startMs + shift).coerceAtLeast(0L),
                        endMs = (it.endMs + shift).coerceAtLeast(0L),
                    )
                },
            )
        },
        sungUntilMs = sungUntilMs?.plus(shift)?.coerceAtLeast(0L),
        background = background?.shifted(shift),
        timingSource = timingSource?.shifted(shift),
    )

    private val STAMP = Regex("""\[(\d+):(\d{2})(?:\.(\d{1,3}))?]""")

    private val VIDEO_ID = Regex("""^[A-Za-z0-9_-]{6,20}$""")
    private val VIDEO_URL_ID =
        Regex("""(?:[?&]v=|youtu\.be/|/embed/|/shorts/)([A-Za-z0-9_-]{6,20})""")

    @Serializable
    private data class VideoLink(
        @kotlinx.serialization.SerialName("video_id") val videoId: String? = null,
        @kotlinx.serialization.SerialName("video_url") val videoUrl: String? = null,
        @kotlinx.serialization.SerialName("offset_ms") val offsetMs: JsonElement? = null,
    )

    /** A linked video's id, from its id field or, failing that, its URL. */
    private fun VideoLink.resolvedId(): String? =
        videoId?.takeIf { VIDEO_ID.matches(it) }
            ?: videoUrl?.let { VIDEO_URL_ID.find(it)?.groupValues?.get(1) }

    @Serializable
    private data class Response(
        @kotlinx.serialization.SerialName("animated_lyrics") val animatedLyrics: String? = null,
        @kotlinx.serialization.SerialName("dynamic_lrc") val dynamicLrc: String? = null,
        @kotlinx.serialization.SerialName("dynamic_lyrics") val dynamicLyrics: String? = null,
        @kotlinx.serialization.SerialName("synced_lyrics") val syncedLyrics: String? = null,
        val lyrics: String? = null,
        @kotlinx.serialization.SerialName("plain_lyrics") val plainLyrics: String? = null,
        val instrumental: Boolean? = null,
        @kotlinx.serialization.SerialName("video_links") val videoLinks: List<VideoLink>? = null,
        @kotlinx.serialization.SerialName("video_id") val videoId: String? = null,
        @kotlinx.serialization.SerialName("offset_ms") val offsetMs: JsonElement? = null,
    )
}
