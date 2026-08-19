package org.mhrri.wavestudio

import kotlin.math.*

internal fun firstOrderLowPass(input: List<Float>, sampleRate: Int, cutoffHz: Float): List<Float> {
    if (input.isEmpty()) return emptyList()
    // Pre-warped bilinear transform of an analog RC low-pass.  This keeps
    // the digital response at -3 dB exactly at cutoffHz for every stage.
    val k = tustinRcK(sampleRate, cutoffHz)
    val b = k / (1f + k)
    val a1 = (k - 1f) / (1f + k)

    val out = ArrayList<Float>(input.size)
    var y = 0f
    var xPrev = 0f
    for (x in input) {
        y = b * (x + xPrev) - a1 * y
        out.add(y)
        xPrev = x
    }
    return out
}
internal fun firstOrderHighPass(input: List<Float>, sampleRate: Int, cutoffHz: Float): List<Float> {
    if (input.isEmpty()) return emptyList()
    // Pre-warped bilinear transform of an analog RC high-pass.  This keeps
    // the digital response at -3 dB exactly at cutoffHz for every stage.
    val k = tustinRcK(sampleRate, cutoffHz)
    val b = 1f / (1f + k)
    val a1 = (k - 1f) / (1f + k)

    val out = ArrayList<Float>(input.size)
    var y = 0f
    var xPrev = 0f
    for (x in input) {
        y = b * (x - xPrev) - a1 * y
        out.add(y)
        xPrev = x
    }
    return out
}

internal fun biquadProcess(input: List<Float>, biquad: Biquad): List<Float> {
    val out = ArrayList<Float>(input.size)
    var x1 = 0f
    var x2 = 0f
    var y1 = 0f
    var y2 = 0f
    for (x0 in input) {
        val y0 = biquad.b0 * x0 + biquad.b1 * x1 + biquad.b2 * x2 - biquad.a1 * y1 - biquad.a2 * y2
        out.add(y0)
        x2 = x1
        x1 = x0
        y2 = y1
        y1 = y0
    }
    return out
}

internal fun biquadProcess(input: List<Float>, biquad: RtBiquad): List<Float> {
    val out = ArrayList<Float>(input.size)
    var z1 = 0f
    var z2 = 0f
    for (x in input) {
        val yRaw = biquad.b0 * x + z1
        val y = if (yRaw.isFinite()) yRaw else 0f
        z1 = biquad.b1 * x - biquad.a1 * y + z2
        z2 = biquad.b2 * x - biquad.a2 * y
        if (!z1.isFinite() || !z2.isFinite()) {
            z1 = 0f
            z2 = 0f
        }
        out.add(y)
    }
    return out
}

internal data class Biquad(val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float)

internal fun designLowPass(sampleRate: Int, cutoffHz: Float, q: Float): Biquad {
    val w0 = (2f * PI.toFloat() * cutoffHz) / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2f * q)

    val b0 = (1f - cosW0) / 2f
    val b1 = 1f - cosW0
    val b2 = (1f - cosW0) / 2f
    val a0 = 1f + alpha
    val a1 = -2f * cosW0
    val a2 = 1f - alpha

    return Biquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

internal fun designHighPass(sampleRate: Int, cutoffHz: Float, q: Float): Biquad {
    val w0 = (2f * PI.toFloat() * cutoffHz) / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2f * q)

    val b0 = (1f + cosW0) / 2f
    val b1 = -(1f + cosW0)
    val b2 = (1f + cosW0) / 2f
    val a0 = 1f + alpha
    val a1 = -2f * cosW0
    val a2 = 1f - alpha

    return Biquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

/**
 * RBJ Audio EQ Cookbook: Peaking EQ
 * gainDb: positive boosts, negative cuts
 */
internal fun designPeakingEq(sampleRate: Int, centerHz: Float, q: Float, gainDb: Float): Biquad {
    val w0 = (2f * PI.toFloat() * centerHz) / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val a = 10f.pow(gainDb / 40f) // sqrt(10^(dBgain/20))
    val alpha = sinW0 / (2f * q)

    val b0 = 1f + alpha * a
    val b1 = -2f * cosW0
    val b2 = 1f - alpha * a
    val a0 = 1f + alpha / a
    val a1 = -2f * cosW0
    val a2 = 1f - alpha / a

    return Biquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

/**
 * RBJ Audio EQ Cookbook: Low Shelf
 * slope: use q parameter as shelf slope (S). Typical 0.5..1.0.
 */
internal fun designLowShelf(sampleRate: Int, centerHz: Float, slope: Float, gainDb: Float): Biquad {
    val w0 = (2f * PI.toFloat() * centerHz) / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val a = 10f.pow(gainDb / 40f)
    val s = safeShelfSlope(slope, gainDb)

    val alphaTerm = max((a + 1f / a) * (1f / s - 1f) + 2f, 0f)
    val alpha = sinW0 / 2f * sqrt(alphaTerm)
    val twoSqrtAAlpha = 2f * sqrt(a) * alpha

    val b0 = a * ((a + 1f) - (a - 1f) * cosW0 + twoSqrtAAlpha)
    val b1 = 2f * a * ((a - 1f) - (a + 1f) * cosW0)
    val b2 = a * ((a + 1f) - (a - 1f) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1f) + (a - 1f) * cosW0 + twoSqrtAAlpha
    val a1 = -2f * ((a - 1f) + (a + 1f) * cosW0)
    val a2 = (a + 1f) + (a - 1f) * cosW0 - twoSqrtAAlpha

    return Biquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

/**
 * RBJ Audio EQ Cookbook: High Shelf
 * slope: use q parameter as shelf slope (S). Typical 0.5..1.0.
 */
internal fun designHighShelf(sampleRate: Int, centerHz: Float, slope: Float, gainDb: Float): Biquad {
    val w0 = (2f * PI.toFloat() * centerHz) / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val a = 10f.pow(gainDb / 40f)
    val s = safeShelfSlope(slope, gainDb)

    val alphaTerm = max((a + 1f / a) * (1f / s - 1f) + 2f, 0f)
    val alpha = sinW0 / 2f * sqrt(alphaTerm)
    val twoSqrtAAlpha = 2f * sqrt(a) * alpha

    val b0 = a * ((a + 1f) + (a - 1f) * cosW0 + twoSqrtAAlpha)
    val b1 = -2f * a * ((a - 1f) + (a + 1f) * cosW0)
    val b2 = a * ((a + 1f) + (a - 1f) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1f) - (a - 1f) * cosW0 + twoSqrtAAlpha
    val a1 = 2f * ((a - 1f) - (a + 1f) * cosW0)
    val a2 = (a + 1f) - (a - 1f) * cosW0 - twoSqrtAAlpha

    return Biquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}
