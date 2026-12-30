package org.mhrri.wavestudio

import android.app.Application
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudioRecordingTest {
    @Test
    fun unfinishedAacRestoresItsPcmAsPlayableWav() = runBlocking {
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as Application
        val vm = withContext(Dispatchers.Main) { AudioEngineViewModel(app) }
        val base = "rec_" + System.currentTimeMillis()
        val backup = File(File(app.filesDir, "recovery").apply { mkdirs() }, "$base.wav")
        check(backup.createNewFile())
        try {
            backup.writeBytes(ByteArray(44 + 48000))
            val info =
                JSONObject()
                    .put("format", "AAC 256k")
                    .put("path", File(app.filesDir, "$base.m4a").absolutePath)
                    .put("rate", 48000)
                    .put("date", System.currentTimeMillis())
            vm.recoverInterruptedTake(info.toString())
            val clip =
                withTimeout(2000) {
                        vm.recordings.first { list ->
                            list.any { it.fileURL == backup.absolutePath }
                        }
                    }
                    .first { it.fileURL == backup.absolutePath }
            assertEquals(.5, clip.duration, .001)
            assertTrue(JSONObject(clip.details).getString("format").startsWith("WAV"))
            val parser = MediaExtractor()
            try {
                parser.setDataSource(clip.fileURL)
                assertEquals(500000L, parser.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION))
            } finally {
                parser.release()
            }
            vm.deleteRecording(clip.id)
            vm.permanentlyDeleteRecording(clip.id)
        } finally {
            vm.viewModelScope.cancel()
            backup.delete()
        }
        Unit
    }

    @Test
    fun importedSourceRemainsLiveWhileFrozenAndPreRollIsWritten() = runBlocking {
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as Application
        val vm = withContext(Dispatchers.Main) { AudioEngineViewModel(app) }
        val file = File(app.cacheDir, "studio-source.wav")
        app.resources.openRawResource(R.raw.test_signal_w7).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val original = vm.recordingFormat.value
        try {
            vm.importAudioAsInput(app, Uri.fromFile(file))
            withTimeout(10000) { while (vm.frame.value.raw.isEmpty()) delay(50) }
            val startGain = vm.filterGain.value
            delay(300)
            vm.updateFilterGain(if (startGain == 2f) 3f else 2f)
            delay(350)
            vm.freeze()
            val first = vm.frame.value
            assertNotNull(first.offset)
            vm.review(.2f)
            vm.review(0f)
            assertArrayEquals(first.raw, vm.frame.value.raw, 0f)
            assertArrayEquals(first.output, vm.frame.value.output, 0f)
            assertEquals(first.hz, vm.frame.value.hz)
            for (fmt in
                listOf(
                    AudioEngineViewModel.RecordingFormat.WAV,
                    AudioEngineViewModel.RecordingFormat.AAC256,
                )) {
                val old = vm.recordings.value.map { it.id }
                vm.setRecordingFormat(fmt)
                vm.startRecording(app, 1)
                assertTrue(vm.engineError.value, vm.isRecording.value)
                delay(450)
                vm.mark()
                delay(350)
                vm.stopRecording()
                withTimeout(6000) { while (vm.recordings.value.none { it.id !in old }) delay(50) }
                withTimeout(5000) { vm.saving.first { !it } }
                val clip = vm.recordings.value.first { it.id !in old }
                val info = JSONObject(clip.details)
                assertEquals(fmt.extension, clip.fileExtension)
                assertTrue("Expected a published URI, got ${clip.fileURL}", clip.fileURL.startsWith("content:"))
                assertFalse(File(info.getString("path")).exists())
                assertTrue(info.getLong("leadMs") > 100)
                assertEquals(0L, info.getJSONArray("events").getJSONObject(0).getLong("ms"))
                if (fmt == AudioEngineViewModel.RecordingFormat.WAV) {
                    val events = info.getJSONArray("events")
                    assertTrue(events.length() >= 2)
                    assertEquals(startGain, events.getJSONObject(0).getJSONObject("preset")
                        .getJSONObject("gain").getDouble("filterGain").toFloat())
                    assertTrue(events.getJSONObject(1).getLong("ms") in 1..info.getLong("leadMs"))
                }
                assertTrue(info.getJSONArray("markers").getLong(0) > info.getLong("leadMs"))
                val parser = MediaExtractor()
                try {
                    if (clip.fileURL.startsWith("content:"))
                        parser.setDataSource(app, Uri.parse(clip.fileURL), null)
                    else parser.setDataSource(clip.fileURL)
                    val actual = parser.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1e6
                    assertEquals(clip.duration, actual, .10)
                } finally {
                    parser.release()
                }
                withContext(Dispatchers.Main) { vm.playRecording(app, clip) }
                val duration = withTimeout(4000) { vm.playbackDurationMs.first { it > 0 } }
                assertEquals(clip.duration, duration / 1000.0, .10)
                withContext(Dispatchers.Main) { vm.stopPlayback() }
                assertEquals(first.offset, vm.frame.value.offset)
                vm.deleteRecording(clip.id)
                vm.permanentlyDeleteRecording(clip.id)
            }
        } finally {
            vm.stopRecording()
            vm.setRecordingFormat(original)
            vm.stopImportedSignalInput()
            vm.stopEngine()
            vm.viewModelScope.cancel()
            file.delete()
        }
        Unit
    }

    @Test
    fun invalidTreeKeepsPrivateCopyAndStopsMonitoring() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val prefs = app.getSharedPreferences("oscope_settings", 0)
        val old = prefs.getString("custom_recording_tree_uri", null)
        val vm = withContext(Dispatchers.Main) { AudioEngineViewModel(app) }
        val source = File.createTempFile("scope", ".wav", app.cacheDir)
        val fmt = vm.recordingFormat.value
        try {
            prefs.edit().putString("custom_recording_tree_uri", "content://invalid/tree/missing").apply()
            app.resources.openRawResource(R.raw.test_signal_w7).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            vm.importAudioAsInput(app, Uri.fromFile(source))
            withTimeout(6000) { vm.frame.first { it.raw.isNotEmpty() } }
            val existing = vm.recordings.value.map { it.id }
            vm.setRecordingFormat(AudioEngineViewModel.RecordingFormat.WAV)
            vm.startRecording(app)
            delay(400)
            vm.toggleMonitoring()
            vm.stopImportedSignalInput()
            assertFalse(vm.isMonitoring.value)
            withTimeout(6000) { vm.saving.first { !it } }
            val clip = vm.recordings.first { list -> list.any { it.id !in existing } }.first { it.id !in existing }
            assertTrue(File(clip.fileURL).length() > 44)
            assertTrue(vm.engineError.value.orEmpty().contains("保留"))
            vm.deleteRecording(clip.id)
            vm.permanentlyDeleteRecording(clip.id)
        } finally {
            prefs.edit().putString("custom_recording_tree_uri", old).apply()
            vm.setRecordingFormat(fmt)
            vm.stopImportedSignalInput()
            vm.viewModelScope.cancel()
            source.delete()
        }
        Unit
    }
}
