package org.mhrri.wavestudio

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import org.junit.*
import org.junit.Assert.*

class StudioWorkflowTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var vm: AudioEngineViewModel

    @Before fun openStudio() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        ui.runOnIdle { vm = AudioEngineViewModel(app) }
    }
    @After fun dispose() {
        ui.runOnIdle { vm.viewModelScope.cancel() }
    }

    @Test fun overwriteAppliesLatestVersionWithoutClosingDialog() {
        ui.setContent { StudioBar(vm, false) {} }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_tools)).performClick()
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_profiles)).performClick()
        ui.onNode(hasSetTextAction()).performTextInput("regression")
        ui.runOnIdle { vm.updateFilterGain(2f) }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_save)).performClick()
        ui.runOnIdle { vm.updateFilterGain(3f) }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_overwrite)).performClick()
        ui.runOnIdle { vm.updateFilterGain(4f) }
        ui.onNodeWithText(vm.getApplication<Application>().getString(R.string.studio_apply)).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(3f, vm.filterGain.value) }
    }

    @Test fun errorMessageDoesNotHidePortraitActions() {
        val app = vm.getApplication<Application>()
        val prefs = app.getSharedPreferences(SETTINGS_PREFS_NAME, 0)
        val old = prefs.getBoolean(KEY_HIDE_STARTUP_NOTE, false)
        try {
            prefs.edit().putBoolean(KEY_HIDE_STARTUP_NOTE, true).apply()
            ui.setContent { OscopeApp(audioViewModel = vm) }
            ui.runOnIdle { vm.applyPreset(vm.exportPreset().copy(unsupported = true)) }
            ui.onNodeWithText(app.getString(R.string.studio_incompatible), substring = true).assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.action_record)).assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.action_start)).assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.load_audio)).assertIsDisplayed()
        } finally {
            prefs.edit().putBoolean(KEY_HIDE_STARTUP_NOTE, old).apply()
        }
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
        val app = vm.getApplication<Application>()
        fun tap(id: Int) {
            val nodes = ui.onAllNodesWithText(app.getString(id))
            val node = nodes.onLast()
            if (id != R.string.studio_done) node.performScrollTo()
            node.performClick()
        }
        ui.setContent { StudioBar(vm, false) {} }
        val initial = vm.options.value
        ui.runOnIdle { vm.configure(initial.copy(timebase = false)) }
        tap(R.string.studio_tools)
        tap(R.string.studio_devices)
        ui.onNodeWithText(app.getString(R.string.studio_in)).assertIsDisplayed()
        tap(R.string.studio_takes)
        ui.onNodeWithText(app.getString(R.string.studio_history)).assertIsDisplayed()
        tap(R.string.studio_response)
        ui.onNodeWithText(app.getString(R.string.studio_gain)).assertIsDisplayed()
        tap(R.string.studio_done)
        ui.onNodeWithText(app.getString(R.string.studio_timebase)).performClick()
        ui.runOnIdle {
            assertTrue(vm.options.value.timebase)
            vm.updateTimeSlider(30f)
            assertFalse(vm.options.value.timebase)
            vm.configure(initial)
        }
    }
}
