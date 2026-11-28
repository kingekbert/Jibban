package com.example.data.backup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

class AutoBackupExclusionAndStorageTest {

    private fun resolveResXml(fileName: String): File {
        return listOf(
            File("src/main/res/xml/$fileName"),
            File("app/src/main/res/xml/$fileName")
        ).first { it.exists() }
    }

    private fun collectExcludes(parent: Element): Set<Pair<String, String>> {
        val result = mutableSetOf<Pair<String, String>>()
        val nodes = parent.getElementsByTagName("exclude")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val domain = el.getAttribute("domain").trim()
            val path = el.getAttribute("path").trim()
            if (domain.isNotEmpty() && path.isNotEmpty()) {
                result.add(domain to path)
            }
        }
        return result
    }

    @Test
    fun `backup_rules xml excludes auto_backups directory from legacy Android Auto Backup`() {
        val xmlFile = resolveResXml("backup_rules.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val root = doc.documentElement
        assertEquals("full-backup-content", root.tagName)

        val excludes = collectExcludes(root)
        assertTrue(
            "backup_rules.xml must exclude domain=file path=auto_backups",
            excludes.contains("file" to AutoBackupStorage.DIR_NAME) || excludes.contains("file" to ".")
        )
        assertTrue(excludes.contains("database" to "fintrack_database.db"))
        assertTrue(excludes.contains("sharedpref" to "."))
    }

    @Test
    fun `data_extraction_rules xml excludes auto_backups directory from cloud-backup and device-transfer`() {
        val xmlFile = resolveResXml("data_extraction_rules.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val root = doc.documentElement
        assertEquals("data-extraction-rules", root.tagName)

        val cloudBackupNodes = root.getElementsByTagName("cloud-backup")
        assertEquals("cloud-backup section must exist", 1, cloudBackupNodes.length)
        val cloudExcludes = collectExcludes(cloudBackupNodes.item(0) as Element)
        assertTrue(
            "cloud-backup must exclude domain=file path=auto_backups",
            cloudExcludes.contains("file" to AutoBackupStorage.DIR_NAME) || cloudExcludes.contains("file" to ".")
        )
        assertTrue(cloudExcludes.contains("database" to "fintrack_database.db"))
        assertTrue(cloudExcludes.contains("sharedpref" to "."))

        val deviceTransferNodes = root.getElementsByTagName("device-transfer")
        assertEquals("device-transfer section must exist", 1, deviceTransferNodes.length)
        val transferExcludes = collectExcludes(deviceTransferNodes.item(0) as Element)
        assertTrue(
            "device-transfer must exclude domain=file path=auto_backups",
            transferExcludes.contains("file" to AutoBackupStorage.DIR_NAME) || transferExcludes.contains("file" to ".")
        )
        assertTrue(transferExcludes.contains("database" to "fintrack_database.db"))
        assertTrue(transferExcludes.contains("sharedpref" to "."))
    }

    @Test
    fun `AutoBackupStorage saves, reads, overwrites cleanly and leaves no temp file behind`() = runBlocking {
        val tempRoot = Files.createTempDirectory("jeebban_autobackup_test").toFile()
        try {
            val backupDir = File(tempRoot, AutoBackupStorage.DIR_NAME)
            val storage = AutoBackupStorage(backupDir)

            assertFalse(storage.hasAutoBackup())
            assertEquals(0L, storage.getLastModifiedTime())
            assertEquals(null, storage.readAutoBackup())

            val payload1 = """{"version":5,"accounts":[{"name":"بانک ملت"}]}"""
            storage.saveAutoBackup(payload1)

            assertTrue(storage.hasAutoBackup())
            assertTrue(storage.getLastModifiedTime() > 0L)
            assertEquals(payload1, storage.readAutoBackup())
            assertTrue(File(backupDir, AutoBackupStorage.FILE_NAME).exists())
            assertFalse(
                "Temporary file must not remain after atomic save",
                File(backupDir, AutoBackupStorage.TEMP_FILE_NAME).exists()
            )

            val payload2 = """{"version":5,"accounts":[{"name":"بانک سامان"}]}"""
            storage.saveAutoBackup(payload2)
            assertEquals(payload2, storage.readAutoBackup())
            assertFalse(File(backupDir, AutoBackupStorage.TEMP_FILE_NAME).exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
