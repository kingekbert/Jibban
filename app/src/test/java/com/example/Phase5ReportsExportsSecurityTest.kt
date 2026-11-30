package com.example

import android.app.Notification
import android.content.Context
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountBalanceSnapshotEntity
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.GetDashboardDataUseCase
import com.example.ui.screens.import_sms.SmsShareActivity
import com.example.ui.screens.reports.CategoryDetailViewModel
import com.example.ui.screens.reports.ReportsViewModel
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.ui.screens.transactions.DateFilterPeriod
import com.example.ui.screens.transactions.TransactionsViewModel
import com.example.util.Constants
import com.example.util.CsvExporter
import com.example.util.JalaliDate
import com.example.util.ParsedSms
import com.example.util.PdfReportData
import com.example.util.PdfReportExporter
import com.example.util.ReminderNotificationHelper
import com.example.util.SafeMath
import com.example.util.SmsScanNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase5ReportsExportsSecurityTest {

    private fun resolveMainSource(relativePath: String): File {
        return listOf(
            File("src/main/java/$relativePath"),
            File("app/src/main/java/$relativePath")
        ).first { it.exists() }
    }

    private fun <T> awaitUiState(
        flow: StateFlow<T>,
        timeoutMs: Long = 10_000L,
        predicate: (T) -> Boolean
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        val subscriber = CoroutineScope(Dispatchers.Default).launch {
            flow.collect { }
        }
        try {
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val current = flow.value
                if (predicate(current)) return current
                Thread.sleep(20)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val finalVal = flow.value
            if (predicate(finalVal)) return finalVal
            throw AssertionError("Timed out waiting for UiState condition; last value = $finalVal")
        } finally {
            subscriber.cancel()
        }
    }

    @Test
    fun `SafeMath prevents Long addition subtraction and Long MIN_VALUE abs overflow`() {
        assertEquals(Long.MAX_VALUE, SafeMath.safeAdd(Long.MAX_VALUE, 1_000L))
        assertEquals(Long.MIN_VALUE, SafeMath.safeAdd(Long.MIN_VALUE, -1_000L))
        assertEquals(Long.MAX_VALUE, SafeMath.safeSubtract(Long.MAX_VALUE, -1L))
        assertEquals(Long.MIN_VALUE, SafeMath.safeSubtract(Long.MIN_VALUE, 1L))
        assertEquals(Long.MAX_VALUE, SafeMath.safeAbs(Long.MIN_VALUE))
        assertEquals(500L, SafeMath.safeAbs(-500L))
    }

    @Test
    fun `ReportsViewModel exposes day-filtered bounds excludes transfers and CategoryDetail resolves uncategorized id 0`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val accRepo = AccountRepository(db.accountDao())
            val catRepo = CategoryRepository(db.categoryDao())
            val txRepo = TransactionRepository(db.transactionDao(), db)

            val acc1 = db.accountDao().insert(AccountEntity(name = "ملت", type = AccountType.BANK, initialBalance = 10_000_000L, color = 1, icon = "bank"))
            val acc2 = db.accountDao().insert(AccountEntity(name = "سامان", type = AccountType.BANK, initialBalance = 5_000_000L, color = 2, icon = "bank"))
            val foodCat = db.categoryDao().insert(CategoryEntity(name = "خوراک", type = CategoryType.EXPENSE, color = 1, icon = "food", monthlyBudget = 2_000_000L))

            val zone = ZoneId.systemDefault()
            val today = JalaliDate.today(zone)
            val todayMid = today.toStartOfDayTimestamp(zone) + 3_600_000L
            val futureTs = today.toLocalDate().plusDays(3).atStartOfDay(zone).toInstant().toEpochMilli() + 3_600_000L

            // Uncategorized expense today + categorized expense today + transfer today + future expense
            db.transactionDao().insert(TransactionEntity(type = TransactionType.EXPENSE, amount = 400_000L, accountId = acc1, categoryId = null, date = todayMid, note = "متفرقه"))
            db.transactionDao().insert(TransactionEntity(type = TransactionType.EXPENSE, amount = 600_000L, accountId = acc1, categoryId = foodCat, date = todayMid, note = "ناهار"))
            db.transactionDao().insert(TransactionEntity(type = TransactionType.TRANSFER, amount = 900_000L, accountId = acc1, toAccountId = acc2, categoryId = null, date = todayMid))
            db.transactionDao().insert(TransactionEntity(type = TransactionType.EXPENSE, amount = 777_000L, accountId = acc1, categoryId = foodCat, date = futureTs, note = "آینده"))

            val reportsVm = ReportsViewModel(txRepo, accRepo, catRepo)
            reportsVm.setDayFilter(todayMid)
            val state = awaitUiState(reportsVm.uiState) {
                !it.isLoading && it.selectedDayTimestamp == todayMid && it.totalExpense == 1_000_000L
            }

            // 1. currentStartTimestamp / currentEndTimestamp must match the selected day, NOT 0..Long.MAX_VALUE
            assertEquals(today.toStartOfDayTimestamp(zone), state.currentStartTimestamp)
            assertEquals(today.toEndOfDayTimestamp(zone), state.currentEndTimestamp)

            // 2. Transfers excluded from totalExpense & totalIncome
            assertEquals(0L, state.totalIncome)
            assertEquals(1_000_000L, state.totalExpense)
            assertEquals(-1_000_000L, state.netBalance)

            // 3. Percentages sum to ~100%
            val pctSum = state.categorySummaries.sumOf { it.percentage.toDouble() }
            assertEquals(100.0, pctSum, 0.1)

            // 4. Uncategorized ("سایر", id=0L) drill-down in CategoryDetailViewModel returns the uncategorized tx!
            val detailVm = CategoryDetailViewModel(
                categoryId = 0L,
                startDate = state.currentStartTimestamp,
                endDate = state.currentEndTimestamp,
                accountId = null,
                reportType = TransactionType.EXPENSE,
                categoryRepository = catRepo,
                transactionRepository = txRepo,
                accountRepository = accRepo
            )
            val detailState = awaitUiState(detailVm.uiState) { !it.isLoading && it.category != null }
            assertEquals("سایر", detailState.category?.name)
            assertEquals(1, detailState.transactionCount)
            assertEquals(400_000L, detailState.totalAmount)

            // 5. TransactionsViewModel WEEK filter excludes future transactions (consistent with ReportsViewModel)
            val txVm = TransactionsViewModel(txRepo, accRepo, catRepo)
            txVm.setPeriod(DateFilterPeriod.WEEK)
            val weekState = awaitUiState(txVm.uiState) {
                !it.isLoading && it.selectedPeriod == DateFilterPeriod.WEEK && it.rawFilteredTransactions.isNotEmpty()
            }
            assertEquals(1_000_000L, weekState.totalExpense)
            assertFalse("Future transaction must be excluded from WEEK filter", weekState.rawFilteredTransactions.any { it.transaction.amount == 777_000L })

            // 6. GetDashboardDataUseCase dynamically responds to current day provider across midnight
            var simulatedToday = today
            val dashboardUseCase = GetDashboardDataUseCase(accRepo, txRepo, todayProvider = { simulatedToday })
            val todaySummary = dashboardUseCase().first()
            assertEquals(1_000_000L, todaySummary.todayExpense)

            simulatedToday = JalaliDate.fromTimestamp(futureTs, zone)
            val futureSummary = dashboardUseCase().first()
            assertEquals(777_000L, futureSummary.todayExpense)
        } finally {
            db.close()
        }
    }

    @Test
    fun `CsvExporter neutralizes all spreadsheet formula injection payloads and preserves filtered rows`() {
        val payloads = listOf(
            "=cmd|' /C calc'!A0",
            "+SUM(A1:A2)",
            "-1+1",
            "@SUM(1+1)",
            "\t=1+1",
            "   =HYPERLINK(\"http://evil.example\")",
            "\r\n=1+1"
        )
        for (payload in payloads) {
            val escaped = CsvExporter.escapeCsv(payload)
            val unquoted = if (escaped.startsWith("\"") && escaped.endsWith("\"")) {
                escaped.substring(1, escaped.length - 1).replace("\"\"", "\"")
            } else escaped
            assertTrue("Payload must be neutralized with leading single quote: $payload -> $escaped", unquoted.startsWith("'"))
        }

        val now = 1_740_000_000_000L
        val tx = TransactionWithDetails(
            transaction = TransactionEntity(
                id = 1L,
                type = TransactionType.EXPENSE,
                amount = 250_000L,
                accountId = 1L,
                categoryId = 1L,
                date = now,
                note = "=HYPERLINK(\"https://evil.test\",\"click\")"
            ),
            accountName = "+BankMellat",
            toAccountName = null,
            categoryName = "@Food,Drinks",
            categoryColor = 0,
            categoryIcon = "food"
        )
        val csv = CsvExporter.generateTransactionsCsv(listOf(tx))
        assertTrue("CSV must start with UTF-8 BOM", csv.startsWith("\uFEFF"))
        val lines = csv.trimEnd('\n').split("\n")
        assertEquals(2, lines.size)
        assertTrue(lines[1].contains(",250000,25000,"))
        assertTrue(lines[1].contains("'+BankMellat"))
        assertTrue(lines[1].contains("\"'@Food,Drinks\""))
        assertTrue(lines[1].contains("\"'=HYPERLINK(\"\"https://evil.test\"\",\"\"click\"\")\""))

        // Snapshot CSV formula neutralization
        val snapCsv = CsvExporter.generateSnapshotsCsv(
            snapshots = listOf(AccountBalanceSnapshotEntity(id = 1L, accountId = 1L, smsDate = now, balance = 1_000_000L, smsHash = "=1+1")),
            accountName = "-MyBank"
        )
        assertTrue(snapCsv.contains("'-MyBank"))
        assertTrue(snapCsv.contains("'=1+1"))
    }

    @Test
    fun `export filename sanitization blocks path traversal and PdfReportExporter handles Long MIN_VALUE`() = runBlocking {
        assertEquals("passwd.csv", CsvExporter.sanitizeExportFileName("../../etc/passwd"))
        assertEquals("report.pdf", CsvExporter.sanitizeExportFileName("..\\..\\report", requiredExtension = ".pdf"))

        val tempDir = Files.createTempDirectory("jeebban_export_cleanup_test").toFile()
        try {
            val stale = File(tempDir, "old.csv").apply {
                writeText("old")
                setLastModified(System.currentTimeMillis() - 48L * 60L * 60L * 1000L)
            }
            val fresh = File(tempDir, "new.csv").apply { writeText("new") }
            CsvExporter.cleanupStaleExports(tempDir)
            assertFalse("Stale export file >24h must be cleaned up", stale.exists())
            assertTrue("Fresh export file must remain", fresh.exists())
        } finally {
            tempDir.deleteRecursively()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val pdfFile = PdfReportExporter.resolveSafeOutputFile(
            context = context,
            fileName = "../../evil_report"
        )
        assertEquals(File(context.cacheDir, "exports").canonicalPath, pdfFile.parentFile?.canonicalPath)
        assertEquals("evil_report.pdf", pdfFile.name)

        // Verify Long.MIN_VALUE net balance formats cleanly without abs(Long.MIN_VALUE) negative overflow
        val formattedMin = PdfReportExporter.formatNetBalanceForPdf(Long.MIN_VALUE)
        assertTrue("Long.MIN_VALUE PDF net balance must start with '- '", formattedMin.startsWith("- "))
        assertFalse("Formatted Long.MIN_VALUE must not contain double negative", formattedMin.contains("--"))
    }

    @Test
    fun `notifications enforce VISIBILITY_PRIVATE redacted publicVersion and privacy-mode redaction`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(Constants.KEY_BIOMETRIC_ENABLED, true)
            .putBoolean(Constants.KEY_BALANCE_HIDDEN, true)
            .commit()

        val cheque = ChequeEntity(
            id = 1L,
            sayadNumber = "1234567890123456",
            type = ChequeType.PAYABLE,
            amount = 98_765_000L,
            dueDate = System.currentTimeMillis() + 86_400_000L,
            partyName = "آقای محرمانه",
            bankName = "بانک ملت",
            status = ChequeStatus.PENDING
        )
        val chequeNotif = ReminderNotificationHelper.buildChequeNotification(context, listOf(cheque))
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, chequeNotif.visibility)
        assertNotNull("Lock-screen publicVersion must be set", chequeNotif.publicVersion)
        val chequeText = chequeNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val publicChequeText = chequeNotif.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertFalse("Redacted cheque notification must not leak party name", chequeText.contains("محرمانه"))
        assertFalse("Redacted cheque notification must not leak amount", chequeText.contains("۹۸"))
        assertFalse("Public lock-screen notification must not leak party name", publicChequeText.contains("محرمانه"))

        val smsItem = ScannedSmsItem(
            id = "1",
            parsedSms = ParsedSms(
                transactionType = TransactionType.EXPENSE,
                amount = 4_500_000L,
                bankName = "بانک ملت",
                accountIdentifier = "1234",
                balance = 9_000_000L,
                rawDescription = "برداشت"
            ),
            rawText = "برداشت 4500000 ریال",
            smsHash = "h1",
            date = System.currentTimeMillis(),
            sender = "BankMellat"
        )
        val smsNotif = SmsScanNotificationHelper.buildNewTransactionsNotification(context, listOf(smsItem))
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, smsNotif.visibility)
        assertNotNull("Lock-screen publicVersion must be set", smsNotif.publicVersion)
        val smsText = smsNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val publicSmsText = smsNotif.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertFalse("Redacted SMS notification must not leak bank name", smsText.contains("ملت"))
        assertFalse("Redacted SMS notification must not leak amount", smsText.contains("۴"))
        assertFalse("Public lock-screen SMS notification must not leak bank name", publicSmsText.contains("ملت"))
    }

    @Test
    fun `external Intent inputs are bounded and stripped of control chars and sensitive PII is scrubbed from Logcat`() {
        val hugeInput = "A".repeat(10_000) + "\u0000\u0007"
        val cleanedSms = SmsShareActivity.cleanSharedSmsText(hugeInput)
        assertEquals(SmsShareActivity.MAX_SHARED_SMS_LENGTH, cleanedSms.length)
        assertFalse(cleanedSms.contains('\u0000'))

        val dirtySender = "BankMellat\r\nInjected" + "X".repeat(200)
        val cleanedSender = SmsShareActivity.sanitizeSender(dirtySender)!!
        assertEquals(SmsShareActivity.MAX_SHARED_SENDER_LENGTH, cleanedSender.length)
        assertFalse(cleanedSender.contains('\r'))
        assertFalse(cleanedSender.contains('\n'))

        val mainCleaned = MainActivity.sanitizeIncomingSharedText("\u0001سلام\n" + "B".repeat(6_000))!!
        assertEquals(SmsShareActivity.MAX_SHARED_SMS_LENGTH - 1, mainCleaned.length)
        assertFalse(mainCleaned.contains('\u0001'))

        // Verify sensitive PII was scrubbed from Logcat & FLAG_SECURE + EXTRA_IS_SENSITIVE are enforced
        val voiceSrc = resolveMainSource("com/example/util/VoiceSpeechManager.kt").readText(Charsets.UTF_8)
        assertFalse("VoiceSpeechManager must not log recognized speech", voiceSrc.contains("top=\${matches"))
        assertFalse("VoiceSpeechManager must not log partial speech", voiceSrc.contains("onPartialResults: \$partial"))

        val recRepoLogLines = resolveMainSource("com/example/data/repository/RecurringRepository.kt")
            .readLines(Charsets.UTF_8)
            .filter { it.contains("Log.") }
        assertTrue("RecurringRepository must not log recurring title", recRepoLogLines.none { it.contains("recurring.title") })

        val recVmLogLines = resolveMainSource("com/example/ui/screens/recurring/RecurringTransactionsViewModel.kt")
            .readLines(Charsets.UTF_8)
            .filter { it.contains("Log.") }
        assertTrue("RecurringTransactionsViewModel must not log recurring title", recVmLogLines.none { it.contains("recurring.title") })

        val pickerSrc = resolveMainSource("com/example/widget/WidgetCategoryPickerActivity.kt").readText(Charsets.UTF_8)
        assertTrue("WidgetCategoryPickerActivity must apply FLAG_SECURE", pickerSrc.contains("FLAG_SECURE"))

        val settingsSrc = resolveMainSource("com/example/ui/screens/settings/SettingsScreen.kt").readText(Charsets.UTF_8)
        assertTrue("SettingsScreen clipboard copy must set EXTRA_IS_SENSITIVE", settingsSrc.contains("EXTRA_IS_SENSITIVE"))
    }
}
