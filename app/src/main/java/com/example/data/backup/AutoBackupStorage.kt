package com.example.data.backup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Persists an internal pre-restore auto-backup snapshot in app-private storage so users can
 * safely roll back after restoring a backup file.
 */
class AutoBackupStorage(private val context: Context) {

    private fun backupFile(): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FILE_NAME)
    }

    fun hasAutoBackup(): Boolean {
        val file = File(File(context.filesDir, DIR_NAME), FILE_NAME)
        return file.exists() && file.length() > 0L
    }

    fun getLastModifiedTime(): Long {
        val file = File(File(context.filesDir, DIR_NAME), FILE_NAME)
        return if (file.exists() && file.length() > 0L) file.lastModified() else 0L
    }

    suspend fun saveAutoBackup(jsonContent: String): Long = withContext(Dispatchers.IO) {
        val target = backupFile()
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        temp.writeText(jsonContent, Charsets.UTF_8)
        if (target.exists()) {
            target.delete()
        }
        if (!temp.renameTo(target)) {
            target.writeText(jsonContent, Charsets.UTF_8)
            temp.delete()
        }
        System.currentTimeMillis()
    }

    suspend fun readAutoBackup(): String? = withContext(Dispatchers.IO) {
        val file = File(File(context.filesDir, DIR_NAME), FILE_NAME)
        if (!file.exists() || file.length() <= 0L) return@withContext null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    companion object {
        private const val DIR_NAME = "auto_backups"
        private const val FILE_NAME = "pre_restore_backup.json"
    }
}
