package com.example.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.TextPaint
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.domain.model.CategorySummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class PdfReportData(
    val periodLabel: String,
    val totalIncome: Long,
    val totalExpense: Long,
    val netBalance: Long,
    val categorySummaries: List<CategorySummary>,
    val chartIsExpense: Boolean,
    val transactions: List<TransactionWithDetails>,
    val generatedAt: Long = System.currentTimeMillis()
)

object PdfReportExporter {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN_X = 32f
    private const val MARGIN_TOP = 32f
    private const val FOOTER_HEIGHT = 34f
    private const val CONTENT_WIDTH = PAGE_WIDTH - (MARGIN_X * 2f)
    private const val MAX_CONTENT_Y = PAGE_HEIGHT - FOOTER_HEIGHT - 12f

    private val COLOR_PRIMARY = Color.parseColor("#0F766E")
    private val COLOR_PRIMARY_SOFT = Color.parseColor("#F0FDFA")
    private val COLOR_TEXT_PRIMARY = Color.parseColor("#0F172A")
    private val COLOR_TEXT_SECONDARY = Color.parseColor("#475569")
    private val COLOR_BORDER = Color.parseColor("#CBD5E1")
    private val COLOR_ROW_ALT = Color.parseColor("#F8FAFC")
    private val COLOR_HEADER_BG = Color.parseColor("#E2E8F0")
    private val COLOR_INCOME = Color.parseColor("#059669")
    private val COLOR_INCOME_BG = Color.parseColor("#ECFDF5")
    private val COLOR_EXPENSE = Color.parseColor("#DC2626")
    private val COLOR_EXPENSE_BG = Color.parseColor("#FEF2F2")
    private val COLOR_TRANSFER = Color.parseColor("#2563EB")

    suspend fun exportAndSharePdf(
        context: Context,
        reportData: PdfReportData,
        fileName: String = defaultFileName(reportData.generatedAt)
    ): Result<File> {
        return runCatching {
            val file = generateReportPdfFile(context, reportData, fileName)
            withContext(Dispatchers.Main) {
                sharePdfFile(context, file)
            }
            file
        }
    }

    suspend fun generateReportPdfFile(
        context: Context,
        reportData: PdfReportData,
        fileName: String = defaultFileName(reportData.generatedAt)
    ): File = withContext(Dispatchers.IO) {
        val regularTypeface = loadTypeface(context, R.font.vazirmatn_regular, Typeface.DEFAULT)
        val boldTypeface = loadTypeface(context, R.font.vazirmatn_bold, Typeface.DEFAULT_BOLD)

        val document = PdfDocument()
        try {
            val writer = PdfPageWriter(
                document = document,
                regularTypeface = regularTypeface,
                boldTypeface = boldTypeface
            )
            writer.startNewPage()
            writer.drawHeaderBanner(reportData)
            writer.drawSummaryCards(reportData)
            if (reportData.categorySummaries.isNotEmpty()) {
                writer.drawCategorySection(reportData)
            }
            if (reportData.transactions.isNotEmpty()) {
                writer.drawTransactionsTable(reportData.transactions)
            }
            writer.finishCurrentPage()

            val outFile = resolveSafeOutputFile(context, fileName, reportData.generatedAt)
            FileOutputStream(outFile).use { fos ->
                document.writeTo(fos)
            }
            outFile
        } finally {
            document.close()
        }
    }

    internal fun resolveSafeOutputFile(
        context: Context,
        fileName: String,
        generatedAt: Long = System.currentTimeMillis()
    ): File {
        val exportsDir = File(context.cacheDir, "exports")
        exportsDir.mkdirs()
        CsvExporter.cleanupStaleExports(exportsDir)
        val safeName = CsvExporter.sanitizeExportFileName(
            rawFileName = fileName,
            defaultName = defaultFileName(generatedAt),
            requiredExtension = ".pdf"
        )
        return File(exportsDir, safeName)
    }

    internal fun formatNetBalanceForPdf(netBalance: Long): String {
        val netPrefix = if (netBalance < 0L) "- " else if (netBalance > 0L) "+ " else ""
        return "$netPrefix${AmountFormatter.format(SafeMath.safeAbs(netBalance))}"
    }

