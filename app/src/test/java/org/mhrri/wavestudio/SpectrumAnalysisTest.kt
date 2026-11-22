package org.mhrri.wavestudio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class SpectrumAnalysisTest {
    private fun tone(amplitude: Double, bin: Int = 186) = FloatArray(32768) {
        (amplitude * sin(2 * PI * bin * it / 32768)).toFloat()
    }
    private fun unsigned(values: ShortArray) = values.map { it.toInt() and 65535 }
    private fun band(hz: Double) = (ln(hz / 40) / ln(500.0) * 1536).toInt()

    @Test fun silenceAndNonFiniteSamplesStayBlack() {
        val analyzer = SpectrumAnalysis()
        for (value in listOf(0f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertTrue(analyzer.analyze(FloatArray(32768) { value }, 44100).all { it == 0.toShort() })
        }
    }

    @Test fun calibratedToneMatchesIosFrequencyAndAmplitudeContract() {
        val analyzer = SpectrumAnalysis()
        val quiet = unsigned(analyzer.analyze(tone(0.01), 44100))
        val loud = unsigned(analyzer.analyze(tone(0.04), 44100))
        val peak = loud.indices.maxBy { loud[it] }
        val expected = 186.0 * 44100 / 32768
        assertTrue(expected >= SpectrumAnalysis.frequency(peak.toDouble()))
        assertTrue(expected <= SpectrumAnalysis.frequency(peak + 1.0))
        assertEquals(0.04, loud[peak] / 65535.0, 0.0001)
        assertEquals(4.0, loud[peak].toDouble() / quiet[peak], 0.02)
    }

    @Test fun lowRateUsesShorterWindowAndLeavesAboveNyquistBlack() {
        val analyzer = SpectrumAnalysis()
        assertEquals(8192, SpectrumAnalysis.frameSize(8000))
        val samples = FloatArray(8192) { (0.04 * sin(2 * PI * 100 * it / 8000)).toFloat() }
        val spectrum = unsigned(analyzer.analyze(samples, 8000))
        assertTrue(spectrum.any { it > 0 })
        for (i in spectrum.indices) if (SpectrumAnalysis.frequency(i.toDouble()) >= 4000) assertEquals(0, spectrum[i])
    }

    @Test fun closeLowTonesRemainSeparated() {
        val samples = FloatArray(32768) {
            val t = (it - 16384) / 44100.0
            (0.03 * (sin(2 * PI * 100 * t) + sin(2 * PI * 104 * t))).toFloat()
        }
        val spectrum = unsigned(SpectrumAnalysis().analyze(samples, 44100))
        val peaks = min(spectrum[band(100.0)], spectrum[band(104.0)])
        assertTrue(peaks > 0)
        assertTrue(spectrum[band(102.0)].toDouble() / peaks < 0.6)
    }

    @Test fun highFrequencyTransientWindowsAreCenterAligned() {
        val analyzer = SpectrumAnalysis()
        fun burst(offset: Double) = FloatArray(32768) {
            val t = (it - 16384) / 44100.0
            if (abs(t - offset) < 0.01) (0.1 * sin(2 * PI * 4000 * t)).toFloat() else 0f
        }
        val centered = unsigned(analyzer.analyze(burst(0.0), 44100))[band(4000.0)]
        val displaced = unsigned(analyzer.analyze(burst(0.06), 44100))[band(4000.0)]
        assertTrue(centered > 0)
        assertTrue(displaced.toDouble() / centered < 0.01)
    }

    @Test fun paletteUsesOriginalReferenceValues() {
        assertEquals(192, WaveTonePalette.rgb.size)
        assertEquals(0x0008FF, WaveTonePalette.rgb[64])
        assertEquals(0x08FF00, WaveTonePalette.rgb[128])
        assertEquals(0xFF0000, WaveTonePalette.rgb[191])
        assertEquals(64, WaveTonePalette.index(1639, 20))
        assertEquals(128, WaveTonePalette.index(3277, 20))
        assertEquals(191, WaveTonePalette.index(4890, 20))
        assertEquals(0, WaveTonePalette.index(65535, 0))
    }

    @Test fun viewportLimitsCannotCrossAndFrequencyAxisIsLogarithmic() {
        val viewport = SpectrumViewport().upper(100f).lower(1000f)
        assertTrue(viewport.lowerHz < viewport.upperHz)
        assertEquals(99f, viewport.lowerHz, 0.001f)
        assertEquals(sqrt(40f * 20000f), SpectrumViewport().frequency(0.5f), 0.001f)
    }
}
