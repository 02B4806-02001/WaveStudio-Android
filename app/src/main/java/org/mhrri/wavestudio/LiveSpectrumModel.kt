package org.mhrri.wavestudio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.ln

/** Bounded input copying on the audio thread; FFT/color work on a dedicated coroutine. */
internal class LiveSpectrumModel {
    private val inputLock = Any()
    private val imageLock = Any()
    private val ring = FloatArray(SpectrumAnalysis.MAX_FRAME * 8)
    private var total = 0L
    private var rate = 0
    private var generation = 0
    private var preview: FloatArray? = null
    @Volatile private var active = false
    @Volatile private var sensitivity = 20
    private var job: Job? = null
    private var bitmap: Bitmap? = null
    private var nextColumn = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    fun ingest(samples: FloatArray, count: Int, sampleRate: Int) {
        if (!active || sampleRate <= 0) return
        synchronized(inputLock) {
            if (!active) return
            if (preview != null) { preview = null; total = 0; generation++ }
            if (rate != sampleRate) { rate = sampleRate; total = 0; generation++ }
            val n = count.coerceIn(0, samples.size)
            val kept = minOf(n, ring.size)
            val start = ((total + n - kept) % ring.size).toInt()
            val first = minOf(kept, ring.size - start)
            samples.copyInto(ring, start, n - kept, n - kept + first)
            samples.copyInto(ring, 0, n - kept + first, n)
            total += n
        }
    }

    fun setSensitivity(value: Int) { sensitivity = value.coerceIn(0, 100) }

    /** Test mode has a static preview, not a running audio stream. */
    fun preview(samples: FloatArray, sampleRate: Int) {
        if (!active) return
        synchronized(inputLock) {
            if (rate != sampleRate || preview == null) { rate = sampleRate; generation++; total = 0 }
            preview = samples
        }
    }

