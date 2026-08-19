package org.mhrri.wavestudio

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingMetadataTest {
    @Test
    fun wavRecordingKeepsItsActualExtensionInDisplayName() {
        val clip = RecordedClip(
            duration = 1.0,
            fileURL = "/tmp/rec_1.wav",
            customName = "录音 1",
        )

        assertEquals("录音 1.wav", clip.fileName)
        assertEquals("audio/wav", clip.mimeType)
    }

    @Test
    fun persistedExtensionSurvivesContentUriAndReplacesWrongTypedSuffix() {
        val clip = RecordedClip(
            duration = 1.0,
            fileURL = "content://media/external/downloads/42",
            customName = "牵引声.m4a",
            fileExtension = "wav",
        )

        assertEquals("牵引声.wav", clip.fileName)
        assertEquals("audio/wav", clip.mimeType)
    }

    @Test
    fun m4aRecordingKeepsM4aNameAndMime() {
        val clip = RecordedClip(
            duration = 1.0,
            fileURL = "/tmp/rec_2.m4a",
            customName = "录音 2",
        )

        assertEquals("录音 2.m4a", clip.fileName)
        assertEquals("audio/mp4", clip.mimeType)
    }

    @Test
    fun recordingRateUsesCurrentSettingWithoutFakeUpsampling() {
        assertEquals(16_000, effectiveRecordingSampleRate(16_000, 44_100))
        assertEquals(44_100, effectiveRecordingSampleRate(48_000, 44_100))
        assertEquals(32_000, effectiveRecordingSampleRate(32_000, 48_000))
    }

    @Test
    fun supportedExtensionCanBeRecoveredFromDisplayName() {
        assertEquals("wav", recordingExtensionOrNull("旧录音.WAV"))
        assertEquals("m4a", recordingExtensionOrNull("rec_1.m4a"))
        assertEquals(null, recordingExtensionOrNull("content://media/downloads/42"))
    }
}
