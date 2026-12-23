package org.mhrri.wavestudio

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class StudioScopeTest {
    @Test fun realCaptureUsesSamePhaseAndTimebaseAtSharedPlaybackPositions() {
        val source = java.io.File(System.getenv("OSCOPE_REAL_TRIGGER_PCM").orEmpty())
        org.junit.Assume.assumeTrue(source.isFile)
        val bytes = ByteArray(48000 * 2 * 8)
        java.io.RandomAccessFile(source,"r").use {
            it.seek(48000L * 2 * 16)
            it.readFully(bytes)
        }
        val pcm = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val slow = StudioScope(History(48000, 1))
        val fast = StudioScope(History(48000, 1))
        val options = ScopeConfig(timebase = true)
        var compared = 0
        var locked = 0
        repeat(400) {
            val x = FloatArray(960) { pcm.short / 32768f }
            slow.history.add(x,x,x.size)
            fast.history.add(x,x,x.size)
            val a = slow.analyze(options,25f,true,6)
            val b = fast.analyze(options,25f,true,60)
            if (a != null && b != null) {
                compared++
                if (a.result?.locked == true) locked++
                assertEquals(a.span,b.span,0f)
                assertArrayEquals(a.raw,b.raw,0f)
                assertArrayEquals(a.output,b.output,0f)
            }
        }
        println("CP013 simultaneous frames $compared, locked $locked")
        assertTrue(compared > 35)
        assertTrue(locked > 0)
    }

    @Test
    fun historyWrapsTogetherAndReviewCannotBeOverwritten() {
        val h = History(1000, 1)
        repeat(4) { k ->
            val a = FloatArray(333) { (it + k * 333).toFloat() }
            h.add(a, FloatArray(333) { -a[it] }, 333)
        }
        val frozen = h.snapshot()
        h.add(FloatArray(1000), FloatArray(1000), 1000)
        assertEquals(332f, frozen.raw.first())
        assertEquals(-1331f, frozen.out.last())
        val f = StudioScope.review(frozen, 100f, .2f, ScopeFrame())
        assertEquals(1032f, f.raw.first())
        assertEquals(-1131f, f.output.last())
        assertTrue(History(8000, 0).snapshot().raw.isEmpty())
    }

    @Test
    fun meterRetainsOverloadBeforeQuantization() {
        val m = MeterAccumulator(false)
        m.add(floatArrayOf(0f, -2f, 1f, 0f), 4)
        val f = m.read()
        assertEquals(1L, f.clips)
        assertEquals(2f, f.hold)
        assertEquals(sqrt(1.25f), f.rms, 1e-5f)
        assertEquals(f.hold, m.read().hold)
        m.clear()
        assertEquals(0L, m.read().clips)
    }

    @Test
    fun rejectOctaveUntilConfirmedAndExpireOnSilence() {
        val g = PeriodGuard()
        assertEquals(50f, g.update(50f, 0, 1000))
        assertEquals(50f, g.update(100f, 20, 1000))
        assertEquals(50f, g.update(100f, 120, 1000))
        assertEquals(100f, g.update(100f, 160, 1000))
        assertNull(g.update(null, 400, 1000))
    }

    @Test
    fun sharedTriggerWindowWithNoChangesToSource() {
        for (fps in listOf(6, 20, 60)) {
            val h = History(48000, 1)
            val s = StudioScope(h)
            var frames = 0
            var locks = 0
            repeat(60) { k ->
                val x = FloatArray(960) { sin((k * 960 + it) * 2 * PI * 53 / 48000).toFloat() }
                val y = FloatArray(960) { -x[it] * .5f }
                val original = y.copyOf()
                h.add(x, y, 960)
                s.analyze(ScopeConfig(timebase = true), 25f, true, fps)?.let { f ->
                    frames++
                    if (f.result?.locked == true) locks++
                    assertArrayEquals(FloatArray(f.raw.size) { -f.raw[it] * .5f }, f.output, 0f)
                }
                assertArrayEquals(original, y, 0f)
            }
            assertTrue(locks > 0)
            assertTrue(frames in 6..60)
        }
    }

    @Test
    fun nextStationDropsNote() {
        assertEquals("01105 通州北苑-", nextSection("01105 果园-通州北苑 无15p"))
        assertNull(nextSection("录音 1"))
    }
}
