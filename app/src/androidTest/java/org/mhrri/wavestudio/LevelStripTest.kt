package org.mhrri.wavestudio

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LevelStripTest {
    @get:Rule val compose = createComposeRule()

    @Test fun meterStaysBelowNormalAndOverloadReadings() {
        compose.setContent {
            Column(Modifier.background(Color.White)) {
                LevelStrip(Meter(.01274f, .008f, .02f, 0), hz = 50f) {}
                LevelStrip(Meter(1.2f, .8f, 1.2f, 1), input = false, hz = 50f) {}
            }
        }
        val bars = compose.onAllNodesWithTag("level-track", useUnmergedTree = true)
        val readings = compose.onAllNodesWithContentDescription("dBFS", substring = true, useUnmergedTree = true)
        for (i in 0..1) {
            bars[i].assertHeightIsEqualTo(4.dp)
            val bar = bars[i].fetchSemanticsNode().boundsInRoot
            val text = readings[i].fetchSemanticsNode().boundsInRoot
            assertTrue(bar.width > 0 && bar.right < text.left)
        }
        for (value in listOf("OVER 1", "50.00 Hz", "20.00 ms"))
            compose.onNodeWithText(value, useUnmergedTree = true).assertIsDisplayed()
    }
}
