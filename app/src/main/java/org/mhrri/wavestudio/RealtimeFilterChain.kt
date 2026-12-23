package org.mhrri.wavestudio

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tan

// ===== Lightweight realtime biquad (no boxing/alloc) for monitor+record path =====
internal data class RtBiquad(val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float)

internal const val DEFAULT_INVERSE_GAIN_LIMIT_DB = 48f
internal const val MIN_INVERSE_GAIN_LIMIT_DB = 12f
internal const val MAX_INVERSE_GAIN_LIMIT_DB = 100f
internal const val INVERSE_GAIN_SOFT_OVERSHOOT_DB = 1.5f

internal fun clampInverseGainLimitDb(value: Float): Float =
    value.coerceIn(MIN_INVERSE_GAIN_LIMIT_DB, MAX_INVERSE_GAIN_LIMIT_DB)

/**
 * C1-continuous soft cap in the gain domain. Gain below the configured limit is
 * unchanged; excess gain bends smoothly toward limit + soft overshoot.
 */
internal fun softCapInverseGainDb(unlimitedGainDb: Float, limitDb: Float): Float {
    val knee = clampInverseGainLimitDb(limitDb)
    if (unlimitedGainDb <= knee) return unlimitedGainDb.coerceAtLeast(0f)
    if (!unlimitedGainDb.isFinite()) return knee + INVERSE_GAIN_SOFT_OVERSHOOT_DB

    val excess = unlimitedGainDb - knee
    val curvedExcess = INVERSE_GAIN_SOFT_OVERSHOOT_DB * (2f / PI.toFloat()) *
        atan((PI.toFloat() / 2f) * excess / INVERSE_GAIN_SOFT_OVERSHOOT_DB)
    return knee + curvedExcess
}

// RBJ shelf filter's S has a gain-dependent stability limit. Clamp to avoid negative sqrt term.
internal fun safeShelfSlope(rawSlope: Float, gainDb: Float): Float {
    val s = rawSlope.coerceIn(0.1f, 18f)
    val a = 10f.pow(gainDb / 40f)
    val t = a + 1f / a // >= 2
    val denom = t - 2f
    if (denom <= 1e-6f) return s // near 0 dB, practical limit tends to infinity
    val sMax = (t / denom).coerceAtLeast(0.1f)
    return s.coerceAtMost(sMax)
}

