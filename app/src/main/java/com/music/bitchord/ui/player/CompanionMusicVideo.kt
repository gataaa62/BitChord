package com.music.bitchord.ui.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.AutomixAnalysisSource
import com.music.bitchord.playback.smart.VersionAudioAligner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The companion music video behind an audio track, for the LRCHub2 lyrics
 * screen's top/background picture modes.
 *
 * Nothing here touches playback: the catalogue audio keeps playing, and the
 * video it belongs to is found with the same machinery the player's
 * Song/Video switch uses — [YtMusicRepository.resolveVideo] (YouTube Music's
 * own pairing first, a matched search after), YouTube's segment map when the
 * pairing carries one, and [VersionAudioAligner]'s waveform measurement when
 * it does not — then handed to [MusicVideoEngine] as a silent picture held
 * to the audio's clock.
 *
 * It only ever runs while asked: the lyrics screen asks while its picture
 * mode is top or background, and stops asking (null) for off, for the
 * sleeve, for the queue, sideways, and when the player closes. Stopping
 * cancels the lookup and drops the picture at once, so no search or stream
 * outlives the mode that wanted it.
 */
@OptIn(UnstableApi::class)
internal object CompanionMusicVideo {

    private const val TAG = "CompanionVideo"

    /** The same budgets the version switch measures under — see PlaybackService. */
    private const val HEAD_TIMEOUT_MS = 20_000L
    private const val MEASURE_TIMEOUT_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<CompanionMusicVideoUi?>(null)

    /** Where the current ask has got; null when nobody is asking. */
    val state: StateFlow<CompanionMusicVideoUi?> = _state.asStateFlow()

    /** The track being asked about, so a repeat ask for it is a no-op. */
    private var wantedId: String? = null
    private var job: Job? = null

    /**
     * Answers already paid for this session: the video found for an audio
     * track, and the tracks with none. [YtMusicRepository] caches the found
     * half itself; the empty half it cannot hold (its cache is a
     * ConcurrentHashMap, which takes no null), so a track with no video
     * would otherwise be searched again on every mode toggle.
     */
    private val found = ConcurrentHashMap<String, Song>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    /**
     * Asks for [song]'s companion video, or stops asking with null. Main
     * thread — the lyrics screen's effect calls it there.
     */
    fun setWanted(context: Context, song: Song?) {
        val ask = song?.takeIf { !it.isVideo && !it.isPodcast && it.localUri == null }
        if (ask?.videoId == wantedId) return
        job?.cancel()
        job = null
        wantedId = ask?.videoId
        MusicVideoEngine.setCompanion(null)
        if (ask == null) {
            _state.value = null
            return
        }
        if (ask.videoId in missing) {
            _state.value = CompanionMusicVideoUi(audioId = ask.videoId)
            return
        }
        _state.value = CompanionMusicVideoUi(audioId = ask.videoId, searching = true)
        val app = context.applicationContext
        job = scope.launch { look(app, ask) }
    }

    private suspend fun look(context: Context, song: Song) {
        try {
            val video = found[song.videoId]
                ?: runCatching { YtMusicRepository.resolveVideo(song) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                    ?.takeIf { it.videoId != song.videoId }
                    ?.also { found[song.videoId] = it }
            if (wantedId != song.videoId) return
            if (video == null) {
                TrackLog.d(TAG, "no companion video for '${song.title}'", about = song.videoId)
                missing += song.videoId
                _state.value = CompanionMusicVideoUi(audioId = song.videoId)
                return
            }
            // How the two cuts line up: YouTube's own map when it paired
            // them, the measured offset when it did not and measuring is on.
            // A measurement that finds nothing still shows the picture
            // unshifted, as the version switch swaps unshifted rather than
            // refusing — the search only accepts a close runtime, so the
            // unshifted picture is usually the right moment anyway.
            val timeMap = YtMusicRepository.versionTimeMap(song.videoId, video.videoId)
            val offsetMs = if (timeMap != null) {
                0L
            } else {
                measuredOffsetMs(context, song, video) ?: 0L
            }
            if (wantedId != song.videoId) return
            TrackLog.d(
                TAG,
                "companion video for '${song.title}': ${video.videoId} " +
                    if (timeMap != null) "by segment map" else "offset ${offsetMs}ms",
                about = song.videoId,
            )
            MusicVideoEngine.setCompanion(
                MusicVideoEngine.Companion(
                    audioId = song.videoId,
                    videoId = video.videoId,
                    timeMap = timeMap,
                    offsetMs = offsetMs,
                ),
            )
            _state.value = CompanionMusicVideoUi(audioId = song.videoId, videoId = video.videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A lookup that fell over is not a verdict: not remembered as
            // missing, and the blurred backdrop simply stays.
            TrackLog.w(TAG, "companion lookup failed for '${song.title}': ${e.message}", about = song.videoId)
            if (wantedId == song.videoId) {
                _state.value = CompanionMusicVideoUi(audioId = song.videoId)
            }
        }
    }

    /**
     * The waveform offset between the audio and its video, fetched and
     * measured the way the version switch does it — both openings pulled to
     * disk together, then correlated. Null when measuring is off in settings
     * or nothing could be measured; a figure already in
     * [VersionAudioAligner]'s cache is reused without asking again.
     */
    private suspend fun measuredOffsetMs(context: Context, song: Song, video: Song): Long? {
        VersionAudioAligner.getCachedOffsetMs(song.videoId, video.videoId)?.let { return it }
        if (!AppSettings.smartVersionAlignment.value) return null
        withContext(Dispatchers.IO) {
            coroutineScope {
                val source = async {
                    song.localUri != null || AudioCache.awaitAnalysisHead(
                        Uri.parse(AutomixAnalysisSource.opusUri(song.videoId)),
                        HEAD_TIMEOUT_MS,
                    )
                }
                val target = async {
                    AudioCache.awaitAnalysisHead(
                        Uri.parse(AutomixAnalysisSource.opusUri(video.videoId)),
                        HEAD_TIMEOUT_MS,
                    )
                }
                // Carried on either way: the aligner opens whatever opening
                // is largest on disk, as the switch's measurement does.
                source.await()
                target.await()
            }
        }
        return withTimeoutOrNull(MEASURE_TIMEOUT_MS) {
            VersionAudioAligner.findOffsetMs(context, song, video)
        }
    }
}