    fun sharePdfFile(context: Context, file: File) {
        val fileUri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, fileUri)
            putExtra(Intent.EXTRA_SUBJECT, "گزارش مالی جیب‌بان")
            clipData = ClipData.newRawUri("Jeebban PDF Report", fileUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "اشتراک‌گذاری گزارش PDF").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    private fun defaultFileName(timestamp: Long): String {
        val jalali = JalaliDate.fromTimestamp(timestamp)
        val stamp = String.format(Locale.US, "%04d%02d%02d", jalali.year, jalali.month, jalali.day)
        return "jeebban_report_$stamp.pdf"
    }

    private fun loadTypeface(context: Context, fontRes: Int, fallback: Typeface): Typeface {
        return try {
            ResourcesCompat.getFont(context, fontRes) ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private class PdfPageWriter(
        private val document: PdfDocument,
        private val regularTypeface: Typeface,
        private val boldTypeface: Typeface
    ) {
        private var currentPage: PdfDocument.Page? = null
        private lateinit var canvas: Canvas
        private var pageNumber = 0
        private var cursorY = MARGIN_TOP

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
        }

        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 16f
            color = Color.WHITE
            textAlign = Paint.Align.RIGHT
        }

        private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 9.5f
            color = Color.parseColor("#CCFBF1")
            textAlign = Paint.Align.RIGHT
        }