private fun rtDesignLowPass(sampleRate: Int, cutoffHz: Float, q: Float = 1f / kotlin.math.sqrt(2f)): RtBiquad {
    val w0 = (2f * kotlin.math.PI.toFloat() * cutoffHz) / sampleRate
    val cosW0 = kotlin.math.cos(w0)
    val sinW0 = kotlin.math.sin(w0)
    val alpha = sinW0 / (2f * q)

    val b0 = (1f - cosW0) / 2f
    val b1 = 1f - cosW0
    val b2 = (1f - cosW0) / 2f
    val a0 = 1f + alpha
    val a1 = -2f * cosW0
    val a2 = 1f - alpha

    return RtBiquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

private fun rtDesignHighPass(sampleRate: Int, cutoffHz: Float, q: Float = 1f / kotlin.math.sqrt(2f)): RtBiquad {
    val w0 = (2f * kotlin.math.PI.toFloat() * cutoffHz) / sampleRate
    val cosW0 = kotlin.math.cos(w0)
    val sinW0 = kotlin.math.sin(w0)
    val alpha = sinW0 / (2f * q)

    val b0 = (1f + cosW0) / 2f
    val b1 = -(1f + cosW0)
    val b2 = (1f + cosW0) / 2f
    val a0 = 1f + alpha
    val a1 = -2f * cosW0
    val a2 = 1f - alpha

    return RtBiquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

private fun rtDesignPeakingEq(sampleRate: Int, centerHz: Float, q: Float, gainDb: Float): RtBiquad {
    val w0 = (2f * kotlin.math.PI.toFloat() * centerHz) / sampleRate
    val cosW0 = kotlin.math.cos(w0)
    val sinW0 = kotlin.math.sin(w0)
    val a = 10f.pow(gainDb / 40f)
    val alpha = sinW0 / (2f * q)

    val b0 = 1f + alpha * a
    val b1 = -2f * cosW0
    val b2 = 1f - alpha * a
    val a0 = 1f + alpha / a
    val a1 = -2f * cosW0
    val a2 = 1f - alpha / a

    return RtBiquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

private fun rtDesignLowShelf(sampleRate: Int, centerHz: Float, slope: Float, gainDb: Float): RtBiquad {
    val w0 = (2f * kotlin.math.PI.toFloat() * centerHz) / sampleRate
    val cosW0 = kotlin.math.cos(w0)
    val sinW0 = kotlin.math.sin(w0)
    val a = 10f.pow(gainDb / 40f)
    val s = safeShelfSlope(slope, gainDb)

    val alphaTerm = max((a + 1f / a) * (1f / s - 1f) + 2f, 0f)
    val alpha = sinW0 / 2f * kotlin.math.sqrt(alphaTerm)
    val twoSqrtAAlpha = 2f * kotlin.math.sqrt(a) * alpha

    val b0 = a * ((a + 1f) - (a - 1f) * cosW0 + twoSqrtAAlpha)
    val b1 = 2f * a * ((a - 1f) - (a + 1f) * cosW0)
    val b2 = a * ((a + 1f) - (a - 1f) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1f) + (a - 1f) * cosW0 + twoSqrtAAlpha
    val a1 = -2f * ((a - 1f) + (a + 1f) * cosW0)
    val a2 = (a + 1f) + (a - 1f) * cosW0 - twoSqrtAAlpha

    return RtBiquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

private fun rtDesignHighShelf(sampleRate: Int, centerHz: Float, slope: Float, gainDb: Float): RtBiquad {
    val w0 = (2f * kotlin.math.PI.toFloat() * centerHz) / sampleRate
    val cosW0 = kotlin.math.cos(w0)
    val sinW0 = kotlin.math.sin(w0)
    val a = 10f.pow(gainDb / 40f)
    val s = safeShelfSlope(slope, gainDb)

    val alphaTerm = max((a + 1f / a) * (1f / s - 1f) + 2f, 0f)
    val alpha = sinW0 / 2f * kotlin.math.sqrt(alphaTerm)
    val twoSqrtAAlpha = 2f * kotlin.math.sqrt(a) * alpha

    val b0 = a * ((a + 1f) + (a - 1f) * cosW0 + twoSqrtAAlpha)
    val b1 = -2f * a * ((a - 1f) + (a + 1f) * cosW0)
    val b2 = a * ((a + 1f) + (a - 1f) * cosW0 - twoSqrtAAlpha)
    val a0 = (a + 1f) - (a - 1f) * cosW0 + twoSqrtAAlpha
    val a1 = 2f * ((a - 1f) - (a + 1f) * cosW0)
    val a2 = (a + 1f) - (a - 1f) * cosW0 - twoSqrtAAlpha

    return RtBiquad(
        b0 = b0 / a0,
        b1 = b1 / a0,
        b2 = b2 / a0,
        a1 = a1 / a0,
        a2 = a2 / a0
    )
}

internal class RtBiquadCascade(private var sampleRate: Int) {
    private var lpCoefs: List<RtBiquad> = emptyList()
    private var hpCoefs: List<RtBiquad> = emptyList()
    private var lpInverseCoefs: List<RtBiquad> = emptyList()
    private var hpInverseCoefs: List<RtBiquad> = emptyList()

    // EQ
    private var eqCoefs: List<RtBiquad> = emptyList()
    private var filterGain: Float = 1f

    // Global unconditional 1 Hz high-pass (one 1st-order RC stage).
    // This ensures a consistent baseline HP filtering regardless of user-enabled filters.
    private var globalHpCoef: RtBiquad = rtDesignRCHighPass(sampleRate, 1f)
    private var globalHpZ1: Float = 0f
    private var globalHpZ2: Float = 0f

    // Direct Form II Transposed states
    // Need states per stage.
    // lpZ1[stage], lpZ2[stage]
    private var lpZ1 = FloatArray(0)
    private var lpZ2 = FloatArray(0)
    private var hpZ1 = FloatArray(0)
    private var hpZ2 = FloatArray(0)
    private var lpInverseZ1 = FloatArray(0)
    private var lpInverseZ2 = FloatArray(0)
    private var hpInverseZ1 = FloatArray(0)
    private var hpInverseZ2 = FloatArray(0)

    // EQ states: one pair of z1/z2 per band. Max supported is arbitrary but we use arrays.
    private var eqZ1 = FloatArray(0)
    private var eqZ2 = FloatArray(0)

    private var lastLpEnabled = false
    private var lastHpEnabled = false
    private var lastLpCutoffs: List<Float> = emptyList()
    private var lastHpCutoffs: List<Float> = emptyList()
    private var lastLpOrder = -1
    private var lastHpOrder = -1
    private var lastLpInverseCutoffs: List<Float> = emptyList()
    private var lastHpInverseCutoffs: List<Float> = emptyList()
    private var lastLpInverseOrder = -1
    private var lastHpInverseOrder = -1
    private var lastLpInverseEnabled = false
    private var lastHpInverseEnabled = false
    private var lastLpInverseGainLimitDb = Float.NaN
    private var lastHpInverseGainLimitDb = Float.NaN

    private var lastEqEnabled = false
    private var lastFilterGain = -1f

    // Store last bands list to avoid unnecessary recalc (assuming immutable list replacement)
    private var lastEqBands: List<AudioEngineViewModel.EqBand>? = null
    private var lastGlobalHpEnabled: Boolean = true
    private var lastGlobalHpCutoff: Float = 1f

    fun update(
        sampleRate: Int,
        lowPassEnabled: Boolean,
        lowPassCutoffHz: Float,
        lowPassOrder: Int,
        lowPassStageCutoffsHz: List<Float>,
        highPassEnabled: Boolean,
        highPassCutoffHz: Float,
        highPassOrder: Int,
        highPassStageCutoffsHz: List<Float>,
        lowPassInverseEnabled: Boolean,
        lowPassInverseCutoffHz: Float,
        lowPassInverseOrder: Int,
        lowPassInverseStageCutoffsHz: List<Float>,
        highPassInverseEnabled: Boolean,
        highPassInverseCutoffHz: Float,
        highPassInverseOrder: Int,
        highPassInverseStageCutoffsHz: List<Float>,
        inverseGainLimitDb: Float,
        filterGain: Float,
        eqEnabled: Boolean,
        eqBands: List<AudioEngineViewModel.EqBand>,
        globalHighPassEnabled: Boolean,
        globalHighPassCutoffHz: Float,
    ) {
        var eqChanged = false
        if (this.sampleRate != sampleRate) {
            this.sampleRate = sampleRate
            resetState()
            lastLpCutoffs = emptyList()
            lastHpCutoffs = emptyList()
            lastLpInverseCutoffs = emptyList()
            lastHpInverseCutoffs = emptyList()
            lastLpInverseGainLimitDb = Float.NaN
            lastHpInverseGainLimitDb = Float.NaN
            lastFilterGain = -1f
            lastEqBands = null
            eqChanged = true
            // Recompute global HP coef for new sample rate using last known cutoff
            globalHpCoef = rtDesignRCHighPass(this.sampleRate, lastGlobalHpCutoff)
        }

        // If global HP params changed, update coefficient
        if (globalHighPassEnabled != lastGlobalHpEnabled || globalHighPassCutoffHz != lastGlobalHpCutoff) {
            lastGlobalHpEnabled = globalHighPassEnabled
            lastGlobalHpCutoff = globalHighPassCutoffHz.coerceAtLeast(0.1f)
            globalHpCoef = rtDesignRCHighPass(this.sampleRate, lastGlobalHpCutoff)
        }

        val lpOrder = lowPassOrder.coerceIn(1, 8)
        val effectiveLpCutoffs = List(lpOrder) { stage ->
            lowPassStageCutoffsHz.getOrElse(stage) { lowPassCutoffHz }
                .coerceIn(5f, sampleRate / 2f - 1f)
        }
        if (lowPassEnabled != lastLpEnabled ||
            (lowPassEnabled && (effectiveLpCutoffs != lastLpCutoffs || lowPassOrder != lastLpOrder))
        ) {
            if (lowPassEnabled) {
                lpCoefs = effectiveLpCutoffs.map { cutoff ->
                    rtDesignRCLowPass(sampleRate, cutoff)
                }
                if (lpZ1.size < lpOrder) {
                    lpZ1 = FloatArray(lpOrder)
                    lpZ2 = FloatArray(lpOrder)
                }
            } else {
                lpCoefs = emptyList()
            }
            lastLpEnabled = lowPassEnabled
            lastLpCutoffs = effectiveLpCutoffs
            lastLpOrder = lowPassOrder
        }

        val hpOrder = highPassOrder.coerceIn(1, 8)
        val effectiveHpCutoffs = List(hpOrder) { stage ->
            highPassStageCutoffsHz.getOrElse(stage) { highPassCutoffHz }
                .coerceIn(5f, sampleRate / 2f - 1f)
        }
        if (highPassEnabled != lastHpEnabled ||
            (highPassEnabled && (effectiveHpCutoffs != lastHpCutoffs || highPassOrder != lastHpOrder))
        ) {
            if (highPassEnabled) {
                hpCoefs = effectiveHpCutoffs.map { cutoff ->
                    rtDesignRCHighPass(sampleRate, cutoff)
                }
                if (hpZ1.size < hpOrder) {
                    hpZ1 = FloatArray(hpOrder)
                    hpZ2 = FloatArray(hpOrder)
                }
            } else {
                hpCoefs = emptyList()
            }
            lastHpEnabled = highPassEnabled
            lastHpCutoffs = effectiveHpCutoffs
            lastHpOrder = highPassOrder
        }

        val effectiveInverseGainLimitDb = clampInverseGainLimitDb(inverseGainLimitDb)
        val inverseGainCeilingDb = softCapInverseGainDb(Float.POSITIVE_INFINITY, effectiveInverseGainLimitDb)

        val lpInverseOrder = lowPassInverseOrder.coerceIn(1, 8)
        val lpInverseStageGainCeilingDb = inverseGainCeilingDb / lpInverseOrder
        val effectiveLpInverseCutoffs = List(lpInverseOrder) { stage ->
            lowPassInverseStageCutoffsHz.getOrElse(stage) { lowPassInverseCutoffHz }
                .coerceIn(5f, sampleRate / 2f - 1f)
        }
        if (lowPassInverseEnabled != lastLpInverseEnabled ||
            (lowPassInverseEnabled && (
                effectiveLpInverseCutoffs != lastLpInverseCutoffs ||
                    lowPassInverseOrder != lastLpInverseOrder ||
                    effectiveInverseGainLimitDb != lastLpInverseGainLimitDb
                ))
        ) {
            if (lowPassInverseEnabled) {
                lpInverseCoefs = effectiveLpInverseCutoffs.map { cutoff ->
                    rtDesignRCLowPassInverse(sampleRate, cutoff, lpInverseStageGainCeilingDb)
                }
                if (lpInverseZ1.size < lpInverseOrder) {
                    lpInverseZ1 = FloatArray(lpInverseOrder)
                    lpInverseZ2 = FloatArray(lpInverseOrder)
                }
            } else {
                lpInverseCoefs = emptyList()
            }
            lastLpInverseEnabled = lowPassInverseEnabled
            lastLpInverseCutoffs = effectiveLpInverseCutoffs
            lastLpInverseOrder = lowPassInverseOrder
            lastLpInverseGainLimitDb = effectiveInverseGainLimitDb
        }

        val hpInverseOrder = highPassInverseOrder.coerceIn(1, 8)
        val hpInverseStageGainCeilingDb = inverseGainCeilingDb / hpInverseOrder
        val effectiveHpInverseCutoffs = List(hpInverseOrder) { stage ->
            highPassInverseStageCutoffsHz.getOrElse(stage) { highPassInverseCutoffHz }
                .coerceIn(5f, sampleRate / 2f - 1f)
        }
        if (highPassInverseEnabled != lastHpInverseEnabled ||
            (highPassInverseEnabled && (
                effectiveHpInverseCutoffs != lastHpInverseCutoffs ||
                    highPassInverseOrder != lastHpInverseOrder ||
                    effectiveInverseGainLimitDb != lastHpInverseGainLimitDb
                ))
        ) {
            if (highPassInverseEnabled) {
                hpInverseCoefs = effectiveHpInverseCutoffs.map { cutoff ->
                    rtDesignRCHighPassInverse(sampleRate, cutoff, hpInverseStageGainCeilingDb)
                }
                if (hpInverseZ1.size < hpInverseOrder) {
                    hpInverseZ1 = FloatArray(hpInverseOrder)
                    hpInverseZ2 = FloatArray(hpInverseOrder)
                }
            } else {
                hpInverseCoefs = emptyList()
            }
            lastHpInverseEnabled = highPassInverseEnabled
            lastHpInverseCutoffs = effectiveHpInverseCutoffs
            lastHpInverseOrder = highPassInverseOrder
            lastHpInverseGainLimitDb = effectiveInverseGainLimitDb
        }

        this.filterGain = filterGain

        // Recompute EQ coefficients if needed
        if (eqChanged || eqEnabled != lastEqEnabled || eqBands != lastEqBands) {
            lastEqEnabled = eqEnabled
            lastEqBands = eqBands

            if (eqEnabled && eqBands.isNotEmpty()) {
                val active = eqBands.filter { it.enabled }
                eqCoefs = active.map { b ->
                    val fc = b.freqHz.coerceIn(5f, sampleRate / 2f - 1f)
                    val g = b.gainDb
                    val qOrSlope = AudioEngineViewModel.clampEqQForBand(b.type, g, b.q)
                    when (b.type) {
                        AudioEngineViewModel.EqBandType.PEAK -> rtDesignPeakingEq(sampleRate, fc, qOrSlope, g)
                        AudioEngineViewModel.EqBandType.LOW_SHELF -> rtDesignLowShelf(sampleRate, fc, qOrSlope, g)
                        AudioEngineViewModel.EqBandType.HIGH_SHELF -> rtDesignHighShelf(sampleRate, fc, qOrSlope, g)
                    }
                }
                // Resize state arrays if needed (preserve old states where possible?)
                // Simpler to just resize. If size grows, new slots are 0.
                if (eqZ1.size < eqCoefs.size) {
                    eqZ1 = FloatArray(eqCoefs.size)
                    eqZ2 = FloatArray(eqCoefs.size)
                }
                // If size shrinks, we just use the first N slots. old states in e.g. slot 0 might not match slot 0's new band
                // but transient artifact is acceptable for realtime slider dragging.
            } else {
                eqCoefs = emptyList()
            }
        }
    }

    // Only queried on an independent response-preview instance.
    internal fun responseSections() = listOf(
        (if(lastGlobalHpEnabled) listOf(globalHpCoef) else emptyList()) + hpCoefs + lpCoefs,
        hpInverseCoefs + lpInverseCoefs, eqCoefs
    )

    fun resetState() {
        lpZ1.fill(0f); lpZ2.fill(0f)
        hpZ1.fill(0f); hpZ2.fill(0f)
        lpInverseZ1.fill(0f); lpInverseZ2.fill(0f)
        hpInverseZ1.fill(0f); hpInverseZ2.fill(0f)
        eqZ1.fill(0f)
        eqZ2.fill(0f)
        globalHpZ1 = 0f
        globalHpZ2 = 0f
    }

    private fun processInverseStages(
        output: FloatArray,
        n: Int,
        coefs: List<RtBiquad>,
        statesZ1: FloatArray,
        statesZ2: FloatArray,
    ) {
        for (stage in coefs.indices) {
            val c = coefs[stage]
            var z1 = statesZ1[stage]
            var z2 = statesZ2[stage]
            for (i in 0 until n) {
                val x = output[i]
                val yRaw = c.b0 * x + z1
                val y = if (yRaw.isFinite()) yRaw else 0f
                z1 = c.b1 * x - c.a1 * y + z2
                z2 = c.b2 * x - c.a2 * y
                if (!z1.isFinite() || !z2.isFinite()) {
                    z1 = 0f
                    z2 = 0f
                }
                output[i] = y
            }
            statesZ1[stage] = z1
            statesZ2[stage] = z2
        }
    }

    fun process(input: FloatArray, output: FloatArray, n: Int) {
        if (n <= 0) return

        if (input !== output) {
            System.arraycopy(input, 0, output, 0, n)
        }

        // Apply global HP first if enabled
        if (lastGlobalHpEnabled) {
            val c = globalHpCoef
            var z1 = globalHpZ1
            var z2 = globalHpZ2
            for (i in 0 until n) {
                val x = output[i]
                val yRaw = c.b0 * x + z1
                val y = if (yRaw.isFinite()) yRaw else 0f
                z1 = c.b1 * x - c.a1 * y + z2
                z2 = c.b2 * x - c.a2 * y
                if (!z1.isFinite() || !z2.isFinite()) {
                    z1 = 0f
                    z2 = 0f
                }
                output[i] = y
            }
            globalHpZ1 = z1
            globalHpZ2 = z2
        }

        // DC → HP inverse → HP → LP inverse → LP → EQ, matching the iOS project.
        processInverseStages(output, n, hpInverseCoefs, hpInverseZ1, hpInverseZ2)

        // High Pass
        val hp = hpCoefs
        for (stage in hp.indices) {
            val c = hp[stage]
            var z1 = hpZ1[stage]
            var z2 = hpZ2[stage]
            for (i in 0 until n) {
                val x = output[i]
                val yRaw = c.b0 * x + z1
                val y = if (yRaw.isFinite()) yRaw else 0f
                z1 = c.b1 * x - c.a1 * y + z2
                z2 = c.b2 * x - c.a2 * y
                if (!z1.isFinite() || !z2.isFinite()) {
                    z1 = 0f
                    z2 = 0f
                }
                output[i] = y
            }
            hpZ1[stage] = z1
            hpZ2[stage] = z2
        }

        processInverseStages(output, n, lpInverseCoefs, lpInverseZ1, lpInverseZ2)

        // Low Pass
        val lp = lpCoefs
        for (stage in lp.indices) {
            val c = lp[stage]
            var z1 = lpZ1[stage]
            var z2 = lpZ2[stage]
            for (i in 0 until n) {
                val x = output[i]
                val yRaw = c.b0 * x + z1
                val y = if (yRaw.isFinite()) yRaw else 0f
                z1 = c.b1 * x - c.a1 * y + z2
                z2 = c.b2 * x - c.a2 * y
                if (!z1.isFinite() || !z2.isFinite()) {
                    z1 = 0f
                    z2 = 0f
                }
                output[i] = y
            }
            lpZ1[stage] = z1
            lpZ2[stage] = z2
        }

        // EQ Bands
        val bands = eqCoefs
        val count = bands.size
        for (bIdx in 0 until count) {
            val c = bands[bIdx]
            var z1 = eqZ1[bIdx]
            var z2 = eqZ2[bIdx]
            for (i in 0 until n) {
                val x = output[i]
                val yRaw = c.b0 * x + z1
                val y = if (yRaw.isFinite()) yRaw else 0f
                z1 = c.b1 * x - c.a1 * y + z2
                z2 = c.b2 * x - c.a2 * y
                if (!z1.isFinite() || !z2.isFinite()) {
                    z1 = 0f
                    z2 = 0f
                }
                output[i] = y
            }
            eqZ1[bIdx] = z1
            eqZ2[bIdx] = z2
        }

        // Gain
        if (filterGain != 1f) {
            val g = filterGain
            for (i in 0 until n) {
                output[i] *= g
            }
        }
    }
}


internal fun rtDesignRCLowPass(sampleRate: Int, cutoffHz: Float): RtBiquad {
    // Pre-warped Tustin transform.  Unlike the previous Backward Euler
    // approximation, a single stage is exactly -3 dB at cutoffHz.
    val k = tustinRcK(sampleRate, cutoffHz)
    val denominator = 1f + k
    return RtBiquad(
        b0 = k / denominator,
        b1 = k / denominator,
        b2 = 0f,
        a1 = (k - 1f) / denominator,
        a2 = 0f
    )
}

internal fun rtDesignRCHighPass(sampleRate: Int, cutoffHz: Float): RtBiquad {
    // Pre-warped Tustin transform.  A single stage is exactly -3 dB at
    // cutoffHz and retains unity gain at Nyquist.
    val k = tustinRcK(sampleRate, cutoffHz)
    val denominator = 1f + k
    return RtBiquad(
        b0 = 1f / denominator,
        b1 = -1f / denominator,
        b2 = 0f,
        a1 = (k - 1f) / denominator,
        a2 = 0f
    )
}

internal const val LOW_PASS_PROCESSING_MAX_HZ = 50_000f

internal fun safeLowPassCutoffHz(value: Float, minimumHz: Float): Float =
    value.coerceIn(minimumHz, LOW_PASS_PROCESSING_MAX_HZ)

internal fun rtDesignRCLowPassInverse(
    sampleRate: Int,
    cutoffHz: Float,
    maxGainDb: Float = MAX_INVERSE_GAIN_LIMIT_DB + INVERSE_GAIN_SOFT_OVERSHOOT_DB,
): RtBiquad {
    val k = tustinRcK(sampleRate, cutoffHz)
    val a1 = (k - 1f) / (1f + k)
    val maxGain = 10f.pow(maxGainDb.coerceAtLeast(0f) / 20f)
    val gainTimesK = maxGain * k
    val radius = ((gainTimesK - 1f) / (gainTimesK + 1f)).coerceIn(-0.999999f, 0.999999f)
    val scale = (1f + radius) / (1f + a1)
    return RtBiquad(
        b0 = scale,
        b1 = a1 * scale,
        b2 = 0f,
        a1 = radius,
        a2 = 0f,
    )
}

internal fun rtDesignRCHighPassInverse(
    sampleRate: Int,
    cutoffHz: Float,
    maxGainDb: Float = MAX_INVERSE_GAIN_LIMIT_DB + INVERSE_GAIN_SOFT_OVERSHOOT_DB,
): RtBiquad {
    val k = tustinRcK(sampleRate, cutoffHz)
    val a1 = (k - 1f) / (1f + k)
    val maxGain = 10f.pow(maxGainDb.coerceAtLeast(0f) / 20f)
    val radius = ((maxGain - k) / (maxGain + k)).coerceIn(-0.999999f, 0.999999f)
    val scale = (1f + radius) / (1f - a1)
    return RtBiquad(
        b0 = scale,
        b1 = a1 * scale,
        b2 = 0f,
        a1 = -radius,
        a2 = 0f,
    )
}

internal fun tustinRcK(sampleRate: Int, cutoffHz: Float): Float {
    val sr = sampleRate.coerceAtLeast(1).toFloat()
    // Keep tan() finite while preserving all user-selectable cutoff values.
    val fc = cutoffHz.coerceIn(0.001f, sr * 0.499999f)
    return tan(PI.toFloat() * fc / sr)
}
