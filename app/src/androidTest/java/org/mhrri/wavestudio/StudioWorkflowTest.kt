package org.mhrri.wavestudio

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import org.junit.Assert.*

class StudioWorkflowTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var vm: AudioEngineViewModel
    private val app get() = vm.getApplication<Application>()
    private lateinit var host: View
    private var originalStartupNote: Boolean? = null

    @Before fun openStudio() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        originalStartupNote = app.getSharedPreferences(SETTINGS_PREFS_NAME, 0).all[KEY_HIDE_STARTUP_NOTE] as? Boolean
        ui.runOnIdle { vm = AudioEngineViewModel(app) }
    }
    @After fun dispose() {
        ui.runOnIdle { vm.viewModelScope.cancel() }
        val edit = app.getSharedPreferences(SETTINGS_PREFS_NAME, 0).edit()
        if (originalStartupNote == null) edit.remove(KEY_HIDE_STARTUP_NOTE)
        else edit.putBoolean(KEY_HIDE_STARTUP_NOTE, originalStartupNote!!)
        edit.apply()
    }

    private fun showPortrait() {
        val prefs = app.getSharedPreferences(SETTINGS_PREFS_NAME, 0)
        prefs.edit().putBoolean(KEY_HIDE_STARTUP_NOTE, true).apply()
        ui.setContent {
            host = LocalView.current
            OscopeApp(audioViewModel = vm)
        }
    }

    private fun openTool(id: Int) {
        ui.onNodeWithContentDescription(app.getString(R.string.studio_tools)).performClick()
        ui.onNodeWithText(app.getString(R.string.studio_profiles)).assertDoesNotExist()
        ui.onNodeWithText(app.getString(id)).performClick()
    }

    private fun closeTool() {
        ui.onNodeWithText(app.getString(R.string.studio_done)).performClick()
        ui.waitForIdle()
    }

    @Test fun overwriteAppliesLatestVersionWithoutClosingDialog() {
        showPortrait()
        ui.onNodeWithContentDescription(app.getString(R.string.preset_menu_title)).performClick()
        ui.onNodeWithText(app.getString(R.string.action_import)).assertIsDisplayed()
        ui.onNodeWithText(app.getString(R.string.studio_profiles)).performClick()
        ui.onNode(hasSetTextAction()).performTextInput("regression")
        ui.runOnIdle { vm.updateFilterGain(2f) }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_save)).performClick()
        ui.runOnIdle { vm.updateFilterGain(3f) }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_overwrite)).performClick()
        ui.runOnIdle {
            assertEquals(3f, FilterPreset.fromJsonString(vm.library.getString("regression", null)!!).filterGain)
            vm.updateFilterGain(4f)
        }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_apply)).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(3f, vm.filterGain.value) }
    }

    @Test fun errorMessageDoesNotHidePortraitActions() {
        showPortrait()
        ui.runOnIdle { vm.applyPreset(vm.exportPreset().copy(unsupported = true)) }
        val warning = requireNotNull(vm.engineError.value)
        ui.onNodeWithText(warning, substring = true).assertIsDisplayed()
        ui.onNodeWithTag("studio-record").assertIsDisplayed()
        ui.onNodeWithText(app.getString(R.string.action_start)).assertIsDisplayed()
        val row = listOf(
            ui.onNodeWithTag("capture-action"), ui.onNodeWithTag("studio-record"),
            ui.onNodeWithText(app.getString(R.string.monitor_on)), ui.onNodeWithTag("import-audio"),
            ui.onNodeWithTag("scope-pause"), ui.onNodeWithContentDescription(app.getString(R.string.list_title))
        ).map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(row.zipWithNext().all { (a, b) -> a.center.x < b.center.x && a.top < b.bottom && b.top < a.bottom })
    }

    @Test fun resetClearsBothDisplayScales() {
        ui.runOnIdle {
            vm.outputScale.value = 9f
            vm.resetFilterPresetToDefault()
            assertEquals(1f, vm.outputScale.value)
        }
    }

    @Test fun malformedNumericPresetIsRejectedBeforeApplication() {
        val input = """{"schemaVersion":4,"gain":{"filterGain":"NaN"}}"""
        assertTrue(runCatching { FilterPreset.fromJsonString(input) }.isFailure)
    }

    @Test fun temporaryComparisonDoesNotEnterUndoHistory() {
        ui.runOnIdle {
            vm.updateFilterGain(1.5f)
            vm.profiles.reset(vm.exportPreset())
            vm.startPreview(vm.exportPreset().copy(filterGain = 4f))
            assertEquals(4f, vm.filterGain.value)
        }
        Thread.sleep(550)
        ui.runOnIdle { vm.endPreview() }
        Thread.sleep(150)
        ui.runOnIdle {
            assertEquals(1.5f, vm.filterGain.value)
            vm.undo(false)
            assertEquals(1.5f, vm.filterGain.value)
        }
    }

    @Test fun openAllToolPagesAndChangeTimebase() {
        val initial = vm.options.value
        ui.runOnIdle {
            vm.configure(initial.copy(timebase = false))
            vm.updateTimeSlider(25f)
        }
        showPortrait()
        ui.onNodeWithTag("scope-options").assertDoesNotExist()
        ui.onNodeWithContentDescription(app.getString(R.string.settings_quick_title)).performClick()
        ui.onNodeWithText(app.getString(R.string.sample_rate_label)).assertExists()
        for (id in listOf(R.string.trigger_label, R.string.recording_format_label, R.string.waveform_refresh_rate_label)) {
            ui.onNodeWithText(app.getString(id)).assertDoesNotExist()
        }
        ui.onNodeWithText(app.getString(R.string.settings_done)).performClick()
        openTool(R.string.studio_devices)
        ui.onNodeWithText(app.getString(R.string.studio_in)).assertIsDisplayed()
        closeTool()
        openTool(R.string.studio_takes)
        ui.onNodeWithText(app.getString(R.string.studio_history)).assertIsDisplayed()
        ui.onNodeWithText("WAV 16-bit PCM").assertIsDisplayed()
        closeTool()
        openTool(R.string.studio_response)
        ui.onNodeWithText(app.getString(R.string.studio_gain)).assertIsDisplayed()
        closeTool()
        ui.onNodeWithTag("scope-disclosure").performScrollTo().performClick()
        ui.onNodeWithText("Trigger").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(app.getString(R.string.time_window_value_ms, "25"))
            .performScrollTo().performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("27.5")
        ui.onNodeWithText(app.getString(R.string.common_confirm)).performClick()
        ui.runOnIdle { assertEquals(27.5f, vm.windowMs.value) }
        ui.onNodeWithTag("window-reset").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(20f, vm.windowMs.value) }
        ui.onNodeWithText(app.getString(R.string.studio_timebase)).performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(vm.options.value.timebase)
            vm.updateTimeSlider(30f)
            assertFalse(vm.options.value.timebase)
            vm.configure(initial)
        }
        ui.onNodeWithTag("scope-options").performScrollTo().performClick()
        ui.onNodeWithText(app.getString(R.string.studio_meters), substring = true).assertIsDisplayed()
        closeTool()
        ui.onNodeWithTag("scope-disclosure").performScrollTo().performClick()
        ui.onNodeWithTag("scope-options").assertDoesNotExist()
    }

    // A semantics click on the underlying view bypasses the popup window's outside-touch guard.
    private fun tapOutsidePopover() {
        val target = ui.runOnIdle {
            val position = IntArray(2)
            host.getLocationOnScreen(position)
            Pair(position[0] + host.width * .34f, position[1] + host.height * .075f)
        }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, target.first, target.second, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
        ui.waitForIdle()
    }

    @Test fun historyAndRecordingPopoversFollowTheirOwnControls() {
        val source = File.createTempFile("scope-ui", ".wav", app.cacheDir)
        val initial = vm.options.value
        try {
            app.resources.openRawResource(R.raw.test_signal_w7).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            ui.runOnIdle { vm.configure(initial.copy(seconds = 5, lead = 0)) }
            showPortrait()
            // Continuous playback keeps Espresso busy. Buffer real samples, then hold
            // the file transport independently of the on-screen waveform freeze.
            vm.importAudioAsInput(app, Uri.fromFile(source))
            runBlocking {
                withTimeout(15_000) { vm.frame.first { it.endSample > vm.currentRate / 2 } }
            }
            vm.toggleImportedSignalPause()
            ui.waitForIdle()

            val pause = ui.onNodeWithTag("scope-pause")
            val history = ui.onNodeWithTag("history-popover")
            pause.assertIsEnabled().performClick()
            history.assertIsDisplayed()
            val frozen = vm.frame.value
            assertEquals(0f, frozen.offset)
            assertTrue(frozen.available > .1f)
            val slider = ui.onNodeWithTag("history-slider")
            slider.performTouchInput { click(percentOffset(.65f, .5f)) }
            ui.waitUntil(3_000) { (vm.frame.value.offset ?: 0f) > .05f }
            ui.onNodeWithTag("history-zero").performClick()
            ui.runOnIdle {
                assertEquals(0f, vm.frame.value.offset)
                assertArrayEquals(frozen.output, vm.frame.value.output, 0f)
            }
            tapOutsidePopover()
            history.assertDoesNotExist()
            assertNotNull(vm.frame.value.offset)
            assertTrue(vm.importedSignalPaused.value)
            openTool(R.string.studio_review)
            history.assertIsDisplayed()
            tapOutsidePopover()
            pause.performClick()
            ui.waitUntil(3_000) { vm.frame.value.offset == null }
            assertTrue(vm.importedSignalPaused.value)
            val record = ui.onNodeWithTag("studio-record").assertIsEnabled()
            record.performTouchInput { longClick() }
            ui.onNodeWithTag("recording-popover").assertIsDisplayed()
            ui.onNodeWithTag("recording-action").assertIsEnabled()
            assertFalse(vm.isRecording.value)
            tapOutsidePopover()
            ui.onNodeWithTag("recording-popover").assertDoesNotExist()
            val previousIds = vm.recordings.value.map { it.id }.toSet()
            record.performClick()
            ui.runOnIdle { assertTrue(vm.isRecording.value) }
            ui.onNodeWithTag("recording-popover").assertDoesNotExist()
            ui.onNodeWithTag("import-audio").assertIsNotEnabled()
            vm.toggleImportedSignalPause()
            runBlocking { withTimeout(5000) { vm.recordingDurationMs.first { it >= 300 } } }
            vm.toggleImportedSignalPause()
            record.performTouchInput { longClick() }
            ui.onNodeWithTag("recording-mark").performClick()
            ui.runOnIdle { assertEquals(1, vm.markerCount.value) }
            tapOutsidePopover()
            record.performClick()
            ui.waitUntil(6000) { !vm.isRecording.value && !vm.saving.value }
            ui.onNodeWithTag("import-audio").assertIsEnabled()
            assertTrue(vm.isRunning.value)
            val clip = vm.recordings.value.single { it.id !in previousIds }
            assertTrue(clip.duration >= .3)
            vm.deleteRecording(clip.id)
            vm.permanentlyDeleteRecording(clip.id)
        } finally {
            vm.stopImportedSignalInput()
            ui.runOnIdle {
                vm.configure(initial)
            }
            source.delete()
        }
    }
}
