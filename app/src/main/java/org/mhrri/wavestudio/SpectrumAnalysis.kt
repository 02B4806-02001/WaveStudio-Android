package org.mhrri.wavestudio

import kotlin.math.*

/** Display-only port of the iOS center-aligned multi-resolution analyzer. */
internal class SpectrumAnalysis {
    companion object {
        const val BANDS = 1536
        const val MAX_FRAME = 32768
        fun frameSize(rate: Int) = when {
            rate < 16000 -> 8192
            rate < 32000 -> 16384
            else -> MAX_FRAME
        }
        fun frequency(band: Double) = 40.0 * exp(ln(500.0) * band / BANDS)
    }

    private val kernels = (9..15).associate { (1 shl it).let { n -> n to Kernel(n) } }
    private val boundaries = DoubleArray(BANDS + 1) { frequency(it.toDouble()) }

    fun analyze(samples: FloatArray, rate: Int): ShortArray {
        val result = ShortArray(BANDS)
        val length = frameSize(rate)
        if (rate <= 0 || samples.size < length) return result
        val sizes = intArrayOf(length, length / 4, length / 16)
        val spectra = sizes.map { kernels.getValue(it).analyze(samples, samples.size - length + (length - it) / 2) }
        for (band in 0 until BANDS) {
            val low = boundaries[band]
            val high = boundaries[band + 1]
            if (low >= rate / 2.0) continue
            val center = sqrt(low * high)
            fun magnitude(resolution: Int): Double {
                val binWidth = rate.toDouble() / sizes[resolution]
                val lastBin = sizes[resolution] / 2
                val first = max(1, ceil(low / binWidth).toInt())
                val last = min(lastBin, floor(high / binWidth).toInt())
                val spectrum = spectra[resolution]
                if (first <= last) {
                    var peak = 0.0
                    for (i in first..last) peak = max(peak, spectrum[i])
                    return peak
                }
                val position = (center / binWidth).coerceIn(1.0, lastBin.toDouble())
                val i = position.toInt()
                return spectrum[i] + (spectrum[min(lastBin, i + 1)] - spectrum[i]) * (position - i)
            }
            val amplitude = when {
                center < 300 -> magnitude(0)
                center < 600 -> { val t = ln(center / 300) / ln(2.0); magnitude(0) * (1 - t) + magnitude(1) * t }
                center < 2000 -> magnitude(1)
                center < 4000 -> { val t = ln(center / 2000) / ln(2.0); magnitude(1) * (1 - t) + magnitude(2) * t }
                else -> magnitude(2)
            }
            result[band] = (amplitude * 65535).coerceIn(0.0, 65535.0).toInt().toShort()
        }
        return result
    }

    private class Kernel(val n: Int) {
        private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
        private val scale = 2 / window.sum()
        private val real = DoubleArray(n)
        private val imaginary = DoubleArray(n)
        private val amplitudes = DoubleArray(n / 2 + 1)
        private val reverse = IntArray(n) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(n)) }
        private val cosines = DoubleArray(n / 2) { cos(-2 * PI * it / n) }
        private val sines = DoubleArray(n / 2) { sin(-2 * PI * it / n) }

        fun analyze(samples: FloatArray, offset: Int): DoubleArray {
            for (i in 0 until n) {
                val sample = samples[offset + i]
                real[reverse[i]] = (if (sample.isFinite()) sample.toDouble() else 0.0) * window[i]
                imaginary[i] = 0.0
            }
            var length = 2
            while (length <= n) {
                val half = length / 2
                val step = n / length
                var start = 0
                while (start < n) {
                    for (j in 0 until half) {
                        val a = start + j
                        val b = a + half
                        val c = cosines[j * step]
                        val s = sines[j * step]
                        val r = real[b] * c - imaginary[b] * s
                        val im = real[b] * s + imaginary[b] * c
                        real[b] = real[a] - r
                        imaginary[b] = imaginary[a] - im
                        real[a] += r
                        imaginary[a] += im
                    }
                    start += length
                }
                length *= 2
            }
            // Inputs are finite Floats, so squared FFT components fit in Double.
            for (i in amplitudes.indices) amplitudes[i] = sqrt(real[i] * real[i] + imaginary[i] * imaginary[i]) * scale
            amplitudes[0] *= 0.5
            amplitudes[n / 2] *= 0.5
            return amplitudes
        }
    }
}

internal data class SpectrumViewport(val lowerHz: Float = 40f, val upperHz: Float = 20000f, val seconds: Float = 20f) {
    fun lower(value: Float) = copy(lowerHz = value.coerceIn(40f, min(upperHz - 1f, upperHz / MIN_RATIO)))
    fun upper(value: Float) = copy(upperHz = value.coerceIn(max(lowerHz + 1f, lowerHz * MIN_RATIO), 20000f))
    fun frequency(fraction: Float) = upperHz * (lowerHz / upperHz).pow(fraction.coerceIn(0f, 1f))
    companion object { private val MIN_RATIO = 500f.pow(1f / SpectrumAnalysis.BANDS) }
}
