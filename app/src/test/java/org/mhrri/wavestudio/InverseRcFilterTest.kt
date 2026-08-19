package org.mhrri.wavestudio

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class InverseRcFilterTest {
    @Test
    fun inverseGainSoftCapIsLinearBelowLimitAndAllowsSmallSmoothOvershoot() {
        val limitDb = 48f

        assertEquals(0f, softCapInverseGainDb(0f, limitDb), 0f)
        assertEquals(24f, softCapInverseGainDb(24f, limitDb), 0f)
        assertEquals(limitDb, softCapInverseGainDb(limitDb, limitDb), 0f)

        val justAbove = softCapInverseGainDb(limitDb + 0.0001f, limitDb)
        val ceiling = softCapInverseGainDb(Float.POSITIVE_INFINITY, limitDb)

        assertTrue(justAbove > limitDb)
        assertTrue(abs(justAbove - (limitDb + 0.0001f)) < 0.00001f)
        assertEquals(limitDb + INVERSE_GAIN_SOFT_OVERSHOOT_DB, ceiling, 0f)
    }

    @Test
    fun fourStageLowPassInverseSharesOneTotalGainBudget() {
        val sampleRate = 48_000
        val order = 4
        val limitDb = 48f
        val totalCeilingDb = softCapInverseGainDb(Float.POSITIVE_INFINITY, limitDb)
        val stageCeilingDb = totalCeilingDb / order
        val filters = List(order) {
            rtDesignRCLowPassInverse(sampleRate, 1_000f, stageCeilingDb)
        }
        val nyquistOmega = PI
        val combinedDb = filters.sumOf { filter ->
            20.0 * log10(magnitude(filter, nyquistOmega))
        }

        assertEquals(totalCeilingDb.toDouble(), combinedDb, 0.02)
        assertTrue(combinedDb > limitDb.toDouble())
        assertTrue(
            combinedDb <= (limitDb + INVERSE_GAIN_SOFT_OVERSHOOT_DB + 0.02f).toDouble()
        )
    }

    @Test
    fun inverseGainLimitSettingUsesRequestedDbRangeAndDefault() {
        assertEquals(
            MIN_INVERSE_GAIN_LIMIT_DB,
            clampInverseGainLimitDb(-100f),
            0f,
        )
        assertEquals(DEFAULT_INVERSE_GAIN_LIMIT_DB, clampInverseGainLimitDb(48f), 0f)
        assertEquals(
            MAX_INVERSE_GAIN_LIMIT_DB,
            clampInverseGainLimitDb(1_000f),
            0f,
        )
    }

    @Test
    fun lowPassForwardAndInverseCancelAtCutoff() {
        assertForwardInverseCancellation(
            forward = rtDesignRCLowPass(48_000, 1_000f),
            inverse = rtDesignRCLowPassInverse(48_000, 1_000f),
            frequencyHz = 1_000f,
        )
    }

    @Test
    fun highPassForwardAndInverseCancelAtCutoff() {
        assertForwardInverseCancellation(
            forward = rtDesignRCHighPass(48_000, 1_000f),
            inverse = rtDesignRCHighPassInverse(48_000, 1_000f),
            frequencyHz = 1_000f,
        )
    }

    @Test
    fun inversePolesStayInsideUnitCircleAndCoefficientsAreFinite() {
        val filters = listOf(
            rtDesignRCLowPassInverse(48_000, 100f),
            rtDesignRCLowPassInverse(48_000, 23_999f),
            rtDesignRCHighPassInverse(48_000, 20f),
            rtDesignRCHighPassInverse(48_000, 10_000f),
        )

        for (filter in filters) {
            assertTrue(abs(filter.a1) < 1f)
            assertTrue(
                listOf(filter.b0, filter.b1, filter.b2, filter.a1, filter.a2)
                    .all(Float::isFinite)
            )
        }
    }

    @Test
    fun inverseResponseIsBypassedUntilItsSwitchIsEnabled() {
        fun response(enabled: Boolean): Float = computeEqResponse(
            bands = emptyList(),
            freqs = floatArrayOf(1_000f),
            lowPassEnabled = false,
            lowPassCutoff = 20_000f,
            lowPassStageCutoffs = listOf(20_000f),
            lowPassOrder = 1,
            highPassEnabled = false,
            highPassCutoff = 20f,
            highPassStageCutoffs = listOf(20f),
            highPassOrder = 1,
            highPassInverseEnabled = enabled,
            highPassInverseCutoff = 1_000f,
            highPassInverseStageCutoffs = listOf(1_000f),
            highPassInverseOrder = 1,
            filterGain = 1f,
            sampleRate = 48_000,
        )[0]

        assertTrue(abs(response(false)) < 0.001f)
        assertTrue(response(true) > 2.9f)
    }

    @Test
    fun lowPassSliderAcceleratesNearItsRightEdgeWithoutExceedingSafeMaximum() {
        val baseToHz: (Float) -> Float = { sliderToHz(it, 600f, 30_000f) }
        val atKnee = lowPassInfinitySliderToHz(0.84f, 600f, baseToHz)
        val nearEdge = lowPassInfinitySliderToHz(0.90f, 600f, baseToHz)
        val veryNearEdge = lowPassInfinitySliderToHz(0.98f, 600f, baseToHz)
        val atEdge = lowPassInfinitySliderToHz(1f, 600f, baseToHz)

        assertTrue(abs(atKnee - 30_000f) < 1f)
        assertTrue(nearEdge in 30_000f..50_000f)
        assertTrue(veryNearEdge in nearEdge..50_000f)
        assertTrue(abs(atEdge - 50_000f) < 1f)
        assertTrue(abs(safeLowPassCutoffHz(100_000_000f, 600f) - 50_000f) < 1f)

        val roundTrip = lowPassHzToInfinitySlider(
            veryNearEdge,
            baseFromHz = { hzToSlider(it, 600f, 30_000f) },
        )
        assertTrue(abs(roundTrip - 0.98f) < 0.001f)
    }

    @Test
    fun highPassEndpointDetentUsesDifferentOffAndOnPositions() {
        assertTrue(filterEndpointDetentFraction(0.00f, FilterOffEdge.START, isOff = false) == 0f)
        assertTrue(filterEndpointDetentFraction(0.029f, FilterOffEdge.START, isOff = false) == 0f)
        assertTrue(filterEndpointDetentFraction(0.031f, FilterOffEdge.START, isOff = false) == 0.10f)
        assertTrue(filterEndpointDetentFraction(0.069f, FilterOffEdge.START, isOff = false) == 0.10f)

        assertTrue(filterEndpointDetentFraction(0.071f, FilterOffEdge.START, isOff = true) == 0f)
        assertTrue(filterEndpointDetentFraction(0.099f, FilterOffEdge.START, isOff = true) == 0f)
        assertTrue(filterEndpointDetentFraction(0.101f, FilterOffEdge.START, isOff = true) > 0.10f)
        assertTrue(filterEndpointDetentFraction(0.25f, FilterOffEdge.START, isOff = true) == 0.25f)

        assertTrue(filterEndpointDetentFraction(0.929f, FilterOffEdge.END, isOff = false) == 0.90f)
        assertTrue(filterEndpointDetentFraction(0.929f, FilterOffEdge.END, isOff = true) == 1f)
        assertTrue(filterEndpointDetentFraction(0.899f, FilterOffEdge.END, isOff = true) < 0.90f)
    }

    private fun assertForwardInverseCancellation(
        forward: RtBiquad,
        inverse: RtBiquad,
        frequencyHz: Float,
    ) {
        val omega = 2.0 * PI * frequencyHz / 48_000.0
        val combinedMagnitude = magnitude(forward, omega) * magnitude(inverse, omega)
        val combinedDb = 20.0 * log10(combinedMagnitude)
        assertTrue("combined response was $combinedDb dB", abs(combinedDb) < 0.02)
    }

    private fun magnitude(filter: RtBiquad, omega: Double): Double {
        val cos1 = cos(omega)
        val sin1 = sin(omega)
        val cos2 = cos(2.0 * omega)
        val sin2 = sin(2.0 * omega)
        val numeratorReal = filter.b0 + filter.b1 * cos1 + filter.b2 * cos2
        val numeratorImaginary = -filter.b1 * sin1 - filter.b2 * sin2
        val denominatorReal = 1.0 + filter.a1 * cos1 + filter.a2 * cos2
        val denominatorImaginary = -filter.a1 * sin1 - filter.a2 * sin2
        return sqrt(
            (numeratorReal * numeratorReal + numeratorImaginary * numeratorImaginary) /
                (denominatorReal * denominatorReal + denominatorImaginary * denominatorImaginary)
        )
    }
}
