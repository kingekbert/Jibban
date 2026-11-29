package com.example.data

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.SavingsGoalEntryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.ChequeRepository
import com.example.data.repository.RecurringRepository
import com.example.data.repository.SavingsGoalRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.validation.FinancialValidationException
import com.example.ui.screens.recurring.AddRecurringTransactionViewModel
import com.example.util.FinancialReminderChecker
import com.example.util.JalaliDate
import com.example.util.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * Phase 3 Comprehensive Financial Integrity Regression Suite backed by a real in-memory Room
 * [FinTrackDatabase] (real SQLite foreign keys, cascades, unique indices, and transactions):
 * - Section A: Savings goals validation, over-withdrawal protection, invalid accounts, atomic rollback,
 *   unclamped balance calculation, completion/reopening lifecycle, linked tx edit/delete protection.
 * - Section B: Recurring transactions & installments validation, missing/deleted accounts (never
 *   falling back to first account), inactive plan rejection, concurrent & DB duplicate prevention,
 *   installment completion/reactivation rules, Jalali month-end & leap-year & DST calendar arithmetic,
 *   sequential overdue catch-up, and transaction preservation on plan deletion.
 * - Section C: Cheque validation, single consistent accounting policy, clearing, duplicate clearing
 *   & cancelled clearing rejection, status reversal without double-counting, clearing tx edit/delete
 *   + Undo restoration, and reminder deduplication hardening.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3FinancialIntegrityTest {

    private lateinit var context: Context
    private lateinit var database: FinTrackDatabase
    private lateinit var transactionRepository: TransactionRepository
    private lateinit var accountRepository: AccountRepository
    private lateinit var categoryRepository: CategoryRepository
    private lateinit var savingsGoalRepository: SavingsGoalRepository
    private lateinit var recurringRepository: RecurringRepository
    private lateinit var chequeRepository: ChequeRepository

    private var accMellatId: Long = 0L
    private var accSamanId: Long = 0L
    private var catBillId: Long = 0L
    private var catSalaryId: Long = 0L

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        transactionRepository = TransactionRepository(database.transactionDao(), database)
        accountRepository = AccountRepository(database.accountDao())
        categoryRepository = CategoryRepository(database.categoryDao())
        savingsGoalRepository = SavingsGoalRepository(database.savingsGoalDao(), database)
        recurringRepository = RecurringRepository(database.recurringDao(), database)
        chequeRepository = ChequeRepository(database.chequeDao(), database)

        accMellatId = database.accountDao().insert(
            AccountEntity(
                name = "بانک ملت",
                type = AccountType.BANK,
                initialBalance = 10_000_000L,
                color = 1,
                icon = "bank"
            )
        )
        accSamanId = database.accountDao().insert(
            AccountEntity(
                name = "بانک سامان",
                type = AccountType.BANK,
                initialBalance = 5_000_000L,
                color = 2,
                icon = "bank"
            )
        )
        catBillId = database.categoryDao().insert(
            CategoryEntity(name = "قبوض", type = CategoryType.EXPENSE, color = 1, icon = "bill")
        )
        catSalaryId = database.categoryDao().insert(
            CategoryEntity(name = "حقوق", type = CategoryType.INCOME, color = 2, icon = "salary")
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    private suspend fun balanceOf(accountId: Long): Long {
        return database.accountDao().getAllWithBalance().first()
            .first { it.account.id == accountId }.currentBalance
    }

    private suspend inline fun assertValidationFails(block: () -> Unit) {
        try {
            block()
            fail("Expected FinancialValidationException")
        } catch (_: FinancialValidationException) {
            // Expected
        }
    }

    // =========================================================================
    // SECTION A: SAVINGS GOALS
    // =========================================================================

    @Test
    fun `1 - savings goals reject invalid goal fields and zero or negative deposit and withdrawal amounts`() = runTest {
        assertValidationFails {
            savingsGoalRepository.insertGoal(
                SavingsGoalEntity(title = "   ", targetAmount = 1_000_000L, color = 1, icon = "star")
            )
        }
        assertValidationFails {
            savingsGoalRepository.insertGoal(
                SavingsGoalEntity(title = "سفر", targetAmount = 0L, color = 1, icon = "star")
            )
        }
        assertValidationFails {
            savingsGoalRepository.insertGoal(
                SavingsGoalEntity(title = "سفر", targetAmount = -500L, color = 1, icon = "star")
            )
        }
        assertValidationFails {
            savingsGoalRepository.insertGoal(
                SavingsGoalEntity(title = "سفر", targetAmount = 1_000_000L, color = 1, icon = "star"),
                initialAmount = -100L
            )
        }

        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "خرید گوشی", targetAmount = 5_000_000L, color = 1, icon = "phone")
        )

        assertValidationFails {
            savingsGoalRepository.deposit(goalId, 0L, accMellatId, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.deposit(goalId, -100_000L, accMellatId, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.withdraw(goalId, 0L, accMellatId, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.withdraw(goalId, -50_000L, accMellatId, transactionRepository)
        }

        assertEquals(0, database.transactionDao().getAll().first().size)
        assertEquals(0, database.savingsGoalDao().getEntriesForGoalSync(goalId).size)
    }

    @Test
    fun `2 - savings goals reject over-withdrawal from zero and positive balances without creating orphan records`() = runTest {
        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "صندوق اضطراری", targetAmount = 2_000_000L, color = 1, icon = "shield")
        )

        // Over-withdrawal from 0 balance must fail
        assertValidationFails {
            savingsGoalRepository.withdraw(goalId, 100_000L, accMellatId, transactionRepository)
        }
        assertEquals(0, database.transactionDao().getAll().first().size)
        assertEquals(10_000_000L, balanceOf(accMellatId))

        // Deposit 500,000 then attempt to withdraw 500,001
        savingsGoalRepository.deposit(goalId, 500_000L, accMellatId, transactionRepository)
        assertEquals(9_500_000L, balanceOf(accMellatId))
        assertEquals(500_000L, database.savingsGoalDao().getById(goalId).first()!!.currentAmount)

        assertValidationFails {
            savingsGoalRepository.withdraw(goalId, 500_001L, accMellatId, transactionRepository)
        }

        // Balance and counts must remain untouched
        assertEquals(9_500_000L, balanceOf(accMellatId))
        assertEquals(1, database.transactionDao().getAll().first().size)
        assertEquals(1, database.savingsGoalDao().getEntriesForGoalSync(goalId).size)

        // Exact full withdrawal succeeds and returns goal balance to 0
        savingsGoalRepository.withdraw(goalId, 500_000L, accMellatId, transactionRepository)
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(0L, database.savingsGoalDao().getById(goalId).first()!!.currentAmount)

        // Verify SavingsGoalWithDetails does NOT silently clamp raw negative entries to 0
        database.savingsGoalDao().insertEntry(
            SavingsGoalEntryEntity(
                goalId = goalId,
                transactionId = null,
                amount = 100_000L,
                type = SavingsEntryType.WITHDRAW
            )
        )
        assertEquals(-100_000L, database.savingsGoalDao().getById(goalId).first()!!.currentAmount)
    }

    @Test
    fun `3 - savings goals reject non-existent or invalid accounts and maintain atomicity on failure`() = runTest {
        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "مسافرت", targetAmount = 3_000_000L, color = 1, icon = "flight"),
            initialAmount = 1_000_000L
        )

        assertValidationFails {
            savingsGoalRepository.deposit(goalId, 500_000L, 999_999L, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.deposit(goalId, 500_000L, 0L, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.withdraw(goalId, 500_000L, 999_999L, transactionRepository)
        }
        assertValidationFails {
            savingsGoalRepository.deposit(999_999L, 500_000L, accMellatId, transactionRepository)
        }

        // Zero financial transactions created and only the initial entry exists
        assertEquals(0, database.transactionDao().getAll().first().size)
        assertEquals(1, database.savingsGoalDao().getEntriesForGoalSync(goalId).size)
        assertEquals(1_000_000L, database.savingsGoalDao().getNetAmountForGoal(goalId))
    }

    @Test
    fun `4 - savings goal completion reopening target edits linked tx guards and restore work consistently`() = runTest {
        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "لپ‌تاپ", targetAmount = 1_000_000L, color = 1, icon = "laptop")
        )
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Deposit 1,000,000 -> auto-completes
        savingsGoalRepository.deposit(goalId, 1_000_000L, accMellatId, transactionRepository)
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Withdraw 400,000 -> reopens (balance = 600,000 < 1,000,000)
        savingsGoalRepository.withdraw(goalId, 400_000L, accMellatId, transactionRepository)
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Lower targetAmount to 600,000 -> auto-completes on update
        val currentGoal = database.savingsGoalDao().getGoalByIdSync(goalId)!!
        savingsGoalRepository.update(currentGoal.copy(targetAmount = 600_000L))
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Raise targetAmount to 1,200,000 -> reopens on update
        savingsGoalRepository.update(currentGoal.copy(targetAmount = 1_200_000L))
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Attempt to delete the deposit tx (1,000,000) while a 400,000 withdrawal exists -> MUST be rejected
        // because deleting the deposit would leave net balance = -400,000!
        val entries = database.savingsGoalDao().getEntriesForGoalSync(goalId)
        val depositTxId = entries.first { it.type == SavingsEntryType.DEPOSIT }.transactionId!!
        val depositTx = database.transactionDao().getByIdSync(depositTxId)!!
        assertValidationFails {
            transactionRepository.deleteTransaction(depositTx)
        }
        assertNotNull("Blocked deposit transaction must remain intact", database.transactionDao().getByIdSync(depositTxId))

        // Reducing deposit tx amount below 400,000 (e.g., to 300,000) -> MUST also be rejected
        assertValidationFails {
            transactionRepository.updateTransaction(depositTx.copy(amount = 300_000L))
        }

        // Raising deposit tx amount to 1,600,000 (net = 1,200,000 == target) -> succeeds & completes goal!
        transactionRepository.updateTransaction(depositTx.copy(amount = 1_600_000L))
        assertEquals(1_200_000L, database.savingsGoalDao().getNetAmountForGoal(goalId))
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Delete & restore goal with its entries -> recomputes completion accurately
        val goalBeforeDelete = database.savingsGoalDao().getGoalByIdSync(goalId)!!
        val entriesBeforeDelete = database.savingsGoalDao().getEntriesForGoalSync(goalId)
        savingsGoalRepository.delete(goalBeforeDelete)
        assertNull(database.savingsGoalDao().getGoalByIdSync(goalId))

        savingsGoalRepository.restoreGoalWithEntries(goalBeforeDelete.copy(isCompleted = false), entriesBeforeDelete)
        val restored = database.savingsGoalDao().getGoalByIdSync(goalId)!!
        assertTrue(restored.isCompleted)
        assertEquals(1_200_000L, database.savingsGoalDao().getNetAmountForGoal(goalId))
    }

    // =========================================================================
    // SECTION B: RECURRING TRANSACTIONS & INSTALLMENTS
    // =========================================================================

    @Test
    fun `5 - recurring rejects missing accounts deleted transfer destination invalid configs and never falls back to first account`() = runTest {
        val now = 1_735_000_000_000L

        // Missing source account
        assertValidationFails {
            recurringRepository.insert(
                RecurringTransactionEntity(
                    title = "قبض برق",
                    type = TransactionType.EXPENSE,
                    amount = 200_000L,
                    accountId = 999_999L,
                    categoryId = catBillId,
                    period = RecurrencePeriod.MONTHLY,
                    startDate = now,
                    nextDueDate = now
                )
            )
        }

        // Same source & destination on transfer
        assertValidationFails {
            recurringRepository.insert(
                RecurringTransactionEntity(
                    title = "انتقال اشتباه",
                    type = TransactionType.TRANSFER,
                    amount = 500_000L,
                    accountId = accMellatId,
                    toAccountId = accMellatId,
                    period = RecurrencePeriod.MONTHLY,
                    startDate = now,
                    nextDueDate = now
                )
            )
        }

        // Transfer with category attached
        assertValidationFails {
            recurringRepository.insert(
                RecurringTransactionEntity(
                    title = "انتقال با دسته",
                    type = TransactionType.TRANSFER,
                    amount = 500_000L,
                    accountId = accMellatId,
                    toAccountId = accSamanId,
                    categoryId = catBillId,
                    period = RecurrencePeriod.MONTHLY,
                    startDate = now,
                    nextDueDate = now
                )
            )
        }

        // Incompatible category (INCOME category on EXPENSE recurring)
        assertValidationFails {
            recurringRepository.insert(
                RecurringTransactionEntity(
                    title = "ناسازگار",
                    type = TransactionType.EXPENSE,
                    amount = 300_000L,
                    accountId = accMellatId,
                    categoryId = catSalaryId,
                    period = RecurrencePeriod.MONTHLY,
                    startDate = now,
                    nextDueDate = now
                )
            )
        }

        // Create valid recurring transfer Mellat -> Saman, then delete Saman
        val transferPlanId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "انتقال پس‌انداز",
                type = TransactionType.TRANSFER,
                amount = 1_000_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = now
            )
        )

        // Add a third account so there IS another account available in DB (must NOT be used as silent fallback!)
        database.accountDao().insert(
            AccountEntity(name = "حساب سوم", type = AccountType.CASH, initialBalance = 1_000_000L, color = 3, icon = "cash")
        )
        database.accountDao().delete(database.accountDao().getAccountById(accSamanId)!!)

        val afterDestDelete = database.recurringDao().getByIdSync(transferPlanId)!!
        assertNull("ON DELETE SET NULL must clear deleted destination account", afterDestDelete.toAccountId)

        // Executing must fail cleanly — NEVER silently transfer to account #3
        assertValidationFails {
            recurringRepository.executeRecurring(afterDestDelete, transactionRepository)
        }
        assertEquals(0, database.transactionDao().getAll().first().size)

        // ViewModel editing this recurring transfer must NOT silently pick another destination account
        val vm = AddRecurringTransactionViewModel(
            recurringRepository = recurringRepository,
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            editRecurringId = transferPlanId
        )
        assertNull(vm.uiState.value.selectedToAccountId)
        vm.save()
        assertFalse(vm.uiState.value.isSaved)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `6 - inactive normal recurring and inactive installment plans are strictly rejected on execution`() = runTest {
        val now = 1_735_000_000_000L

        val inactiveNormalId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "اشتراک متوقف‌شده",
                type = TransactionType.EXPENSE,
                amount = 250_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = now,
                isActive = false
            )
        )
        val inactiveInstallmentId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "قسط متوقف‌شده",
                type = TransactionType.EXPENSE,
                amount = 1_000_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = now,
                isInstallment = true,
                totalInstallments = 6,
                paidInstallments = 1,
                isActive = false
            )
        )

        val normal = database.recurringDao().getByIdSync(inactiveNormalId)!!
        val installment = database.recurringDao().getByIdSync(inactiveInstallmentId)!!

        assertValidationFails { recurringRepository.executeRecurring(normal, transactionRepository) }
        assertValidationFails { recurringRepository.executeRecurring(installment, transactionRepository) }
        assertEquals(0, database.transactionDao().getAll().first().size)
    }

    @Test
    fun `7 - duplicate recurring execution is prevented across stale snapshots concurrency and SQLite unique index`() = runTest {
        val now = 1_735_000_000_000L
        val planId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "اجاره ماهانه",
                type = TransactionType.EXPENSE,
                amount = 2_000_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = now
            )
        )
        val snapshot = database.recurringDao().getByIdSync(planId)!!

        // Fire 5 concurrent executions with the exact same snapshot
        val results = (1..5).map {
            async(Dispatchers.IO) {
                recurringRepository.executeRecurring(snapshot, transactionRepository)
            }
        }.awaitAll()

        val createdIds = results.filter { it > 0L }
        val skippedResults = results.filter { it == -1L }
        assertEquals("Exactly 1 transaction must be created across concurrent calls", 1, createdIds.size)
        assertEquals("All 4 concurrent duplicates must be cleanly skipped (-1L)", 4, skippedResults.size)
        assertEquals(1, database.transactionDao().getAll().first().size)
        assertEquals(8_000_000L, balanceOf(accMellatId))

        // Retrying with the same stale snapshot again returns -1L
        assertEquals(-1L, recurringRepository.executeRecurring(snapshot, transactionRepository))

        // Direct DB insert violating UNIQUE(recurringId, executedForDate) must throw SQLiteConstraintException
        try {
            database.transactionDao().insert(
                TransactionEntity(
                    type = TransactionType.EXPENSE,
                    amount = 2_000_000L,
                    accountId = accMellatId,
                    categoryId = catBillId,
                    date = now,
                    recurringId = planId,
                    executedForDate = now
                )
            )
            fail("Expected SQLiteConstraintException on duplicate (recurringId, executedForDate)")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }
    }

    @Test
    fun `8 - installment completion deactivates plan blocks extra payment and reactivation and preserves txs on delete`() = runTest {
        val now = JalaliDate(1404, 1, 15).toStartOfDayTimestamp()
        val planId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "وام مسکن",
                type = TransactionType.EXPENSE,
                amount = 1_000_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = now,
                isInstallment = true,
                totalInstallments = 3,
                paidInstallments = 0
            )
        )

        // Execute 3 installments sequentially
        repeat(3) { step ->
            val current = database.recurringDao().getByIdSync(planId)!!
            val txId = recurringRepository.executeRecurring(current, transactionRepository)
            assertTrue(txId > 0L)
            val updated = database.recurringDao().getByIdSync(planId)!!
            assertEquals(step + 1, updated.paidInstallments)
            if (step < 2) {
                assertTrue(updated.isActive)
            } else {
                assertFalse("Installment plan must auto-deactivate upon reaching totalInstallments", updated.isActive)
            }
        }

        // 4th execution rejected
        val completedPlan = database.recurringDao().getByIdSync(planId)!!
        assertValidationFails { recurringRepository.executeRecurring(completedPlan, transactionRepository) }

        // Reactivating without raising totalInstallments rejected
        assertValidationFails { recurringRepository.update(completedPlan.copy(isActive = true)) }

        // Raising totalInstallments to 4 & editing amount to 1,500,000 succeeds and next execution uses new amount
        recurringRepository.update(completedPlan.copy(totalInstallments = 4, amount = 1_500_000L, isActive = true))
        val updatedPlan = database.recurringDao().getByIdSync(planId)!!
        assertTrue(updatedPlan.isActive)
        val fourthTxId = recurringRepository.executeRecurring(updatedPlan, transactionRepository)
        assertEquals(1_500_000L, database.transactionDao().getByIdSync(fourthTxId)!!.amount)
        assertFalse(database.recurringDao().getByIdSync(planId)!!.isActive)

        // Deleting the recurring plan MUST preserve all 4 previously generated transactions & account balance
        assertEquals(5_500_000L, balanceOf(accMellatId)) // 10M - 3*1M - 1.5M
        recurringRepository.deleteById(planId)
        assertNull(database.recurringDao().getByIdSync(planId))
        assertEquals(4, database.transactionDao().getAll().first().size)
        assertEquals(5_500_000L, balanceOf(accMellatId))
    }

    @Test
    fun `9 - calendar arithmetic preserves Jalali month-end anchor leap years and DST transitions`() = runTest {
        val tehranZone = ZoneId.of("Asia/Tehran")

        // 9a. Monthly month-end anchor preservation (31 Shahrivar 1404 -> ... -> 29 Esfand 1404 -> 31 Farvardin 1405)
        val startShahrivar31 = JalaliDate(1404, 6, 31).toStartOfDayTimestamp(tehranZone)
        val expectedMonths = listOf(
            Triple(1404, 7, 30),  // Mehr (30 days)
            Triple(1404, 8, 30),  // Aban (30 days)
            Triple(1404, 9, 30),  // Azar (30 days)
            Triple(1404, 10, 30), // Dey (30 days)
            Triple(1404, 11, 30), // Bahman (30 days)
            Triple(1404, 12, 29), // Esfand 1404 (non-leap, 29 days)
            Triple(1405, 1, 31)   // Farvardin 1405 -> restores 31st!
        )
        var cursor = startShahrivar31
        for ((y, m, d) in expectedMonths) {
            cursor = RecurringRepository.calculateNextDueDate(
                currentDueDate = cursor,
                period = RecurrencePeriod.MONTHLY,
                anchorDay = 31,
                zoneId = tehranZone
            )
            val actual = JalaliDate.fromTimestamp(cursor, tehranZone)
            assertEquals("Expected $y/$m/$d", JalaliDate(y, m, d), actual)
        }

        // 9b. Yearly Jalali leap year (30 Esfand 1403 [leap] -> 29 Esfand 1404..1407 -> 30 Esfand 1408 [leap])
        assertTrue(JalaliDate.isLeapYear(1403))
        assertFalse(JalaliDate.isLeapYear(1404))
        assertTrue(JalaliDate.isLeapYear(1408))
        var yearlyCursor = JalaliDate(1403, 12, 30).toStartOfDayTimestamp(tehranZone)
        val expectedYears = listOf(
            JalaliDate(1404, 12, 29),
            JalaliDate(1405, 12, 29),
            JalaliDate(1406, 12, 29),
            JalaliDate(1407, 12, 29),
            JalaliDate(1408, 12, 30) // Leap year restores day 30!
        )
        for (expected in expectedYears) {
            yearlyCursor = RecurringRepository.calculateNextDueDate(
                currentDueDate = yearlyCursor,
                period = RecurrencePeriod.YEARLY,
                anchorDay = 30,
                zoneId = tehranZone
            )
            assertEquals(expected, JalaliDate.fromTimestamp(yearlyCursor, tehranZone))
        }

        // 9c. DST-safe DAILY & WEEKLY across America/New_York spring-forward (2025-03-09, 23h) & fall-back (2025-11-02, 25h)
        val nyZone = ZoneId.of("America/New_York")
        val springDayStart = LocalDate.of(2025, 3, 9).atStartOfDay(nyZone).toInstant().toEpochMilli()
        val afterSpringDaily = RecurringRepository.calculateNextDueDate(
            currentDueDate = springDayStart,
            period = RecurrencePeriod.DAILY,
            zoneId = nyZone
        )
        assertEquals(
            LocalDate.of(2025, 3, 10).atStartOfDay(nyZone).toInstant().toEpochMilli(),
            afterSpringDaily
        )

        val fallDayStart = LocalDate.of(2025, 11, 2).atStartOfDay(nyZone).toInstant().toEpochMilli()
        val afterFallWeekly = RecurringRepository.calculateNextDueDate(
            currentDueDate = fallDayStart,
            period = RecurrencePeriod.WEEKLY,
            zoneId = nyZone
        )
        assertEquals(
            LocalDate.of(2025, 11, 9).atStartOfDay(nyZone).toInstant().toEpochMilli(),
            afterFallWeekly
        )
    }

    @Test
    fun `10 - executeDueOccurrences catches up missed periods sequentially without skipping or duplicating`() = runTest {
        val start = JalaliDate(1404, 1, 10).toStartOfDayTimestamp()
        val asOfMonth3 = JalaliDate(1404, 3, 15).toStartOfDayTimestamp() // Covers 1/10, 2/10, 3/10 (3 due periods)

        val planId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "قسط اینترنت",
                type = TransactionType.EXPENSE,
                amount = 300_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = start,
                nextDueDate = start,
                isInstallment = true,
                totalInstallments = 5,
                paidInstallments = 0
            )
        )

        val batch = recurringRepository.executeDueOccurrences(
            recurringId = planId,
            transactionRepository = transactionRepository,
            asOfTimestamp = asOfMonth3
        )
        assertEquals(3, batch.executedTransactionIds.size)
        assertEquals(0, batch.skippedDuplicateCount)
        assertFalse(batch.reachedPeriodCap)

        val updated = database.recurringDao().getByIdSync(planId)!!
        assertEquals(3, updated.paidInstallments)
        assertTrue(updated.isActive)
        assertEquals(JalaliDate(1404, 4, 10), JalaliDate.fromTimestamp(updated.nextDueDate))
        assertEquals(9_100_000L, balanceOf(accMellatId))

        // Immediate re-run at same timestamp executes 0 more periods
        val rerun = recurringRepository.executeDueOccurrences(
            recurringId = planId,
            transactionRepository = transactionRepository,
            asOfTimestamp = asOfMonth3
        )
        assertTrue(rerun.executedTransactionIds.isEmpty())
        assertEquals(3, database.transactionDao().getAll().first().size)
    }

    // =========================================================================
    // SECTION C: CHEQUES & REMINDERS
    // =========================================================================

    @Test
    fun `11 - cheque repository validates fields dates accounts and rejects direct CLEARED insert or bare updateStatus`() = runTest {
        val now = 1_735_000_000_000L
        val due = now + 86_400_000L

        assertValidationFails {
            chequeRepository.insert(
                ChequeEntity(sayadNumber = " ", type = ChequeType.PAYABLE, amount = 1_000_000L, dueDate = due, partyName = "الف", bankName = "ملت")
            )
        }
        assertValidationFails {
            chequeRepository.insert(
                ChequeEntity(sayadNumber = "1234", type = ChequeType.PAYABLE, amount = 0L, dueDate = due, partyName = "الف", bankName = "ملت")
            )
        }
        assertValidationFails {
            chequeRepository.insert(
                ChequeEntity(sayadNumber = "1234", type = ChequeType.PAYABLE, amount = 1_000_000L, dueDate = due, issueDate = due + 1_000L, partyName = "الف", bankName = "ملت")
            )
        }
        assertValidationFails {
            chequeRepository.insert(
                ChequeEntity(sayadNumber = "1234", type = ChequeType.PAYABLE, amount = 1_000_000L, dueDate = due, partyName = "الف", bankName = "ملت", accountId = 999_999L)
            )
        }
        assertValidationFails {
            chequeRepository.insert(
                ChequeEntity(sayadNumber = "1234", type = ChequeType.PAYABLE, amount = 1_000_000L, dueDate = due, partyName = "الف", bankName = "ملت", status = ChequeStatus.CLEARED)
            )
        }

        val validId = chequeRepository.insert(
            ChequeEntity(sayadNumber = "1234567890123456", type = ChequeType.PAYABLE, amount = 1_000_000L, dueDate = due, issueDate = now, partyName = "تامین‌کننده", bankName = "ملت", accountId = accMellatId)
        )
        // Bare updateStatus(CLEARED) must be rejected — must go through clearChequeAndRegisterTransaction
        assertValidationFails {
            chequeRepository.updateStatus(validId, ChequeStatus.CLEARED)
        }
        assertEquals(ChequeStatus.PENDING, database.chequeDao().getByIdSync(validId)!!.status)
        assertEquals(10_000_000L, balanceOf(accMellatId))
    }

    @Test
    fun `12 - cheque clearing reversal re-clearing and transaction edit delete Undo stay completely consistent`() = runTest {
        val now = 1_735_000_000_000L
        val due = now + 86_400_000L

        // Payable cheque (1,500,000) & Receivable cheque (2,000,000)
        val payableId = chequeRepository.insert(
            ChequeEntity(
                sayadNumber = "1000000000000001",
                type = ChequeType.PAYABLE,
                amount = 1_500_000L,
                dueDate = due,
                issueDate = now,
                partyName = "فروشنده",
                bankName = "ملت",
                accountId = accMellatId
            )
        )
        val receivableId = chequeRepository.insert(
            ChequeEntity(
                sayadNumber = "2000000000000002",
                type = ChequeType.RECEIVABLE,
                amount = 2_000_000L,
                dueDate = due,
                issueDate = now,
                partyName = "خریدار",
                bankName = "سامان",
                accountId = accSamanId
            )
        )

        // Pending cheques do NOT touch account balances
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(5_000_000L, balanceOf(accSamanId))

        // Clear payable cheque -> creates 1 EXPENSE tx, decreases Mellat by 1.5M
        val payableTxId = chequeRepository.clearChequeAndRegisterTransaction(payableId, accMellatId, transactionRepository)
        assertEquals(8_500_000L, balanceOf(accMellatId))
        val clearedPayable = database.chequeDao().getByIdSync(payableId)!!
        assertEquals(ChequeStatus.CLEARED, clearedPayable.status)
        assertEquals(payableTxId, clearedPayable.clearedTransactionId)

        // Repeated clearing rejected (zero duplicate tx)
        assertValidationFails {
            chequeRepository.clearChequeAndRegisterTransaction(payableId, accMellatId, transactionRepository)
        }
        assertEquals(8_500_000L, balanceOf(accMellatId))
        assertEquals(1, database.transactionDao().getAll().first().size)

        // Editing financial fields (amount/type/accountId) of a CLEARED cheque rejected; editing note succeeds
        assertValidationFails { chequeRepository.update(clearedPayable.copy(amount = 1_800_000L)) }
        assertValidationFails { chequeRepository.update(clearedPayable.copy(accountId = accSamanId)) }
        chequeRepository.update(clearedPayable.copy(note = "توضیح جدید"))
        assertEquals("توضیح جدید", database.chequeDao().getByIdSync(payableId)!!.note)

        // Editing linked clearing transaction amount/type via TransactionRepository is rejected
        val clearingTx = database.transactionDao().getByIdSync(payableTxId)!!
        assertValidationFails { transactionRepository.updateTransaction(clearingTx.copy(amount = 1_200_000L)) }
        assertValidationFails { transactionRepository.updateTransaction(clearingTx.copy(type = TransactionType.INCOME)) }

        // Reversing CLEARED -> BOUNCED atomically deletes the clearing tx and restores Mellat balance
        chequeRepository.updateStatus(payableId, ChequeStatus.BOUNCED)
        assertNull(database.transactionDao().getByIdSync(payableTxId))
        val bouncedPayable = database.chequeDao().getByIdSync(payableId)!!
        assertEquals(ChequeStatus.BOUNCED, bouncedPayable.status)
        assertNull(bouncedPayable.clearedTransactionId)
        assertNull(bouncedPayable.clearedDate)
        assertEquals(10_000_000L, balanceOf(accMellatId))

        // Re-clearing after reversal creates exactly 1 tx (zero double-counting)
        val reClearedTxId = chequeRepository.clearChequeAndRegisterTransaction(payableId, accMellatId, transactionRepository)
        assertEquals(8_500_000L, balanceOf(accMellatId))
        assertEquals(1, database.transactionDao().getAll().first().size)

        // Deleting the clearing tx from Transactions screen reverts cheque to PENDING, and Undo restores it to CLEARED
        val reClearedTx = database.transactionDao().getByIdSync(reClearedTxId)!!
        val snapshot = transactionRepository.deleteTransactionWithSnapshot(reClearedTx)!!
        assertEquals(10_000_000L, balanceOf(accMellatId))
        val revertedCheque = database.chequeDao().getByIdSync(payableId)!!
        assertEquals(ChequeStatus.PENDING, revertedCheque.status)
        assertNull(revertedCheque.clearedTransactionId)

        transactionRepository.restoreDeletedTransaction(snapshot)
        assertEquals(8_500_000L, balanceOf(accMellatId))
        val undoRestoredCheque = database.chequeDao().getByIdSync(payableId)!!
        assertEquals(ChequeStatus.CLEARED, undoRestoredCheque.status)
        assertEquals(reClearedTxId, undoRestoredCheque.clearedTransactionId)

        // Cancelled cheque cannot be cleared
        chequeRepository.updateStatus(receivableId, ChequeStatus.CANCELLED)
        assertValidationFails {
            chequeRepository.clearChequeAndRegisterTransaction(receivableId, accSamanId, transactionRepository)
        }
        // Moving back to PENDING then clearing receivable increases Saman balance by 2M
        chequeRepository.updateStatus(receivableId, ChequeStatus.PENDING)
        val recTxId = chequeRepository.clearChequeAndRegisterTransaction(receivableId, accSamanId, transactionRepository)
        assertEquals(7_000_000L, balanceOf(accSamanId))

        // Deleting cheque & deleting its tx -> restore() must safely downgrade cheque to PENDING
        val clearedReceivable = database.chequeDao().getByIdSync(receivableId)!!
        chequeRepository.delete(clearedReceivable)
        transactionRepository.deleteTransaction(database.transactionDao().getByIdSync(recTxId)!!)
        chequeRepository.restore(clearedReceivable)
        val restoredReceivable = database.chequeDao().getByIdSync(receivableId)!!
        assertEquals(ChequeStatus.PENDING, restoredReceivable.status)
        assertNull(restoredReceivable.clearedTransactionId)
    }

    @Test
    fun `13 - financial reminder checker filters eligible items deduplicates same day and never suppresses without permission`() = runTest {
        val prefs = Preferences(context)
        prefs.isFinancialRemindersEnabled = true
        prefs.reminderDaysBefore = 3
        val dayStamp = LocalDate.now(ZoneId.systemDefault()).toString()
        prefs.saveNotifiedReminderKeysForDay(dayStamp, emptySet())

        val now = System.currentTimeMillis()
        val dueSoon = now + 24L * 60L * 60L * 1000L

        // Insert 1 PENDING due cheque & 1 CANCELLED due cheque
        val pendingChequeId = chequeRepository.insert(
            ChequeEntity(
                sayadNumber = "3000000000000003",
                type = ChequeType.PAYABLE,
                amount = 500_000L,
                dueDate = dueSoon,
                issueDate = now,
                partyName = "شخص الف",
                bankName = "ملت",
                accountId = accMellatId
            )
        )
        val cancelledChequeId = chequeRepository.insert(
            ChequeEntity(
                sayadNumber = "4000000000000004",
                type = ChequeType.PAYABLE,
                amount = 400_000L,
                dueDate = dueSoon,
                issueDate = now,
                partyName = "شخص ب",
                bankName = "ملت",
                status = ChequeStatus.CANCELLED
            )
        )

        // Insert 1 active due recurring & 1 inactive due recurring
        val activeRecId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "قبض آب",
                type = TransactionType.EXPENSE,
                amount = 150_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = dueSoon,
                isActive = true
            )
        )
        val inactiveRecId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "اشتراک غیرفعال",
                type = TransactionType.EXPENSE,
                amount = 100_000L,
                accountId = accMellatId,
                categoryId = catBillId,
                period = RecurrencePeriod.MONTHLY,
                startDate = now,
                nextDueDate = dueSoon,
                isActive = false
            )
        )

        val shadowApp = Shadows.shadowOf(context as Application)
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(notificationManager)

        // 1. Without POST_NOTIFICATIONS permission -> no notifications posted AND dedup keys stay empty
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        FinancialReminderChecker.checkAndNotify(context, databaseOverride = database)
        assertEquals(0, shadowNm.allNotifications.size)
        assertTrue(prefs.getNotifiedReminderKeysForDay(dayStamp).isEmpty())

        // 2. Grant POST_NOTIFICATIONS -> posts cheque + recurring notifications and records only eligible keys
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        FinancialReminderChecker.checkAndNotify(context, databaseOverride = database)
        assertEquals(2, shadowNm.allNotifications.size)

        val recordedKeys = prefs.getNotifiedReminderKeysForDay(dayStamp)
        assertTrue(recordedKeys.contains("cheque_${pendingChequeId}_$dueSoon"))
        assertFalse(recordedKeys.contains("cheque_${cancelledChequeId}_$dueSoon"))
        assertTrue(recordedKeys.contains("recurring_${activeRecId}_$dueSoon"))
        assertFalse(recordedKeys.contains("recurring_${inactiveRecId}_$dueSoon"))

        // 3. Re-running on same day does NOT post duplicate notifications
        notificationManager.cancelAll()
        FinancialReminderChecker.checkAndNotify(context, databaseOverride = database)
        assertEquals(0, shadowNm.allNotifications.size)
    }
}
