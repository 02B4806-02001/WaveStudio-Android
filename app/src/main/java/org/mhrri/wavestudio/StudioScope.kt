package org.mhrri.wavestudio

import kotlin.math.*

internal data class ScopeConfig(
    val timebase: Boolean = false,
    val cycles: Float = 2f,
    val autoIn: Boolean = false,
    val autoOut: Boolean = false,
    val meters: Boolean = true,
    val frequency: Boolean = true,
    val height: Float = .8f,
    val floor: Float = -60f,
    val speed: Float = .4f,
    val ceiling: Float = 30f,
    val seconds: Int = 10,
    val lead: Int = 0,
)

internal data class Meter(
    val peak: Float = 0f,
    val rms: Float = 0f,
    val hold: Float = 0f,
    val clips: Long = 0,
)

internal class MeterAccumulator(private val input: Boolean) {
    private var peak = 0f
    private var sum = 0.0
    private var count = 0
    private var hold = 0f
    private var clips = 0L

    fun add(x: FloatArray, n: Int) {
        for (i in 0 until n) {
            val v = abs(x[i])
            peak = max(peak, v)
            sum += v.toDouble() * v
            if (if (input) v >= 32767f / 32768 else v > 1f) clips++
        }
        count += n
    }

    fun read(): Meter {
        hold = max(peak, hold)
        val m = Meter(peak, sqrt(sum / max(count, 1)).toFloat(), hold, clips)
        peak = 0f
        sum = 0.0
        count = 0
        return m
    }

    fun clear() {
        hold = 0f
        clips = 0
    }
}

internal data class Samples(val raw: FloatArray, val out: FloatArray, val end: Long, val rate: Int)

internal class History(val rate: Int, val seconds: Int) {
    private val capacity = rate * max(1, seconds)
    private val raw = FloatArray(capacity)
    private val out = FloatArray(capacity)
    private var pos = 0
    private var end = 0L
    @Synchronized fun position(): Long = end
    private val a = MeterAccumulator(true)
    private val b = MeterAccumulator(false)

    @Synchronized
    fun add(x: FloatArray, y: FloatArray, n: Int) {
        a.add(x, n)
        b.add(y, n)
        val first = min(n, capacity - pos)
        x.copyInto(raw, pos, 0, first)
        y.copyInto(out, pos, 0, first)
        x.copyInto(raw, 0, first, n)
        y.copyInto(out, 0, first, n)
        pos = (pos + n) % capacity
        end += n
    }

    @Synchronized
    fun snapshot(length: Int = rate * seconds): Samples {
        val n = min(length.toLong(), min(end, capacity.toLong())).toInt()
        val start = (pos - n + capacity) % capacity
        val first = min(n, capacity - start)
        fun copy(src: FloatArray) =
            FloatArray(n).also {
                src.copyInto(it, 0, start, start + first)
                src.copyInto(it, first, 0, n - first)
            }
        return Samples(copy(raw), copy(out), end, rate)
    }

    @Synchronized fun meters() = a.read() to b.read()

    @Synchronized
    fun clear() {
        a.clear()
        b.clear()
    }
}

internal data class ScopeFrame(
    val raw: FloatArray = floatArrayOf(),
    val output: FloatArray = floatArrayOf(),
    val inputLevel: Meter = Meter(),
    val outputLevel: Meter = Meter(),
    val hz: Float? = null,
    val span: Float = 0f,
    val scaleIn: Float = 1f,
    val scaleOut: Float = 1f,
    val offset: Float? = null,
    val available: Float = 0f,
    val result: SimpleTriggerEngine.Result? = null,
    val immersive: FloatArray = output,
    val endSample: Long = 0L,
)

internal class PeriodGuard {
    var hz: Float? = null
        private set

    private var pending = 0f
    private var since = 0L
    private var good = 0L