    fun start(scope: CoroutineScope) {
        if (active) return
        synchronized(inputLock) { total = 0; rate = 0; preview = null; generation++; active = true }
        job = scope.launch(Dispatchers.Default) {
            val analyzer = SpectrumAnalysis()
            val history = ShortArray(WIDTH * SpectrumAnalysis.BANDS)
            val columnPixels = IntArray(SpectrumAnalysis.BANDS)
            val columnValues = ShortArray(SpectrumAnalysis.BANDS)
            var colors = IntArray(65536) { WaveTonePalette.color(it, sensitivity) }
            var appliedSensitivity = sensitivity
            var seenGeneration = -1
            var columnNumber = 0L
            var previewClock = System.nanoTime()
            var analyzedPreview: FloatArray? = null
            var previewValues: ShortArray? = null
            var frame = FloatArray(0)
            synchronized(imageLock) {
                bitmap = Bitmap.createBitmap(WIDTH, SpectrumAnalysis.BANDS, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
                nextColumn = 0
            }
            try {
                while (isActive && active) {
                    var changed = false
                    val desiredSensitivity = sensitivity
                    if (desiredSensitivity != appliedSensitivity) {
                        colors = IntArray(65536) { WaveTonePalette.color(it, desiredSensitivity) }
                        // Only on slider release; preserve the UInt16 history for recoloring.
                        for (x in 0 until WIDTH) {
                            ensureActive()
                            for (y in columnPixels.indices) columnPixels[y] = colors[history[x * SpectrumAnalysis.BANDS + y].toInt() and 65535]
                            synchronized(imageLock) { bitmap?.setPixels(columnPixels, 0, 1, x, 0, 1, columnPixels.size) }
                        }
                        appliedSensitivity = desiredSensitivity
                        changed = true
                    }
                    // Bound catch-up work. Input has bounded storage even if analysis is slow.
                    repeat(8) {
                        ensureActive()
                        var snapshotRate = 0
                        var ready = false
                        var reset = false
                        var isPreview = false
                        var missingColumns = 0
                        var span = 1
                        synchronized(inputLock) {
                            if (seenGeneration != generation) {
                                seenGeneration = generation; columnNumber = 0; reset = true
                                previewClock = System.nanoTime()
                            }
                            snapshotRate = rate
                            val length = SpectrumAnalysis.frameSize(rate)
                            val hop = rate / 80.0
                            val previewFrame = preview
                            if (previewFrame != null && previewFrame.size >= length) {
                                isPreview = true
                                if (System.nanoTime() - previewClock >= 12_500_000L) {
                                    frame = previewFrame
                                    previewClock += 12_500_000L
                                    ready = true
                                }
                            } else if (rate > 0 && total >= length) {
                                // Columns are positions on the sample clock, including time
                                // already overwritten. Resume at the OLDEST readable window.
                                val oldest = kotlin.math.ceil((total - ring.size) / hop).toLong().coerceAtLeast(0)
                                if (columnNumber < oldest) {
                                    missingColumns = (oldest - columnNumber).coerceAtMost(WIDTH.toLong()).toInt()
                                    columnNumber = oldest
                                }
                                val last = kotlin.math.floor((total - length) / hop).toLong()
                                val pending = last - columnNumber + 1
                                if (pending > 0) {
                                    // Under load reduce FFT density, keeping the original display
                                    // duration. A measurement represents at most 100 ms of audio.
                                    span = ((pending + 3) / 4).coerceIn(1L, 8L).toInt()
                                    val centerColumn = columnNumber + span / 2
                                    val sampleOffset = kotlin.math.round(centerColumn * hop).toLong()
                                    if (frame.size != length) frame = FloatArray(length)
                                    val start = (sampleOffset % ring.size).toInt()
                                    val first = minOf(length, ring.size - start)
                                    ring.copyInto(frame, 0, start, start + first)
                                    ring.copyInto(frame, first, 0, length - first)
                                    columnNumber += span
                                    ready = true
                                }
                            }
                        }
                        if (reset) {
                            history.fill(0)
                            synchronized(imageLock) { bitmap?.eraseColor(android.graphics.Color.BLACK); nextColumn = 0 }
                            changed = true
                        }
                        if (ready) {
                            val values = if (isPreview && analyzedPreview === frame && previewValues != null) {
                                previewValues!!
                            } else {
                                analyzer.analyze(frame, snapshotRate).also {
                                    analyzedPreview = if (isPreview) frame else null
                                    previewValues = if (isPreview) it else null
                                }
                            }
                            synchronized(imageLock) {
                                if (missingColumns > 0) {
                                    columnPixels.fill(android.graphics.Color.BLACK)
                                    repeat(missingColumns) {
                                        val offset = nextColumn * SpectrumAnalysis.BANDS
                                        history.fill(0, offset, offset + SpectrumAnalysis.BANDS)
                                        bitmap?.setPixels(columnPixels, 0, 1, nextColumn, 0, 1, columnPixels.size)
                                        nextColumn = (nextColumn + 1) % WIDTH
                                    }
                                }
                                for (y in columnPixels.indices) {
                                    val value = values[SpectrumAnalysis.BANDS - 1 - y]
                                    columnValues[y] = value
                                    columnPixels[y] = colors[value.toInt() and 65535]
                                }
                                repeat(span) {
                                    columnValues.copyInto(history, nextColumn * SpectrumAnalysis.BANDS)
                                    bitmap?.setPixels(columnPixels, 0, 1, nextColumn, 0, 1, columnPixels.size)
                                    nextColumn = (nextColumn + 1) % WIDTH
                                }
                            }
                            changed = true
                        }
                    }
                    if (changed) _revision.value++
                    delay(33)
                }
            } finally {
                synchronized(imageLock) { bitmap = null }
            }
        }
    }

    suspend fun stop() {
        active = false
        job?.cancelAndJoin()
        job = null
    }

    fun draw(canvas: Canvas, width: Int, height: Int, viewport: SpectrumViewport) {
        synchronized(imageLock) {
            val image = bitmap ?: return
            val fullWidth = width * 40f / viewport.seconds
            val left = width - fullWidth
            val logRange = ln(500f)
            val topFraction = ln(20000f / viewport.upperHz) / logRange
            val span = ln(viewport.upperHz / viewport.lowerHz) / logRange
            val fullHeight = height / span
            val top = -topFraction * fullHeight
            val split = (WIDTH - nextColumn) / WIDTH.toFloat()
            canvas.drawBitmap(image, Rect(nextColumn, 0, WIDTH, image.height), RectF(left, top, left + fullWidth * split, top + fullHeight), paint)
            if (nextColumn > 0) canvas.drawBitmap(image, Rect(0, 0, nextColumn, image.height), RectF(left + fullWidth * split, top, width.toFloat(), top + fullHeight), paint)
        }
    }

    companion object { const val WIDTH = 3200 }
}
