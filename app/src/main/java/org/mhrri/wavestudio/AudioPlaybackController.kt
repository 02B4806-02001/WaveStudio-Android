package org.mhrri.wavestudio

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Playback seam used by the audio coordinator and UI.
 */
internal interface AudioPlaybackController {
    fun stopPlayback()
    fun playRecording(context: Context, clip: RecordedClip)
    fun seekPlaybackTo(positionMs: Long)
}

/**
 * Owns the complete Media3 playback lifecycle while preserving the coordinator's existing
 * observable state and toggle semantics.
 */
internal class Media3AudioPlaybackController(
    private val scope: CoroutineScope,
    private val isRecording: () -> Boolean,
    private val reportError: (String?) -> Unit,
) : AudioPlaybackController {
    @Volatile
    private var player: ExoPlayer? = null
    private var progressJob: Job? = null

    private val _playingId = MutableStateFlow<String?>(null)
    val playingId: StateFlow<String?> = _playingId.asStateFlow()

    private val _playbackPositionMs = MutableStateFlow(0L)
    val playbackPositionMs: StateFlow<Long> = _playbackPositionMs.asStateFlow()

    private val _playbackDurationMs = MutableStateFlow(0L)
    val playbackDurationMs: StateFlow<Long> = _playbackDurationMs.asStateFlow()

    private val _isSeeking = MutableStateFlow(false)
    val isSeeking: StateFlow<Boolean> = _isSeeking.asStateFlow()

    override fun stopPlayback() {
        progressJob?.cancel()
        progressJob = null
        try {
            player?.stop()
        } catch (_: Throwable) {
        }
        try {
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
        _playingId.value = null
        _playbackPositionMs.value = 0L
        _playbackDurationMs.value = 0L
        _isSeeking.value = false
    }

    override fun playRecording(context: Context, clip: RecordedClip) {
        if (isRecording()) {
            reportError("录音中无法播放")
            return
        }
        if (_playingId.value == clip.id) {
            stopPlayback()
            return
        }
        stopPlayback()
        _playbackPositionMs.value = 0L
        try {
            val uri = if (clip.fileURL.startsWith("content://")) {
                Uri.parse(clip.fileURL)
            } else {
                Uri.fromFile(File(clip.fileURL))
            }
            val exoPlayer = ExoPlayer.Builder(context).build()
            exoPlayer.setMediaItem(MediaItem.fromUri(uri))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            exoPlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player !== exoPlayer) return
                    if (playbackState == Player.STATE_READY)
                        _playbackDurationMs.value = exoPlayer.duration.coerceAtLeast(0L)
                    if (playbackState == Player.STATE_ENDED) stopPlayback()
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (player !== exoPlayer) return
                    stopPlayback()
                    reportError("播放失败：${error.errorCodeName}")
                }
            })
            player = exoPlayer
            _playingId.value = clip.id
            _playbackDurationMs.value = exoPlayer.duration.coerceAtLeast(0L)
            reportError(null)

            progressJob?.cancel()
            progressJob = scope.launch(Dispatchers.Main) {
                while (isActive) {
                    player?.let { _playbackPositionMs.value = it.currentPosition }
                    delay(50)
                }
            }
        } catch (e: Exception) {
            Log.e("AudioEngineVM", "playRecording failed", e)
            reportError("播放失败：${e.localizedMessage}")
        }
    }

    override fun seekPlaybackTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }
}
