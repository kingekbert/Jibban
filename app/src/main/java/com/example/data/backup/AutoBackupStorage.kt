package com.example.data.backup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Persists an internal pre-restore auto-backup snapshot in app-private storage so users can
 * safely roll back after restoring a backup file.
 *
 * The [DIR_NAME] directory under app files is explicitly excluded from Android Cloud Backup
 * and Device Transfer via backup_rules.xml and data_extraction_rules.xml.
 */
class AutoBackupStorage internal constructor(private val backupDir: File) {

    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    private fun backupFile(): File {
        if (!backupDir.exists()) {
            backupDir.mkdirs()
        }
        return File(backupDir, FILE_NAME)
    }

    fun hasAutoBackup(): Boolean {
        val file = File(backupDir, FILE_NAME)
        return file.exists() && file.length() > 0L
    }

    fun getLastModifiedTime(): Long {
        val file = File(backupDir, FILE_NAME)
        return if (file.exists() && file.length() > 0L) file.lastModified() else 0L
    }

    suspend fun saveAutoBackup(jsonContent: String): Long = withContext(Dispatchers.IO) {
        val target = backupFile()
        val temp = File(target.parentFile, TEMP_FILE_NAME)
        temp.writeText(jsonContent, Charsets.UTF_8)
        // Prefer POSIX atomic rename in place without deleting existing target first
        if (!temp.renameTo(target)) {
            try {
                target.writeText(jsonContent, Charsets.UTF_8)
            } finally {
                temp.delete()
            }
        }
        System.currentTimeMillis()
    }

    suspend fun readAutoBackup(): String? = withContext(Dispatchers.IO) {
        val file = File(backupDir, FILE_NAME)
        if (!file.exists() || file.length() <= 0L) return@withContext null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    companion object {
        internal const val DIR_NAME = "auto_backups"
        internal const val FILE_NAME = "pre_restore_backup.json"
        internal const val TEMP_FILE_NAME = "$FILE_NAME.tmp"
    }
}
