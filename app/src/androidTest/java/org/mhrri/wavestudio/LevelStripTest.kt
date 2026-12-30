package org.mhrri.wavestudio

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

class LevelStripTest {
    @get:Rule val compose = createComposeRule()

    @Test fun meterStaysBelowNormalAndOverloadReadings() {
        compose.setContent {
            Column(Modifier.background(Color.White)) {
                LevelStrip(Meter(.01274f, .008f, .02f, 0)) {}
                LevelStrip(Meter(1.2f, .8f, 1.2f, 1)) {}
            }
        }
        val bars = compose.onAllNodesWithText("dBFS", substring = true)
        val height = with(compose.density) { 5.dp.roundToPx() }
        for (i in 0..1) {
            val pixels = bars[i].captureToImage().toPixelMap()
            val top = pixels.height - height
            for (x in 0 until pixels.width) assertEquals(Color.White, pixels[x, top - 1])
            assertNotEquals(Color.White, pixels[2, top + height / 2])
        }
    }
}
