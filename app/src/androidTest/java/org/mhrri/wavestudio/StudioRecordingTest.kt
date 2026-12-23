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
            delay(650)
            vm.freeze()
            val first = vm.frame.value
            assertNotNull(first.offset)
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
                delay(400)
                val clip = vm.recordings.value.first { it.id !in old }
                val info = JSONObject(clip.details)
                assertEquals(fmt.extension, clip.fileExtension)
                assertTrue(info.getLong("leadMs") > 100)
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
}
