package org.mhrri.wavestudio

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class LiveSpectrumInstrumentedTest {
    @Test fun overwrittenInputKeepsElapsedTimeInsteadOfJoiningDistantColumns() = runBlocking {
        val model = LiveSpectrumModel()
        val rate = 48000
        val window = SpectrumAnalysis.frameSize(rate)
        val image = Bitmap.createBitmap(800, 384, Bitmap.Config.ARGB_8888)
        fun coloredColumn(x: Int): Boolean {
            model.draw(Canvas(image), 800, 384, SpectrumViewport(seconds = 10f))
            return (0 until 384).any { image.getPixel(x, it) and 0xffffff != 0 }
        }
        model.start(this)
        try {
            val first = FloatArray(window) { (0.3 * sin(2 * PI * 250 * it / rate)).toFloat() }
            model.ingest(first, first.size, rate)
            withTimeout(10000) { while (!coloredColumn(799)) delay(30) }
            // Six seconds arrive before the worker can run. Some early windows are overwritten,
            // but five seconds of recoverable sweep must still occupy five seconds on the plot.
            val sweep = FloatArray(6 * rate) {
                val t = it.toDouble() / rate
                (0.3 * sin(2 * PI * (250 * t + 100 * t * t))).toFloat()
            }
            model.ingest(sweep, sweep.size, rate)
            withTimeout(15000) { while (!coloredColumn(319)) delay(60) }
            assertTrue("retained sweep must occupy the intervening time", coloredColumn(560))
            assertFalse("overwritten windows must leave an actual time gap", coloredColumn(350))
        } finally { model.stop(); image.recycle() }
    }
    @Test fun continuousInputRecolorsHistoryAndStopsWithoutChangingSamples() = runBlocking {
        val model = LiveSpectrumModel()
        val image = Bitmap.createBitmap(800, 384, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(800 * 384)
        fun hasColor(): Boolean {
            image.eraseColor(android.graphics.Color.BLACK)
            model.draw(Canvas(image), image.width, image.height, SpectrumViewport(seconds = 5f))
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return pixels.any { it and 0xFFFFFF != 0 }
        }
        val samples = FloatArray(44100) { (0.04 * sin(2 * PI * 250 * it / 44100)).toFloat() }
        val original = samples.copyOf()
        model.start(this)
        try {
            model.ingest(samples, samples.size, 44100)
            withTimeout(10000) { while (!hasColor()) delay(50) }
            assertArrayEquals(original, samples, 0f)
            model.setSensitivity(0)
            withTimeout(10000) { while (hasColor()) delay(50) }
            model.setSensitivity(20)
            withTimeout(10000) { while (!hasColor()) delay(50) }
        } finally { model.stop() }
        val stoppedRevision = model.revision.value
        model.ingest(samples, samples.size, 44100)
        delay(100)
        assertEquals(stoppedRevision, model.revision.value)
        image.recycle()
    }

    @Test fun staticTestPreviewCanRestartWithoutKeepingAnOldConsumer() = runBlocking {
        val model = LiveSpectrumModel()
        repeat(3) {
            val before = model.revision.value
            model.start(this)
            model.preview(FloatArray(32768) { index -> (0.1 * sin(2 * PI * 440 * index / 44100)).toFloat() }, 44100)
            try {
                withTimeout(10000) { while (model.revision.value <= before + 1) delay(50) }
            } finally { model.stop() }
        }
    }
}