    fun update(candidate: Float?, end: Long, rate: Int): Float? {
        if (end - good > rate * .18) {
            hz = null
            pending = 0f
        }
        val old = hz
        if (candidate == null || !candidate.isFinite() || candidate <= 0) return hz
        if (old != null && abs(candidate / old - 1) > .18f) {
            if (pending == 0f || abs(candidate / pending - 1) > .08f) {
                pending = candidate
                since = end
            }
            val ratio = max(candidate / old, old / candidate)
            val harmonic = abs(ratio - round(ratio)) < .09f
            if (end - since < rate * (if (harmonic) .13 else .06)) return old
        }
        pending = 0f
        good = end
        hz = candidate
        return hz
    }
}

// One worker owns phase tracking. Capture only appends paired samples and signals readiness.
internal class StudioScope(val history: History) {
    private val tracker = SimpleTriggerEngine(512)
    private val guard = PeriodGuard()
    private var analyzed = -1L
    private var lastLock = -1L
    private var width = 0f
    private var previous = ScopeFrame()
    private var anchor = 0.0
    private var previousPeriod = 0.0
    private var next = 0.0
    private var lastFrame = -1L
    private var rejectedAt = -1L
    private var template = FloatArray(0)

    // Match the actual output for one cycle, within a small phase neighborhood.
    // Only the common window origin moves. Never average or resynthesize samples.
    private fun align(data: Samples, start: Int, n: Int, period: Double): Int {
        val x = data.out
        val length = min(n, period.roundToInt())
        val radius = min(96, min(n / 12, (period * .04).roundToInt()))
        if (length < 32 || radius < 2) return start
        val points = min(192, length)
        var best = start
        if (template.size == points) {
            fun score(at: Int): Double {
                var dot = 0.0
                var xy = 0.0
                var yy = 0.0
                for (k in 0 until points) {
                    val a = template[k].toDouble()
                    val b = x[at + k * length / points].toDouble()
                    dot += a * b
                    xy += a * a
                    yy += b * b
                }
                return dot / sqrt(max(1e-16, xy * yy))
            }
            val center = score(start)
            var peak = max(.68, center + .05)
            if (center < .97) {
                for (i in max(0, start - radius)..min(x.size - n, start + radius)) {
                    val s = score(i) - .04 * abs(i - start) / radius
                    if (s > peak) { best = i; peak = s }
                }
            }
        } else template = FloatArray(points)
        for (k in 0 until points) template[k] = x[best + k * length / points]
        return best
    }