        private val sectionTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 11.5f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.RIGHT
        }

        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 8.5f
            color = COLOR_TEXT_SECONDARY
            textAlign = Paint.Align.RIGHT
        }

        private val bodyRightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 9f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.RIGHT
        }

        private val bodyBoldRightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 9.5f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.RIGHT
        }

        private val bodyLeftPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 9f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.LEFT
        }

        private val bodyBoldLeftPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 9.5f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.LEFT
        }

        private val tableHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 8.5f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.RIGHT
        }

        private val tableCellRightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 8f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.RIGHT
        }

        private val tableCellLeftPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            textSize = 8f
            color = COLOR_TEXT_PRIMARY
            textAlign = Paint.Align.LEFT
        }

        private val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = regularTypeface
            textSize = 8f
            color = COLOR_TEXT_SECONDARY
        }

        fun startNewPage() {
            finishCurrentPage()
            pageNumber += 1
            val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create()
            val page = document.startPage(pageInfo)
            currentPage = page
            canvas = page.canvas
            cursorY = MARGIN_TOP
        }

        fun finishCurrentPage() {
            val page = currentPage ?: return
            drawFooter(page.canvas)
            document.finishPage(page)
            currentPage = null
        }

        private fun ensureSpace(requiredHeight: Float, onNewPage: (() -> Unit)? = null) {
            if (cursorY + requiredHeight > MAX_CONTENT_Y) {
                startNewPage()
                onNewPage?.invoke()
            }
        }

        private fun drawFooter(targetCanvas: Canvas) {
            val lineY = PAGE_HEIGHT - FOOTER_HEIGHT
            strokePaint.color = COLOR_BORDER
            targetCanvas.drawLine(MARGIN_X, lineY, PAGE_WIDTH - MARGIN_X, lineY, strokePaint)

            footerPaint.textAlign = Paint.Align.RIGHT
            targetCanvas.drawText("جیب‌بان — مدیریت مالی شخصی", PAGE_WIDTH - MARGIN_X, lineY + 18f, footerPaint)

            footerPaint.textAlign = Paint.Align.LEFT
            val pageText = "صفحه ${pageNumber.toString().toPersianDigits()}"
            targetCanvas.drawText(pageText, MARGIN_X, lineY + 18f, footerPaint)
        }

        fun drawHeaderBanner(data: PdfReportData) {
            val bannerHeight = 68f
            val rect = RectF(MARGIN_X, cursorY, PAGE_WIDTH - MARGIN_X, cursorY + bannerHeight)
            fillPaint.color = COLOR_PRIMARY
            canvas.drawRoundRect(rect, 12f, 12f, fillPaint)

            canvas.drawText(
                "گزارش مالی جیب‌بان",
                rect.right - 16f,
                rect.top + 28f,
                titlePaint
            )

            val periodText = ellipsize("بازه گزارش: ${data.periodLabel}", subtitlePaint, CONTENT_WIDTH * 0.58f)
            canvas.drawText(
                periodText,
                rect.right - 16f,
                rect.top + 50f,
                subtitlePaint
            )

            val datePaint = TextPaint(subtitlePaint).apply { textAlign = Paint.Align.LEFT }
            val generatedText = "تاریخ تهیه: ${DateFormatter.formatDateTime(data.generatedAt)}"
            canvas.drawText(
                generatedText,
                rect.left + 16f,
                rect.top + 50f,
                datePaint
            )

            cursorY += bannerHeight + 16f
        }

        fun drawSummaryCards(data: PdfReportData) {
            val cardHeight = 62f
            val gap = 10f
            val cardWidth = (CONTENT_WIDTH - gap * 2f) / 3f

            // Right-to-left order: Income (right), Expense (center), Net (left)
            val rightX = PAGE_WIDTH - MARGIN_X
            val incomeRect = RectF(rightX - cardWidth, cursorY, rightX, cursorY + cardHeight)
            val expenseRect = RectF(incomeRect.left - gap - cardWidth, cursorY, incomeRect.left - gap, cursorY + cardHeight)
            val netRect = RectF(MARGIN_X, cursorY, expenseRect.left - gap, cursorY + cardHeight)

            drawMetricCard(
                rect = incomeRect,
                label = "درآمد کل",
                value = AmountFormatter.format(data.totalIncome),
                valueColor = COLOR_INCOME,
                bgColor = COLOR_INCOME_BG
            )
            drawMetricCard(
                rect = expenseRect,
                label = "هزینه کل",
                value = AmountFormatter.format(data.totalExpense),
                valueColor = COLOR_EXPENSE,
                bgColor = COLOR_EXPENSE_BG
            )
            val netValueText = formatNetBalanceForPdf(data.netBalance)
            drawMetricCard(
                rect = netRect,
                label = "تراز دوره",
                value = netValueText,
                valueColor = if (data.netBalance >= 0L) COLOR_PRIMARY else COLOR_EXPENSE,
                bgColor = COLOR_PRIMARY_SOFT
            )

            cursorY += cardHeight + 18f
        }

        private fun drawMetricCard(
            rect: RectF,
            label: String,
            value: String,
            valueColor: Int,
            bgColor: Int
        ) {
            fillPaint.color = bgColor
            canvas.drawRoundRect(rect, 10f, 10f, fillPaint)
            strokePaint.color = COLOR_BORDER
            canvas.drawRoundRect(rect, 10f, 10f, strokePaint)

            canvas.drawText(label, rect.right - 12f, rect.top + 20f, labelPaint)

            val valuePaint = TextPaint(bodyBoldRightPaint).apply {
                color = valueColor
                textSize = 10.5f
            }
            val fittedValue = fitTextSize(value, valuePaint, rect.width() - 24f, minSize = 7.5f)
            canvas.drawText(fittedValue, rect.right - 12f, rect.top + 45f, valuePaint)
        }

        fun drawCategorySection(data: PdfReportData) {
            ensureSpace(56f)
            val heading = if (data.chartIsExpense) {
                "تفکیک هزینه‌ها بر اساس دسته‌بندی"
            } else {
                "تفکیک درآمدها بر اساس دسته‌بندی"
            }
            canvas.drawText(heading, PAGE_WIDTH - MARGIN_X, cursorY + 12f, sectionTitlePaint)
            cursorY += 22f

            val rowHeight = 28f
            val barTrackWidth = 110f

            data.categorySummaries.forEachIndexed { index, summary ->
                ensureSpace(rowHeight + 4f)

                val rowRect = RectF(MARGIN_X, cursorY, PAGE_WIDTH - MARGIN_X, cursorY + rowHeight)
                if (index % 2 == 1) {
                    fillPaint.color = COLOR_ROW_ALT
                    canvas.drawRoundRect(rowRect, 6f, 6f, fillPaint)
                }

                // Category color dot (right side)
                val dotCenterX = rowRect.right - 10f
                val dotCenterY = rowRect.centerY()
                fillPaint.color = summary.category.color
                canvas.drawCircle(dotCenterX, dotCenterY, 4.5f, fillPaint)

                // Category name + count (RTL)
                val nameText = ellipsize(
                    "${summary.category.name} (${summary.transactionCount.toString().toPersianDigits()} تراکنش)",
                    bodyRightPaint,
                    190f
                )
                canvas.drawText(nameText, dotCenterX - 10f, rowRect.centerY() + 3.5f, bodyRightPaint)

                // Progress bar in the middle
                val barRight = rowRect.left + 150f + barTrackWidth
                val barLeft = rowRect.left + 150f
                val barTop = rowRect.centerY() - 3f
                val barBottom = rowRect.centerY() + 3f
                fillPaint.color = COLOR_HEADER_BG
                canvas.drawRoundRect(RectF(barLeft, barTop, barRight, barBottom), 3f, 3f, fillPaint)

                val clampedPct = (summary.percentage / 100f).coerceIn(0f, 1f)
                if (clampedPct > 0f) {
                    fillPaint.color = summary.category.color
                    val fillWidth = (barTrackWidth * clampedPct).coerceAtLeast(4f)
                    canvas.drawRoundRect(
                        RectF(barRight - fillWidth, barTop, barRight, barBottom),
                        3f,
                        3f,
                        fillPaint
                    )
                }

                // Percentage label next to bar
                val pctText = "${String.format(Locale.US, "%.1f", summary.percentage).toPersianDigits()}٪"
                val pctPaint = TextPaint(labelPaint).apply { textAlign = Paint.Align.RIGHT }
                canvas.drawText(pctText, barLeft - 8f, rowRect.centerY() + 3f, pctPaint)

                // Amount on the far left
                val amountPaint = TextPaint(bodyBoldLeftPaint).apply {
                    color = if (data.chartIsExpense) COLOR_EXPENSE else COLOR_INCOME
                    textSize = 8.5f
                }
                val amountText = fitTextSize(AmountFormatter.format(summary.totalAmount), amountPaint, 108f, minSize = 7f)
                canvas.drawText(amountText, rowRect.left + 6f, rowRect.centerY() + 3.5f, amountPaint)

                cursorY += rowHeight + 2f
            }

            cursorY += 14f
        }

        fun drawTransactionsTable(transactions: List<TransactionWithDetails>) {
            ensureSpace(58f)
            val title = "فهرست تراکنش‌ها (${transactions.size.toString().toPersianDigits()} مورد)"
            canvas.drawText(title, PAGE_WIDTH - MARGIN_X, cursorY + 12f, sectionTitlePaint)
            cursorY += 22f

            // RTL Column boundaries (from right edge to left edge)
            // Total width = 531pt
            val colRowNumRight = PAGE_WIDTH - MARGIN_X           // width 28
            val colDateRight = colRowNumRight - 28f              // width 56
            val colTypeRight = colDateRight - 56f                // width 46
            val colCategoryRight = colTypeRight - 46f            // width 96
            val colAccountRight = colCategoryRight - 96f         // width 96
            val colAmountRight = colAccountRight - 96f           // width 102
            val colNoteRight = colAmountRight - 102f             // width 107 (to MARGIN_X)

            val drawTableHeader = {
                val headerHeight = 24f
                val rect = RectF(MARGIN_X, cursorY, PAGE_WIDTH - MARGIN_X, cursorY + headerHeight)
                fillPaint.color = COLOR_HEADER_BG
                canvas.drawRoundRect(rect, 6f, 6f, fillPaint)

                val textY = cursorY + 15.5f
                canvas.drawText("#", colRowNumRight - 6f, textY, tableHeaderPaint)
                canvas.drawText("تاریخ", colDateRight - 4f, textY, tableHeaderPaint)
                canvas.drawText("نوع", colTypeRight - 4f, textY, tableHeaderPaint)
                canvas.drawText("دسته‌بندی", colCategoryRight - 4f, textY, tableHeaderPaint)
                canvas.drawText("حساب", colAccountRight - 4f, textY, tableHeaderPaint)
                canvas.drawText("مبلغ (ریال)", colAmountRight - 4f, textY, tableHeaderPaint)
                canvas.drawText("یادداشت", colNoteRight - 4f, textY, tableHeaderPaint)
                cursorY += headerHeight + 2f
            }

            drawTableHeader()

            val rowHeight = 22f
            transactions.forEachIndexed { index, item ->
                ensureSpace(rowHeight + 2f) {
                    drawTableHeader()
                }

                val tx = item.transaction
                val rowRect = RectF(MARGIN_X, cursorY, PAGE_WIDTH - MARGIN_X, cursorY + rowHeight)
                if (index % 2 == 1) {
                    fillPaint.color = COLOR_ROW_ALT
                    canvas.drawRect(rowRect, fillPaint)
                }

                val textY = cursorY + 14.5f
                canvas.drawText(
                    (index + 1).toString().toPersianDigits(),
                    colRowNumRight - 6f,
                    textY,
                    tableCellRightPaint
                )

                val dateText = DateFormatter.formatShort(tx.date)
                canvas.drawText(dateText, colDateRight - 4f, textY, tableCellRightPaint)

                val (typeText, typeColor) = when (tx.type) {
                    TransactionType.INCOME -> "درآمد" to COLOR_INCOME
                    TransactionType.EXPENSE -> "هزینه" to COLOR_EXPENSE
                    TransactionType.TRANSFER -> "انتقال" to COLOR_TRANSFER
                }
                val typePaint = TextPaint(tableCellRightPaint).apply {
                    typeface = boldTypeface
                    color = typeColor
                }
                canvas.drawText(typeText, colTypeRight - 4f, textY, typePaint)

                val categoryLabel = when (tx.type) {
                    TransactionType.TRANSFER -> "انتقال بین حساب"
                    else -> item.categoryName ?: "سایر"
                }
                canvas.drawText(
                    ellipsize(categoryLabel, tableCellRightPaint, 88f),
                    colCategoryRight - 4f,
                    textY,
                    tableCellRightPaint
                )

                val accountLabel = if (tx.type == TransactionType.TRANSFER && !item.toAccountName.isNullOrBlank()) {
                    "${item.accountName ?: ""} به ${item.toAccountName}"
                } else {
                    item.accountName ?: "—"
                }
                canvas.drawText(
                    ellipsize(accountLabel, tableCellRightPaint, 88f),
                    colAccountRight - 4f,
                    textY,
                    tableCellRightPaint
                )

                val amountPaint = TextPaint(tableCellRightPaint).apply {
                    typeface = boldTypeface
                    color = typeColor
                }
                val formattedAmount = fitTextSize(
                    AmountFormatter.format(tx.amount, includeCurrency = false),
                    amountPaint,
                    94f,
                    minSize = 6.5f
                )
                canvas.drawText(formattedAmount, colAmountRight - 4f, textY, amountPaint)

                val noteText = tx.note?.trim().orEmpty().ifEmpty { "—" }
                canvas.drawText(
                    ellipsize(noteText, tableCellRightPaint, (colNoteRight - MARGIN_X) - 6f),
                    colNoteRight - 4f,
                    textY,
                    tableCellRightPaint
                )

                strokePaint.color = COLOR_HEADER_BG
                canvas.drawLine(MARGIN_X, rowRect.bottom, PAGE_WIDTH - MARGIN_X, rowRect.bottom, strokePaint)

                cursorY += rowHeight
            }
        }

        private fun ellipsize(text: String, paint: TextPaint, maxWidth: Float): String {
            if (text.isEmpty() || paint.measureText(text) <= maxWidth) return text
            val ellipsis = "…"
            val available = (maxWidth - paint.measureText(ellipsis)).coerceAtLeast(8f)
            val count = paint.breakText(text, true, available, null)
            return if (count <= 0) ellipsis else text.substring(0, count).trimEnd() + ellipsis
        }

        private fun fitTextSize(text: String, paint: TextPaint, maxWidth: Float, minSize: Float): String {
            while (paint.textSize > minSize && paint.measureText(text) > maxWidth) {
                paint.textSize -= 0.5f
            }
            return ellipsize(text, paint, maxWidth)
        }
    }
}
