package com.example.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import java.io.File
import java.time.ZoneId
import java.util.Locale

object CsvExporter {

    private const val TAG = "CsvExporter"
    private const val EXPORTS_DIR_NAME = "exports"
    private const val STALE_EXPORT_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private val FORMULA_TRIGGER_CHARS = charArrayOf('=', '+', '-', '@', '\t', '\r', '\n')
    private val LEADING_FORMULA_CHARS = charArrayOf('=', '+', '-', '@')

    /**
     * Generates a standard CSV with UTF-8 BOM (\uFEFF) for 100% compatibility with
     * Microsoft Excel and Persian characters, protecting every user-controlled cell
     * against spreadsheet formula injection.
     */
    fun generateTransactionsCsv(transactions: List<TransactionWithDetails>): String {
        val zoneId = ZoneId.systemDefault()
        val builder = java.lang.StringBuilder()

        // UTF-8 BOM
        builder.append('\uFEFF')

        // CSV Header
        builder.append("ردیف,تاریخ شمسی,ساعت,نوع تراکنش,مبلغ (ریال),مبلغ (تومان),حساب,به حساب,دسته‌بندی,یادداشت\n")

        transactions.forEachIndexed { index, item ->
            val tx = item.transaction
            val jalali = JalaliDate.fromTimestamp(tx.date, zoneId)
            val dateStr = jalali.format(includeDayName = false)
            val (h, m) = DateFormatter.extractHourAndMinute(tx.date)
            val timeStr = String.format(Locale.US, "%02d:%02d", h, m)

            val typeStr = when (tx.type) {
                TransactionType.EXPENSE -> "هزینه"
                TransactionType.INCOME -> "درآمد"
                TransactionType.TRANSFER -> "انتقال"
            }

            val amountRial = tx.amount
            val amountToman = tx.amount / 10
            val account = escapeCsv(item.accountName ?: "")
            val toAccount = escapeCsv(item.toAccountName ?: "")
            val category = escapeCsv(item.categoryName ?: "")
            val note = escapeCsv(tx.note ?: "")

            builder.append("${index + 1},$dateStr,$timeStr,$typeStr,$amountRial,$amountToman,$account,$toAccount,$category,$note\n")
        }

        return builder.toString()
    }

    /**
     * Neutralizes CSV/spreadsheet formula injection (cells beginning with =, +, -, @, tab, CR, LF,
     * or leading whitespace followed by a formula operator) and applies RFC-4180 quoting.
     */
    internal fun escapeCsv(value: String): String {
        val neutralized = neutralizeFormula(value)
        if (neutralized.contains(",") ||
            neutralized.contains("\"") ||
            neutralized.contains("\n") ||
            neutralized.contains("\r")
        ) {
            return "\"" + neutralized.replace("\"", "\"\"") + "\""
        }
        return neutralized
    }

    internal fun neutralizeFormula(value: String): String {
        if (value.isEmpty()) return value
        val firstChar = value[0]
        val firstNonWs = value.trimStart().firstOrNull()
        val isDangerous = firstChar in FORMULA_TRIGGER_CHARS ||
            (firstNonWs != null && firstNonWs in LEADING_FORMULA_CHARS)
        return if (isDangerous) "'$value" else value
    }

    internal fun sanitizeExportFileName(
        rawFileName: String,
        defaultName: String = "jeebban_report.csv",
        requiredExtension: String = ".csv"
    ): String {
        val base = rawFileName.substringAfterLast('/').substringAfterLast('\\')
            .replace("..", "_")
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('.', '_')
        if (base.isBlank()) return defaultName
        return if (base.endsWith(requiredExtension, ignoreCase = true)) base else "$base$requiredExtension"
    }

    internal fun cleanupStaleExports(exportsDir: File, nowMs: Long = System.currentTimeMillis()) {
        val files = exportsDir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && (nowMs - file.lastModified()) > STALE_EXPORT_MAX_AGE_MS) {
                runCatching { file.delete() }
            }
        }
    }

    fun shareCsv(context: Context, csvContent: String, fileName: String = "jeebban_report.csv") {
        try {
            val cachePath = File(context.cacheDir, EXPORTS_DIR_NAME)
            cachePath.mkdirs()
            cleanupStaleExports(cachePath)

            val safeName = sanitizeExportFileName(fileName)
            val file = File(cachePath, safeName)
            file.writeText(csvContent, Charsets.UTF_8)

            val fileUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, fileUri)
                putExtra(Intent.EXTRA_SUBJECT, "گزارش تراکنش‌های جیب‌بان")
                clipData = ClipData.newRawUri("Jeebban CSV Report", fileUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooser = Intent.createChooser(intent, "اشتراک‌گذاری گزارش اکسل (CSV)").apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export/share CSV report: ${e.javaClass.simpleName}")
        }
    }

    fun generateSnapshotsCsv(
        snapshots: List<com.example.data.local.entity.AccountBalanceSnapshotEntity>,
        accountName: String
    ): String {
        val zoneId = ZoneId.systemDefault()
        val builder = java.lang.StringBuilder()
        builder.append('\uFEFF')
        builder.append("ردیف,حساب,تاریخ شمسی,ساعت,مانده بانک (ریال),شناسه پیامک\n")
        snapshots.forEachIndexed { index, s ->
            val jalali = JalaliDate.fromTimestamp(s.smsDate, zoneId)
            val dateStr = jalali.format(includeDayName = false)
            val (h, m) = DateFormatter.extractHourAndMinute(s.smsDate)
            val timeStr = String.format(Locale.US, "%02d:%02d", h, m)
            val escName = escapeCsv(accountName)
            val escHash = escapeCsv(s.smsHash)
            builder.append("${index + 1},$escName,$dateStr,$timeStr,${s.balance},$escHash\n")
        }
        return builder.toString()
    }
}
