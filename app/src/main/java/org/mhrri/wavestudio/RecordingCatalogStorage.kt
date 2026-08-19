package org.mhrri.wavestudio

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Persists the recording catalog and owns cleanup of expired or permanently deleted files. */
internal class RecordingCatalogStorage(
    private val context: Context,
    private val preferences: SharedPreferences,
) {
    fun save(recordings: List<RecordedClip>) {
        try {
            val array = JSONArray()
            for (clip in recordings) {
                val item = JSONObject()
                item.put("id", clip.id)
                item.put("date", clip.date)
                item.put("duration", clip.duration)
                item.put("fileURL", clip.fileURL)
                if (clip.customName != null) item.put("customName", clip.customName)
                if (clip.deletedAt != null) item.put("deletedAt", clip.deletedAt)
                array.put(item)
            }
            preferences.edit().putString(PERSISTED_RECORDINGS_KEY, array.toString()).apply()
        } catch (_: Throwable) {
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
                val customName = if (item.has("customName")) item.optString("customName", null) else null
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
                            deletedAt = deletedAt,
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

    private companion object {
        const val PERSISTED_RECORDINGS_KEY = "persisted_recordings_json"
    }
}
