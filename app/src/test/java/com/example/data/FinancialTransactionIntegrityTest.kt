package com.example.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountBalanceAdjustmentEntity
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.ChequeRepository
import com.example.data.repository.DebtRepository
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.data.repository.GroupExpenseRepository
import com.example.data.repository.ReconciliationRepository
import com.example.data.repository.RecurringRepository
import com.example.data.repository.SavingsGoalRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.validation.FinancialValidationException
import com.example.ui.screens.scan_sms.PreConfirmViewModel
import com.example.ui.screens.scan_sms.ScanSmsDataHolder
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.BalanceReconciliationEngine
import com.example.util.ParsedSms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive Phase 1 Financial Transaction Integrity regression & integration test suite
 * executed against a real in-memory Room [FinTrackDatabase] via Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FinancialTransactionIntegrityTest {

    private lateinit var database: FinTrackDatabase
    private lateinit var transactionRepository: TransactionRepository
    private lateinit var accountRepository: AccountRepository
    private lateinit var categoryRepository: CategoryRepository
    private lateinit var groupExpenseRepository: GroupExpenseRepository
    private lateinit var recurringRepository: RecurringRepository
    private lateinit var chequeRepository: ChequeRepository
    private lateinit var savingsGoalRepository: SavingsGoalRepository
    private lateinit var debtRepository: DebtRepository
    private lateinit var reconciliationRepository: ReconciliationRepository
    private lateinit var addTransactionUseCase: AddTransactionUseCase

    private var accMellatId: Long = 0L
    private var accSamanId: Long = 0L
    private var accCashId: Long = 0L

    private var catExpenseId: Long = 0L
    private var catIncomeId: Long = 0L
    private var catBothId: Long = 0L
    private var catFeeId: Long = 0L

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        transactionRepository = TransactionRepository(database.transactionDao(), database)
        accountRepository = AccountRepository(database.accountDao())
        categoryRepository = CategoryRepository(database.categoryDao())
        groupExpenseRepository = GroupExpenseRepository(database)
        recurringRepository = RecurringRepository(database.recurringDao(), database)
        chequeRepository = ChequeRepository(database.chequeDao(), database)
        savingsGoalRepository = SavingsGoalRepository(database.savingsGoalDao(), database)
        debtRepository = DebtRepository(database.debtDao(), database)
        reconciliationRepository = ReconciliationRepository(database)
        addTransactionUseCase = AddTransactionUseCase(
            transactionRepository = transactionRepository,
            groupExpenseRepository = groupExpenseRepository
        )

        accMellatId = database.accountDao().insert(
            AccountEntity(
                name = "بانک ملت",
                type = AccountType.BANK,
                initialBalance = 10_000_000L,
                color = 0xFF1565C0.toInt(),
                icon = "account_balance",
                cardNumber = "6104337712345678"
            )
        )
        accSamanId = database.accountDao().insert(
            AccountEntity(
                name = "بانک سامان",
                type = AccountType.BANK,
                initialBalance = 5_000_000L,
                color = 0xFF00897B.toInt(),
                icon = "account_balance",
                cardNumber = "6219861098764321"
            )
        )
        accCashId = database.accountDao().insert(
            AccountEntity(
                name = "کیف پول نقد",
                type = AccountType.CASH,
                initialBalance = 2_000_000L,
                color = 0xFF43A047.toInt(),
                icon = "wallet"
            )
        )

        catExpenseId = database.categoryDao().insert(
            CategoryEntity(name = "خوراک", type = CategoryType.EXPENSE, color = 0xFFE53935.toInt(), icon = "restaurant")
        )
        catIncomeId = database.categoryDao().insert(
            CategoryEntity(name = "حقوق", type = CategoryType.INCOME, color = 0xFF43A047.toInt(), icon = "payments")
        )
        catBothId = database.categoryDao().insert(
            CategoryEntity(name = "عمومی", type = CategoryType.BOTH, color = 0xFF546E7A.toInt(), icon = "category")
        )
        catFeeId = database.categoryDao().insert(
            CategoryEntity(name = "کارمزد بانکی", type = CategoryType.EXPENSE, color = 0xFFFB8C00.toInt(), icon = "receipt")
        )
    }

    @After
    fun tearDown() {
        ScanSmsDataHolder.selectedItem = null
        ScanSmsDataHolder.detectedTransfer = null
        ScanSmsDataHolder.openAsTransfer = false
        database.close()
    }

    private suspend fun balanceOf(accountId: Long): Long =
        database.accountDao().getAccountWithBalance(accountId).first()!!.currentBalance

    private suspend fun allTransactions(): List<TransactionEntity> =
        database.transactionDao().getAll().first()

    // =========================================================================
    // 1. Income & Expense Validation
    // =========================================================================

    @Test
    fun `rejects zero negative amount invalid date missing or unknown account and incompatible category`() = runTest {
        val now = 1_720_000_000_000L

        val invalidCases = listOf(
            // Zero amount
            TransactionEntity(type = TransactionType.EXPENSE, amount = 0L, accountId = accMellatId, categoryId = catExpenseId, date = now),
            // Negative amount
            TransactionEntity(type = TransactionType.INCOME, amount = -500L, accountId = accMellatId, categoryId = catIncomeId, date = now),
            // Invalid date <= 0
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = accMellatId, categoryId = catExpenseId, date = 0L),
            // Missing accountId
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = null, categoryId = catExpenseId, date = now),
            // Non-existent accountId
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = 99999L, categoryId = catExpenseId, date = now),
            // Non-null toAccountId on EXPENSE
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = accMellatId, toAccountId = accSamanId, categoryId = catExpenseId, date = now),
            // INCOME category used on EXPENSE
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = accMellatId, categoryId = catIncomeId, date = now),
            // EXPENSE category used on INCOME
            TransactionEntity(type = TransactionType.INCOME, amount = 1_000L, accountId = accMellatId, categoryId = catExpenseId, date = now),
            // Non-existent categoryId
            TransactionEntity(type = TransactionType.EXPENSE, amount = 1_000L, accountId = accMellatId, categoryId = 88888L, date = now)
        )

        invalidCases.forEach { tx ->
            val result = addTransactionUseCase(tx)
            assertTrue("Expected failure for invalid tx: $tx", result.isFailure)
            assertTrue(
                "Expected FinancialValidationException for $tx but got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is FinancialValidationException
            )
        }

        // Database and balances must remain completely untouched
        assertTrue(allTransactions().isEmpty())
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(5_000_000L, balanceOf(accSamanId))

        // CategoryType.BOTH is accepted on BOTH EXPENSE and INCOME, and minimum valid amount 1L works
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.EXPENSE, amount = 1L, accountId = accMellatId, categoryId = catBothId, date = now)
            ).isSuccess
        )
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.INCOME, amount = 1L, accountId = accMellatId, categoryId = catBothId, date = now + 1000L)
            ).isSuccess
        )
        assertEquals(10_000_000L, balanceOf(accMellatId))
    }

    // =========================================================================
    // 2. Transfer Validation, Accounting & Fee Handling
    // =========================================================================

    @Test
    fun `rejects invalid transfers and verifies exact source destination and fee accounting across all balance engines`() = runTest {
        val t1 = 1_720_000_000_000L

        // Reject missing destination
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.TRANSFER, amount = 1_000_000L, accountId = accMellatId, toAccountId = null, date = t1)
            ).exceptionOrNull() is FinancialValidationException
        )
        // Reject non-existent destination
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.TRANSFER, amount = 1_000_000L, accountId = accMellatId, toAccountId = 77777L, date = t1)
            ).exceptionOrNull() is FinancialValidationException
        )
        // Reject same source & destination
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.TRANSFER, amount = 1_000_000L, accountId = accMellatId, toAccountId = accMellatId, date = t1)
            ).exceptionOrNull() is FinancialValidationException
        )
        // Reject category on transfer
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(type = TransactionType.TRANSFER, amount = 1_000_000L, accountId = accMellatId, toAccountId = accSamanId, categoryId = catExpenseId, date = t1)
            ).exceptionOrNull() is FinancialValidationException
        )
        // Reject fee with incompatible INCOME category (must roll back transfer too!)
        val badFeeResult = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 1_000_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = t1,
                smsHash = "tr_bad_fee"
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_200L,
                accountId = accMellatId,
                categoryId = catIncomeId, // incompatible!
                date = t1,
                smsHash = "tr_bad_fee_fee"
            )
        )
        assertTrue(badFeeResult.exceptionOrNull() is FinancialValidationException)
        assertTrue(allTransactions().isEmpty())

        // Valid transfer (2,000,000) + fee (7,200)
        val validResult = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 2_000_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = t1,
                note = "انتقال کارت به کارت",
                smsHash = "w_hash|d_hash"
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_200L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = t1,
                note = "کارمزد انتقال",
                smsHash = "w_hash|d_hash_fee"
            )
        )
        assertTrue(validResult.isSuccess)
        val inserted = validResult.getOrThrow()
        assertNotNull(inserted.feeTransactionId)

        // Source: 10,000,000 - 2,000,000 - 7,200 = 7,992,800
        // Dest: 5,000,000 + 2,000,000 = 7,000,000
        assertEquals(7_992_800L, balanceOf(accMellatId))
        assertEquals(7_000_000L, balanceOf(accSamanId))

        // Add balance adjustment (+50,000 on Mellat) and verify all 3 balance calculation engines agree
        val adj = AccountBalanceAdjustmentEntity(
            accountId = accMellatId,
            amount = 50_000L,
            date = t1 + 10_000L,
            note = "تطبیق موجودی"
        )
        database.accountBalanceAdjustmentDao().insert(adj)
        val expectedMellat = 8_042_800L
        assertEquals(expectedMellat, balanceOf(accMellatId))
        val allWithBal = database.accountDao().getAllWithBalance().first().associateBy { it.account.id }
        assertEquals(expectedMellat, allWithBal[accMellatId]!!.currentBalance)
        assertEquals(7_000_000L, allWithBal[accSamanId]!!.currentBalance)
        assertEquals(expectedMellat, database.accountDao().calculateAppBalanceAtDate(accMellatId, t1 + 20_000L))
        assertEquals(
            expectedMellat,
            BalanceReconciliationEngine.calculateAppBalance(
                initialBalance = 10_000_000L,
                accountId = accMellatId,
                transactionsUpToDate = allTransactions(),
                adjustmentsUpToDate = listOf(adj)
            )
        )

        // Duplicate *_fee hash alone must also be blocked
        val dupFee = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_200L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = t1,
                smsHash = "w_hash|d_hash_fee"
            )
        )
        assertTrue(dupFee.exceptionOrNull() is DuplicateSmsTransactionException)

        // Deleting the transfer atomically removes its linked transfer fee and restores exact balances
        val transferRow = database.transactionDao().getByIdSync(inserted.transferId)!!
        transactionRepository.deleteTransaction(transferRow)

        assertTrue(allTransactions().isEmpty())
        assertEquals(10_050_000L, balanceOf(accMellatId)) // initial 10M + adjustment 50k
        assertEquals(5_000_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // 3. Transaction Editing & Dependent Reconciliation
    // =========================================================================

    @Test
    fun `editing transactions updates balances cleanly and reconciles group expenses and savings goals`() = runTest {
        val now = 1_720_100_000_000L

        // 3a. Group expense created on Mellat (600,000), edited to Saman (900,000) and then converted to INCOME -> group expense cleaned up!
        val groupResult = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catExpenseId,
                date = now,
                note = "شام تیم"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("علی" to 200_000L, "سارا" to 200_000L)
        ).getOrThrow()

        assertEquals(9_400_000L, balanceOf(accMellatId))
        assertNotNull(database.groupExpenseDao().getByTransactionId(groupResult.transactionId))

        // Atomic update: change account Mellat -> Saman, amount 600k -> 900k, update shares
        val origTx = database.transactionDao().getByIdSync(groupResult.transactionId)!!
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = origTx.copy(accountId = accSamanId, amount = 900_000L),
            isGroupExpense = true,
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("علی" to 400_000L)
        )
        assertEquals(10_000_000L, balanceOf(accMellatId)) // Mellat fully restored!
        assertEquals(4_100_000L, balanceOf(accSamanId))   // Saman -900k
        val updatedGroup = database.groupExpenseDao().getByTransactionId(groupResult.transactionId)!!
        assertEquals(1, updatedGroup.shares.size)
        assertEquals(400_000L, updatedGroup.shares.first().amount)

        // Settle Ali's share (400k INCOME into Cash)
        val aliShare = updatedGroup.shares.first()
        val settlementTxId = groupExpenseRepository.settleShareWithIncomeTransaction(
            shareId = aliShare.id,
            incomeTransaction = TransactionEntity(
                type = TransactionType.INCOME,
                amount = aliShare.amount,
                accountId = accCashId,
                categoryId = catIncomeId,
                date = now + 5_000L,
                note = "تسویه دنگ علی"
            )
        )
        assertEquals(2_400_000L, balanceOf(accCashId))
        assertTrue(database.groupExpenseDao().getShareById(aliShare.id)!!.isSettled)

        // Converting settlement INCOME tx into EXPENSE must atomically unsettle Ali's share!
        val settlementTx = database.transactionDao().getByIdSync(settlementTxId)!!
        transactionRepository.updateTransaction(
            settlementTx.copy(type = TransactionType.EXPENSE, categoryId = catExpenseId)
        )
        val shareAfterConversion = database.groupExpenseDao().getShareById(aliShare.id)!!
        assertFalse(shareAfterConversion.isSettled)
        assertNull(shareAfterConversion.settledTransactionId)
        assertEquals(1_600_000L, balanceOf(accCashId)) // 2M - 400k

        // Converting the group expense tx into TRANSFER (Saman -> Cash) must delete the attached group_expense!
        val updatedOrigTx = database.transactionDao().getByIdSync(groupResult.transactionId)!!
        transactionRepository.updateTransaction(
            updatedOrigTx.copy(
                type = TransactionType.TRANSFER,
                accountId = accSamanId,
                toAccountId = accCashId,
                categoryId = null
            )
        )
        assertNull(database.groupExpenseDao().getByTransactionId(groupResult.transactionId))
        assertEquals(4_100_000L, balanceOf(accSamanId)) // still -900k from Saman
        assertEquals(2_500_000L, balanceOf(accCashId))  // 1.6M + 900k

        // Editing transfer destination Cash -> Mellat must restore Cash and credit Mellat
        val transferTx = database.transactionDao().getByIdSync(groupResult.transactionId)!!
        transactionRepository.updateTransaction(transferTx.copy(toAccountId = accMellatId))
        assertEquals(10_900_000L, balanceOf(accMellatId))
        assertEquals(1_600_000L, balanceOf(accCashId))

        // Reject editing non-existent transaction ID
        var notFoundThrown = false
        try {
            transactionRepository.updateTransaction(
                TransactionEntity(
                    id = 99999L,
                    type = TransactionType.EXPENSE,
                    amount = 10_000L,
                    accountId = accMellatId,
                    categoryId = catExpenseId,
                    date = now
                )
            )
        } catch (e: FinancialValidationException) {
            notFoundThrown = true
        }
        assertTrue(notFoundThrown)
    }

    @Test
    fun `deleting or editing savings deposit transaction syncs savings goal entry and completion flag`() = runTest {
        val goalId = savingsGoalRepository.insert(
            SavingsGoalEntity(title = "خرید لپ‌تاپ", targetAmount = 1_000_000L)
        )

        // Deposit 1,000,000 -> goal becomes completed
        savingsGoalRepository.deposit(goalId, 1_000_000L, accMellatId, transactionRepository)
        assertEquals(9_000_000L, balanceOf(accMellatId))
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        val depositTx = allTransactions().single()

        // Edit deposit transaction down to 400,000 -> entry synced to 400,000 and isCompleted flips to false!
        transactionRepository.updateTransaction(depositTx.copy(amount = 400_000L))
        assertEquals(9_600_000L, balanceOf(accMellatId))
        assertEquals(400_000L, database.savingsGoalDao().getNetAmountForGoal(goalId))
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Edit back up to 1,200,000 -> isCompleted flips back to true!
        transactionRepository.updateTransaction(depositTx.copy(amount = 1_200_000L))
        assertEquals(8_800_000L, balanceOf(accMellatId))
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        // Delete the deposit transaction -> balance restored, entry deleted, isCompleted becomes false!
        val latestTx = database.transactionDao().getByIdSync(depositTx.id)!!
        transactionRepository.deleteTransaction(latestTx)
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(0L, database.savingsGoalDao().getNetAmountForGoal(goalId))
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)
    }

    @Test
    fun `deleting group expense settlement transaction atomically unsettles linked share`() = runTest {
        val now = 1_720_200_000_000L
        val created = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 800_000L,
                accountId = accMellatId,
                categoryId = catExpenseId,
                date = now,
                note = "سفر"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("رضا" to 400_000L)
        ).getOrThrow()

        val share = database.groupExpenseDao().getByTransactionId(created.transactionId)!!.shares.single()
        val settlementTxId = groupExpenseRepository.settleShareWithIncomeTransaction(
            shareId = share.id,
            incomeTransaction = TransactionEntity(
                type = TransactionType.INCOME,
                amount = share.amount,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 5_000L,
                note = "تسویه دنگ رضا"
            )
        )
        assertEquals(5_400_000L, balanceOf(accSamanId))
        assertTrue(database.groupExpenseDao().getShareById(share.id)!!.isSettled)

        // Delete settlement transaction directly via TransactionRepository
        val settlementTx = database.transactionDao().getByIdSync(settlementTxId)!!
        transactionRepository.deleteTransaction(settlementTx)

        // Balance restored AND share cleanly unsettled (no orphan isSettled=true with null txId!)
        assertEquals(5_000_000L, balanceOf(accSamanId))
        val shareAfterDelete = database.groupExpenseDao().getShareById(share.id)!!
        assertFalse(shareAfterDelete.isSettled)
        assertNull(shareAfterDelete.settledTransactionId)
    }

    // =========================================================================
    // 4. OnConflictStrategy.ABORT Protection Against Silent Overwrite/Cascade
    // =========================================================================

    @Test
    fun `inserting duplicate primary key on accounts or transactions aborts and never cascades existing records`() = runTest {
        val now = 1_720_300_000_000L
        val created = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = accMellatId,
                categoryId = catExpenseId,
                date = now,
                note = "هزینه مشترک مهم"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("نرگس" to 250_000L)
        ).getOrThrow()

        // Attempt duplicate AccountEntity PK insert -> MUST throw SQLiteConstraintException and NOT cascade transactions!
        var accountConstraintHit = false
        try {
            database.accountDao().insert(
                AccountEntity(
                    id = accMellatId,
                    name = "حساب تکراری",
                    type = AccountType.BANK,
                    initialBalance = 0L,
                    color = 0,
                    icon = "bank"
                )
            )
        } catch (e: SQLiteConstraintException) {
            accountConstraintHit = true
        }
        assertTrue("Duplicate account PK must abort instead of REPLACE", accountConstraintHit)
        assertEquals("بانک ملت", database.accountDao().getAccountById(accMellatId)!!.name)
        assertEquals(1, allTransactions().size)

        // Attempt duplicate TransactionEntity PK insert -> MUST throw SQLiteConstraintException and NOT cascade group_expenses!
        var txConstraintHit = false
        try {
            database.transactionDao().insert(
                TransactionEntity(
                    id = created.transactionId,
                    type = TransactionType.EXPENSE,
                    amount = 1L,
                    accountId = accMellatId,
                    categoryId = catExpenseId,
                    date = now
                )
            )
        } catch (e: SQLiteConstraintException) {
            txConstraintHit = true
        }
        assertTrue("Duplicate transaction PK must abort instead of REPLACE", txConstraintHit)
        assertNotNull(database.groupExpenseDao().getByTransactionId(created.transactionId))
        assertEquals(500_000L, database.transactionDao().getByIdSync(created.transactionId)!!.amount)
    }

    // =========================================================================
    // 5. Concurrent Duplicate Insert Protection & Idempotency Guards
    // =========================================================================

    @Test
    fun `concurrent duplicate SMS inserts allow exactly one commit and reject all duplicates`() = runBlocking {
        val now = 1_720_400_000_000L
        val sharedHash = "concurrent_sms_hash_001"

        val results = (1..8).map { attempt ->
            async(Dispatchers.Default) {
                addTransactionUseCase(
                    TransactionEntity(
                        type = TransactionType.EXPENSE,
                        amount = 350_000L,
                        accountId = accMellatId,
                        categoryId = catExpenseId,
                        date = now,
                        note = "خرید همزمان #$attempt",
                        smsHash = sharedHash
                    )
                )
            }
        }.awaitAll()

        val successes = results.count { it.isSuccess }
        val duplicateFailures = results.count { it.exceptionOrNull() is DuplicateSmsTransactionException }

        assertEquals("Exactly one concurrent insert must succeed", 1, successes)
        assertEquals("All remaining concurrent inserts must fail as duplicate", 7, duplicateFailures)
        assertEquals(1, allTransactions().size)
        assertEquals(9_650_000L, balanceOf(accMellatId))
    }

    @Test
    fun `concurrent duplicate transfer with fee inserts allow exactly one transfer and one fee`() = runBlocking {
        val now = 1_720_450_000_000L
        val compositeHash = "conc_w|conc_d"
        val feeHash = "${compositeHash}_fee"

        val results = (1..6).map {
            async(Dispatchers.Default) {
                addTransactionUseCase.addTransferWithOptionalFee(
                    transferTransaction = TransactionEntity(
                        type = TransactionType.TRANSFER,
                        amount = 1_000_000L,
                        accountId = accMellatId,
                        toAccountId = accSamanId,
                        date = now,
                        smsHash = compositeHash
                    ),
                    feeTransaction = TransactionEntity(
                        type = TransactionType.EXPENSE,
                        amount = 7_200L,
                        accountId = accMellatId,
                        categoryId = catFeeId,
                        date = now,
                        smsHash = feeHash
                    )
                )
            }
        }.awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(5, results.count { it.exceptionOrNull() is DuplicateSmsTransactionException })
        assertEquals(2, allTransactions().size) // 1 transfer + 1 fee
        assertEquals(8_992_800L, balanceOf(accMellatId))
        assertEquals(6_000_000L, balanceOf(accSamanId))
    }

    @Test
    fun `double clearing cheque double settling debt and double settling share are blocked atomically`() = runTest {
        val now = 1_720_500_000_000L

        // 1. Cheque double-clear guard
        val chequeId = chequeRepository.insert(
            ChequeEntity(
                sayadNumber = "1234567890123456",
                type = ChequeType.PAYABLE,
                amount = 1_500_000L,
                dueDate = now,
                partyName = "فروشگاه الف",
                bankName = "ملت"
            )
        )
        chequeRepository.clearChequeAndRegisterTransaction(chequeId, accMellatId, transactionRepository)
        assertEquals(8_500_000L, balanceOf(accMellatId))

        var secondClearRejected = false
        try {
            chequeRepository.clearChequeAndRegisterTransaction(chequeId, accMellatId, transactionRepository)
        } catch (e: FinancialValidationException) {
            secondClearRejected = true
        }
        assertTrue("Second clear of already-cleared cheque must fail", secondClearRejected)
        assertEquals(8_500_000L, balanceOf(accMellatId))

        // 2. Debt atomic settlement rollback on invalid account + double-settle guard
        val debtId = debtRepository.insertDebt(
            DebtEntity(personName = "حسین", type = DebtType.OWED_TO_ME, amount = 500_000L)
        )
        val savedDebt = database.debtDao().getByIdSync(debtId)!!

        // Invalid account -> must rollback so debt stays unsettled!
        var invalidDebtAccountRejected = false
        try {
            debtRepository.settleDebtWithOptionalTransaction(savedDebt, 99999L, transactionRepository)
        } catch (e: FinancialValidationException) {
            invalidDebtAccountRejected = true
        }
        assertTrue(invalidDebtAccountRejected)
        assertFalse("Debt must remain unsettled after failed transaction rollback", database.debtDao().getByIdSync(debtId)!!.isSettled)

        // Valid settlement succeeds once
        debtRepository.settleDebtWithOptionalTransaction(savedDebt, accSamanId, transactionRepository)
        assertTrue(database.debtDao().getByIdSync(debtId)!!.isSettled)
        assertEquals(5_500_000L, balanceOf(accSamanId))

        // Second settlement attempt rejected
        var secondDebtSettleRejected = false
        try {
            debtRepository.settleDebtWithOptionalTransaction(savedDebt, accSamanId, transactionRepository)
        } catch (e: FinancialValidationException) {
            secondDebtSettleRejected = true
        }
        assertTrue(secondDebtSettleRejected)
        assertEquals(5_500_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // 6. No Silent Account Substitution (Recurring & PreConfirm)
    // =========================================================================

    @Test
    fun `recurring execution never substitutes a different account or downgrades invalid transfer`() = runTest {
        val due = 1_720_600_000_000L

        // Create a recurring expense on accCashId, then delete accCashId? Since FK cascades, test a stale object whose accountId no longer exists
        val staleSourceRecurring = RecurringTransactionEntity(
            id = 501L,
            title = "اجاره با حساب حذف‌شده",
            type = TransactionType.EXPENSE,
            amount = 1_000_000L,
            accountId = 99999L, // does not exist
            categoryId = catExpenseId,
            period = RecurrencePeriod.MONTHLY,
            startDate = due,
            nextDueDate = due
        )
        var missingSourceRejected = false
        try {
            recurringRepository.executeRecurring(staleSourceRecurring, transactionRepository)
        } catch (e: FinancialValidationException) {
            missingSourceRejected = true
        }
        assertTrue("Missing source account must throw instead of substituting first account", missingSourceRejected)
        assertTrue(allTransactions().isEmpty())
        assertEquals(10_000_000L, balanceOf(accMellatId))

        // Recurring TRANSFER whose destination account is deleted (FK SET_NULL sets toAccountId = null)
        val transferRecurringId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "انتقال ماهانه پس‌انداز",
                type = TransactionType.TRANSFER,
                amount = 1_000_000L,
                accountId = accMellatId,
                toAccountId = accCashId,
                categoryId = null,
                period = RecurrencePeriod.MONTHLY,
                startDate = due,
                nextDueDate = due
            )
        )
        // Delete destination account -> FK SET_NULL turns toAccountId into null in DB
        database.accountDao().delete(database.accountDao().getAccountById(accCashId)!!)
        val brokenTransferRecurring = database.recurringDao().getByIdSync(transferRecurringId)!!
        assertNull(brokenTransferRecurring.toAccountId)

        var brokenTransferRejected = false
        try {
            recurringRepository.executeRecurring(brokenTransferRecurring, transactionRepository)
        } catch (e: FinancialValidationException) {
            brokenTransferRejected = true
        }
        assertTrue("Transfer with missing destination must be rejected, never saved with toAccountId=null", brokenTransferRejected)
        assertTrue(allTransactions().isEmpty())
        assertEquals(10_000_000L, balanceOf(accMellatId))

        // Valid recurring execution succeeds once and rejects duplicate execution for the same due date
        val validRecurringId = recurringRepository.insert(
            RecurringTransactionEntity(
                title = "قبض اینترنت",
                type = TransactionType.EXPENSE,
                amount = 200_000L,
                accountId = accMellatId,
                categoryId = catExpenseId,
                period = RecurrencePeriod.MONTHLY,
                startDate = due,
                nextDueDate = due
            )
        )
        val validRecurring = database.recurringDao().getByIdSync(validRecurringId)!!
        val firstId = recurringRepository.executeRecurring(validRecurring, transactionRepository)
        assertTrue(firstId > 0L)
        assertEquals(9_800_000L, balanceOf(accMellatId))

        // Executing again with stale snapshot for same dueDate returns -1L (duplicate guard)
        val secondId = recurringRepository.executeRecurring(validRecurring, transactionRepository)
        assertEquals(-1L, secondId)
        assertEquals(9_800_000L, balanceOf(accMellatId))
    }

    @Test
    fun `PreConfirmViewModel refuses silent account substitution when SMS bank is unmatched`() = runBlocking {
        val vm = PreConfirmViewModel(
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            addTransactionUseCase = addTransactionUseCase,
            groupExpenseRepository = groupExpenseRepository
        )

        val unmatchedSmsItem = ScannedSmsItem(
            id = "unmatched_1",
            parsedSms = ParsedSms(
                amount = 750_000L,
                transactionType = TransactionType.EXPENSE,
                date = 1_720_700_000_000L,
                bankName = "بانک ناشناس جدید",
                accountIdentifier = "9999",
                rawDescription = "خرید تست"
            ),
            rawText = "برداشت 750,000 ریال بانک ناشناس جدید 9999",
            smsHash = "hash_unmatched_1",
            date = 1_720_700_000_000L,
            isRegistered = false
        )

        vm.initFromItem(unmatchedSmsItem)
        // Wait briefly for viewModelScope coroutines to load accounts/categories
        val deadline = System.currentTimeMillis() + 3000L
        while (vm.uiState.value.accounts.isEmpty() && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(25L)
        }

        // Must NOT silently default to Mellat or Saman!
        assertNull("Unmatched SMS must leave selectedAccountId null", vm.uiState.value.selectedAccountId)

        // quickSaveTransaction must also refuse to save without an explicit valid account
        vm.quickSaveTransaction()
        assertFalse(vm.uiState.value.isSavedSuccess)
        assertNotNull("Refused quickSave must surface a validation error", vm.uiState.value.errorMessage)
        assertTrue(allTransactions().isEmpty())
        assertEquals(10_000_000L, balanceOf(accMellatId))
    }

    // =========================================================================
    // 7. Boundary Cases: Large Rial Amounts & Historical Date Boundaries
    // =========================================================================

    @Test
    fun `large Rial amounts and historical balance date boundaries compute without overflow or off-by-one`() = runTest {
        val t1 = 1_720_800_000_000L
        val t2 = t1 + 1_000L
        val largeIncome = 50_000_000_000_000L   // 50 trillion Rials (exceeds Int.MAX_VALUE)
        val largeTransfer = 20_000_000_000_000L // 20 trillion Rials

        assertTrue(
            addTransactionUseCase(
                TransactionEntity(
                    type = TransactionType.INCOME,
                    amount = largeIncome,
                    accountId = accMellatId,
                    categoryId = catIncomeId,
                    date = t1
                )
            ).isSuccess
        )
        assertTrue(
            addTransactionUseCase(
                TransactionEntity(
                    type = TransactionType.TRANSFER,
                    amount = largeTransfer,
                    accountId = accMellatId,
                    toAccountId = accSamanId,
                    date = t2
                )
            ).isSuccess
        )

        // Exact boundary checks: t1 - 1, t1, t2 - 1, t2
        assertEquals(10_000_000L, database.accountDao().calculateAppBalanceAtDate(accMellatId, t1 - 1L))
        assertEquals(10_000_000L + largeIncome, database.accountDao().calculateAppBalanceAtDate(accMellatId, t1))
        assertEquals(10_000_000L + largeIncome, database.accountDao().calculateAppBalanceAtDate(accMellatId, t2 - 1L))
        assertEquals(10_000_000L + largeIncome - largeTransfer, database.accountDao().calculateAppBalanceAtDate(accMellatId, t2))
        assertEquals(5_000_000L + largeTransfer, database.accountDao().calculateAppBalanceAtDate(accSamanId, t2))
        assertEquals(10_000_000L + largeIncome - largeTransfer, balanceOf(accMellatId))
        assertEquals(5_000_000L + largeTransfer, balanceOf(accSamanId))
    }

    @Test
    fun `savings deposit rolls back completely when account does not exist`() = runTest {
        val goalId = savingsGoalRepository.insert(
            SavingsGoalEntity(title = "صندوق اضطراری", targetAmount = 500_000L)
        )

        var rejected = false
        try {
            savingsGoalRepository.deposit(goalId, 500_000L, 99999L, transactionRepository)
        } catch (e: FinancialValidationException) {
            rejected = true
        }
        assertTrue(rejected)
        assertTrue(allTransactions().isEmpty())
        assertEquals(0L, database.savingsGoalDao().getNetAmountForGoal(goalId))
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)
    }
}
