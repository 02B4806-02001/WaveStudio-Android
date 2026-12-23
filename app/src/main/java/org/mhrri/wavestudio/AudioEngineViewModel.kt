package org.mhrri.wavestudio

import org.json.JSONObject
import org.json.JSONArray
import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.net.Uri
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaMuxer
import java.nio.ByteBuffer

class AudioEngineViewModel(application: Application) : AndroidViewModel(application) {
    // Optional display consumer. It only copies samples; never changes the DSP buffers.
    @Volatile internal var spectrumConsumer: LiveSpectrumModel? = null
    companion object {
        const val DEFAULT_EQ_Q = 0.4f
        const val DEFAULT_EQ_GAIN_LIMIT_DB = 40f
        const val MIN_EQ_GAIN_LIMIT_DB = 1f
        const val MAX_EQ_GAIN_LIMIT_DB = 60f
        private const val SETTINGS_PREFS_NAME = "oscope_settings"
        private const val KEY_RECORDING_FORMAT = "recording_format"
        private const val KEY_RECORDING_SAMPLE_RATE = "recording_sample_rate"
        private const val KEY_WAVEFORM_PUBLISH_RATE_HZ = "waveform_publish_rate_hz"
        private const val KEY_EQ_GAIN_LIMIT_DB = "eq_gain_limit_db"
        private const val KEY_CUSTOM_RECORDING_PATH = "custom_recording_path"
        private const val KEY_CUSTOM_RECORDING_TREE_URI = "custom_recording_tree_uri"

        // Global HP setting keys
        private const val KEY_GLOBAL_HP_ENABLED = "global_hp_enabled"
        private const val KEY_GLOBAL_HP_CUTOFF_HZ = "global_hp_cutoff_hz"

        fun maxEqQForGainDb(gainDb: Float): Float {
            val a = abs(gainDb).coerceAtLeast(1e-3f)
            val a20 = 10f.pow(a / 20f)
            val a40 = 10f.pow(a / 40f)
            val denom = (a40 - 1f).let { it * it }
            if (denom <= 1e-6f) return 100f
            return (((a20 + 1f) / denom) - 0.07f).coerceAtLeast(0.2f)
        }

        fun clampEqQForBand(type: EqBandType, gainDb: Float, q: Float): Float {
            val qClamped = q.coerceIn(0.2f, 6f)
            return when (type) {
                EqBandType.PEAK -> qClamped
                EqBandType.LOW_SHELF,
                EqBandType.HIGH_SHELF -> qClamped.coerceAtMost(maxEqQForGainDb(gainDb))
            }
        }

        fun clampEqGainLimitDb(valueDb: Float): Float =
            valueDb.coerceIn(MIN_EQ_GAIN_LIMIT_DB, MAX_EQ_GAIN_LIMIT_DB)
    }

    enum class PublishRateOption(val hz: Int) {
        HZ_6(6),
        HZ_8(8),
        HZ_10(10),
        HZ_12(12),
        HZ_16(16),
        HZ_20(20),
        HZ_24(24),
        HZ_30(30),
        HZ_40(40),
        HZ_50(50),
        HZ_60(60);

        val publishIntervalMs: Long
            get() = (1000f / hz).roundToInt().toLong().coerceAtLeast(1L)
    }

    private val settingsPrefs: SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val recordingCatalogStorage: RecordingCatalogStorage by lazy {
        RecordingCatalogStorage(getApplication(), settingsPrefs)
    }

    private fun persistRecordingsToPrefs() {
        recordingCatalogStorage.save(_allRecordings.value)
    }

    private fun restorePersistedRecordings() {
        val recordings = recordingCatalogStorage.restore()
        if (recordings.isNotEmpty()) _allRecordings.update { recordings }
    }

    /** 删除录音文件（如果存在） */
    private fun deleteRecordingFile(fileURL: String) {
        recordingCatalogStorage.deleteFile(fileURL)
    }

    private val _publishRateOption = MutableStateFlow(PublishRateOption.HZ_20)
    val publishRateOption: StateFlow<PublishRateOption> = _publishRateOption.asStateFlow()

    private fun currentPublishIntervalMs(): Long = _publishRateOption.value.publishIntervalMs

    // ===== Public recording controls (used by MainActivity) =====
    fun stopRecording() {
        val shouldFinalize = synchronized(recordingLifecycleLock) {
            if (!_isRecording.value) return
            Log.i("WaveStudio", "Stop recording")
            _isRecording.value = false
            if (recordingFinalizing) {
                false
            } else {
                recordingFinalizing = true
                true
            }
        }
        if (shouldFinalize) launchReservedRecordingFinalization()
    }

    // ===== Playback API (used by MainActivity) =====
    fun stopPlayback() {
        playbackController.stopPlayback()
    }

    fun playRecording(context: Context, clip: RecordedClip) {
        playbackController.playRecording(context, clip)
    }

    fun seekPlaybackTo(positionMs: Long) {
        playbackController.seekPlaybackTo(positionMs)
    }

