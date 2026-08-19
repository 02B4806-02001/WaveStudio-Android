package org.mhrri.wavestudio

import kotlin.math.abs
import kotlin.math.min

/**
 * Peak-preserving sampler used by both the production waveform publisher and Trigger tests.
 *
 * Keeping this operation shared matters because Trigger stability is judged on the rendered
 * waveform, not on the higher-resolution analysis buffer that precedes it.
 */
internal fun downsamplePeakFloatArray(
    input: FloatArray,
    start: Int,
    endExclusive: Int,
    targetPoints: Int,
): FloatArray {
    val n = (endExclusive - start).coerceAtLeast(0)
    if (n <= 0 || targetPoints <= 0) return floatArrayOf()
    if (n <= targetPoints) return input.copyOfRange(start, endExclusive)

    val bucketSize = n.toFloat() / targetPoints
    return FloatArray(targetPoints) { point ->
        val bucketStart = start + (point * bucketSize).toInt()
        val bucketEnd =
            min(start + ((point + 1) * bucketSize).toInt(), endExclusive)
        var peak = 0f
        for (sampleIndex in bucketStart until bucketEnd) {
            val sample = input[sampleIndex]
            if (abs(sample) > abs(peak)) peak = sample
        }
        peak
    }
}

// ===== Waveform downsample =====
internal fun downsamplePeak(input: List<Float>, targetPoints: Int): List<Float> {
    if (input.isEmpty()) return emptyList()
    if (input.size <= targetPoints) return input

    val bucketSize = input.size.toFloat() / targetPoints
    val out = ArrayList<Float>(targetPoints)

    for (i in 0 until targetPoints) {
        val start = (i * bucketSize).toInt()
        val end = min(((i + 1) * bucketSize).toInt(), input.size)
        var peak = 0f
        for (j in start until end) {
            val v = input[j]
            if (abs(v) > abs(peak)) peak = v
        }
        out.add(peak)
    }
    return out
}

internal fun resampleLinearFloatArray(
    input: FloatArray,
    start: Int,
    endExclusive: Int,
    targetPoints: Int,
): FloatArray {
    val n = (endExclusive - start).coerceAtLeast(0)
    if (n <= 0 || targetPoints <= 0) return floatArrayOf()
    if (n == 1) return FloatArray(targetPoints) { input[start] }
    if (targetPoints == 1) return floatArrayOf(input[start])

    val out = FloatArray(targetPoints)
    val lastSourceIndex = (n - 1).toFloat()
    val lastTargetIndex = (targetPoints - 1).toFloat().coerceAtLeast(1f)
    for (i in 0 until targetPoints) {
        val pos = (i.toFloat() / lastTargetIndex) * lastSourceIndex
        val base = pos.toInt().coerceIn(0, n - 1)
        val next = (base + 1).coerceAtMost(n - 1)
        val frac = pos - base.toFloat()
        val a = input[start + base]
        val b = input[start + next]
        out[i] = a + (b - a) * frac
    }
    return out
}
