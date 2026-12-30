package org.mhrri.wavestudio

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Persists the recording catalog and owns cleanup of expired or permanently deleted files. */
internal class RecordingCatalogStorage(
    private val context: Context,
    private val preferences: SharedPreferences,
) {
    fun save(recordings: List<RecordedClip>, durable: Boolean = false): Boolean {
        try {
            val array = JSONArray()
            for (clip in recordings) {
                val item = JSONObject()
                item.put("id", clip.id)
                item.put("details",clip.details).put("note",clip.note)
                item.put("date", clip.date)
                item.put("duration", clip.duration)
                item.put("fileURL", clip.fileURL)
                item.put("fileExtension", clip.fileExtension)
                if (clip.customName != null) item.put("customName", clip.customName)
                if (clip.deletedAt != null) item.put("deletedAt", clip.deletedAt)
                array.put(item)
            }
            val edit = preferences.edit().putString(PERSISTED_RECORDINGS_KEY, array.toString())
            if (durable) return edit.commit()
            edit.apply()
            return true
        } catch (e: Exception) {
            android.util.Log.e("WaveStudio", "Could not store recording catalog", e)
            return false
        }
    }

    fun restore(): List<RecordedClip> {
        return try {
            val text = preferences.getString(PERSISTED_RECORDINGS_KEY, null) ?: return emptyList()
            val array = JSONArray(text)
            val recordings = ArrayList<RecordedClip>(array.length())
            val now = System.currentTimeMillis()
            val thirtyDaysMs = 30L * 24 * 60 * 60 * 1000
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id", UUID.randomUUID().toString())
                val date = item.optLong("date", System.currentTimeMillis())
                val duration = item.optDouble("duration", 0.0)
                val fileUrl = item.optString("fileURL", "")
                val storedExtension = if (item.has("fileExtension")) {
                    item.optString("fileExtension").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val fileExtension = resolveFileExtension(fileUrl, storedExtension)
                val customName = if (item.has("customName")) {
                    item.optString("customName").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val deletedAt = if (item.has("deletedAt")) {
                    item.optLong("deletedAt", -1L).let { if (it < 0L) null else it }
                } else {
                    null
                }
                if (fileUrl.isNotBlank()) {
                    if (deletedAt != null && (now - deletedAt) > thirtyDaysMs) {
                        deleteFile(fileUrl)
                        continue
                    }
                    recordings.add(
                        RecordedClip(
                            id = id,
                            date = date,
                            duration = duration,
                            fileURL = fileUrl,
                            customName = customName,
                            fileExtension = fileExtension,
                            deletedAt = deletedAt,
                            details=item.optString("details"),note=item.optString("note"),
                        )
                    )
                }
            }
            recordings
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun deleteFile(fileUrl: String) {
        try {
            if (fileUrl.startsWith("content://")) {
                context.contentResolver.delete(Uri.parse(fileUrl), null, null)
            } else {
                val file = File(fileUrl)
                if (file.exists()) file.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun resolveFileExtension(fileUrl: String, storedExtension: String?): String {
        recordingExtensionOrNull(storedExtension)?.let { return it }
        recordingExtensionOrNull(fileUrl)?.let { return it }
        if (!fileUrl.startsWith("content://")) return recordingExtension(fileUrl)

        val uri = Uri.parse(fileUrl)
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) {
                    recordingExtensionOrNull(cursor.getString(index))?.let { return it }
                }
            }
        } catch (_: Throwable) {
        }

        return try {
            when (context.contentResolver.getType(uri)?.lowercase()) {
                "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "wav"
                "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
                else -> recordingExtension(fileUrl)
            }
        } catch (_: Throwable) {
            recordingExtension(fileUrl)
        }
    }

    private companion object {
        const val PERSISTED_RECORDINGS_KEY = "persisted_recordings_json"
    }
}
