package org.mhrri.wavestudio

import java.util.Locale

private const val DEFAULT_RECORDING_EXTENSION = "m4a"
private val supportedRecordingExtensions = setOf("m4a", "wav")

internal fun recordingExtensionOrNull(value: String?): String? {
    val candidate = value
        ?.trim()
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.substringAfterLast('/')
        .orEmpty()
    val extension = if ('.' in candidate) {
        candidate.substringAfterLast('.')
    } else {
        candidate.removePrefix(".")
    }.lowercase(Locale.ROOT)
    return extension.takeIf { it in supportedRecordingExtensions }
}

internal fun recordingExtension(fileUrl: String, storedExtension: String? = null): String {
    return recordingExtensionOrNull(storedExtension)
        ?: recordingExtensionOrNull(fileUrl)
        ?: DEFAULT_RECORDING_EXTENSION
}

internal fun recordingMimeType(extension: String): String =
    when (extension.trim().removePrefix(".").lowercase(Locale.ROOT)) {
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        else -> "application/octet-stream"
    }

internal fun effectiveRecordingSampleRate(requestedRate: Int, captureRate: Int): Int {
    val safeCaptureRate = captureRate.coerceAtLeast(8_000)
    return requestedRate.coerceIn(8_000, safeCaptureRate)
}