    fun analyze(config: ScopeConfig, manual: Float, trigger: Boolean, fps: Int): ScopeFrame? {
        val rate = history.rate
        val ms = if (config.timebase && width > 0) width else manual
        val count = max(64, (rate * ms / 1000).roundToInt())
        val data = history.snapshot(max(rate / 8, count * 2))
        val size = data.out.size
        if (size < 64 || data.end == analyzed) return null
        val n = min(count, size)
        val result =
            if (trigger || config.frequency || config.timebase)
                tracker.process(
                    data.out,
                    SimpleTriggerEngine.Config(
                        SimpleTriggerEngine.Mode.RISING,
                        rate.toFloat(),
                        .2f,
                        n,
                        512,
                        data.end - size,
                        .02f,
                        1f,
                    ),
                )
            else null
        val locked = result != null && result.locked && result.anchorUsable
        val hz = guard.update(result?.takeIf { locked }?.freqHz, data.end, rate)
        val dt = if (analyzed < 0) .02f else (data.end - analyzed).toFloat() / rate
        analyzed=data.end
        if (!config.timebase) width = 0f
        else if (hz != null && locked) {
            val goal = (1000 * config.cycles / hz).coerceIn(5f, 120f)
            val before = if (width == 0f) manual else width
            width = goal.coerceIn(before * exp(-3f * dt), before * exp(3f * dt))
        }
        var start = size - n
        if (trigger) {
            val base = data.end - size
            val pre = (.2f * n).roundToInt()
            val latest = (data.end - n + pre).toDouble()
            val period = if (hz != null) rate.toDouble() / hz else 0.0
            val tracking =
                lastLock >= 0 &&
                    data.end - lastLock < rate * .15 &&
                    period > 0 &&
                    abs(period / previousPeriod - 1) < .15
            val predicted =
                if (tracking) anchor + floor((latest - anchor) / period) * period else latest
            if (locked && period > 0) {
                var observed = (base + result.anchorIndex).toDouble()
                if (tracking) {
                    val error = Math.IEEEremainder(observed - predicted, period)
                    if (abs(error) > .22 * period) {
                        if (rejectedAt < 0) rejectedAt = data.end
                        if (data.end - rejectedAt < rate * .14) observed = predicted
                        else rejectedAt = -1
                    } else rejectedAt = -1
                }
                anchor = observed
                previousPeriod = period
                lastLock = data.end
                start = (observed - base - pre).roundToInt().coerceIn(0, size - n)
            } else if (tracking) start = (predicted - base - pre).roundToInt().coerceIn(0, size - n)
            else if (lastLock >= 0 && data.end - lastLock < rate * .12) return null
            if (locked && period > 0) start = align(data, start, n, period)
        } else {
            lastLock = -1
            template = FloatArray(0)
        }
        // The publisher may skip frames. Phase tracking and timebase run on every analysis.
        if (data.end < next) return null
        val step = rate.toDouble() / fps
        next = if (data.end - next >= step || next == 0.0) data.end + step else next + step
        val displayDt = if (lastFrame < 0) .02f else (data.end - lastFrame).toFloat() / rate
        lastFrame = data.end
        val (a, b) = history.meters()
        fun scale(old: Float, m: Meter): Float {
            if (m.peak <= 10f.pow(config.floor / 20)) return old
            val goal = (config.height / m.peak).coerceIn(.1f, config.ceiling)
            return min(goal, old * exp(displayDt / config.speed))
        }
        previous =
            ScopeFrame(
                slice(data.raw, start, n),
                slice(data.out, start, n),
                a,
                b,
                hz,
                n * 1000f / rate,
                scale(previous.scaleIn, a),
                scale(previous.scaleOut, b),
                result = result,
                immersive = resampleLinearFloatArray(data.out, start, start+n,512),
                endSample = data.end - size + start + n,
            )
        return previous
    }

    companion object {
        fun slice(x: FloatArray, start: Int, n: Int) =
            downsamplePeakFloatArray(x, start, start + n, 512)

        fun review(data: Samples, ms: Float, offset: Float, frame: ScopeFrame): ScopeFrame {
            val n = min(data.raw.size, max(64, (data.rate * ms / 1000).roundToInt()))
            val end = if (frame.endSample <= 0) data.raw.size else
                (data.raw.size - (data.end - frame.endSample)).coerceIn(0, data.raw.size.toLong()).toInt()
            val available = (end - n).coerceAtLeast(0)
            val back = (offset * data.rate).roundToInt().coerceIn(0, available)
            val start = available - back
            if (back == 0 && ms == frame.span && frame.raw.isNotEmpty())
                return frame.copy(offset = 0f, available = available.toFloat() / data.rate)
            fun level(samples: FloatArray, input: Boolean) = MeterAccumulator(input).apply {
                add(samples.copyOfRange(start, start + n), n)
            }.read()
            return frame.copy(
                inputLevel = level(data.raw, true),
                outputLevel = level(data.out, false),
                immersive = resampleLinearFloatArray(data.out, start, start+n,512),
                result = null,
                raw = slice(data.raw, start, n),
                output = slice(data.out, start, n),
                offset = back.toFloat() / data.rate,
                available = available.toFloat() / data.rate,
                span = n * 1000f / data.rate,
                hz = if (back == 0) frame.hz else null,
            )
        }
    }
}
