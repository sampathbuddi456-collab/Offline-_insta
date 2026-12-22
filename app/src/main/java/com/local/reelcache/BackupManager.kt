package com.local.reelcache

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object BackupManager {

    private const val PREFS_NAME = "reel_cache_prefs"
    private const val BACKUP_FILE_NAME = "offline_insta_backup.json"
    private const val BACKUP_FOLDER = "OfflineInsta"
    private var lastBackupAtMs = 0L

    fun autoBackup(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastBackupAtMs < 15_000L) return
        lastBackupAtMs = now

        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = JSONObject().apply {
                put("backupTime", now)
                put("daily_data_limit_mb", prefs.getInt("daily_data_limit_mb", 100))
                put("daily_used_bytes", prefs.getLong("daily_used_bytes", 0L))
                put("daily_used_date", prefs.getString("daily_used_date", ""))
                val seen = prefs.getStringSet("seen_reel_ids", emptySet()) ?: emptySet()
                put("seen_reel_ids", JSONArray(seen.toList()))
            }
            val bytes = json.toString(2).toByteArray(Charsets.UTF_8)

            // App-local backup copy
            val localFile = File(context.filesDir, BACKUP_FILE_NAME)
            localFile.writeBytes(bytes)

            // Persistent copy in Downloads/OfflineInsta/ (survives uninstall/reinstall)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$BACKUP_FOLDER/"
                val args = arrayOf(BACKUP_FILE_NAME, relPath)
                resolver.delete(collection, selection, args)

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILE_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            }
        } catch (_: Exception) {}
    }

    fun restoreIfNeeded(context: Context): Boolean {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains("seen_reel_ids")) return false

            val localFile = File(context.filesDir, BACKUP_FILE_NAME)
            if (!localFile.exists()) return false

            val json = JSONObject(localFile.readText(Charsets.UTF_8))
            val arr = json.optJSONArray("seen_reel_ids") ?: JSONArray()
            val seenSet = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotEmpty()) seenSet.add(id)
            }
            prefs.edit()
                .putInt("daily_data_limit_mb", json.optInt("daily_data_limit_mb", 100))
                .putLong("daily_used_bytes", json.optLong("daily_used_bytes", 0L))
                .putString("daily_used_date", json.optString("daily_used_date", ""))
                .putStringSet("seen_reel_ids", seenSet)
                .apply()
            true
        } catch (_: Exception) {
            false
        }
    }
}
