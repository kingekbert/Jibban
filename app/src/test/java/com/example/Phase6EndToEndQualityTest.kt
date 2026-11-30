package com.example

import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.BackupManager
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.AccountSmsSenderRepository
import com.example.data.repository.AppLockRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.ChequeRepository
import com.example.data.repository.DebtRepository
import com.example.data.repository.ReconciliationRepository
import com.example.data.repository.RecurringRepository
import com.example.data.repository.SavingsGoalRepository
import com.example.data.repository.SettingsRepository
import com.example.data.repository.SmsPatternRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.ui.navigation.Screen
import com.example.ui.screens.accounts.AccountDetailViewModel
import com.example.ui.screens.accounts.AddAccountViewModel
import com.example.ui.screens.categories.AddCategoryViewModel
import com.example.ui.screens.cheques.AddChequeViewModel
import com.example.ui.screens.cheques.ChequesViewModel
import com.example.ui.screens.debts.DebtsViewModel
import com.example.ui.screens.import_sms.ImportSmsViewModel
import com.example.ui.screens.import_sms.SharedSmsHolder
import com.example.ui.screens.pattern_learner.SmsPatternLearnerViewModel
import com.example.ui.screens.recurring.AddRecurringTransactionViewModel
import com.example.ui.screens.savings.AddSavingsGoalViewModel
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.ui.screens.settings.SettingsViewModel
import com.example.util.FinancialReminderChecker
import com.example.util.FinancialReminderScheduler
import com.example.util.ParsedSms
import com.example.util.Preferences
import com.example.util.SmsScanNotificationHelper
import com.example.util.SmsScanScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase6EndToEndQualityTest {

    private fun resolveMainSourceDir(): File {
        return listOf(
            File("src/main/java"),
            File("app/src/main/java")
        ).first { it.exists() && it.isDirectory }
    }

    private fun resolveMainSource(relativePath: String): File {
        return File(resolveMainSourceDir(), relativePath)
    }

    private fun createInMemoryDb(context: Context): FinTrackDatabase {
        return Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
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
    fun `Navigation SMS routes preserve spaces plus percent and Persian text losslessly via Uri encode`() {
        val sampleSms = "بانک ملت\nواریز +1,500,000 ریال (سود 100%)\nمانده: 2,500,000"

        val importRoute = Screen.ImportSms.createRoute(sampleSms)
        val parsedImport = Uri.parse("app://host/$importRoute")
        assertEquals(sampleSms, parsedImport.getQueryParameter("initialText"))
        assertEquals("import_sms", Screen.ImportSms.createRoute(null))

        val learnerRoute = Screen.PatternLearner.createRoute(accountId = 7L, initialText = sampleSms, patternId = 3L)
        val parsedLearner = Uri.parse("app://host/$learnerRoute")
        assertEquals("7", parsedLearner.getQueryParameter("accountId"))
        assertEquals("3", parsedLearner.getQueryParameter("patternId"))
        assertEquals(sampleSms, parsedLearner.getQueryParameter("initialText"))
    }

    @Test
    fun `MainActivity parseIncomingIntent validates routes increments eventId and sanitizes shared text`() {
        val validIntent = Intent().apply {
            putExtra("navigate_to", "import_sms")
            putExtra("shared_sms_text", "  واریز\u0000 500,000\nریال  ")
        }
        val cmd1 = MainActivity.parseIncomingIntent(validIntent, 1L)
        val cmd2 = MainActivity.parseIncomingIntent(validIntent, 2L)
        assertNotNull(cmd1)
        assertNotNull(cmd2)
        assertEquals(1L, cmd1!!.eventId)
        assertEquals(2L, cmd2!!.eventId)
        assertEquals("import_sms", cmd1.navigateToRoute)
        assertEquals("واریز 500,000\nریال", cmd1.sharedSmsText)

        val unknownRouteIntent = Intent().apply {
            putExtra("navigate_to", "settings/../../evil")
        }
        assertNull(MainActivity.parseIncomingIntent(unknownRouteIntent, 3L))
    }

    @Test
    fun `AddAccountViewModel and AddCategoryViewModel prevent duplicate rapid saves`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val senderRepo = AccountSmsSenderRepository(db.accountSmsSenderDao())
            val catRepo = CategoryRepository(db.categoryDao())

            val accVm = AddAccountViewModel(null, accRepo, senderRepo)
            accVm.setName("حساب پس‌انداز ملی")
            accVm.setInitialBalance(1_000_000L)
            accVm.saveAccount()
            accVm.saveAccount()
            accVm.saveAccount()
            val accState = awaitUiState(accVm.uiState) { it.isSuccess }
            assertTrue(accState.isSuccess)
            // Post-save repeat call must also be ignored
            accVm.saveAccount()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val savedAccounts = runBlocking { accRepo.getAll().first() }
            assertEquals(1, savedAccounts.size)

            val catVm = AddCategoryViewModel(null, "EXPENSE", catRepo)
            catVm.setName("کتاب و آموزش")
            catVm.saveCategory()
            catVm.saveCategory()
            val catState = awaitUiState(catVm.uiState) { it.isSuccess }
            assertTrue(catState.isSuccess)
            catVm.saveCategory()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val savedCategories = runBlocking { catRepo.getAll().first() }
            assertEquals(1, savedCategories.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `AddRecurringTransactionViewModel accepts Persian installment digits and blocks duplicate saves`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val catRepo = CategoryRepository(db.categoryDao())
            val recRepo = RecurringRepository(db.recurringDao(), db)

            runBlocking {
                accRepo.insertAccount(AccountEntity(name = "بانک ملت", type = AccountType.BANK, initialBalance = 5_000_000L, color = 0xFF1E88E5.toInt(), icon = "account_balance"))
                catRepo.insertCategory(CategoryEntity(name = "اقساط", type = CategoryType.EXPENSE, color = 0xFFE53935.toInt(), icon = "payments"))
            }

            val vm = AddRecurringTransactionViewModel(recRepo, accRepo, catRepo, null)
            awaitUiState(vm.uiState) { it.accounts.isNotEmpty() && it.selectedAccountId != null }

            vm.setTitle("قسط وام مسکن")
            vm.setAmount(2_500_000L)
            vm.setIsInstallment(true)
            vm.setTotalInstallments("۱۲")
            vm.save()
            vm.save()

            val savedState = awaitUiState(vm.uiState) { it.isSaved }
            assertTrue(savedState.isSaved)
            assertFalse(savedState.isSaving)

            val allRecurring = runBlocking { recRepo.getAll().first() }
            assertEquals(1, allRecurring.size)
            assertEquals(12, allRecurring.first().recurring.totalInstallments)
        } finally {
            db.close()
        }
    }

    @Test
    fun `AddChequeViewModel and AddSavingsGoalViewModel block duplicate saves`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val chequeRepo = ChequeRepository(db.chequeDao(), db)
            val savingsRepo = SavingsGoalRepository(db.savingsGoalDao(), db)

            runBlocking {
                accRepo.insertAccount(AccountEntity(name = "حساب جاری", type = AccountType.BANK, initialBalance = 10_000_000L, color = 0xFF1E88E5.toInt(), icon = "account_balance"))
            }

            val chequeVm = AddChequeViewModel(chequeRepo, accRepo, null)
            awaitUiState(chequeVm.uiState) { it.accounts.isNotEmpty() }
            chequeVm.setSayadNumber("1234567890123456")
            chequeVm.setAmount(3_000_000L)
            chequeVm.setPartyName("شرکت نمونه")
            chequeVm.save()
            chequeVm.save()
            val cState = awaitUiState(chequeVm.uiState) { it.isSaved }
            assertTrue(cState.isSaved)
            assertEquals(1, runBlocking { chequeRepo.getAll().first().size })

            val goalVm = AddSavingsGoalViewModel(savingsRepo, null)
            goalVm.setTitle("صندوق اضطراری")
            goalVm.setTargetAmount(50_000_000L)
            goalVm.save()
            goalVm.save()
            val gState = awaitUiState(goalVm.uiState) { it.isSaved }
            assertTrue(gState.isSaved)
            assertEquals(1, runBlocking { savingsRepo.getAll().first().size })
        } finally {
            db.close()
        }
    }

    @Test
    fun `DebtsViewModel emits Persian validation errors instead of silent no-op`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val txRepo = TransactionRepository(db.transactionDao(), db)
            val debtRepo = DebtRepository(db.debtDao(), db)
            val vm = DebtsViewModel(debtRepo, accRepo, txRepo)

            vm.openAddDialog()
            vm.setPersonName("   ")
            vm.setAmount(100_000L)
            vm.saveDebt()
            val blankNameState = awaitUiState(vm.uiState) { it.userMessage != null }
            assertTrue(blankNameState.userMessage!!.contains("نام شخص"))

            vm.clearUserMessage()
            vm.setPersonName("رضا")
            vm.setAmount(0L)
            vm.saveDebt()
            val zeroAmtState = awaitUiState(vm.uiState) { it.userMessage != null }
            assertTrue(zeroAmtState.userMessage!!.contains("بیشتر از صفر"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `SmsPatternLearnerViewModel and ImportSmsViewModel enforce save guards and cleanup`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val catRepo = CategoryRepository(db.categoryDao())
            val patRepo = SmsPatternRepository(db.smsPatternDao())
            val senderRepo = AccountSmsSenderRepository(db.accountSmsSenderDao())
            val txRepo = TransactionRepository(db.transactionDao(), db)
            val addTxUseCase = AddTransactionUseCase(txRepo)

            val accId = runBlocking {
                accRepo.insertAccount(AccountEntity(name = "بانک سامان", type = AccountType.BANK, initialBalance = 1_000_000L, color = 0xFF1E88E5.toInt(), icon = "account_balance"))
            }
            val catId = runBlocking {
                catRepo.insertCategory(CategoryEntity(name = "خرید", type = CategoryType.EXPENSE, color = 0xFF43A047.toInt(), icon = "shopping_bag"))
            }

            val learnerVm = SmsPatternLearnerViewModel(patRepo, accRepo, accId, "برداشت 250,000 ریال بانک سامان", null)
            awaitUiState(learnerVm.uiState) { it.extractedFields.isNotEmpty() }
            learnerVm.savePattern()
            learnerVm.savePattern()
            val patState = awaitUiState(learnerVm.uiState) { it.isSuccess }
            assertTrue(patState.isSuccess)
            assertEquals(1, runBlocking { patRepo.allPatterns.first().size })

            SharedSmsHolder.sharedSender = "+9820001234"
            val importVm = ImportSmsViewModel(accRepo, catRepo, patRepo, addTxUseCase, senderRepo)
            awaitUiState(importVm.uiState) { it.accounts.isNotEmpty() && it.categories.isNotEmpty() }
            importVm.setSelectedAccount(accId)
            importVm.setSelectedCategory(catId)
            importVm.setAmount(120_000L)
            importVm.setNote("خرید آزمایشی")
            importVm.saveTransaction()
            importVm.saveTransaction()
            val impState = awaitUiState(importVm.uiState) { it.isSavedSuccess }
            assertTrue(impState.isSavedSuccess)
            assertNull(SharedSmsHolder.sharedSender)
            // Post-save tap must not insert a duplicate
            importVm.saveTransaction()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, runBlocking { txRepo.allTransactions.first().size })
        } finally {
            SharedSmsHolder.sharedText = null
            SharedSmsHolder.sharedSender = null
            db.close()
        }
    }

    @Test
    fun `AccountDetailViewModel starts in loading state and sums safely without Long overflow`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val txRepo = TransactionRepository(db.transactionDao(), db)
            val patRepo = SmsPatternRepository(db.smsPatternDao())
            val recRepo = ReconciliationRepository(db)

            val accId = runBlocking {
                val id = accRepo.insertAccount(AccountEntity(name = "حساب اصلی", type = AccountType.BANK, initialBalance = 0L, color = 0xFF1E88E5.toInt(), icon = "account_balance"))
                val otherAccId = accRepo.insertAccount(AccountEntity(name = "حساب دوم", type = AccountType.BANK, initialBalance = 1_000_000L, color = 0xFF43A047.toInt(), icon = "account_balance"))
                val incomeCatId = db.categoryDao().insert(CategoryEntity(name = "درآمد", type = CategoryType.INCOME, color = 0xFF43A047.toInt(), icon = "attach_money"))
                val expenseCatId = db.categoryDao().insert(CategoryEntity(name = "هزینه", type = CategoryType.EXPENSE, color = 0xFFE53935.toInt(), icon = "shopping_bag"))
                val now = System.currentTimeMillis()
                db.transactionDao().insert(
                    TransactionEntity(type = TransactionType.INCOME, amount = Long.MAX_VALUE - 500L, accountId = id, categoryId = incomeCatId, date = now)
                )
                db.transactionDao().insert(
                    TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000_000L, accountId = id, categoryId = expenseCatId, date = now + 500L)
                )
                db.transactionDao().insert(
                    TransactionEntity(type = TransactionType.TRANSFER, amount = 10_000L, accountId = otherAccId, toAccountId = id, categoryId = null, date = now + 1000L)
                )
                id
            }

            val vm = AccountDetailViewModel(accId, accRepo, txRepo, patRepo, recRepo)
            assertTrue("Initial AccountDetailUiState must be loading to prevent false not-found flash", vm.uiState.value.isLoading)

            val loaded = awaitUiState(vm.uiState) { !it.isLoading }
            assertNotNull(loaded.accountWithBalance)
            assertEquals(Long.MAX_VALUE, loaded.totalIncome)
            assertEquals(1_000_000L, loaded.totalExpense)
        } finally {
            db.close()
        }
    }

    @Test
    fun `ChequesViewModel sums huge pending cheques without Long overflow`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        try {
            val accRepo = AccountRepository(db.accountDao())
            val txRepo = TransactionRepository(db.transactionDao(), db)
            val chequeRepo = ChequeRepository(db.chequeDao(), db)

            runBlocking {
                val due = System.currentTimeMillis() + 86_400_000L
                chequeRepo.insert(
                    ChequeEntity(
                        sayadNumber = "1111111111111111",
                        type = ChequeType.PAYABLE,
                        amount = Long.MAX_VALUE - 100L,
                        dueDate = due,
                        partyName = "الف",
                        bankName = "ملی",
                        status = ChequeStatus.PENDING
                    )
                )
                chequeRepo.insert(
                    ChequeEntity(
                        sayadNumber = "2222222222222222",
                        type = ChequeType.PAYABLE,
                        amount = 50_000L,
                        dueDate = due,
                        partyName = "ب",
                        bankName = "ملت",
                        status = ChequeStatus.PENDING
                    )
                )
            }

            val vm = ChequesViewModel(chequeRepo, accRepo, txRepo)
            val loaded = awaitUiState(vm.uiState) { !it.isLoading && it.cheques.size == 2 }
            assertEquals(Long.MAX_VALUE, loaded.pendingPayableTotal)
        } finally {
            db.close()
        }
    }

    @Test
    fun `SettingsViewModel does not record backup completion before file write succeeds`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        val prefs = Preferences(context)
        prefs.lastBackupTime = 0L
        try {
            val settingsRepo = SettingsRepository(prefs)
            val appLockRepo = AppLockRepository(prefs)
            val accRepo = AccountRepository(db.accountDao())
            val backupManager = BackupManager(db)
            val vm = SettingsViewModel(settingsRepo, appLockRepo, backupManager, accRepo)

            val rawJson = runBlocking { vm.createPlainBackupJsonRaw() }
            assertTrue(rawJson.isNotBlank())
            assertEquals(0L, vm.uiState.value.lastBackupTime)
            assertNull(vm.uiState.value.userMessage)

            // Even if encrypted backup generation fails (e.g. AndroidKeyStore unavailable in Robolectric),
            // lastBackupTime and userMessage must remain untouched until recordBackupCompleted() is called.
            runCatching { runBlocking { vm.createEncryptedBackupBytes() } }
            assertEquals(0L, vm.uiState.value.lastBackupTime)
            assertNull(vm.uiState.value.userMessage)

            vm.recordBackupCompleted("ذخیره شد")
            assertTrue(vm.uiState.value.lastBackupTime > 0L)
            assertEquals("ذخیره شد", vm.uiState.value.userMessage)
        } finally {
            db.close()
        }
    }

    @Test
    fun `JobSchedulers preserve pending job on cold start sync and reschedule on interval change`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Preferences(context)
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        scheduler.cancelAll()

        prefs.isPeriodicSmsScanEnabled = true
        prefs.periodicSmsScanIntervalHours = 4
        SmsScanScheduler.syncSchedule(context)
        val firstJob = scheduler.getPendingJob(SmsScanScheduler.JOB_ID)
        assertNotNull(firstJob)
        assertEquals(4L * 3_600_000L, firstJob!!.intervalMillis)

        // Calling syncSchedule again without changes must keep the same pending job
        SmsScanScheduler.syncSchedule(context)
        val secondJob = scheduler.getPendingJob(SmsScanScheduler.JOB_ID)
        assertNotNull(secondJob)
        assertEquals(firstJob.intervalMillis, secondJob!!.intervalMillis)

        // Changing interval updates the job
        prefs.periodicSmsScanIntervalHours = 6
        SmsScanScheduler.syncSchedule(context, forceReschedule = true)
        val updatedJob = scheduler.getPendingJob(SmsScanScheduler.JOB_ID)
        assertNotNull(updatedJob)
        assertEquals(6L * 3_600_000L, updatedJob!!.intervalMillis)

        // Financial reminder scheduler
        prefs.isFinancialRemindersEnabled = true
        FinancialReminderScheduler.syncSchedule(context)
        assertNotNull(scheduler.getPendingJob(FinancialReminderScheduler.JOB_ID))
        prefs.isFinancialRemindersEnabled = false
        FinancialReminderScheduler.syncSchedule(context)
        assertNull(scheduler.getPendingJob(FinancialReminderScheduler.JOB_ID))
    }

    @Test
    fun `Notification helpers return false when blocked and cancel stale reminders when no due items exist`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = createInMemoryDb(context)
        val prefs = Preferences(context)
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val shadowNm = Shadows.shadowOf(nm)

            // Empty list must return false
            assertFalse(SmsScanNotificationHelper.showNewTransactionsNotification(context, emptyList()))

            // Disabled system notifications must return false
            shadowNm.setNotificationsEnabled(false)
            val dummyItem = ScannedSmsItem(
                id = "sms_1",
                sender = "Bank",
                rawText = "برداشت 50,000 ریال",
                date = System.currentTimeMillis(),
                parsedSms = ParsedSms(amount = 50_000L, transactionType = TransactionType.EXPENSE, bankName = "ملت"),
                smsHash = "hash_1"
            )
            assertFalse(SmsScanNotificationHelper.showNewTransactionsNotification(context, listOf(dummyItem)))

            // Post a stale cheque notification manually, then run FinancialReminderChecker with empty DB -> must cancel
            shadowNm.setNotificationsEnabled(true)
            val staleNotif = NotificationCompat.Builder(context, "jeebban_reminders_channel")
                .setSmallIcon(R.drawable.ic_notification_wallet)
                .setContentTitle("stale")
                .build()
            nm.notify(4201, staleNotif)
            assertNotNull(shadowNm.getNotification(4201))

            prefs.isFinancialRemindersEnabled = true
            runBlocking {
                FinancialReminderChecker.checkAndNotify(context, databaseOverride = db)
            }
            assertNull("Stale cheque reminder notification should be cancelled when no due cheques exist", shadowNm.getNotification(4201))
        } finally {
            db.close()
        }
    }

    @Test
    fun `Code hygiene checks verify zero printStackTrace sensitive clipboard and safe navigation routes`() {
        val mainDir = resolveMainSourceDir()
        val offenders = mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains(".printStackTrace(") }
            .map { it.name }
            .toList()
        assertEquals("No main source file should call printStackTrace()", emptyList<String>(), offenders)

        val accountDetailSrc = resolveMainSource("com/example/ui/screens/accounts/AccountDetailScreen.kt").readText()
        assertTrue(accountDetailSrc.contains("ClipDescription.EXTRA_IS_SENSITIVE"))

        val preConfirmSrc = resolveMainSource("com/example/ui/screens/scan_sms/PreConfirmScreen.kt").readText()
        assertTrue(preConfirmSrc.contains("ScanSmsDataHolder.clear()"))
        assertTrue(preConfirmSrc.contains("transfer.withdrawalItem.smsHash"))
        assertTrue(preConfirmSrc.contains("transfer.depositItem.smsHash"))

        val coreNavSrc = resolveMainSource("com/example/ui/navigation/CoreNavRoutes.kt").readText()
        assertFalse(
            "CoreNavRoutes must navigate with Screen.ImportSms.createRoute() instead of raw template route",
            coreNavSrc.contains("navigate(Screen.ImportSms.route)") ||
                coreNavSrc.contains("navigateSingleTop(Screen.ImportSms.route)")
        )
    }
}