    /**
     * Drains encoder output once (may drain multiple buffers per call) and returns true if more draining is needed.
     */
    private fun drainRecordingEncoderOnce(codec: MediaCodec, muxer: MediaMuxer, waitUs:Long=0): Boolean {
        val info = MediaCodec.BufferInfo()
        var didWork = false

        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, waitUs)
            } catch (_: Throwable) {
                return false
            }
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    return didWork
                }

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!recordingMuxerStarted) {
                        val newFormat = codec.outputFormat
                        recordingTrackIndex = muxer.addTrack(newFormat)
                        muxer.start()
                        recordingMuxerStarted = true
                    }
                    didWork = true
                }

                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0 && recordingMuxerStarted && recordingTrackIndex >= 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        if(info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                            muxer.writeSampleData(recordingTrackIndex, outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    didWork = true
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return false
                    }
                }

                else -> return didWork
            }
        }
    }

    // ===== Engine state: public API (used by MainActivity) =====
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    @Volatile
    private var _triggerEnabled = false
    fun setTriggerEnabled(enabled: Boolean) {
        if (_triggerEnabled == enabled) return
        _triggerEnabled = enabled
        resetTriggerPipeline()
    }

    private val _recordingDurationMs = MutableStateFlow(0L)
    val recordingDurationMs: StateFlow<Long> = _recordingDurationMs.asStateFlow()

    private val _isMonitoring = MutableStateFlow(false)
    val isMonitoring: StateFlow<Boolean> = _isMonitoring.asStateFlow()

    /** 全部录音（含已删除），内部状态 */
    private val _allRecordings = MutableStateFlow(emptyList<RecordedClip>())

    /** 活跃录音列表（排除已删除的） */
    val recordings: StateFlow<List<RecordedClip>> = _allRecordings
        .map { list -> list.filter { it.deletedAt == null } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    /** 最近删除的录音列表 */
    val recentlyDeletedRecordings: StateFlow<List<RecordedClip>> = _allRecordings
        .map { list ->
            list.filter { it.deletedAt != null }
                .sortedByDescending { it.deletedAt }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    // 低通/高通：统一从 EQ bands(L/H) 派生（仍保留这四个 StateFlow 以兼容 MainActivity 现有 UI）
    private val _lowPassEnabled = MutableStateFlow(false)
    val lowPassEnabled: StateFlow<Boolean> = _lowPassEnabled.asStateFlow()

    private val _lowPassCutoff = MutableStateFlow(20000f)
    val lowPassCutoff: StateFlow<Float> = _lowPassCutoff.asStateFlow()
    private val _lowPassStageCutoffs = MutableStateFlow(List(8) { 20000f })
    val lowPassStageCutoffs: StateFlow<List<Float>> = _lowPassStageCutoffs.asStateFlow()

    private val _highPassEnabled = MutableStateFlow(false)
    val highPassEnabled: StateFlow<Boolean> = _highPassEnabled.asStateFlow()

    private val _highPassCutoff = MutableStateFlow(20f)
    val highPassCutoff: StateFlow<Float> = _highPassCutoff.asStateFlow()
    private val _highPassStageCutoffs = MutableStateFlow(List(8) { 20f })
    val highPassStageCutoffs: StateFlow<List<Float>> = _highPassStageCutoffs.asStateFlow()

    // Stable inverse filters used to undo an external HP/LP response.
    private val _lowPassInverseEnabled = MutableStateFlow(false)
    val lowPassInverseEnabled: StateFlow<Boolean> = _lowPassInverseEnabled.asStateFlow()
    private val _lowPassInverseCutoff = MutableStateFlow(30000f)
    val lowPassInverseCutoff: StateFlow<Float> = _lowPassInverseCutoff.asStateFlow()
    private val _lowPassInverseStageCutoffs = MutableStateFlow(List(8) { 30000f })
    val lowPassInverseStageCutoffs: StateFlow<List<Float>> = _lowPassInverseStageCutoffs.asStateFlow()
    private val _lowPassInverseOrder = MutableStateFlow(1)
    val lowPassInverseOrder: StateFlow<Int> = _lowPassInverseOrder.asStateFlow()

    private val _highPassInverseEnabled = MutableStateFlow(false)
    val highPassInverseEnabled: StateFlow<Boolean> = _highPassInverseEnabled.asStateFlow()
    private val _highPassInverseCutoff = MutableStateFlow(20f)
    val highPassInverseCutoff: StateFlow<Float> = _highPassInverseCutoff.asStateFlow()
    private val _highPassInverseStageCutoffs = MutableStateFlow(List(8) { 20f })
    val highPassInverseStageCutoffs: StateFlow<List<Float>> = _highPassInverseStageCutoffs.asStateFlow()
    private val _highPassInverseOrder = MutableStateFlow(1)
    val highPassInverseOrder: StateFlow<Int> = _highPassInverseOrder.asStateFlow()

    private val _inverseGainLimitDb = MutableStateFlow(DEFAULT_INVERSE_GAIN_LIMIT_DB)
    val inverseGainLimitDb: StateFlow<Float> = _inverseGainLimitDb.asStateFlow()

    // Global 1Hz high-pass setting (exposed in settings)
    private val _globalHighPassEnabled = MutableStateFlow(true)
    val globalHighPassEnabled: StateFlow<Boolean> = _globalHighPassEnabled.asStateFlow()

    private val _globalHighPassCutoff = MutableStateFlow(1f)
    val globalHighPassCutoff: StateFlow<Float> = _globalHighPassCutoff.asStateFlow()

    private val _windowMs = MutableStateFlow(25f)
    val windowMs: StateFlow<Float> = _windowMs.asStateFlow()

    private val _ampScale = MutableStateFlow(1f)
    val ampScale: StateFlow<Float> = _ampScale.asStateFlow()

    private val _rawWaveform = MutableStateFlow(floatArrayOf())
    val rawWaveform: StateFlow<FloatArray> = _rawWaveform.asStateFlow()

    private val _filteredWaveform = MutableStateFlow(floatArrayOf())
    val filteredWaveform: StateFlow<FloatArray> = _filteredWaveform.asStateFlow()

    // 沉浸模式专用：保相位的均匀重采样波形，用于 Trigger 和全屏显示
    private val _immersiveFilteredWaveform = MutableStateFlow(floatArrayOf())
    val immersiveFilteredWaveform: StateFlow<FloatArray> = _immersiveFilteredWaveform.asStateFlow()

    // Simple trigger engine
    private val triggerEngine = SimpleTriggerEngine(windowSize = 512)
    private val _triggerResult = MutableStateFlow<SimpleTriggerEngine.Result?>(null)
    internal val triggerResult: StateFlow<SimpleTriggerEngine.Result?> = _triggerResult.asStateFlow()
    private val _triggeredWindow = MutableStateFlow(floatArrayOf())
    val triggeredWindow: StateFlow<FloatArray> = _triggeredWindow.asStateFlow()
    private val _pendingTimeWindowUpdate = MutableStateFlow(false)
    private val triggerPipelineStateLock = Any()
    private var triggerPipelineGeneration = 0L

    private fun resetTriggerPipeline() {
        synchronized(triggerPipelineStateLock) {
            triggerPipelineGeneration++
            triggerEngine.reset()
            _triggerResult.value = null
            _triggeredWindow.value = floatArrayOf()
        }
    }

    private fun publishTriggeredWindow(
        signal: FloatArray,
        sampleRateHz: Float,
        displayWindowSamples: Int,
        displayAlignmentPoints: Int,
        globalBase: Long,
        fallbackWindow: FloatArray,
        errorContext: String,
    ) {
        if (!_triggerEnabled) {
            synchronized(triggerPipelineStateLock) {
                if (!_triggerEnabled) {
                    _triggerResult.value = null
                    _triggeredWindow.value = floatArrayOf()
                }
            }
            return
        }

        val generation = synchronized(triggerPipelineStateLock) {
            triggerPipelineGeneration
        }
        try {
            val result = triggerEngine.process(
                signal = signal,
                config = SimpleTriggerEngine.Config(
                    mode = SimpleTriggerEngine.Mode.RISING,
                    sampleRateHz = sampleRateHz,
                    preTriggerRatio = 0.20f,
                    displayWindowSamples = displayWindowSamples,
                    displayAlignmentPoints = displayAlignmentPoints,
                    globalBase = globalBase,
                    triggerThreshold = 0.02f,
                    holdoffMs = 1f,
                ),
            )
            val window =
                if (result.locked && result.anchorUsable) {
                    val extracted = triggerEngine.extractWindow(
                        source = signal,
                        result = result,
                        targetSize = displayWindowSamples,
                        preTriggerRatio = 0.20f,
                    )
                    downsamplePeakFloatArray(
                        input = extracted,
                        start = 0,
                        endExclusive = extracted.size,
                        targetPoints = displayAlignmentPoints,
                    )
                } else {
                    fallbackWindow
                }
            synchronized(triggerPipelineStateLock) {
                if (generation != triggerPipelineGeneration || !_triggerEnabled) return
                _triggerResult.value = result
                _triggeredWindow.value = window
            }
        } catch (t: Throwable) {
            Log.e("WaveStudio", "Trigger engine error ($errorContext)", t)
            synchronized(triggerPipelineStateLock) {
                if (generation != triggerPipelineGeneration || !_triggerEnabled) return
                _triggerResult.value = null
                _triggeredWindow.value = fallbackWindow
            }
        }
    }

    private val _publishedWaveformSpanMs = MutableStateFlow(20f)
    val publishedWaveformSpanMs: StateFlow<Float> = _publishedWaveformSpanMs.asStateFlow()

    private val _publishedWaveformFps = MutableStateFlow(0f)
    val publishedWaveformFps: StateFlow<Float> = _publishedWaveformFps.asStateFlow()

    private var waveformPublishWindowStartMs = 0L
    private var waveformPublishFrameCount = 0

    private fun resetWaveformPublishStats() {
        waveformPublishWindowStartMs = 0L
        waveformPublishFrameCount = 0
        _publishedWaveformFps.value = 0f
    }

    private fun markWaveformPublished() {
        val nowMs = SystemClock.elapsedRealtime()
        if (waveformPublishWindowStartMs == 0L) waveformPublishWindowStartMs = nowMs
        waveformPublishFrameCount++
        val elapsedMs = nowMs - waveformPublishWindowStartMs
        if (elapsedMs >= 500L) {
            _publishedWaveformFps.value = (waveformPublishFrameCount * 1000f / elapsedMs).coerceAtLeast(0f)
            waveformPublishFrameCount = 0
            waveformPublishWindowStartMs = nowMs
        }
    }

    // ===== UI state: EQ graph draggable (to allow touch dragging on nodes) =====
    private val _eqGraphDraggable = MutableStateFlow(false)
    val eqGraphDraggable: StateFlow<Boolean> = _eqGraphDraggable.asStateFlow()

    fun setEqGraphDraggable(draggable: Boolean) {
        _eqGraphDraggable.value = draggable
    }

    // ===== UI state: EQ graph dragging (to disable surrounding scroll while dragging nodes) =====
    private val _eqGraphDragging = MutableStateFlow(false)
    val eqGraphDragging: StateFlow<Boolean> = _eqGraphDragging.asStateFlow()

    fun setEqGraphDragging(dragging: Boolean) {
        _eqGraphDragging.value = dragging
    }

    // ===== AudioRecord =====
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    private var sampleRate = 44100
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    // Realtime filter state for monitor + recording path (avoid per-block allocations)
    private var monitorRecordFilter = RtBiquadCascade(sampleRate)

    // ====== 采集诊断状态（用于判断“有没有真实音频输入”） ======
    private val _audioInputAlive = MutableStateFlow(false)

    /** 最近一段时间是否检测到非零音频输入（maxAbs > 0） */
    val audioInputAlive: StateFlow<Boolean> = _audioInputAlive.asStateFlow()

    private val _lastReadSamples = MutableStateFlow(0)

    /** 最近一次 read() 读到的采样点数（short 数量） */
    val lastReadSamples: StateFlow<Int> = _lastReadSamples.asStateFlow()

    private val _lastMaxAbsPcm = MutableStateFlow(0)

    /** 最近一次 buffer 的最大绝对值（0 表示全静音/无输入） */
    val lastMaxAbsPcm: StateFlow<Int> = _lastMaxAbsPcm.asStateFlow()

    // ====== 更详细的诊断状态 ======
    private val _audioInitOk = MutableStateFlow(false)

    /** AudioRecord 是否初始化成功 */
    val audioInitOk: StateFlow<Boolean> = _audioInitOk.asStateFlow()

    private val _audioRecordingState = MutableStateFlow(AudioRecord.RECORDSTATE_STOPPED)

    /** AudioRecord.recordingState（STOPPED/RECORDING） */
    val audioRecordingState: StateFlow<Int> = _audioRecordingState.asStateFlow()

    private val _audioState = MutableStateFlow(AudioRecord.STATE_UNINITIALIZED)

    /** AudioRecord.state（INITIALIZED/UNINITIALIZED） */
    val audioState: StateFlow<Int> = _audioState.asStateFlow()

    private val _audioSourceUsed = MutableStateFlow(Int.MIN_VALUE)

    /** 实际使用的 AudioSource（例如 MIC/VOICE_RECOGNITION） */
    val audioSourceUsed: StateFlow<Int> = _audioSourceUsed.asStateFlow()

    private val _lastReadError = MutableStateFlow(0)

    /** 最近一次 read() 的错误码（0 表示无错误；负数一般表示 ERROR_*） */
    val lastReadError: StateFlow<Int> = _lastReadError.asStateFlow()

    private val _engineError = MutableStateFlow<String?>(null)

    /** 引擎错误信息（用于直接在界面提示用户） */
    val engineError: StateFlow<String?> = _engineError.asStateFlow()

    private val _filterGain = MutableStateFlow(1f)

    /** 手动滤波增益（autoGain 关闭时使用；或者作为 autoGain 的额外倍率） */
    val filterGain: StateFlow<Float> = _filterGain.asStateFlow()

    // 每个滤波器独立的“阶数”选择（用户可选 1-8）
    private val _lowPassOrder = MutableStateFlow(1)  // 默认低通 1 阶
    val lowPassOrder: StateFlow<Int> = _lowPassOrder.asStateFlow()

    private val _highPassOrder = MutableStateFlow(1) // 默认高通 1 阶
    val highPassOrder: StateFlow<Int> = _highPassOrder.asStateFlow()

    fun setLowPassOrder(order: Int) {
        _lowPassOrder.value = order.coerceIn(1, 8)
    }

    fun setHighPassOrder(order: Int) {
        _highPassOrder.value = order.coerceIn(1, 8)
    }

    fun setLowPassInverseOrder(order: Int) {
        _lowPassInverseOrder.value = order.coerceIn(1, 8)
    }

    fun setHighPassInverseOrder(order: Int) {
        _highPassInverseOrder.value = order.coerceIn(1, 8)
    }

    fun toggleLowPassInverse(enabled: Boolean) {
        _lowPassInverseEnabled.value = enabled
    }

    fun toggleHighPassInverse(enabled: Boolean) {
        _highPassInverseEnabled.value = enabled
    }

    private val _useTestSignal = MutableStateFlow(false)
    val useTestSignal: StateFlow<Boolean> = _useTestSignal.asStateFlow()

    enum class TestSignalPreset(
        @StringRes
        val labelResId: Int,
        val carrierMultiple: Float = 0f,
        val modulationAmp: Float = 0f,
    ) {
        SPWM_1P(R.string.test_signal_spwm_1p, 3f, 2.5f),
        REC_5P(R.string.test_signal_5p),
        W7(R.string.test_signal_w7),
    }

    private val _testSignalPreset = MutableStateFlow(TestSignalPreset.SPWM_1P)
    val testSignalPreset: StateFlow<TestSignalPreset> = _testSignalPreset.asStateFlow()

    private val _useImportedSignal = MutableStateFlow(false)
    val useImportedSignal: StateFlow<Boolean> = _useImportedSignal.asStateFlow()

    private val _importedAudioLabel = MutableStateFlow<String?>(null)
    val importedAudioLabel: StateFlow<String?> = _importedAudioLabel.asStateFlow()

    private val _isImportingAudio = MutableStateFlow(false)
    val isImportingAudio: StateFlow<Boolean> = _isImportingAudio.asStateFlow()

    private val _importProgress = MutableStateFlow(0f)
    val importProgress: StateFlow<Float> = _importProgress.asStateFlow()

    private val _importResultMessage = MutableStateFlow<String?>(null)
    val importResultMessage: StateFlow<String?> = _importResultMessage.asStateFlow()

    private val _importedSignalPaused = MutableStateFlow(false)
    val importedSignalPaused: StateFlow<Boolean> = _importedSignalPaused.asStateFlow()

    private val _importedPlaybackPositionMs = MutableStateFlow(0L)
    val importedPlaybackPositionMs: StateFlow<Long> = _importedPlaybackPositionMs.asStateFlow()

    private val _importedPlaybackDurationMs = MutableStateFlow(0L)
    val importedPlaybackDurationMs: StateFlow<Long> = _importedPlaybackDurationMs.asStateFlow()

    // ===== EQ (Parametric) =====
    enum class EqBandType { PEAK, LOW_SHELF, HIGH_SHELF }

    data class EqBand(
        val id: Int,
        val label: String,
        val type: EqBandType = EqBandType.PEAK,
        val enabled: Boolean = false,
        val freqHz: Float = 1000f,
        val gainDb: Float = 0f,
        val q: Float = DEFAULT_EQ_Q,
    )

    private val _eqEnabled = MutableStateFlow(true)
    val eqEnabled: StateFlow<Boolean> = _eqEnabled.asStateFlow()

    private val _eqGainLimitDb = MutableStateFlow(DEFAULT_EQ_GAIN_LIMIT_DB)
    val eqGainLimitDb: StateFlow<Float> = _eqGainLimitDb.asStateFlow()

    private val _eqBands = MutableStateFlow(
        listOf(
            // Keep original 4-band EQ layout (do not change defaults)
            EqBand(
                id = 0,
                label = "1",
                type = EqBandType.LOW_SHELF,
                enabled = true,
                freqHz = 200f,
                gainDb = 0f,
                q = 0.3f
            ),
            EqBand(id = 1, label = "2", type = EqBandType.PEAK, enabled = true, freqHz = 800f, gainDb = 0f, q = 0.5f),
            EqBand(id = 2, label = "3", type = EqBandType.PEAK, enabled = true, freqHz = 2000f, gainDb = 0f, q = 0.5f),
            EqBand(
                id = 3,
                label = "4",
                type = EqBandType.HIGH_SHELF,
                enabled = true,
                freqHz = 5000f,
                gainDb = 0f,
                q = 0.3f
            ),
        )
    )
    val eqBands: StateFlow<List<EqBand>> = _eqBands.asStateFlow()

    fun setEqEnabled(enabled: Boolean) {
        _eqEnabled.value = enabled
    }

    fun setEqBandEnabled(id: Int, enabled: Boolean) {
        _eqBands.update { list -> list.map { if (it.id == id) it.copy(enabled = enabled) else it } }
    }

    fun setEqBandFreq(id: Int, freqHz: Float) {
        _eqBands.update { list -> list.map { if (it.id == id) it.copy(freqHz = freqHz) else it } }
    }

    /** 重置某一段 EQ 的频率为默认值（不会改启用状态/增益/Q）。 */
    fun resetEqBandFreq(id: Int) {
        val defaultFreq = when (id) {
            0 -> 200f
            1 -> 800f
            2 -> 2000f
            3 -> 5000f
            else -> 1000f
        }
        setEqBandFreq(id, defaultFreq)
    }

    fun setEqBandGainDb(id: Int, gainDb: Float) {
        val limitDb = _eqGainLimitDb.value
        _eqBands.update { list ->
            list.map { band ->
                if (band.id != id) band
                else band.copy(gainDb = gainDb.coerceIn(-limitDb, limitDb))
            }
        }
    }

    fun updateEqGainLimitDb(valueDb: Float) {
        val limitDb = clampEqGainLimitDb(valueDb)
        _eqGainLimitDb.value = limitDb
        _eqBands.update { bands ->
            bands.map { band -> band.copy(gainDb = band.gainDb.coerceIn(-limitDb, limitDb)) }
        }
        persistAppSettings()
    }

    fun setEqBandQ(id: Int, q: Float) {
        _eqBands.update { list ->
            list.map { band ->
                if (band.id != id) band
                else band.copy(q = q.coerceIn(0.2f, 6f))
            }
        }
    }

    fun setEqBandType(id: Int, type: EqBandType) {
        _eqBands.update { list ->
            list.map { band ->
                if (band.id == id) {
                    band.copy(type = type)
                } else band
            }
        }
    }

    fun resetEq() {
        _eqEnabled.value = true
        _eqBands.value = _eqBands.value.map { band ->
            when (band.id) {
                0 -> band.copy(type = EqBandType.LOW_SHELF, enabled = true, freqHz = 200f, gainDb = 0f, q = 0.3f)
                1 -> band.copy(type = EqBandType.PEAK, enabled = true, freqHz = 800f, gainDb = 0f, q = 0.6f)
                2 -> band.copy(type = EqBandType.PEAK, enabled = true, freqHz = 2000f, gainDb = 0f, q = 0.6f)
                3 -> band.copy(type = EqBandType.HIGH_SHELF, enabled = true, freqHz = 5000f, gainDb = 0f, q = 0.3f)
                else -> band.copy(enabled = true, gainDb = 0f, q = DEFAULT_EQ_Q)
            }
        }
    }

    // ===== Filtered recording (PCM -> filter -> AAC -> M4A) =====

    private var currentRecordingPath: String? = null
    @Volatile
    private var recordingMuxer: MediaMuxer? = null
    @Volatile
    private var recordingCodec: MediaCodec? = null
    private var recordingTrackIndex: Int = -1
    private var recordingMuxerStarted: Boolean = false
    private var recordingPtsUs: Long = 0L

    // WAV (raw PCM) recording
    @Volatile
    private var wavOut: java.io.RandomAccessFile? = null
    private var wavDataBytes: Long = 0L
    private var wavSampleRate: Int = 44100
    private var recordingActiveSampleRateHz: Int = 44100
    private var recordingDownsampleBuffer = ShortArray(0)
    private var recordingPcmBytesBuffer = ByteArray(0)
    private var pendingRelativeRecordingPath: String? = null
    private var lastRecordingUsedAbsoluteCustomPath: Boolean = false

    // Serializes capture writes, encoder teardown, and the next recording start.
    private val recordingLifecycleLock = Any()
    @Volatile
    private var recordingFinalizing = false

    // stopRecording 时的后台收尾任务，避免 UI 卡死
    @Volatile
    private var recordingStopJob: Job? = null

    private fun launchReservedRecordingFinalization() {
        recordingStopJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                stopRecordingInternalBlocking()
            } finally {
                synchronized(recordingLifecycleLock) {
                    recordingFinalizing = false
                }
                recordingStopJob = null
            }
        }
    }

    private fun requestRecordingFinalization(markRecordingStopped: Boolean = false) {
        val shouldFinalize = synchronized(recordingLifecycleLock) {
            if (markRecordingStopped) _isRecording.value = false
            if (recordingFinalizing) {
                false
            } else {
                recordingFinalizing = true
                true
            }
        }
        if (shouldFinalize) launchReservedRecordingFinalization()
    }

    private var monitorTrack: AudioTrack? = null

    private val playbackController = Media3AudioPlaybackController(
        scope = viewModelScope,
        isRecording = { _isRecording.value },
        reportError = { _engineError.value = it },
    )
    private val _playingId = playbackController.playingId
    val playingId: StateFlow<String?> = _playingId
    val playbackPositionMs: StateFlow<Long> = playbackController.playbackPositionMs
    val playbackDurationMs: StateFlow<Long> = playbackController.playbackDurationMs
    val isSeeking: StateFlow<Boolean> = playbackController.isSeeking

    // ===== Debug: track who last wrote key UI params (to diagnose 'value snaps back') =====
    private val _lastWindowWriteSource = MutableStateFlow("init")
    val lastWindowWriteSource: StateFlow<String> = _lastWindowWriteSource.asStateFlow()

    private val _lastAmpWriteSource = MutableStateFlow("init")
    val lastAmpWriteSource: StateFlow<String> = _lastAmpWriteSource.asStateFlow()

    // ===== UI actions / setters (MainActivity 依赖) =====
    fun toggleLowPass(enabled: Boolean) {
        _lowPassEnabled.value = enabled
    }

    fun updateLowPassSlider(value: Float) {
        val cutoff = safeLowPassCutoffHz(value, 600f)
        _lowPassCutoff.value = cutoff
        _lowPassStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[0] = cutoff }
        }
    }

    fun updateLowPassStageCutoff(stageIndex: Int, value: Float) {
        if (stageIndex !in 0 until 8) return
        val cutoff = if (stageIndex == 0) {
            safeLowPassCutoffHz(value, 600f)
        } else {
            value.coerceIn(600f, 30001f)
        }
        _lowPassStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[stageIndex] = cutoff }
        }
        if (stageIndex == 0) _lowPassCutoff.value = cutoff
    }

    fun toggleHighPass(enabled: Boolean) {
        _highPassEnabled.value = enabled
    }

    fun updateHighPassSlider(value: Float) {
        _highPassCutoff.value = value
        _highPassStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[0] = value }
        }
    }

    fun updateHighPassStageCutoff(stageIndex: Int, value: Float) {
        if (stageIndex !in 0 until 8) return
        val cutoff = value.coerceIn(20f, 10000f)
        _highPassStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[stageIndex] = cutoff }
        }
        if (stageIndex == 0) _highPassCutoff.value = cutoff
    }

    fun updateLowPassInverseCutoff(stageIndex: Int, value: Float) {
        if (stageIndex !in 0 until 8) return
        val cutoff = if (stageIndex == 0) {
            safeLowPassCutoffHz(value, 100f)
        } else {
            value.coerceIn(100f, 30000f)
        }
        _lowPassInverseStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[stageIndex] = cutoff }
        }
        if (stageIndex == 0) _lowPassInverseCutoff.value = cutoff
    }

    fun updateHighPassInverseCutoff(stageIndex: Int, value: Float) {
        if (stageIndex !in 0 until 8) return
        val cutoff = value.coerceIn(20f, 10000f)
        _highPassInverseStageCutoffs.update { cutoffs ->
            cutoffs.toMutableList().also { it[stageIndex] = cutoff }
        }
        if (stageIndex == 0) _highPassInverseCutoff.value = cutoff
    }

    fun updateTimeSlider(value: Float) {
        if(options.value.timebase) configure(options.value.copy(timebase=false))
        if(frozen!=null) review(frame.value.offset ?: 0f,value)
        _lastWindowWriteSource.value = "ui"
        _windowMs.value = value
        // 不清空 _triggeredWindow — 时间窗改变时由 trigger 处理循环自然刷新
        // 但立即触发一次重新提取（如果有有效的 trigger 结果缓存）
        _pendingTimeWindowUpdate.value = true
    }

    fun updateAmpSlider(value: Float) {
        _lastAmpWriteSource.value = "ui"
        _ampScale.value = value
    }

    fun updateFilterGain(value: Float) {
        _filterGain.value = value
    }

    fun updateInverseGainLimitDb(valueDb: Float) {
        _inverseGainLimitDb.value = clampInverseGainLimitDb(valueDb)
    }

    fun setTestSignalPreset(preset: TestSignalPreset) {
        if (_testSignalPreset.value == preset) return
        _testSignalPreset.value = preset
        if (_useTestSignal.value) resetTriggerPipeline()
    }

    fun toggleVvvfTestSignal() {
        val next = !_useTestSignal.value
        _useTestSignal.value = next

        if (next) {
            // 切到测试波形：停止采集/监听/录音/播放，并启动测试协程
            stopPlayback()
            monitorTrack?.let {
                try {
                    it.release()
                } catch (_: Throwable) {
                }
            }
            monitorTrack = null
            stopImportedSignalInput()
            stopEngine()
            startVvvfTestJob()
        } else {
            stopVvvfTestJob()
        }
    }

    fun importAudioAsInput(context: Context, uri: Uri) {
        if (_isImportingAudio.value) return
        Log.i("WaveStudio", "Prepare to import audio: $uri")
        _isImportingAudio.value = true
        _importProgress.value = 0f
        _importResultMessage.value = null
        // 使用传入的 context（已被 attachBaseContext 包装语言），不能用 applicationContext
        val ctx = context
        importJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                val decoded = decodeAudioToMonoTempPcm(
                    context, uri,
                    onProgress = { progress -> _importProgress.value = progress },
                    shouldCancel = { !isActive }
                )
                _importProgress.value = 1f
                if (!decoded.pcmFile.exists() || decoded.pcmFile.length() < 2L) {
                    val failMsg =
                        ctx.getString(R.string.import_audio_failed_prefix) + ctx.getString(R.string.preset_import_failed_empty)
                    _engineError.value = failMsg
                    _importResultMessage.value = failMsg
                    clearImportedSignalData(decoded)
                    return@launch
                }

                _engineError.value = null
                stopPlayback()
                if (_isRecording.value) stopRecording()
                stopVvvfTestJob()
                _useTestSignal.value = false
                // 支持"导入中替换导入"：先显式停掉旧的导入协程，避免 startImportedSignalJob 被 guard 掉。
                stopImportedSignalInput()
                stopEngine()

                importedSignalData = decoded
                _importedAudioLabel.value = decoded.label
                _importedSignalPaused.value = false
                _importedPlaybackPositionMs.value = 0L
                _importedPlaybackDurationMs.value = (
                        (decoded.pcmFile.length().coerceAtLeast(0L) / 2L) * 1000L / decoded.sampleRate.coerceAtLeast(1)
                        ).coerceAtLeast(1L)
                _useImportedSignal.value = true
                _isRunning.value = true
                startImportedSignalJob()
                Log.i("WaveStudio", "Import audio success: ${decoded.label ?: "unknown"}")
                _importResultMessage.value = ctx.getString(R.string.import_audio_success_prefix) + (decoded.label ?: "")
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) {
                    // 用户主动取消：显示取消提示，不报错
                    _engineError.value = null
                    _importResultMessage.value = ctx.getString(R.string.import_audio_cancelled)
                } else {
                    val failMsg =
                        ctx.getString(R.string.import_audio_failed_prefix) + (t.message ?: t.javaClass.simpleName)
                    _engineError.value = failMsg
                    _importResultMessage.value = failMsg
                }
            } finally {
                _isImportingAudio.value = false
                importJob = null
            }
        }
    }

    fun clearImportResultMessage() {
        _importResultMessage.value = null
    }

    fun cancelImport() {
        importJob?.cancel()
        importJob = null
    }

    fun stopImportedSignalInput() {
        if(_useImportedSignal.value){streamNow=null;frozen=null;frame.value=ScopeFrame()}
        _useImportedSignal.value = false
        _importedSignalPaused.value = false
        importedSeekRequestBytes = null
        _importedPlaybackPositionMs.value = 0L
        _importedPlaybackDurationMs.value = 0L
        stopImportedSignalJob()
        resetTriggerPipeline()
        if (_isRecording.value) stopRecording()
        monitorTrack?.let {
            try {
                it.pause()
            } catch (_: Throwable) {
            }
            try {
                it.flush()
            } catch (_: Throwable) {
            }
            try {
                it.release()
            } catch (_: Throwable) {
            }
        }
        monitorTrack = null
        _isRunning.value = false
        _audioInputAlive.value = false
        _lastReadSamples.value = 0
        _lastMaxAbsPcm.value = 0
        clearImportedSignalData(importedSignalData)
        importedSignalData = null
    }

    fun toggleImportedSignalPause() {
        if (!_useImportedSignal.value) return
        _importedSignalPaused.value = !_importedSignalPaused.value
    }

    @SuppressLint("SuspiciousIndentation")
    fun startEngine(context: Context, local:Boolean=false) {
        if (_isRunning.value) return

        _engineError.value = null
        resetWaveformPublishStats()

        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            _engineError.value = "未授予麦克风权限（RECORD_AUDIO）"
            return
        }

        try {
            val preferred=if(local) routes.devices(true).firstOrNull{it.type==android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC} else routes.selected(true)
            if(!local && preferred==null) when(routes.prefs.getInt("missing",2)){
                0->{_engineError.value="请连接拾音器"; return}
                1->{startEngine(context,true); if(_isRunning.value)_engineError.value="未连接拾音器，使用本机"; return}
                2->{routes.ask.value=true; return}
                else->{startEngine(context,true); return}
            }
            val requestedRate = _recordingSampleRate.value
            val preferredRates = buildList {
                add(requestedRate)
                listOf(48000, 44100, 32000, 24000, 22050).forEach {
                    if (!contains(it)) add(it)
                }
            }

            // 某些机型/模拟器 MIC 会初始化失败，做一个 fallback
            val sources = listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            )

            var record: AudioRecord? = null
            var chosenSource: Int? = null
            var chosenRate: Int? = null
            var chosenBufferBytes: Int? = null
            var lastMinBufError: Int? = null
            rateLoop@ for (rate in preferredRates) {
                val minBuf = AudioRecord.getMinBufferSize(rate, channelConfig, audioFormat)
                if (minBuf <= 0) {
                    lastMinBufError = minBuf
                    continue
                }

                // 用更小的采集 block（~20ms）来降低处理尖峰带来的 AudioTrack underrun（噼啪响常见原因）
                val targetBlockBytes = (rate / 50) * 2 // 20ms, mono 16bit
                val bufferSizeInBytes = max(minBuf, targetBlockBytes)

                for (src in sources) {
                    val r = AudioRecord(
                        src,
                        rate,
                        channelConfig,
                        audioFormat,
                        bufferSizeInBytes
                    )
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        record = r
                        chosenSource = src
                        chosenRate = rate
                        chosenBufferBytes = bufferSizeInBytes
                        break@rateLoop
                    }
                    r.release()
                }
            }
            if (record == null) {
                _audioInitOk.value = false
                _audioState.value = AudioRecord.STATE_UNINITIALIZED
                _audioRecordingState.value = AudioRecord.RECORDSTATE_STOPPED
                _audioSourceUsed.value = Int.MIN_VALUE
                _engineError.value = if (lastMinBufError != null) {
                    "AudioRecord 初始化失败（getMinBufferSize=$lastMinBufError）"
                } else {
                    "AudioRecord 初始化失败（state != INITIALIZED）"
                }
                Log.e("WaveStudio", "AudioRecord init failed for all sources")
                return
            }

            sampleRate = chosenRate ?: requestedRate
            monitorRecordFilter = RtBiquadCascade(sampleRate)
            resetTriggerPipeline()
            val captureBufferBytes = chosenBufferBytes ?: return
            val monitorTargetBlockBytes = (sampleRate / 50) * 2 // 20ms, mono 16bit
            if (requestedRate != sampleRate) {
                _engineError.value = "设备不支持 ${requestedRate}Hz，已自动切换到 ${sampleRate}Hz"
            } else {
                _engineError.value = null
            }

            _audioInitOk.value = true
            _audioState.value = record.state
            _audioRecordingState.value = record.recordingState
            _audioSourceUsed.value = chosenSource ?: Int.MIN_VALUE

            audioRecord = record
            routes.attach(record,preferred)
            record.startRecording()
            routes.checkInput(record)
            if(preferred!=null && routes.external(preferred) && record.routedDevice?.id!=preferred.id && routes.prefs.getBoolean("lock",true)){
                _engineError.value="拾音器路由未生效，已停止采集"
                stopEngine()
                return
            }

            _audioRecordingState.value = record.recordingState

            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                _engineError.value = "startRecording() 后仍未进入 RECORDING（recState=${record.recordingState}）"
                Log.e(
                    "WaveStudio",
                    "startRecording did not enter RECORDSTATE_RECORDING; state=${record.state}, recState=${record.recordingState}"
                )
            }

            Log.i(
                "WaveStudio",
                "AudioRecord started: src=$chosenSource, sr=$sampleRate, bufBytes=${chosenBufferBytes ?: -1}, state=${record.state}, recState=${record.recordingState}"
            )

            _isRunning.value = true

            // 重置诊断
            _audioInputAlive.value = false
            _lastReadSamples.value = 0
            _lastMaxAbsPcm.value = 0
            _lastReadError.value = 0

            // 用 ring buffer，避免每帧都做 List 拼接
            captureJob = viewModelScope.launch(Dispatchers.Default) {
                // 尽量把采集线程提到更高优先级（防止被系统调度导致周期性 underrun）
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Throwable) {
                }

                val shortBuf = ShortArray(captureBufferBytes / 2)
                val readBlockSamples = (sampleRate / 50).coerceAtLeast(64).coerceAtMost(shortBuf.size)

                // 监听输出：尽量低延迟
                fun ensureMonitorStarted(): AudioTrack? {
                    if (!_isMonitoring.value) {
                        monitorTrack?.let {
                            try {
                                it.pause()
                            } catch (_: Throwable) {
                            }
                            try {
                                it.flush()
                            } catch (_: Throwable) {
                            }
                            try {
                                it.release()
                            } catch (_: Throwable) {
                            }
                        }
                        monitorTrack = null
                        return null
                    }
                    if (monitorTrack != null) return monitorTrack

                    val minOut = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minOut <= 0) return null

                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    val format = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()

                    // 给监听更大的缓冲避免噼啪（underrun）；minOut 通常偏小
                    val outBufferBytes = max(minOut * 4, monitorTargetBlockBytes * 4)
                    val track = AudioTrack(
                        attrs,
                        format,
                        outBufferBytes,
                        AudioTrack.MODE_STREAM,
                        AudioManager.AUDIO_SESSION_ID_GENERATE
                    )
                    try {
                        routes.attach(track)
                        track.play()
                    } catch (_: Throwable) {
                    }
                    monitorTrack = track
                    return track
                }

                // 预分配滤波 block 的 float 缓冲，避免每次都 new ArrayList (会造成 GC，形成周期性噼啪)
                val inBlock = FloatArray(shortBuf.size)
                val filteredBlock = FloatArray(shortBuf.size)
                var filteredOutShort: ShortArray? = null
                val monitorSilence = ShortArray(shortBuf.size)

                val stream = newStream()
                var lastNonZeroAt = 0L
                var consecutiveZeroReads = 0
                var lastDiagPublishAt = 0L
                var lastPublishedRead = 0
                var lastPublishedMaxAbs = 0
                var lastPublishedAlive = false
                var lastLogAt = 0L
                var lastUiUpdateAt = 0L
                fun publishCaptureDiagnostics(readSamples: Int, maxAbs: Int, alive: Boolean, force: Boolean = false) {
                    val now = SystemClock.elapsedRealtime()
                    val significantChange =
                        alive != lastPublishedAlive ||
                                readSamples != lastPublishedRead ||
                                kotlin.math.abs(maxAbs - lastPublishedMaxAbs) >= 512
                    val publishIntervalMs = currentPublishIntervalMs()
                    val shouldPublish = force ||
                            alive != lastPublishedAlive ||
                            (significantChange && now - lastDiagPublishAt >= publishIntervalMs)
                    if (!shouldPublish) return

                    lastDiagPublishAt = now
                    lastPublishedRead = readSamples
                    lastPublishedMaxAbs = maxAbs
                    lastPublishedAlive = alive

                    _lastReadSamples.value = readSamples
                    _lastMaxAbsPcm.value = maxAbs
                    _audioInputAlive.value = alive
                }

                while (isActive && _isRunning.value) {
                    val read = record.read(shortBuf, 0, readBlockSamples)

                    // 诊断节流输出：每 2s 打一次
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLogAt >= 2000L) {
                        lastLogAt = now
                        Log.i(
                            "WaveStudio",
                            "capture: read=$read err=${_lastReadError.value} state=${record.state} recState=${record.recordingState}"
                        )
                    }

                    // read() 可能返回 ERROR_INVALID_OPERATION / ERROR_BAD_VALUE
                    if (read <= 0) {
                        val alive = (SystemClock.elapsedRealtime() - lastNonZeroAt) <= 300L
                        publishCaptureDiagnostics(read, 0, alive, force = read < 0)

                        if (read == 0) {
                            consecutiveZeroReads++
                            // 某些环境会卡在 0：连续 1s 都是 0，就认为采集卡死
                            if (consecutiveZeroReads >= 10) {
                                _engineError.value =
                                    "AudioRecord.read() 连续返回 0：可能是模拟器无麦克风输入或麦克风被占用"
                                Log.e("WaveStudio", "AudioRecord.read() stuck at 0; stopping engine")
                                _isRunning.value = false
                                break
                            }
                        } else {
                            consecutiveZeroReads = 0
                        }

                        // 如果是明显错误，直接停止，避免“按钮没反应”
                        if (read < 0) {
                            _lastReadError.value = read
                            _engineError.value = "AudioRecord.read() 错误：$read"
                            _isRunning.value = false
                            break
                        }
                        continue
                    }

                    consecutiveZeroReads = 0

                    // ===== 监听/录音共享：把当前 block 做滤波（用于监听输出 + 写入录音） =====
                    val shouldOutputFilteredPcm =
                        _isMonitoring.value
                    var filteredBlockReady = false
                    try {
                        // The filter is a stream processor, not a UI snapshot processor.
                        // Run every captured block so monitor/record toggles cannot change the
                        // Trigger input or reprocess overlapping history with stale IIR state.
                        for (i in 0 until read) {
                            inBlock[i] = (shortBuf[i] / 32768f).coerceIn(-1f, 1f)
                        }
                        monitorRecordFilter.update(
                            sampleRate = sampleRate,
                            lowPassEnabled = lowPassEnabled.value,
                            lowPassCutoffHz = lowPassCutoff.value,
                            lowPassOrder = lowPassOrder.value,
                            lowPassStageCutoffsHz = lowPassStageCutoffs.value,
                            highPassEnabled = highPassEnabled.value,
                            highPassCutoffHz = highPassCutoff.value,
                            highPassOrder = highPassOrder.value,
                            highPassStageCutoffsHz = highPassStageCutoffs.value,
                            lowPassInverseEnabled = lowPassInverseEnabled.value,
                            lowPassInverseCutoffHz = lowPassInverseCutoff.value,
                            lowPassInverseOrder = lowPassInverseOrder.value,
                            lowPassInverseStageCutoffsHz = lowPassInverseStageCutoffs.value,
                            highPassInverseEnabled = highPassInverseEnabled.value,
                            highPassInverseCutoffHz = highPassInverseCutoff.value,
                            highPassInverseOrder = highPassInverseOrder.value,
                            highPassInverseStageCutoffsHz = highPassInverseStageCutoffs.value,
                            inverseGainLimitDb = inverseGainLimitDb.value,
                            filterGain = filterGain.value,
                            eqEnabled = eqEnabled.value,
                            eqBands = eqBands.value,
                            globalHighPassEnabled = _globalHighPassEnabled.value,
                            globalHighPassCutoffHz = _globalHighPassCutoff.value,
                        )
                        monitorRecordFilter.process(inBlock, filteredBlock, read)
                        spectrumConsumer?.ingest(filteredBlock, read, sampleRate)
                        filteredBlockReady = true

                        if (shouldOutputFilteredPcm) {
                            if (filteredOutShort == null || filteredOutShort.size < read) {
                                filteredOutShort = ShortArray(read)
                            }
                            val outShort = filteredOutShort

                            for (i in 0 until read) {
                                val v = filteredBlock[i].coerceIn(-1f, 1f)
                                outShort[i] = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            }
                        } else {
                            filteredOutShort = null
                        }
                    } catch (_: Throwable) {
                        filteredOutShort = null
                    }

                    // 监听：尽早写 PCM 到 AudioTrack（减少延迟、避免后面处理阻塞）
                    val track = ensureMonitorStarted()
                    if (track != null) {
                        try {
                            // 监听：强制使用滤波后的数据（如果滤波失败，则静音这一帧，避免“回退原始”造成听感错乱）
                            val out = filteredOutShort
                            val pcm = out ?: monitorSilence
                            var offset = 0
                            while (offset < read) {
                                val written = track.write(pcm, offset, read - offset, AudioTrack.WRITE_NON_BLOCKING)
                                if (written > 0) {
                                    offset += written
                                } else if (written == 0) {
                                    break
                                } else {
                                    throw IllegalStateException("AudioTrack.write failed: $written")
                                }
                            }
                        } catch (_: Throwable) {
                            try {
                                track.release()
                            } catch (_: Throwable) {
                            }
                            monitorTrack = null
                        }
                    }

                    var maxAbs = 0
                    for (i in 0 until read) {
                        val v = abs(shortBuf[i].toInt())
                        if (v > maxAbs) maxAbs = v
                    }
                    if (maxAbs > 0) {
                        lastNonZeroAt = SystemClock.elapsedRealtime()
                    }
                    val alive = (SystemClock.elapsedRealtime() - lastNonZeroAt) <= 300L
                    publishCaptureDiagnostics(read, maxAbs, alive)

                    if(filteredBlockReady) feedStudio(stream,inBlock,filteredBlock,read)
                }
                if(isActive && !_isRunning.value && audioRecord===record){
                    viewModelScope.launch { if(audioRecord===record)stopEngine() }
                }
            }
        } catch (t: Throwable) {
            _engineError.value = "启动录音失败：${t.message}"
            Log.e("WaveStudio", "startEngine failed", t)
            stopEngine()
        }
    }

    private var testJob: Job? = null
    private var cachedTestAudioSamples: FloatArray? = null
    private var wavTestSignalSampleRate: Int = 0
    private var importedSignalJob: Job? = null
    private var importJob: Job? = null
    private var importedSignalData: ImportedAudioData? = null
    @Volatile
    private var importedSeekRequestBytes: Long? = null

    private data class ImportedAudioData(
        val sampleRate: Int,
        val pcmFile: File,
        val label: String,
    )

    private fun clearImportedSignalData(data: ImportedAudioData?) {
        val file = data?.pcmFile ?: return
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }

    /** Load cached WAV test signal from res/raw, parse 16-bit mono PCM into -1..1 floats */
    private fun loadWavTestSignal(): FloatArray? {
        cachedTestAudioSamples?.let { return it }
        try {
            val app = getApplication<Application>()
            val rawResId = when (_testSignalPreset.value) {
                TestSignalPreset.W7 -> R.raw.test_signal_w7
                else -> R.raw.test_signal_5p
            }
            val inputStream = app.resources.openRawResource(rawResId)
            val rawBytes = inputStream.readBytes()
            inputStream.close()
            if (rawBytes.size < 44) return null
            // Parse WAV header: sample rate at byte 24 (4 bytes LE), data size at byte 40 (4 bytes LE)
            val formatTag = (rawBytes[20].toInt() and 0xFF)
                .or((rawBytes[21].toInt() and 0xFF) shl 8)
            val sampleRate = (rawBytes[24].toInt() and 0xFF)
                .or((rawBytes[25].toInt() and 0xFF) shl 8)
                .or((rawBytes[26].toInt() and 0xFF) shl 16)
                .or((rawBytes[27].toInt() and 0xFF) shl 24)
            wavTestSignalSampleRate = sampleRate
            val bitsPerSample = (rawBytes[34].toInt() and 0xFF)
                .or((rawBytes[35].toInt() and 0xFF) shl 8)
            val dataSize = (rawBytes[40].toInt() and 0xFF)
                .or((rawBytes[41].toInt() and 0xFF) shl 8)
                .or((rawBytes[42].toInt() and 0xFF) shl 16)
                .or((rawBytes[43].toInt() and 0xFF) shl 24)
            val offset = 44
            val samples: FloatArray
            if (formatTag == 3) {
                // WAVE_FORMAT_IEEE_FLOAT: 32-bit float
                val sampleCount = dataSize / 4
                samples = FloatArray(sampleCount)
                for (i in 0 until sampleCount) {
                    val bits = (rawBytes[offset + i * 4].toInt() and 0xFF)
                        .or((rawBytes[offset + i * 4 + 1].toInt() and 0xFF) shl 8)
                        .or((rawBytes[offset + i * 4 + 2].toInt() and 0xFF) shl 16)
                        .or((rawBytes[offset + i * 4 + 3].toInt() and 0xFF) shl 24)
                    samples[i] = Float.fromBits(bits)
                }
            } else {
                // WAVE_FORMAT_PCM: assume 16-bit mono
                val sampleCount = dataSize / 2
                samples = FloatArray(sampleCount)
                for (i in 0 until sampleCount) {
                    val lo = rawBytes[offset + i * 2].toInt() and 0xFF
                    val hi = rawBytes[offset + i * 2 + 1].toInt() and 0xFF
                    val pcm16 = (hi shl 8 or lo).toShort().toInt()
                    samples[i] = pcm16 / 32767f
                }
            }
            cachedTestAudioSamples = samples
            return samples
        } catch (e: Exception) {
            Log.e("Oscope", "loadWavTestSignal failed", e)
            return null
        }
    }

    private fun startVvvfTestJob() {
        if (testJob != null) return
        resetWaveformPublishStats()
        testJob = viewModelScope.launch(Dispatchers.Default) {
            var cachedWavResampled: FloatArray? = null
            var lastWavPreset: TestSignalPreset? = null
            var wasWav = false
            var cycleOffset = 0L
            var spectrumPreviewKey: List<Any>? = null
            var spectrumPreviewSamples: FloatArray? = null

            while (isActive && _useTestSignal.value) {
                val window = _windowMs.value
                val displayTargetPoints = 512
                val immersiveTargetPoints = 512 * 3
                val analysisSpanMs = max(window * 2f, 100f)

                val samplesNeeded =
                    ((sampleRate * analysisSpanMs) / 1000f).roundToInt().coerceAtLeast(1)
                val isWav =
                    _testSignalPreset.value == TestSignalPreset.REC_5P || _testSignalPreset.value == TestSignalPreset.W7

                // Invalidate WAV caches when switching between different WAV presets (e.g. REC_5P ↔ W7)
                if (isWav && _testSignalPreset.value != lastWavPreset) {
                    cachedTestAudioSamples = null
                    cachedWavResampled = null
                    lastWavPreset = _testSignalPreset.value
                }

                // (Re)load resampled WAV cache only when entering WAV mode
                if (isWav && cachedWavResampled == null) {
                    val wavSamples = loadWavTestSignal()
                    val wavSampleRate = if (wavSamples != null) wavTestSignalSampleRate else sampleRate
                    cachedWavResampled = if (wavSamples != null && wavSampleRate != sampleRate) {
                        resampleLinearFloatArray(
                            wavSamples,
                            0,
                            wavSamples.size,
                            (wavSamples.size.toLong() * sampleRate / wavSampleRate).toInt()
                        )
                    } else {
                        wavSamples
                    }
                }
                if (!isWav) {
                    cachedWavResampled = null
                    lastWavPreset = null
                }

                // Reset cycle position when switching modes (SPWM↔WAV)
                if (isWav != wasWav) {
                    cycleOffset = 0
                    wasWav = isWav
                }

                val samples: FloatArray
                if (isWav && cachedWavResampled != null && cachedWavResampled!!.isNotEmpty()) {
                    val cache = cachedWavResampled!!
                    // Static display: always show from the beginning, never scroll
                    samples = FloatArray(samplesNeeded) { i ->
                        if (i < cache.size) cache[i] else 0f
                    }
                    cycleOffset = 0
                } else {
                    val preset = _testSignalPreset.value
                    samples = VvvfTestSignal.generateLineUv(
                        sampleRate = sampleRate,
                        windowMs = analysisSpanMs,
                        baseHz = 50f,
                        modulationAmp = preset.modulationAmp,
                        carrierMultiple = preset.carrierMultiple,
                    )
                }

                val rawList = samples.toList()
                val visibleWindowSamples = ((sampleRate * window) / 1000f).roundToInt().coerceIn(1, samplesNeeded)
                val visibleStart = (samplesNeeded - visibleWindowSamples).coerceAtLeast(0)
                val downRaw =
                    downsamplePeakFloatArray(samples, visibleStart, samples.size, targetPoints = displayTargetPoints)

                val filteredAll = applyFiltersBiquad(
                    input = rawList,
                    sampleRate = sampleRate,
                    lowPassEnabled = lowPassEnabled.value,
                    lowPassCutoffHz = lowPassCutoff.value,
                    highPassEnabled = highPassEnabled.value,
                    highPassCutoffHz = highPassCutoff.value
                )
                val downFiltered = downsamplePeak(
                    filteredAll.subList(visibleStart, filteredAll.size),
                    targetPoints = displayTargetPoints
                ).toFloatArray()
                val filteredArray = filteredAll.toFloatArray()
                spectrumConsumer?.let { consumer ->
                    // Independent analysis window: do not change the existing preview/trigger window.
                    val key = listOf(exportPreset().copy(windowMs = 0f, ampScale = 1f),
                        _testSignalPreset.value, sampleRate, _globalHighPassEnabled.value,
                        _globalHighPassCutoff.value, _eqGainLimitDb.value)
                    if (key != spectrumPreviewKey || spectrumPreviewSamples == null) {
                        val frameSize = SpectrumAnalysis.frameSize(sampleRate)
                        val spectrumRaw = if (isWav && cachedWavResampled != null) {
                            val source = cachedWavResampled
                            FloatArray(frameSize) { source.getOrElse(it) { 0f } }
                        } else {
                            val preset = _testSignalPreset.value
                            VvvfTestSignal.generateLineUv(
                                sampleRate = sampleRate,
                                windowMs = (frameSize + 1) * 1000f / sampleRate,
                                baseHz = 50f,
                                modulationAmp = preset.modulationAmp,
                                carrierMultiple = preset.carrierMultiple,
                            )
                        }
                        spectrumPreviewSamples = applyFiltersBiquad(
                            spectrumRaw.toList(), sampleRate, lowPassEnabled.value,
                            lowPassCutoff.value, highPassEnabled.value, highPassCutoff.value,
                        ).toFloatArray()
                        spectrumPreviewKey = key
                    }
                    consumer.preview(spectrumPreviewSamples!!, sampleRate)
                }
                val immersiveFiltered =
                    resampleLinearFloatArray(
                        filteredArray,
                        visibleStart,
                        filteredArray.size,
                        immersiveTargetPoints,
                    )

                _rawWaveform.value = downRaw
                _filteredWaveform.value = downFiltered
                _immersiveFilteredWaveform.value = immersiveFiltered
                _publishedWaveformSpanMs.value = window
                markWaveformPublished()

                publishTriggeredWindow(
                    signal = filteredArray,
                    sampleRateHz = sampleRate.toFloat(),
                    displayWindowSamples = visibleWindowSamples,
                    displayAlignmentPoints = displayTargetPoints,
                    globalBase = 0L,
                    fallbackWindow = downFiltered,
                    errorContext = "test signal",
                )

                val result=_triggerResult.value
                val start=if(result!=null && result.locked && result.anchorUsable)
                    (result.anchorIndex-(visibleWindowSamples*.2f).roundToInt()).coerceIn(0,visibleStart) else visibleStart
                val aligned=StudioScope.slice(samples,start,visibleWindowSamples)
                _rawWaveform.value=aligned
                val mIn=MeterAccumulator(true).also{it.add(samples,samples.size)}.read()
                val mOut=MeterAccumulator(false).also{it.add(filteredArray,filteredArray.size)}.read()
                frame.value=ScopeFrame(aligned,_triggeredWindow.value.takeIf{it.isNotEmpty()}?:downFiltered,mIn,mOut,
                    result?.takeIf{it.locked}?.freqHz,window,result=result)
                _audioInputAlive.value = true
                _lastReadSamples.value = samplesNeeded
                _lastMaxAbsPcm.value = if (isWav && cachedWavResampled != null) {
                    var maxAbs = 0
                    for (i in samples.indices) {
                        val pcm = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                        val a = kotlin.math.abs(pcm)
                        if (a > maxAbs) maxAbs = a
                    }
                    maxAbs
                } else {
                    32767
                }

                kotlinx.coroutines.delay(currentPublishIntervalMs())
            }
        }
    }

    private fun stopVvvfTestJob() {
        testJob?.cancel()
        testJob = null
        resetTriggerPipeline()
    }

    fun seekImportedSignalTo(positionMs: Long) {
        val totalMs = _importedPlaybackDurationMs.value.coerceAtLeast(1L)
        val posMs = positionMs.coerceIn(0L, totalMs)
        val sRate = importedSignalData?.sampleRate?.coerceAtLeast(8000) ?: return
        val posBytes = (posMs * sRate / 1000L) * 2L
        importedSeekRequestBytes = posBytes - (posBytes % 2L)
        _importedPlaybackPositionMs.value = posMs
    }

    private fun startImportedSignalJob() {
        if (importedSignalJob != null) return
        val data = importedSignalData ?: return
        resetWaveformPublishStats()
        importedSignalJob = viewModelScope.launch(Dispatchers.Default) {
            var raf: RandomAccessFile? = null
            try {
                val sourceFile = data.pcmFile
                val sourceBytes = sourceFile.length().coerceAtLeast(0L)
                if (!sourceFile.exists() || sourceBytes < 2L) {
                    _useImportedSignal.value = false
                    return@launch
                }

                raf = RandomAccessFile(sourceFile, "r")

                val importSampleRate = data.sampleRate.coerceAtLeast(8000)
                sampleRate = importSampleRate
                monitorRecordFilter = RtBiquadCascade(sampleRate)

                val totalAudioBytes = (sourceBytes - (sourceBytes % 2L)).coerceAtLeast(2L)
                val totalDurationMs = ((totalAudioBytes / 2L) * 1000L / sampleRate.coerceAtLeast(1)).coerceAtLeast(1L)
                _importedPlaybackDurationMs.value = totalDurationMs
                _importedPlaybackPositionMs.value = 0L

                var stream = newStream()
                val inBlock = FloatArray(max(64, sampleRate / 50))
                val filteredBlock = FloatArray(inBlock.size)
                var filteredOutShort: ShortArray? = null
                val monitorSilence = ShortArray(inBlock.size)

                fun ensureMonitorStarted(): AudioTrack? {
                    if (!_isMonitoring.value) {
                        monitorTrack?.let {
                            try {
                                it.pause()
                            } catch (_: Throwable) {
                            }
                            try {
                                it.flush()
                            } catch (_: Throwable) {
                            }
                            try {
                                it.release()
                            } catch (_: Throwable) {
                            }
                        }
                        monitorTrack = null
                        return null
                    }
                    if (monitorTrack != null) return monitorTrack

                    val minOut = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minOut <= 0) return null

                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    val format = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()

                    val monitorTargetBlockBytes = (sampleRate / 50) * 2
                    val outBufferBytes = max(minOut * 4, monitorTargetBlockBytes * 4)
                    val track = AudioTrack(
                        attrs,
                        format,
                        outBufferBytes,
                        AudioTrack.MODE_STREAM,
                        AudioManager.AUDIO_SESSION_ID_GENERATE
                    )
                    try {
                        routes.attach(track)
                        track.play()
                    } catch (_: Throwable) {
                    }
                    monitorTrack = track
                    return track
                }

                val chunkSize = inBlock.size
                val chunkDurationMs = (chunkSize * 1000L / sampleRate).coerceAtLeast(8L)
                val chunk = FloatArray(chunkSize)
                val chunkBytes = ByteArray(chunkSize * 2)
                var filePosBytes = 0L
                var streamDiscontinuity = false
                var seekReset=false
                var nextChunkAtMs = SystemClock.elapsedRealtime()

                fun fillChunkBytes(): Int {
                    val localRaf = raf ?: return 0
                    var filled = 0
                    while (filled < chunkBytes.size && isActive && _useImportedSignal.value) {
                        val seekReq = importedSeekRequestBytes
                        if (seekReq != null) {
                            filePosBytes = seekReq.coerceIn(0L, totalAudioBytes - 2L)
                            importedSeekRequestBytes = null
                            seekReset=true
                            streamDiscontinuity = true
                        }
                        if (filePosBytes >= totalAudioBytes) {
                            if (filled > 0) return filled - (filled % 2)
                            filePosBytes = 0L
                            streamDiscontinuity = true
                        }
                        localRaf.seek(filePosBytes)
                        val maxRead = minOf(
                            (totalAudioBytes - filePosBytes).toInt(),
                            chunkBytes.size - filled,
                        )
                        val read = localRaf.read(chunkBytes, filled, maxRead)
                        if (read <= 0) {
                            if (filled > 0) return filled - (filled % 2)
                            filePosBytes = 0L
                            streamDiscontinuity = true
                            continue
                        }
                        filled += read
                        filePosBytes += read.toLong()
                    }
                    return filled
                }

                fun publishImportedPosition() {
                    val durationBytes = totalAudioBytes.coerceAtLeast(2L)
                    val posBytes = (filePosBytes % durationBytes).coerceAtLeast(0L)
                    val posMs = ((posBytes / 2L) * 1000L / sampleRate.coerceAtLeast(1)).coerceIn(0L, totalDurationMs)
                    _importedPlaybackPositionMs.value = posMs
                }

                while (isActive && _useImportedSignal.value) {
                    if (_importedSignalPaused.value) {
                        _audioInputAlive.value = true
                        delay(50)
                        continue
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now < nextChunkAtMs) {
                        delay(nextChunkAtMs - now)
                    } else if (now - nextChunkAtMs > chunkDurationMs * 4L) {
                        // If processing was stalled, resync to avoid long-term drift bursts.
                        nextChunkAtMs = now
                    }

                    val bytesRead = fillChunkBytes()
                    if (bytesRead <= 0) break
                    val samplesRead = bytesRead / 2

                    if (streamDiscontinuity) {
                        monitorRecordFilter.resetState()
                        resetTriggerPipeline()
                        stream = if(seekReset)newStream() else StudioScope(stream.history).also{streamNow=it}
                        seekReset=false
                        streamDiscontinuity = false
                    }

                    publishImportedPosition()

                    for (i in 0 until samplesRead) {
                        val lo = chunkBytes[i * 2].toInt() and 0xFF
                        val hi = chunkBytes[i * 2 + 1].toInt()
                        val sample = ((hi shl 8) or lo).toShort().toInt()
                        chunk[i] = (sample / 32768f).coerceIn(-1f, 1f)
                    }

                    var maxAbs = 0
                    for (i in 0 until samplesRead) {
                        val absPcm = abs((chunk[i] * 32767f).toInt())
                        if (absPcm > maxAbs) maxAbs = absPcm
                    }
                    _audioInputAlive.value = maxAbs > 0
                    _lastReadSamples.value = samplesRead
                    _lastMaxAbsPcm.value = maxAbs

                    val shouldOutputFilteredPcm =
                        _isMonitoring.value
                    var filteredBlockReady = false
                    try {
                        for (i in 0 until samplesRead) {
                            inBlock[i] = chunk[i].coerceIn(-1f, 1f)
                        }
                        monitorRecordFilter.update(
                            sampleRate = sampleRate,
                            lowPassEnabled = lowPassEnabled.value,
                            lowPassCutoffHz = lowPassCutoff.value,
                            lowPassOrder = lowPassOrder.value,
                            lowPassStageCutoffsHz = lowPassStageCutoffs.value,
                            highPassEnabled = highPassEnabled.value,
                            highPassCutoffHz = highPassCutoff.value,
                            highPassOrder = highPassOrder.value,
                            highPassStageCutoffsHz = highPassStageCutoffs.value,
                            lowPassInverseEnabled = lowPassInverseEnabled.value,
                            lowPassInverseCutoffHz = lowPassInverseCutoff.value,
                            lowPassInverseOrder = lowPassInverseOrder.value,
                            lowPassInverseStageCutoffsHz = lowPassInverseStageCutoffs.value,
                            highPassInverseEnabled = highPassInverseEnabled.value,
                            highPassInverseCutoffHz = highPassInverseCutoff.value,
                            highPassInverseOrder = highPassInverseOrder.value,
                            highPassInverseStageCutoffsHz = highPassInverseStageCutoffs.value,
                            inverseGainLimitDb = inverseGainLimitDb.value,
                            filterGain = filterGain.value,
                            eqEnabled = eqEnabled.value,
                            eqBands = eqBands.value,
                            globalHighPassEnabled = globalHighPassEnabled.value,
                            globalHighPassCutoffHz = globalHighPassCutoff.value,
                        )
                        monitorRecordFilter.process(inBlock, filteredBlock, samplesRead)
                        spectrumConsumer?.ingest(filteredBlock, samplesRead, sampleRate)
                        filteredBlockReady = true

                        if (shouldOutputFilteredPcm) {
                            if (filteredOutShort == null || filteredOutShort.size < samplesRead) {
                                filteredOutShort = ShortArray(samplesRead)
                            }
                            val outShort = filteredOutShort!!
                            for (i in 0 until samplesRead) {
                                val v = filteredBlock[i].coerceIn(-1f, 1f)
                                outShort[i] =
                                    (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            }
                        } else {
                            filteredOutShort = null
                        }
                    } catch (_: Throwable) {
                        filteredOutShort = null
                    }

                    val track = ensureMonitorStarted()
                    if (track != null) {
                        try {
                            val out = filteredOutShort
                            val pcm = out ?: monitorSilence
                            var offset = 0
                            while (offset < samplesRead) {
                                val written =
                                    track.write(
                                        pcm,
                                        offset,
                                        samplesRead - offset,
                                        AudioTrack.WRITE_NON_BLOCKING,
                                    )
                                if (written > 0) {
                                    offset += written
                                } else if (written == 0) {
                                    break
                                } else {
                                    throw IllegalStateException("AudioTrack.write failed: $written")
                                }
                            }
                        } catch (_: Throwable) {
                            try {
                                track.release()
                            } catch (_: Throwable) {
                            }
                            monitorTrack = null
                        }
                    }

                    if(filteredBlockReady) feedStudio(stream,inBlock,filteredBlock,samplesRead)

                    // Imported loop keeps a stable real-time cadence regardless of monitor write mode.
                    nextChunkAtMs +=
                        (samplesRead * 1000L / sampleRate).coerceAtLeast(1L)
                }
            } finally {
                _isRunning.value = false
                resetTriggerPipeline()
                importedSignalJob = null
            }
        }
    }

    private fun stopImportedSignalJob() {
        importedSignalJob?.cancel()
        importedSignalJob = null
    }

    private fun decodeAudioToMonoTempPcm(
        context: Context,
        uri: Uri,
        onProgress: ((Float) -> Unit)? = null,
        shouldCancel: (() -> Boolean)? = null,
    ): ImportedAudioData {
        val extractor = MediaExtractor()
        val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw IllegalStateException("无法打开音频文件")
        extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)

        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            try {
                afd.close()
            } catch (_: Throwable) {
            }
            extractor.release()
            throw IllegalStateException("未找到可解码音轨")
        }

        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("音频格式未知")
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false
        var outChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        var outSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
        var outEncoding = AudioFormat.ENCODING_PCM_16BIT

        val totalBytes = afd.length
        var bytesRead = 0L

        val outFile = File.createTempFile("oscope_import_", ".pcm", context.cacheDir)
        var success = false

        try {
            FileOutputStream(outFile).buffered().use { out ->
                fun writeSample(v: Float) {
                    val pcm = (v.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
                    out.write(pcm and 0xFF)
                    out.write((pcm ushr 8) and 0xFF)
                }

                while (!sawOutputEos) {
                    if (shouldCancel?.invoke() == true) {
                        throw kotlinx.coroutines.CancellationException("导入已取消")
                    }
                    if (!sawInputEos) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val inBuf = codec.getInputBuffer(inIndex)
                            if (inBuf != null) {
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    sawInputEos = true
                                } else {
                                    bytesRead += sampleSize
                                    if (totalBytes > 0 && onProgress != null) {
                                        onProgress((bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.95f))
                                    }
                                    codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            outSampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                            outEncoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                AudioFormat.ENCODING_PCM_16BIT
                            }
                        }

                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outIndex >= 0) {
                            val outBuf = codec.getOutputBuffer(outIndex)
                            if (outBuf != null && info.size > 0) {
                                val data = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(data)

                                if (outEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                    val bb = java.nio.ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                                    val frameCount = info.size / (4 * outChannels)
                                    for (f in 0 until frameCount) {
                                        var s = 0f
                                        for (c in 0 until outChannels) s += bb.float
                                        writeSample(s / outChannels)
                                    }
                                } else {
                                    val bb = java.nio.ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                                    val frameCount = info.size / (2 * outChannels)
                                    for (f in 0 until frameCount) {
                                        var s = 0f
                                        for (c in 0 until outChannels) s += (bb.short.toInt() / 32768f)
                                        writeSample(s / outChannels)
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true
                        }
                    }
                }
                success = true
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
            extractor.release()
            try {
                afd.close()
            } catch (_: Throwable) {
            }
            if (!success) {
                try {
                    outFile.delete()
                } catch (_: Throwable) {
                }
            }
        }

        return ImportedAudioData(
            sampleRate = outSampleRate,
            pcmFile = outFile,
            label = resolveDisplayName(context, uri),
        )
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        val fallback = uri.lastPathSegment ?: "导入音频"
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val index = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && c.moveToFirst()) c.getString(index) ?: fallback else fallback
            } ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    fun stopEngine() {
        routes.stopped()
        frame.value=ScopeFrame()
        streamNow=null
        frozen=null
        _isRunning.value = false
        resetTriggerPipeline()

        // reset realtime filter states so next start doesn't pop
        try {
            monitorRecordFilter.resetState()
        } catch (_: Throwable) {
        }

        captureJob?.cancel()
        captureJob = null

        // stop monitor
        monitorTrack?.let {
            try {
                it.pause()
            } catch (_: Throwable) {
            }
            try {
                it.flush()
            } catch (_: Throwable) {
            }
            try {
                it.release()
            } catch (_: Throwable) {
            }
        }
        monitorTrack = null

        // stop recording if any (don't block)
        requestRecordingFinalization(markRecordingStopped = true)

        // stop playback
        stopPlayback()

        audioRecord?.let {
            try {
                it.stop()
            } catch (_: Throwable) {
            }
            it.release()
        }
        audioRecord = null

        _audioInitOk.value = false
        _audioState.value = AudioRecord.STATE_UNINITIALIZED
        _audioRecordingState.value = AudioRecord.RECORDSTATE_STOPPED
        _audioSourceUsed.value = Int.MIN_VALUE
        _lastReadError.value = 0

        _audioInputAlive.value = false
        _lastReadSamples.value = 0
        _lastMaxAbsPcm.value = 0
        _immersiveFilteredWaveform.value = floatArrayOf()
        _publishedWaveformSpanMs.value = _windowMs.value
    }

    override fun onCleared() {
        stopPlayback()
        monitorTrack?.let {
            try {
                it.release()
            } catch (_: Throwable) {
            }
        }
        monitorTrack = null
        try {
            monitorRecordFilter.resetState()
        } catch (_: Throwable) {
        }
        stopVvvfTestJob()
        stopImportedSignalInput()
        stopEngine()
        // Wait for the already reserved finalizer instead of cancelling it midway. Then run
        // one idempotent cleanup pass outside viewModelScope before it is cancelled.
        kotlinx.coroutines.runBlocking {
            recordingStopJob?.join()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Default) {
                stopRecordingInternalBlocking()
            }
        }
        super.onCleared()
    }

    // ===== Recording settings =====
    enum class RecordingFormat(
        val label: String,
        val extension: String,
        /** For MediaMuxer based containers; ignored for raw formats like WAV. */
        val muxerFormat: Int,
        /** For MediaCodec encoder; ignored for raw PCM containers like WAV. */
        val mimeType: String,
        /** Whether this format is written using MediaMuxer + MediaCodec. */
        val usesMuxer: Boolean,
    ) {
        M4A_AAC(
            label = "AAC 128k",
            extension = "m4a",
            muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            mimeType = android.media.MediaFormat.MIMETYPE_AUDIO_AAC,
            usesMuxer = true
        ),
        AAC256("AAC 256k","m4a",MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,MediaFormat.MIMETYPE_AUDIO_AAC,true),
        WAV(
            label = "wav",
            extension = "wav",
            muxerFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            mimeType = "audio/raw",
            usesMuxer = false
        ),
    }

    private val _recordingFormat = MutableStateFlow(RecordingFormat.M4A_AAC)
    val recordingFormat: StateFlow<RecordingFormat> = _recordingFormat.asStateFlow()

    // Recording encoder sample rate. This is independent of capture sampleRate.
    // We only support recording at or below the capture sample rate.
    // The engine currently captures at fixed 44.1k, so requesting 48k would otherwise
    // create a fake upsampled file with wrong spectral behavior.
    private val _recordingSampleRate = MutableStateFlow(44100)
    val recordingSampleRate: StateFlow<Int> = _recordingSampleRate.asStateFlow()

    init {
        restorePersistedAppSettings()

    }

    fun setRecordingFormat(fmt: RecordingFormat) {
        if (_isRecording.value) return
        _recordingFormat.value = fmt
        persistAppSettings()
    }

    fun setRecordingSampleRate(sr: Int) {
        if (_isRecording.value) return
        val safe = sanitizeRecordingSampleRate(sr)
        _recordingSampleRate.value = safe
        persistAppSettings()
    }

    fun setPublishRateOption(option: PublishRateOption) {
        if (_publishRateOption.value == option) return
        _publishRateOption.value = option
        persistAppSettings()
    }

    private fun restorePersistedAppSettings() {
        val restoredFormat = settingsPrefs.getString(KEY_RECORDING_FORMAT, null)
            ?.let { raw -> RecordingFormat.entries.firstOrNull { it.name == raw } }
            ?: RecordingFormat.M4A_AAC
        _recordingFormat.value = restoredFormat

        val restoredSampleRate = settingsPrefs.getInt(KEY_RECORDING_SAMPLE_RATE, _recordingSampleRate.value)
        _recordingSampleRate.value = sanitizeRecordingSampleRate(restoredSampleRate)

        val restoredPublishRateHz = settingsPrefs.getInt(KEY_WAVEFORM_PUBLISH_RATE_HZ, _publishRateOption.value.hz)
        _publishRateOption.value = sanitizePublishRateOption(restoredPublishRateHz)
        _eqGainLimitDb.value = clampEqGainLimitDb(
            settingsPrefs.getFloat(KEY_EQ_GAIN_LIMIT_DB, DEFAULT_EQ_GAIN_LIMIT_DB)
        )
        // global HP
        val globalHpEnabled = settingsPrefs.getBoolean(KEY_GLOBAL_HP_ENABLED, true)
        _globalHighPassEnabled.value = globalHpEnabled
        val globalHpCut = settingsPrefs.getFloat(KEY_GLOBAL_HP_CUTOFF_HZ, 1f)
        _globalHighPassCutoff.value = globalHpCut.coerceAtLeast(0.1f)
        // restore recordings list
        restorePersistedRecordings()
    }

    private fun persistAppSettings() {
        settingsPrefs.edit()
            .putString(KEY_RECORDING_FORMAT, _recordingFormat.value.name)
            .putInt(KEY_RECORDING_SAMPLE_RATE, _recordingSampleRate.value)
            .putInt(KEY_WAVEFORM_PUBLISH_RATE_HZ, _publishRateOption.value.hz)
            .putFloat(KEY_EQ_GAIN_LIMIT_DB, _eqGainLimitDb.value)
            .putBoolean(KEY_GLOBAL_HP_ENABLED, _globalHighPassEnabled.value)
            .putFloat(KEY_GLOBAL_HP_CUTOFF_HZ, _globalHighPassCutoff.value)
            .apply()
    }

    fun setGlobalHighPassEnabled(enabled: Boolean) {
        _globalHighPassEnabled.value = enabled
        persistAppSettings()
    }

    fun setGlobalHighPassCutoff(hz: Float) {
        _globalHighPassCutoff.value = hz.coerceAtLeast(0.1f)
        persistAppSettings()
    }

    private fun sanitizeRecordingSampleRate(sr: Int): Int {
        return when (sr) {
            22050, 24000, 32000, 44100, 48000 -> sr
            else -> sr.coerceIn(22050, 48000)
        }
    }

    private fun sanitizePublishRateOption(hz: Int): PublishRateOption {
        return PublishRateOption.entries.firstOrNull { it.hz == hz } ?: PublishRateOption.HZ_20
    }

    private fun ensureRecordingDownsampleBuffer(minLen: Int): ShortArray {
        if (recordingDownsampleBuffer.size < minLen) {
            recordingDownsampleBuffer = ShortArray(minLen)
        }
        return recordingDownsampleBuffer
    }

    private fun ensureRecordingPcmBytesBuffer(minBytes: Int): ByteArray {
        if (recordingPcmBytesBuffer.size < minBytes) {
            recordingPcmBytesBuffer = ByteArray(minBytes)
        }
        return recordingPcmBytesBuffer
    }

    private fun downsampleNearest(pcm16: ShortArray, len: Int, srcRate: Int, dstRate: Int): Pair<ShortArray, Int> {
        if (dstRate == srcRate) return pcm16 to len
        if (dstRate <= 0 || srcRate <= 0) return pcm16 to len
        // Never upsample above capture rate here. Fake upsampling creates misleading spectra
        // and obvious artifacts in WAV files.
        if (dstRate >= srcRate) return pcm16 to len
        val outLen = ((len.toLong() * dstRate.toLong()) / srcRate.toLong()).toInt().coerceAtLeast(1)
        val out = ensureRecordingDownsampleBuffer(outLen)
        for (i in 0 until outLen) {
            val srcIndex = ((i.toLong() * srcRate.toLong()) / dstRate.toLong()).toInt().coerceIn(0, len - 1)
            out[i] = pcm16[srcIndex]
        }
        return out to outLen
    }

    private fun pcm16ToLeBytes(pcm: ShortArray, len: Int): Pair<ByteArray, Int> {
        val byteCount = len * 2
        val bytes = ensureRecordingPcmBytesBuffer(byteCount)
        var bi = 0
        for (i in 0 until len) {
            val v = pcm[i].toInt()
            bytes[bi++] = (v and 0xFF).toByte()
            bytes[bi++] = ((v ushr 8) and 0xFF).toByte()
        }
        return bytes to byteCount
    }

    private fun defaultRecordingDir(context: Context): File {
        val base = context.filesDir
        return File(base, "recordings").apply { mkdirs() }
    }

    private fun isUsableDirectory(dir: File): Boolean {
        return try {
            (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveRecordingDir(context: Context): File {
        pendingRelativeRecordingPath = null
        lastRecordingUsedAbsoluteCustomPath = false

        val treeUriStr = settingsPrefs.getString(KEY_CUSTOM_RECORDING_TREE_URI, null)
        if (!treeUriStr.isNullOrBlank()) {
            return defaultRecordingDir(context)
        }

        val customPath = settingsPrefs.getString(KEY_CUSTOM_RECORDING_PATH, null)
        if (!customPath.isNullOrBlank()) {
            val normalized = customPath.trim()
            val candidate = try {
                File(normalized)
            } catch (_: Throwable) {
                null
            }
            if (candidate != null) {
                if (candidate.isAbsolute) {
                    val dir = if (
                        normalized.endsWith(".wav", ignoreCase = true) ||
                        normalized.endsWith(".m4a", ignoreCase = true) ||
                        normalized.endsWith(".mp4", ignoreCase = true) ||
                        normalized.endsWith(".aac", ignoreCase = true)
                    ) {
                        candidate.parentFile ?: candidate
                    } else {
                        candidate
                    }
                    if (isUsableDirectory(dir)) {
                        lastRecordingUsedAbsoluteCustomPath = true
                        return dir
                    }
                } else {
                    pendingRelativeRecordingPath = normalized
                    return defaultRecordingDir(context)
                }
            }
        }

        return defaultRecordingDir(context)
    }

    private fun normalizeRelativeRecordingPath(rawPath: String?): String {
        val clean = rawPath?.trim().orEmpty()
        if (clean.isBlank()) return ""
        return clean
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
    }

    private fun publicDownloadsTargetPath(relativePath: String? = null): String {
        val rel = normalizeRelativeRecordingPath(relativePath)
        return if (rel.isBlank()) {
            "WaveStudio"
        } else {
            "WaveStudio/$rel"
        }
    }

    private fun recordingMimeType(fileName: String): String {
        val lower = fileName.lowercase(Locale.getDefault())
        return when {
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".m4a") || lower.endsWith(".mp4") -> "audio/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            else -> "application/octet-stream"
        }
    }

    private fun copyRecordingToSelectedTree(sourceFile: File): String? {
        try {
            if (!sourceFile.exists() || !sourceFile.isFile) return null
            val treeUriStr = settingsPrefs.getString(KEY_CUSTOM_RECORDING_TREE_URI, null)
            if (treeUriStr.isNullOrBlank()) return null

            val app = getApplication<Application>()
            val treeUri = android.net.Uri.parse(treeUriStr)
            try {
                app.contentResolver.takePersistableUriPermission(
                    treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Throwable) {
            }

            val createdUri = try {
                DocumentFile.fromTreeUri(app, treeUri)
                    ?.createFile(recordingMimeType(sourceFile.name), sourceFile.name)?.uri
            } catch (_: Throwable) {
                null
            }
                ?: try {
                    android.provider.DocumentsContract.createDocument(
                        app.contentResolver,
                        treeUri,
                        recordingMimeType(sourceFile.name),
                        sourceFile.name,
                    )
                } catch (_: Throwable) {
                    null
                }
                ?: return null

            var copied = false
            app.contentResolver.openOutputStream(createdUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                    copied = true
                }
            }

            if (copied) {
                val sourceSize = try {
                    sourceFile.length()
                } catch (_: Throwable) {
                    -1L
                }
                val copiedOk = if (sourceSize > 0L) {
                    try {
                        app.contentResolver.openFileDescriptor(createdUri, "r")?.use { fd ->
                            fd.statSize < 0L || fd.statSize == sourceSize
                        } ?: false
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    true
                }

                if (!copiedOk) {
                    try {
                        app.contentResolver.delete(createdUri, null, null)
                    } catch (_: Throwable) {
                    }
                    return null
                }

                val newUriStr = createdUri.toString()
                _allRecordings.update { list -> list.map { if (it.fileURL == sourceFile.absolutePath) it.copy(fileURL = newUriStr) else it } }
                try {
                    persistRecordingsToPrefs()
                } catch (_: Throwable) {
                }
                return newUriStr
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun copyRecordingToPublicDownloads(sourceFile: File, relativePath: String? = null): String? {
        return try {
            if (!sourceFile.exists() || !sourceFile.isFile) return null
            val app = getApplication<Application>()
            val mime = recordingMimeType(sourceFile.name)
            val displayName = sourceFile.name
            val targetRelativePath = publicDownloadsTargetPath(relativePath)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$targetRelativePath")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = app.contentResolver.insert(collection, values) ?: return null
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                } ?: return null
                try {
                    app.contentResolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null
                    )
                } catch (_: Throwable) {
                }
                val newUriStr = uri.toString()
                _allRecordings.update { list -> list.map { if (it.fileURL == sourceFile.absolutePath) it.copy(fileURL = newUriStr) else it } }
                try {
                    persistRecordingsToPrefs()
                } catch (_: Throwable) {
                }
                newUriStr
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    targetRelativePath
                ).apply { mkdirs() }
                val outFile = File(dir, displayName)
                sourceFile.copyTo(outFile, overwrite = false)
                val newPath = outFile.absolutePath
                _allRecordings.update { list -> list.map { if (it.fileURL == sourceFile.absolutePath) it.copy(fileURL = newPath) else it } }
                try {
                    persistRecordingsToPrefs()
                } catch (_: Throwable) {
                }
                newPath
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun publishRecordingForVisibility(sourceFile: File): String? {
        val treeUriStr = settingsPrefs.getString(KEY_CUSTOM_RECORDING_TREE_URI, null)
        if (!treeUriStr.isNullOrBlank()) return copyRecordingToSelectedTree(sourceFile)
            ?: copyRecordingToPublicDownloads(sourceFile, null)
        if (!pendingRelativeRecordingPath.isNullOrBlank()) return copyRecordingToPublicDownloads(
            sourceFile,
            pendingRelativeRecordingPath
        )
        if (!lastRecordingUsedAbsoluteCustomPath) return copyRecordingToPublicDownloads(sourceFile, null)
        return null
    }

    /** 计算下一个录音显示名称（格式："Record n"） */
    private fun nextRecordingDisplayName(): String {
        val maxNum = _allRecordings.value.maxOfOrNull { clip ->
            val name = clip.customName?.takeIf { it.isNotBlank() } ?: clip.fileName.removeSuffix(".m4a")
            Regex("""^(?:Record|录音)\s*(\d+)$""").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        } ?: 0
        return "录音 ${maxNum + 1}"
    }

    private fun addCompletedRecording(file: File) {
        if(written==0L || !file.exists() || file.length()<=44L){
            if(file.extension=="m4a" && safetyFile(file).length()>44){
                recoverInterruptedTake(takeInfo.toString());return
            }
            settingsPrefs.edit().remove("take.pending").apply()
            _engineError.value="录音没有可用数据，未加入列表"
            return
        }
        if(file.extension=="m4a"){
            val backup=safetyFile(file)
            val valid=runCatching{aacDuration(file)>=written.toDouble()/takeRate-.12}.getOrDefault(false)
            if(!valid || writeFailed){
                recoverInterruptedTake(takeInfo.toString())
                return
            }
            if(takeInfo.optString("path")==file.absolutePath)backup.delete()
        }
        val displayName = nextRecordingDisplayName()
        val durationSec =
            written.toDouble()/takeRate
        val clip = RecordedClip(
            id = file.nameWithoutExtension + "_" + file.lastModified().toString(),
            date = takeInfo.optLong("date",System.currentTimeMillis()),
            duration = durationSec,
            fileURL = file.absolutePath,
            customName = displayName,
            details = takeInfo.toString(),
            fileExtension = recordingExtension(file.absolutePath),
        )
        _allRecordings.update { list -> list + clip }
        // Persist only after StateFlow has committed the new list.
        persistRecordingsToPrefs()
        val published=if(!writeFailed)publishRecordingForVisibility(file) else null
        if(published!=null && file.parentFile==File(getApplication<Application>().filesDir,"recordings")){
            val size=runCatching{
                if(published.startsWith("content:"))getApplication<Application>().contentResolver
                    .openFileDescriptor(Uri.parse(published),"r")?.use{it.statSize}
                else File(published).length()
            }.getOrNull()
            if(size==file.length() && settingsPrefs.edit().commit())file.delete()
        }
        settingsPrefs.edit().remove("take.pending").apply()
    }

    fun startRecording(context: Context, leadSeconds:Int=0) {
        if (!_isRunning.value && !_useImportedSignal.value) return
        if (_useTestSignal.value) {
            _engineError.value = "测试模式中无法录音"
            return
        }
        var startFailure: Throwable? = null
        var cleanupReserved = false

        synchronized(recordingLifecycleLock) {
            if (_isRecording.value) return
            if (recordingFinalizing || recordingCodec != null || wavOut != null) {
                _engineError.value = "上一段录音仍在保存，请稍后再试"
                return
            }

            Log.i("WaveStudio", "Start recording")
            try {
                val dir = resolveRecordingDir(context)
                val fmt = _recordingFormat.value
                var stamp=System.currentTimeMillis()
                while(File(dir,"rec_$stamp.${fmt.extension}").exists() || safetyFile(File("rec_$stamp.m4a")).exists())stamp++
                val outFile = File(dir, "rec_$stamp.${fmt.extension}")
                currentRecordingPath = outFile.absolutePath


                val targetSampleRate = effectiveRecordingSampleRate(
                    requestedRate = _recordingSampleRate.value,
                    captureRate = sampleRate,
                )
                startFilteredRecording(outFile, fmt, targetSampleRate)
                beginTake(outFile,leadSeconds)
            } catch (t: Throwable) {
                startFailure = t
                _isRecording.value = false
                recordingFinalizing = true
                cleanupReserved = true
            }
        }

        startFailure?.let { t ->
            _engineError.value = "录音启动失败：${t.message ?: t.javaClass.simpleName}"
        }
        if (cleanupReserved) {
            launchReservedRecordingFinalization()
        }
    }

    @SuppressLint("SuspiciousIndentation")
    private fun stopRecordingInternalBlocking() {
        val pending=synchronized(feedLock){writer?.close(); writer=null; writeJob}
        kotlinx.coroutines.runBlocking {pending?.join()}
        runCatching{safetyCopy?.close()}
        safetyCopy=null
        synchronized(recordingLifecycleLock) {
            stopRecordingSessionLocked()
        }
    }

    private fun stopRecordingSessionLocked() {
        // WAV path: finalize header and close.
        val wav = wavOut
        if (wav != null) {
            try {
                finalizeWavRecording(wav, wavSampleRate, wavDataBytes)
            } catch (_: Throwable) {
            }
            try {
                wav.close()
            } catch (_: Throwable) {
            }
            wavOut = null
            wavDataBytes = 0L
            recordingActiveSampleRateHz = sampleRate

            currentRecordingPath?.let { path ->
                val f = try {
                    File(path)
                } catch (_: Throwable) {
                    null
                }
                if (f != null && f.exists() && f.isFile) {
                    addCompletedRecording(f)
                }
            }
            return
        }

        val codec = recordingCodec
        val muxer = recordingMuxer

        recordingCodec = null
        recordingMuxer = null

        if (codec == null || muxer == null) {
            recordingMuxerStarted = false
            recordingTrackIndex = -1
            recordingPtsUs = 0L
            recordingActiveSampleRateHz = sampleRate
            return
        }

        try {
            // Signal EOS
            val inIndex = try {
                codec.dequeueInputBuffer(10_000)
            } catch (_: Throwable) {
                -1
            }
            if (inIndex >= 0) {
                codec.queueInputBuffer(inIndex, 0, 0, recordingPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (_: Throwable) {
            // ignore
        }

        try {
            // Give asynchronous encoders time to flush the last packets.
            while (drainRecordingEncoderOnce(codec, muxer,100_000)) {
                // keep draining
            }
        } catch (_: Throwable) {
        }

        try {
            codec.stop()
        } catch (_: Throwable) {
        }
        try {
            codec.release()
        } catch (_: Throwable) {
        }

        try {
            if (recordingMuxerStarted) {
                try {
                    muxer.stop()
                } catch (_: Throwable) {
                    writeFailed=true
                }
            }
        } finally {
            try {
                muxer.release()
            } catch (_: Throwable) {
            }
        }

        recordingMuxerStarted = false
        recordingTrackIndex = -1
        recordingPtsUs = 0L
        recordingActiveSampleRateHz = sampleRate

        currentRecordingPath?.let { path ->
            val f = try {
                File(path)
            } catch (_: Throwable) {
                null
            }
            if (f != null && f.exists() && f.isFile) {
                addCompletedRecording(f)
            }
        }
    }

    // ===== Filtered recording encoder setup/feed =====
    private fun startFilteredRecording(outFile: File, fmt: RecordingFormat, targetSampleRate: Int) {
        // Reset counters/state for a new file
        recordingPtsUs = 0L
        recordingTrackIndex = -1
        recordingMuxerStarted = false
        recordingActiveSampleRateHz = effectiveRecordingSampleRate(targetSampleRate, sampleRate)

        if (fmt == RecordingFormat.WAV) {
            startWavRecording(outFile, targetSampleRate)
            return
        }

        // Only M4A(AAC) uses muxer/codec.
        if (!fmt.usesMuxer) {
            throw IllegalArgumentException("Unsupported recording format: ${fmt.name}")
        }

        // Encoder sample rate might differ from capture sampleRate.
        val encSr = effectiveRecordingSampleRate(targetSampleRate, sampleRate)

        fun buildAacFormat(sr: Int): android.media.MediaFormat {
            return android.media.MediaFormat.createAudioFormat(fmt.mimeType, sr, 1).apply {
                setInteger(
                    android.media.MediaFormat.KEY_AAC_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(android.media.MediaFormat.KEY_BIT_RATE, if(fmt==RecordingFormat.AAC256) 256_000 else 128_000)
                setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
        }

        val codec = try {
            android.media.MediaCodec.createEncoderByType(fmt.mimeType)
        } catch (t: Throwable) {
            throw IllegalStateException("Failed to create AAC encoder (${fmt.mimeType}): ${t.message}", t)
        }

        var configuredSampleRate = encSr
        try {
            try {
                codec.configure(buildAacFormat(encSr), null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
            } catch (t: Throwable) {
                // Fallback to capture sample rate
                configuredSampleRate = sampleRate
                try {
                    codec.reset()
                } catch (_: Throwable) {
                }
                codec.configure(buildAacFormat(sampleRate), null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
            }
        } catch (t: Throwable) {
            try {
                codec.release()
            } catch (_: Throwable) {
            }
            throw IllegalStateException("Failed to initialize AAC encoder: ${t.message}", t)
        }

        val muxer = try {
            MediaMuxer(outFile.absolutePath, fmt.muxerFormat)
        } catch (t: Throwable) {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
            throw IllegalStateException("Failed to initialize muxer: ${t.message}", t)
        }

        recordingActiveSampleRateHz = configuredSampleRate
        recordingCodec = codec
        recordingMuxer = muxer
    }

    /** Single writer drains accepted samples before finalizing the file. */
    private fun writeRecordingPcm(pcm16: ShortArray, len: Int) {
        val failure = synchronized(encoderLock) {

            try {
                // WAV path
                val wav = wavOut
                if (wav != null) {
                    val dstRate = min(wavSampleRate, takeRate)
                    val (pcm, newLen) = downsampleNearest(pcm16, len, takeRate, dstRate)
                    val (bytes, byteCount) = pcm16ToLeBytes(pcm, newLen)

                    wav.write(bytes, 0, byteCount)
                    wavDataBytes += byteCount.toLong()
                    return@synchronized null
                }

                val codec = recordingCodec
                    ?: throw IllegalStateException("录音编码器不可用")
                val muxer = recordingMuxer
                    ?: throw IllegalStateException("录音封装器不可用")

                // Resample if target differs.
                val dstRate = recordingActiveSampleRateHz
                val (pcm, newLen) = downsampleNearest(pcm16, len, takeRate, dstRate)
                val (bytes, byteCount) = pcm16ToLeBytes(pcm, newLen)

                safetyCopy?.write(bytes,0,byteCount)
                var offset = 0
                var unavailableAttempts = 0
                while (offset < byteCount) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex < 0) {
                        // Make output progress before retrying. Never silently discard the
                        // remainder of this microphone block just because the codec is busy.
                        while (drainRecordingEncoderOnce(codec, muxer)) {
                            // keep draining
                        }
                        unavailableAttempts++
                        if (unavailableAttempts >= 5) {
                            throw IllegalStateException("AAC 编码器持续无可用输入缓冲")
                        }
                        continue
                    }
                    unavailableAttempts = 0

                    val inBuf = codec.getInputBuffer(inIndex)
                        ?: throw IllegalStateException("AAC 编码器输入缓冲不可用")
                    inBuf.clear()

                    val toWrite = min(inBuf.remaining(), byteCount - offset)
                    inBuf.put(bytes, offset, toWrite)

                    val frames = toWrite / 2 // mono 16-bit
                    val ptsUs = recordingPtsUs
                    val srForPts = dstRate.takeIf { it > 0 } ?: sampleRate
                    recordingPtsUs += (frames * 1_000_000L) / srForPts

                    codec.queueInputBuffer(inIndex, 0, toWrite, ptsUs, 0)
                    offset += toWrite

                    while (drainRecordingEncoderOnce(codec, muxer)) {
                        // keep draining
                    }
                }
                null
            } catch (t: Throwable) {
                t
            }
        }

        if (failure != null) {
            writeFailed=true
            Log.e("WaveStudio", "Recording write failed", failure)
            _engineError.value = "录音写入失败：${failure.message ?: failure.javaClass.simpleName}"
            requestRecordingFinalization(markRecordingStopped = true)
        }
    }

    private fun startWavRecording(outFile: File, targetSampleRate: Int) {
        wavSampleRate = effectiveRecordingSampleRate(targetSampleRate, sampleRate)
        recordingActiveSampleRateHz = wavSampleRate
        wavDataBytes = 0L
        val raf = java.io.RandomAccessFile(outFile, "rw")
        raf.setLength(0L)
        writeWavHeader(raf, wavSampleRate, 0L)
        wavOut = raf
    }

    private fun finalizeWavRecording(raf: java.io.RandomAccessFile, sampleRate: Int, dataBytes: Long) {
        raf.seek(0L)
        writeWavHeader(raf, sampleRate, dataBytes)
    }

    private fun writeWavHeader(raf: java.io.RandomAccessFile, sampleRate: Int, dataBytes: Long) {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val riffChunkSize = 36L + dataBytes

        fun writeString(s: String) {
            raf.write(s.toByteArray(Charsets.US_ASCII))
        }

        fun writeLe16(v: Int) {
            raf.write(v and 0xFF)
            raf.write((v ushr 8) and 0xFF)
        }

        fun writeLe32(v: Long) {
            raf.write((v and 0xFF).toInt())
            raf.write(((v ushr 8) and 0xFF).toInt())
            raf.write(((v ushr 16) and 0xFF).toInt())
            raf.write(((v ushr 24) and 0xFF).toInt())
        }

        writeString("RIFF")
        writeLe32(riffChunkSize)
        writeString("WAVE")
        writeString("fmt ")
        writeLe32(16) // PCM fmt chunk size
        writeLe16(1) // PCM format
        writeLe16(channels)
        writeLe32(sampleRate.toLong())
        writeLe32(byteRate.toLong())
        writeLe16(blockAlign)
        writeLe16(bitsPerSample)
        writeString("data")
        writeLe32(dataBytes)
    }

    private fun applyFiltersBiquad(
        input: List<Float>,
        sampleRate: Int,
        lowPassEnabled: Boolean,
        lowPassCutoffHz: Float,
        highPassEnabled: Boolean,
        highPassCutoffHz: Float
    ): List<Float> {
        if (input.isEmpty()) return emptyList()

        var out: List<Float> = input

        // Global HP: apply if enabled in settings
        if (_globalHighPassEnabled.value) {
            val cut = _globalHighPassCutoff.value.coerceAtLeast(0.1f)
            out = firstOrderHighPass(out, sampleRate, cut)
        }

        val nyquist = (sampleRate / 2f) - 1f
        val inverseGainCeilingDb = softCapInverseGainDb(
            Float.POSITIVE_INFINITY,
            _inverseGainLimitDb.value,
        )

        // Match the realtime path: DC → HP inverse → HP → LP inverse → LP → EQ.
        if (_highPassInverseEnabled.value) {
            val order = _highPassInverseOrder.value.coerceIn(1, 8)
            val stageGainCeilingDb = inverseGainCeilingDb / order
            repeat(order) { stage ->
                val fc = _highPassInverseStageCutoffs.value
                    .getOrElse(stage) { _highPassInverseCutoff.value }
                    .coerceIn(5f, nyquist)
                out = biquadProcess(out, rtDesignRCHighPassInverse(sampleRate, fc, stageGainCeilingDb))
            }
        }

        if (highPassEnabled) {
            val order = _highPassOrder.value.coerceIn(1, 8)
            repeat(order) { stage ->
                val fc = _highPassStageCutoffs.value
                    .getOrElse(stage) { highPassCutoffHz }
                    .coerceIn(5f, nyquist)
                out = firstOrderHighPass(out, sampleRate, fc)
            }
        }

        if (_lowPassInverseEnabled.value) {
            val order = _lowPassInverseOrder.value.coerceIn(1, 8)
            val stageGainCeilingDb = inverseGainCeilingDb / order
            repeat(order) { stage ->
                val fc = _lowPassInverseStageCutoffs.value
                    .getOrElse(stage) { _lowPassInverseCutoff.value }
                    .coerceIn(5f, nyquist)
                out = biquadProcess(out, rtDesignRCLowPassInverse(sampleRate, fc, stageGainCeilingDb))
            }
        }

        // RC 等效：频率即截止频率；阶数即级联层数
        if (lowPassEnabled) {
            val order = _lowPassOrder.value.coerceIn(1, 8)
            repeat(order) { stage ->
                val fc = _lowPassStageCutoffs.value
                    .getOrElse(stage) { lowPassCutoffHz }
                    .coerceIn(5f, nyquist)
                out = firstOrderLowPass(out, sampleRate, fc)
            }
        }

        // EQ：peaking + shelves
        if (_eqEnabled.value) {
            val bands = _eqBands.value
            for (b in bands) {
                if (!b.enabled) continue
                val fc = b.freqHz.coerceIn(5f, nyquist)
                val g = b.gainDb.coerceIn(-_eqGainLimitDb.value, _eqGainLimitDb.value)
                val qOrSlope = clampEqQForBand(b.type, g, b.q)
                out = when (b.type) {
                    EqBandType.PEAK -> biquadProcess(out, designPeakingEq(sampleRate, fc, qOrSlope, g))
                    EqBandType.LOW_SHELF -> biquadProcess(out, designLowShelf(sampleRate, fc, qOrSlope, g))
                    EqBandType.HIGH_SHELF -> biquadProcess(out, designHighShelf(sampleRate, fc, qOrSlope, g))
                }
            }
        }

        val gain = _filterGain.value.coerceIn(0.1f, 100f)
        if (gain == 1f) return out
        return out.map { it * gain }
    }


    fun toggleMonitoring() {
        if (!_isRunning.value && !_useImportedSignal.value) return
        if (_useTestSignal.value) return
        if(!_isMonitoring.value && routes.preferred(false).isNotEmpty() && routes.selected(false)==null){
            _engineError.value="首选监听设备未连接，请先选择其他输出"
            return
        }
        _isMonitoring.value = !_isMonitoring.value
        Log.i("WaveStudio", if (_isMonitoring.value) "Enable monitoring" else "Disable monitoring")
    }

    fun renameRecording(clipId: String, newBaseName: String) {
        val trimmed = newBaseName.trim()
        if (trimmed.isEmpty()) return

        _allRecordings.update { list ->
            list.map { clip ->
                if (clip.id != clipId) clip else clip.copy(customName = trimmed)
            }
        }
        try {
            persistRecordingsToPrefs()
        } catch (_: Throwable) {
        }
    }


    fun deleteRecording(clipId: String) {
        Log.i("WaveStudio", "Delete recording: $clipId")
        val clip = _allRecordings.value.firstOrNull { it.id == clipId }
        if (clip != null) {
            if (_playingId.value == clipId) stopPlayback()
            // 不再删除文件，仅标记删除时间
        }
        _allRecordings.update { list ->
            list.map { if (it.id == clipId) it.copy(deletedAt = System.currentTimeMillis()) else it }
        }
        try {
            persistRecordingsToPrefs()
        } catch (_: Throwable) {
        }
    }

    /** 恢复最近删除的录音 */
    fun restoreRecording(clipId: String) {
        _allRecordings.update { list ->
            list.map { if (it.id == clipId) it.copy(deletedAt = null) else it }
        }
        try {
            persistRecordingsToPrefs()
        } catch (_: Throwable) {
        }
    }

    /** 永久删除录音文件并从列表中移除 */
    fun permanentlyDeleteRecording(clipId: String) {
        Log.i("WaveStudio", "Permanently delete recording: $clipId")
        val clip = _allRecordings.value.firstOrNull { it.id == clipId }
        if (clip != null) {
            if (_playingId.value == clipId) stopPlayback()
            try {
                if (clip.fileURL.startsWith("content://")) {
                    try {
                        val app = getApplication<Application>()
                        app.contentResolver.delete(android.net.Uri.parse(clip.fileURL), null, null)
                    } catch (_: Throwable) {
                    }
                } else {
                    val f = File(clip.fileURL)
                    if (f.exists()) f.delete()
                }
            } catch (_: Throwable) {
            }
        }
        _allRecordings.update { list -> list.filterNot { it.id == clipId } }
        try {
            persistRecordingsToPrefs()
        } catch (_: Throwable) {
        }
    }

    // NOTE: The public controls/playback stubs are defined at the top of this file.
    // (Removed duplicate definitions of stopRecording/stopPlayback/playRecording/seekPlaybackTo/drainRecordingEncoderOnce that
    // accidentally existed here in some merges.)

    /** 导出当前参数为预设（用于导出/分享） */
    private fun normalizeStageCutoffs(
        values: List<Float>,
        fallback: Float,
        minimum: Float,
        maximum: Float,
    ): List<Float> {
        val source = values.ifEmpty { listOf(fallback) }
        return List(8) { index ->
            source.getOrElse(index) { source.last() }.coerceIn(minimum, maximum)
        }
    }

    internal val outputScale=MutableStateFlow(1f)
    fun exportPreset(name: String? = null): FilterPreset {
        val bands = _eqBands.value.map {
            FilterPreset.EqBandPreset(
                id = it.id,
                enabled = it.enabled,
                freqHz = it.freqHz,
                gainDb = it.gainDb,
                q = it.q,
                type = it.type.name,
            )
        }

        return FilterPreset(
            schemaVersion = 4,
            outputScale=outputScale.value,eqMax=_eqGainLimitDb.value,
            globalHp=_globalHighPassEnabled.value,globalHz=_globalHighPassCutoff.value,
            name = name,
            lowPassEnabled = _lowPassEnabled.value,
            lowPassCutoffHz = _lowPassCutoff.value,
            lowPassOrder = _lowPassOrder.value,
            lowPassStageCutoffsHz = _lowPassStageCutoffs.value.take(_lowPassOrder.value),
            highPassEnabled = _highPassEnabled.value,
            highPassCutoffHz = _highPassCutoff.value,
            highPassOrder = _highPassOrder.value,
            highPassStageCutoffsHz = _highPassStageCutoffs.value.take(_highPassOrder.value),
            lowPassInverseEnabled = _lowPassInverseEnabled.value,
            lowPassInverseCutoffHz = _lowPassInverseCutoff.value,
            lowPassInverseOrder = _lowPassInverseOrder.value,
            lowPassInverseStageCutoffsHz = _lowPassInverseStageCutoffs.value.take(_lowPassInverseOrder.value),
            highPassInverseEnabled = _highPassInverseEnabled.value,
            highPassInverseCutoffHz = _highPassInverseCutoff.value,
            highPassInverseOrder = _highPassInverseOrder.value,
            highPassInverseStageCutoffsHz = _highPassInverseStageCutoffs.value.take(_highPassInverseOrder.value),
            inverseGainLimitDb = _inverseGainLimitDb.value,
            filterGain = _filterGain.value,
            windowMs = _windowMs.value,
            ampScale = _ampScale.value,
            eqEnabled = _eqEnabled.value,
            eqBands = bands,
        )
    }

    /** 应用导入的预设到当前参数（忽略未知字段；缺省会用默认值回填） */
    fun applyPreset(preset: FilterPreset) {
        preset.eqMax?.let{updateEqGainLimitDb(it)}
        preset.globalHp?.let{setGlobalHighPassEnabled(it)}
        preset.globalHz?.let{setGlobalHighPassCutoff(it)}
        outputScale.value=(preset.outputScale?:preset.ampScale).coerceIn(.5f,30f)
        if(preset.unsupported || preset.eqBands.any{it.q !in .2f..6f} || preset.filterGain !in .1f..100f)
            _engineError.value="预设包含不支持或超范围的参数，仅应用兼容部分"
        _lowPassEnabled.value = preset.lowPassEnabled
        _lowPassCutoff.value = safeLowPassCutoffHz(preset.lowPassCutoffHz, 600f)
        _lowPassOrder.value = preset.lowPassOrder.coerceIn(1, 8)
        _lowPassStageCutoffs.value = normalizeStageCutoffs(
            preset.lowPassStageCutoffsHz,
            _lowPassCutoff.value,
            600f,
            LOW_PASS_PROCESSING_MAX_HZ,
        )
        _lowPassCutoff.value = _lowPassStageCutoffs.value.first()

        _highPassEnabled.value = preset.highPassEnabled
        _highPassCutoff.value = preset.highPassCutoffHz.coerceIn(20f, 10000f)
        _highPassOrder.value = preset.highPassOrder.coerceIn(1, 8)
        _highPassStageCutoffs.value = normalizeStageCutoffs(
            preset.highPassStageCutoffsHz,
            _highPassCutoff.value,
            20f,
            10000f,
        )
        _highPassCutoff.value = _highPassStageCutoffs.value.first()

        _lowPassInverseEnabled.value = preset.lowPassInverseEnabled
        _lowPassInverseCutoff.value = safeLowPassCutoffHz(preset.lowPassInverseCutoffHz, 100f)
        _lowPassInverseOrder.value = preset.lowPassInverseOrder.coerceIn(1, 8)
        _lowPassInverseStageCutoffs.value = normalizeStageCutoffs(
            preset.lowPassInverseStageCutoffsHz,
            _lowPassInverseCutoff.value,
            100f,
            LOW_PASS_PROCESSING_MAX_HZ,
        )
        _lowPassInverseCutoff.value = _lowPassInverseStageCutoffs.value.first()

        _highPassInverseEnabled.value = preset.highPassInverseEnabled
        _highPassInverseCutoff.value = preset.highPassInverseCutoffHz.coerceIn(20f, 10000f)
        _highPassInverseOrder.value = preset.highPassInverseOrder.coerceIn(1, 8)
        _highPassInverseStageCutoffs.value = normalizeStageCutoffs(
            preset.highPassInverseStageCutoffsHz,
            _highPassInverseCutoff.value,
            20f,
            10000f,
        )
        _highPassInverseCutoff.value = _highPassInverseStageCutoffs.value.first()

        _inverseGainLimitDb.value = clampInverseGainLimitDb(preset.inverseGainLimitDb)

        _filterGain.value = preset.filterGain.coerceIn(0.1f, 100f)

        _lastWindowWriteSource.value = "applyPreset"
        _windowMs.value = preset.windowMs.coerceIn(2f, 500f)

        _lastAmpWriteSource.value = "applyPreset"
        _ampScale.value = preset.ampScale.coerceIn(0.25f, 30f)

        _eqEnabled.value = preset.eqEnabled

        // merge bands by id (import type from preset, keep label from existing list)
        val importedById = preset.eqBands.associateBy { it.id }
        _eqBands.update { list ->
            list.map { b ->
                val p = importedById[b.id] ?: return@map b
                val importedType = try {
                    EqBandType.valueOf(p.type)
                } catch (e: IllegalArgumentException) {
                    b.type  // fallback to existing type if invalid
                }
                b.copy(
                    enabled = p.enabled,
                    freqHz = p.freqHz.coerceIn(20f, 20000f),
                    gainDb = p.gainDb.coerceIn(-_eqGainLimitDb.value, _eqGainLimitDb.value),
                    q = p.q.coerceIn(0.2f, 6f),
                    type = importedType,
                )
            }
        }
    }

    /** 恢复一套“温和默认值”（不会影响录音文件） */
    fun resetFilterPresetToDefault() {
        _lowPassEnabled.value = false
        _lowPassCutoff.value = 20000f
        _lowPassStageCutoffs.value = List(8) { 20000f }
        _lowPassOrder.value = 1

        _highPassEnabled.value = false
        _highPassCutoff.value = 20f
        _highPassStageCutoffs.value = List(8) { 20f }
        _highPassOrder.value = 1

        _lowPassInverseEnabled.value = false
        _lowPassInverseCutoff.value = 30000f
        _lowPassInverseStageCutoffs.value = List(8) { 30000f }
        _lowPassInverseOrder.value = 1

        _highPassInverseEnabled.value = false
        _highPassInverseCutoff.value = 20f
        _highPassInverseStageCutoffs.value = List(8) { 20f }
        _highPassInverseOrder.value = 1

        _inverseGainLimitDb.value = DEFAULT_INVERSE_GAIN_LIMIT_DB

        _filterGain.value = 1f

        _lastWindowWriteSource.value = "resetDefault"
        _windowMs.value = 25f

        _lastAmpWriteSource.value = "resetDefault"
        _ampScale.value = 1f

        _eqEnabled.value = false
        resetEq()
    }

    internal val routes =
        StudioRoutes(application) { input ->
            _isMonitoring.value = false
            if (input) stopEngine()
            _engineError.value = if (input) "拾音器断开，已停止采集并保存录音" else "输出设备变更，已停止监听"
        }
    internal val frame = MutableStateFlow(ScopeFrame())
    internal val options = MutableStateFlow(ScopeConfig())
    internal val library by lazy { application.getSharedPreferences("studio_library", 0) }
    internal val comparison = mutableMapOf<String, FilterPreset>()
    internal var activeSlot = "A"
    internal val profiles = ProfileHistory()
    @Volatile private var streamNow: StudioScope? = null
    @Volatile private var frozen: Samples? = null
    private val ready =
        kotlinx.coroutines.channels.Channel<StudioScope>(
            kotlinx.coroutines.channels.Channel.CONFLATED
        )
    private val feedLock = Any()
    private val encoderLock = Any()
    private var writer: kotlinx.coroutines.channels.Channel<FloatArray>? = null
    private var writeJob: Job? = null
    private var safetyCopy: RandomAccessFile? = null

    private fun safetyFile(file: File) =
        File(
            File(getApplication<Application>().filesDir, "recovery").apply { mkdirs() },
            file.nameWithoutExtension + ".wav",
        )

    private var written = 0L
    @Volatile private var accepted = 0L
    private var takeRate = 44100
    private var writeFailed = false
    private var takeInfo = JSONObject()
    private var events = JSONArray()
    private var markers = JSONArray()
    internal val markerCount = MutableStateFlow(0)
    internal val currentRate
        get() = sampleRate

    internal fun configure(c: ScopeConfig) {
        options.value = c
        settingsPrefs
            .edit()
            .putString(
                "scope2",
                listOf(
                        c.timebase,
                        c.cycles,
                        c.autoIn,
                        c.autoOut,
                        c.meters,
                        c.frequency,
                        c.height,
                        c.floor,
                        c.speed,
                        c.ceiling,
                        c.seconds,
                        c.lead,
                    )
                    .joinToString(","),
            )
            .apply()
    }

    private fun newStream() =
        StudioScope(History(sampleRate, options.value.seconds)).also {
            streamNow = it
            frozen = null
            frame.value = ScopeFrame()
        }

    internal fun clearPeaks() {
        streamNow?.history?.clear()
    }

    internal fun freeze() {
        if (frozen != null) {
            frozen = null
            frame.value = frame.value.copy(offset = null)
            return
        }
        val h = streamNow?.history ?: return
        val s = h.snapshot()
        if (s.raw.isEmpty()) return
        frozen = s
        frame.value =
            frame.value.copy(
                offset = 0f,
                available = max(0f, s.raw.size.toFloat() / s.rate - frame.value.span / 1000),
            )
    }

    internal fun review(back: Float, ms: Float = frame.value.span) {
        val s = frozen ?: return
        frame.value = StudioScope.review(s, ms, back, frame.value)
    }

    private fun feedStudio(stream: StudioScope, x: FloatArray, y: FloatArray, n: Int) {
        if (stream !== streamNow) return
        val full =
            synchronized(feedLock) {
                stream.history.add(x, y, n)
                if (_isRecording.value && writer != null) {
                    if (writer!!.trySend(y.copyOf(n)).isSuccess) {
                        accepted += n
                        false
                    } else true
                } else false
            }
        ready.trySend(stream)
        if (full) {
            _engineError.value = "录音写入过慢，正在保存已接收部分"
            stopRecording()
        }
    }

    private fun bootStudio() {
        settingsPrefs.getString("scope2", null)?.split(",")?.let { v ->
            runCatching {
                options.value =
                    ScopeConfig(
                        v[0].toBoolean(),
                        v[1].toFloat(),
                        v[2].toBoolean(),
                        v[3].toBoolean(),
                        v[4].toBoolean(),
                        v[5].toBoolean(),
                        v[6].toFloat(),
                        v[7].toFloat(),
                        v[8].toFloat(),
                        v[9].toFloat(),
                        v[10].toInt(),
                        v[11].toInt(),
                    )
            }
        }
        settingsPrefs.getString("last.profile", null)?.let {
            runCatching { applyPreset(FilterPreset.fromJsonString(it)) }
        }
        profiles.reset(exportPreset())
        val interrupted = settingsPrefs.getString("take.pending", null)
        if (interrupted != null) recoverInterruptedTake(interrupted)
        viewModelScope.launch(Dispatchers.Default) {
            for (stream in ready) {
                if (stream !== streamNow || frozen != null) continue
                val f =
                    runCatching {
                            stream.analyze(
                                options.value,
                                _windowMs.value,
                                _triggerEnabled,
                                _publishRateOption.value.hz,
                            )
                        }
                        .getOrNull() ?: continue
                if (stream !== streamNow || frozen != null) continue
                frame.value = f
                _rawWaveform.value = f.raw
                _filteredWaveform.value = f.output
                _triggeredWindow.value = if (_triggerEnabled) f.output else floatArrayOf()
                _triggerResult.value = if (_triggerEnabled) f.result else null
                _immersiveFilteredWaveform.value = f.immersive
                _publishedWaveformSpanMs.value = f.span
                markWaveformPublished()
            }
        }
        viewModelScope.launch {
            var last = exportPreset()
            var saved = last
            var since = 0L
            while (isActive) {
                delay(80)
                val p = exportPreset()
                val now = SystemClock.elapsedRealtime()
                if (last != p) {
                    profiles.observe(p, now)
                    last = p
                    since = now
                    if (_isRecording.value) event(p)
                }
                if (now - since > 400 && saved != p) {
                    settingsPrefs.edit().putString("last.profile", p.toJsonString(false)).apply()
                    saved = p
                }
            }
        }
    }

    internal fun undo(redo: Boolean) {
        val now = exportPreset()
        profiles.observe(now, SystemClock.elapsedRealtime())
        profiles.move(now, redo)?.let { applyPreset(it) }
    }

    private fun event(p: FilterPreset) {
        events.put(
            JSONObject()
                .put("ms", accepted * 1000 / takeRate)
                .put("preset", JSONObject(p.toJsonString(false)))
        )
        checkpoint()
    }

    private fun checkpoint() {
        settingsPrefs.edit().putString("take.pending", takeInfo.toString()).apply()
    }

    internal fun mark() {
        if (!_isRecording.value) return
        markers.put(accepted * 1000 / takeRate)
        markerCount.value = markers.length()
        checkpoint()
    }

    internal fun annotate(id: String, note: String) {
        _allRecordings.update { list -> list.map { if (it.id == id) it.copy(note = note) else it } }
        persistRecordingsToPrefs()
    }

    private fun beginTake(file: File, lead: Int) {
        val q = kotlinx.coroutines.channels.Channel<FloatArray>(100)
        _recordingDurationMs.value = 0L
        takeRate = sampleRate
        written = 0
        writeFailed = false
        if (file.extension == "m4a") {
            val backup = safetyFile(file)
            check(backup.createNewFile()) { "无法创建恢复副本" }
            run {
                safetyCopy = RandomAccessFile(backup, "rw")
                writeWavHeader(safetyCopy!!, recordingActiveSampleRateHz, 0)
            }
        }
        markers = JSONArray()
        events = JSONArray()
        markerCount.value = 0
        takeInfo =
            JSONObject()
                .put("path", file.absolutePath)
                .put("rate", recordingActiveSampleRateHz)
                .put("device", if (_useImportedSignal.value) "导入音频" else routes.input.value)
                .put("format", _recordingFormat.value.label)
                .put("date", System.currentTimeMillis())
                .put("markers", markers)
                .put("events", events)
        synchronized(feedLock) {
            val length = lead.coerceIn(0, options.value.seconds) * takeRate
            val prior = if (length > 0) streamNow?.history?.snapshot(length)?.out else null
            accepted = prior?.size?.toLong() ?: 0L
            if (prior != null && prior.isNotEmpty()) q.trySend(prior)
            takeInfo.put("leadMs", accepted * 1000 / takeRate)
            writer = q
            _isRecording.value = true
        }
        event(exportPreset())
        writeJob =
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                var nextCheck = 0L
                var warned = false
                try {
                    for (block in q) {
                        var pos = 0
                        while (pos < block.size) {
                            val n = min(takeRate / 50, block.size - pos)
                            val pcm =
                                ShortArray(n) {
                                    (block[pos + it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                }
                            writeRecordingPcm(pcm, n)
                            if (writeFailed) return@launch
                            written += n
                            pos += n
                            _recordingDurationMs.value = written * 1000 / takeRate
                            if (written >= nextCheck) {
                                nextCheck = written + takeRate * 2
                                wavOut?.fd?.sync()
                                safetyCopy?.fd?.sync()
                                val space =
                                    min(
                                        file.parentFile?.usableSpace ?: Long.MAX_VALUE,
                                        getApplication<Application>().filesDir.usableSpace,
                                    )
                                if (space < 8_000_000 || wavDataBytes > 4_290_000_000L) {
                                    _engineError.value = "容量不足，已结束录音"
                                    stopRecording()
                                    return@launch
                                }
                                if (space < 100_000_000 && !warned) {
                                    warned = true
                                    _engineError.value = "录音存储空间不足 100 MB"
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    writeFailed = true
                    _engineError.value = "写入中断：${e.message}"
                    stopRecording()
                }
            }
    }

    private fun aacDuration(file: File): Double {
        val parser = MediaExtractor()
        try {
            parser.setDataSource(file.absolutePath)
            return parser.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1e6
        } finally {
            parser.release()
        }
    }

    internal fun recoverInterruptedTake(json: String) {
        runCatching {
                val info = JSONObject(json)
                val original = File(info.getString("path"))
                val backup = safetyFile(original)
                val f =
                    if (original.extension == "m4a" && backup.length() > 44) backup else original
                if (_allRecordings.value.any { it.details == json }) return@runCatching
                require(f.isFile && f.name.matches(Regex("rec_[0-9]+[.](wav|m4a)")))
                if (
                    _allRecordings.value.none { it.fileURL == f.absolutePath || it.details == json }
                ) {
                    val sr = info.getInt("rate")
                    require(sr in 8000..192000)
                    val duration =
                        if (f.extension == "wav") {
                            val bytes = (f.length() - 44) / 2 * 2
                            require(bytes > 0 && sr > 0)
                            RandomAccessFile(f, "rw").use { finalizeWavRecording(it, sr, bytes) }
                            bytes.toDouble() / 2 / sr
                        } else {
                            aacDuration(f)
                        }
                    require(duration > 0)
                    if (f == backup) info.put("format", "WAV · 异常恢复")
                    _allRecordings.update {
                        it +
                            RecordedClip(
                                date = info.getLong("date"),
                                duration = duration,
                                fileURL = f.absolutePath,
                                customName = "恢复 · " + nextRecordingDisplayName(),
                                details = json,
                            )
                    }
                    persistRecordingsToPrefs()
                    _engineError.value = "已恢复中断录音，请检查末尾"
                }
            }
            .onFailure {
                _engineError.value = "中断录音无法验证，保留原文件及恢复记录"
                settingsPrefs
                    .edit()
                    .putString("unverified." + System.currentTimeMillis(), json)
                    .apply()
            }
        settingsPrefs.edit().remove("take.pending").apply()
    }

    init {
        bootStudio()
    }
}
