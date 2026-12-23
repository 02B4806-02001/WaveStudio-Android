package org.mhrri.wavestudio

import kotlin.math.*

internal class ProfileHistory {
    private val past = ArrayDeque<FilterPreset>()
    private val future = ArrayDeque<FilterPreset>()
    private var current: FilterPreset? = null
    private var changed = -1000L
    private var dragging = false

    fun begin(p: FilterPreset) {
        dragging = false
        observe(p, android.os.SystemClock.elapsedRealtime())
        changed = -1000
        dragging = true
    }

    fun end(p: FilterPreset) {
        dragging = false
        observe(p, android.os.SystemClock.elapsedRealtime())
        changed = -1000
    }

    fun reset(p: FilterPreset) {
        current = p
        past.clear()
        future.clear()
    }

    fun observe(p: FilterPreset, time: Long) {
        val old = current ?: return reset(p)
        if (old == p || dragging) return
        if (time - changed > 350) {
            if (past.size >= 60) past.removeFirst()
            past.addLast(old)
        }
        future.clear()
        current = p
        changed = time
    }

    fun move(p: FilterPreset, redo: Boolean): FilterPreset? {
        val target = (if (redo) future else past).removeLastOrNull() ?: return null
        (if (redo) past else future).addLast(p)
        current = target
        changed = -1000
        return target
    }
}

internal fun FilterPreset.sections(rate: Int): List<List<RtBiquad>> {
    val chain = RtBiquadCascade(rate)
    chain.update(
        rate,
        lowPassEnabled,
        lowPassCutoffHz,
        lowPassOrder,
        lowPassStageCutoffsHz,
        highPassEnabled,
        highPassCutoffHz,
        highPassOrder,
        highPassStageCutoffsHz,
        lowPassInverseEnabled,
        lowPassInverseCutoffHz,
        lowPassInverseOrder,
        lowPassInverseStageCutoffsHz,
        highPassInverseEnabled,
        highPassInverseCutoffHz,
        highPassInverseOrder,
        highPassInverseStageCutoffsHz,
        inverseGainLimitDb,
        filterGain,
        eqEnabled,
        eqBands.map {
            AudioEngineViewModel.EqBand(
                it.id,
                "",
                AudioEngineViewModel.EqBandType.valueOf(it.type),
                it.enabled,
                it.freqHz,
                it.gainDb,
                it.q,
            )
        },
        globalHp ?: true,
        globalHz ?: 1f,
    )
    return chain.responseSections()
}

internal fun List<RtBiquad>.db(f: Double, rate: Int): Double {
    val w = 2 * PI * f / rate
    val c = cos(w)
    val s = sin(w)
    fun power(a: Float, b: Float, d: Float) = ((a + d) * c + b).pow(2) + ((a - d) * s).pow(2)
    return sumOf {
        10 *
            log10(
                power(it.b0, it.b1, it.b2).coerceAtLeast(1e-25) /
                    power(1f, it.a1, it.a2).coerceAtLeast(1e-25)
            )
    }
}

internal fun nextSection(name: String): String? {
    val match =
        Regex("""^([A-Za-z0-9]+)\s+(.+?)\s*[-–—→]\s*([^\s-]+)(?:\s+.*)?$""")
            .matchEntire(name.trim()) ?: return null
    return match.groupValues[1] + " " + match.groupValues[3] + "-"
}
