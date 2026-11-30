package com.example.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.DebtRepository
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.data.repository.GroupExpenseRepository
import com.example.data.repository.SavingsGoalRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.TransactionValidator
import com.example.ui.screens.transactions.TransactionsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2FinancialDependencyIntegrityTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    private lateinit var database: FinTrackDatabase
    private lateinit var accountRepository: AccountRepository
    private lateinit var categoryRepository: CategoryRepository
    private lateinit var transactionRepository: TransactionRepository
    private lateinit var groupExpenseRepository: GroupExpenseRepository
    private lateinit var debtRepository: DebtRepository
    private lateinit var savingsGoalRepository: SavingsGoalRepository
    private lateinit var addTransactionUseCase: AddTransactionUseCase

    private var accMellatId: Long = 0L
    private var accSamanId: Long = 0L
    private var accBlueId: Long = 0L
    private var catFoodId: Long = 0L
    private var catFeeId: Long = 0L
    private var catSalaryId: Long = 0L
    private var catLendId: Long = 0L
    private var catBorrowId: Long = 0L

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        accountRepository = AccountRepository(database.accountDao())
        categoryRepository = CategoryRepository(database.categoryDao())
        transactionRepository = TransactionRepository(database.transactionDao(), database)
        groupExpenseRepository = GroupExpenseRepository(database)
        debtRepository = DebtRepository(database.debtDao(), database)
        savingsGoalRepository = SavingsGoalRepository(database.savingsGoalDao(), database)
        addTransactionUseCase = AddTransactionUseCase(
            transactionRepository = transactionRepository,
            categoryRepository = categoryRepository,
            debtRepository = debtRepository,
            groupExpenseRepository = groupExpenseRepository
        )

        accMellatId = database.accountDao().insert(
            AccountEntity(name = "ملت", type = AccountType.BANK, initialBalance = 10_000_000L, color = 1, icon = "bank")
        )
        accSamanId = database.accountDao().insert(
            AccountEntity(name = "سامان", type = AccountType.BANK, initialBalance = 5_000_000L, color = 2, icon = "bank")
        )
        accBlueId = database.accountDao().insert(
            AccountEntity(name = "بلو", type = AccountType.BANK, initialBalance = 2_000_000L, color = 3, icon = "bank")
        )

        catFoodId = database.categoryDao().insert(
            CategoryEntity(name = "خوراک", type = CategoryType.EXPENSE, color = 1, icon = "food")
        )
        catFeeId = database.categoryDao().insert(
            CategoryEntity(name = "کارمزد بانکی", type = CategoryType.EXPENSE, color = 2, icon = "fee")
        )
        catSalaryId = database.categoryDao().insert(
            CategoryEntity(name = "حقوق", type = CategoryType.INCOME, color = 3, icon = "salary")
        )
        catLendId = database.categoryDao().insert(
            CategoryEntity(name = "قرض دادن", type = CategoryType.EXPENSE, color = 4, icon = "lend")
        )
        catBorrowId = database.categoryDao().insert(
            CategoryEntity(name = "قرض گرفتن", type = CategoryType.INCOME, color = 5, icon = "borrow")
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    private suspend fun balanceOf(accountId: Long): Long {
        val list = database.accountDao().getAllWithBalance().first()
        return list.first { it.account.id == accountId }.currentBalance
    }

    private suspend fun allTransactions(): List<TransactionEntity> =
        database.transactionDao().getAll().first()

    private suspend fun allDebts(): List<DebtEntity> =
        database.debtDao().getAll().first()

    // =========================================================================
    // PART 1.1 — Transfer & Companion Fee Synchronization During Editing
    // =========================================================================

    @Test
    fun `editing transfer source dest amount date and smsHash synchronizes companion fee atomically`() = runTest {
        val t1 = 1_730_000_000_000L
        val t2 = 1_730_086_400_000L
        val inserted = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 1_000_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = t1,
                note = "انتقال اول",
                smsHash = "sms_tr_001"
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_200L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = t1,
                note = "کارمزد انتقال",
                smsHash = "sms_tr_001_fee"
            )
        ).getOrThrow()

        val originalTransfer = database.transactionDao().getByIdSync(inserted.transferId)!!
        val originalFee = database.transactionDao().getByIdSync(inserted.feeTransactionId!!)!!
        assertEquals(inserted.transferId, originalFee.linkedTransferId)
        assertEquals(8_992_800L, balanceOf(accMellatId))
        assertEquals(6_000_000L, balanceOf(accSamanId))

        // Change source -> Saman, destination -> Blue, amount -> 1_500_000, date -> t2, smsHash -> sms_tr_002
        transactionRepository.updateTransaction(
            originalTransfer.copy(
                accountId = accSamanId,
                toAccountId = accBlueId,
                amount = 1_500_000L,
                date = t2,
                smsHash = "sms_tr_002"
            )
        )

        val updatedFee = database.transactionDao().getByIdSync(originalFee.id)!!
        assertEquals(accSamanId, updatedFee.accountId)
        assertEquals(t2, updatedFee.date)
        assertEquals(7_200L, updatedFee.amount)
        assertEquals("sms_tr_002_fee", updatedFee.smsHash)
        assertEquals(originalTransfer.id, updatedFee.linkedTransferId)

        // Exact balances across all 3 accounts
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(3_492_800L, balanceOf(accSamanId))
        assertEquals(3_500_000L, balanceOf(accBlueId))

        // Removing smsHash clears companion fee's derived hash while preserving linkedTransferId
        val transferAfterEdit = database.transactionDao().getByIdSync(originalTransfer.id)!!
        transactionRepository.updateTransaction(transferAfterEdit.copy(smsHash = null))
        val feeAfterHashRemoval = database.transactionDao().getByIdSync(originalFee.id)!!
        assertNull(feeAfterHashRemoval.smsHash)
        assertEquals(originalTransfer.id, feeAfterHashRemoval.linkedTransferId)
    }

    @Test
    fun `converting transfer to expense deletes companion fee and keeps balances consistent`() = runTest {
        val now = 1_730_100_000_000L
        val inserted = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 500_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = now
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 6_000L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = now
            )
        ).getOrThrow()

        val transfer = database.transactionDao().getByIdSync(inserted.transferId)!!
        transactionRepository.updateTransaction(
            transfer.copy(
                type = TransactionType.EXPENSE,
                toAccountId = null,
                categoryId = catFoodId
            )
        )

        // Companion fee must be removed atomically
        assertNull(database.transactionDao().getByIdSync(inserted.feeTransactionId!!))
        assertEquals(1, allTransactions().size)
        assertEquals(9_500_000L, balanceOf(accMellatId))
        assertEquals(5_000_000L, balanceOf(accSamanId))
    }

    @Test
    fun `editing companion fee directly rejects invalid type or mismatched account`() = runTest {
        val now = 1_730_150_000_000L
        val inserted = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 400_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = now
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 5_000L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = now
            )
        ).getOrThrow()

        val fee = database.transactionDao().getByIdSync(inserted.feeTransactionId!!)!!

        // Changing fee account away from transfer source must fail
        var failedAccountChange = false
        try {
            transactionRepository.updateTransaction(fee.copy(accountId = accSamanId))
        } catch (_: FinancialValidationException) {
            failedAccountChange = true
        }
        assertTrue(failedAccountChange)

        // Changing fee type to INCOME must fail
        var failedTypeChange = false
        try {
            transactionRepository.updateTransaction(fee.copy(type = TransactionType.INCOME, categoryId = catSalaryId))
        } catch (_: FinancialValidationException) {
            failedTypeChange = true
        }
        assertTrue(failedTypeChange)

        // Valid fee amount edit succeeds and preserves linkedTransferId
        transactionRepository.updateTransaction(fee.copy(amount = 8_000L))
        val updatedFee = database.transactionDao().getByIdSync(fee.id)!!
        assertEquals(8_000L, updatedFee.amount)
        assertEquals(inserted.transferId, updatedFee.linkedTransferId)
    }

    @Test
    fun `converting normal transaction to transfer validates transfer rules and cleans up auto debt`() = runTest {
        val now = 1_730_200_000_000L
        val txId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 300_000L,
                accountId = accMellatId,
                categoryId = catLendId,
                date = now,
                note = "قرض به حامد"
            )
        ).getOrThrow()

        assertEquals(1, allDebts().size)

        val tx = database.transactionDao().getByIdSync(txId)!!
        // Invalid transfer (same source & destination) must fail and preserve auto-debt
        var rejected = false
        try {
            transactionRepository.updateTransaction(
                tx.copy(type = TransactionType.TRANSFER, toAccountId = accMellatId, categoryId = null)
            )
        } catch (_: FinancialValidationException) {
            rejected = true
        }
        assertTrue(rejected)
        assertEquals(1, allDebts().size)

        // Valid conversion to transfer removes the unsettled auto-debt atomically
        transactionRepository.updateTransaction(
            tx.copy(type = TransactionType.TRANSFER, toAccountId = accSamanId, categoryId = null)
        )
        assertEquals(0, allDebts().size)
        assertEquals(9_700_000L, balanceOf(accMellatId))
        assertEquals(5_300_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // PART 2 — Debt & Loan Full Lifecycle & Settlement Integrity
    // =========================================================================

    @Test
    fun `lending and borrowing transactions atomically create update and delete linked auto debts without affecting manual debts`() = runTest {
        val now = 1_730_300_000_000L
        // Manual debt must never be touched by transaction sync
        val manualDebtId = debtRepository.insertDebt(
            DebtEntity(personName = "مهدی", type = DebtType.OWED_TO_ME, amount = 250_000L, note = "دستی")
        )

        val lendTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catLendId,
                date = now,
                note = "قرض به سارا"
            )
        ).getOrThrow()

        val autoDebt = debtRepository.getBySourceTransactionId(lendTxId)
        assertNotNull(autoDebt)
        assertEquals("سارا", autoDebt!!.personName)
        assertEquals(DebtType.OWED_TO_ME, autoDebt.type)
        assertEquals(600_000L, autoDebt.amount)
        assertEquals(lendTxId, autoDebt.sourceTransactionId)

        // Edit lending tx amount, person, and switch to borrowing (INCOME + catBorrowId)
        val lendTx = database.transactionDao().getByIdSync(lendTxId)!!
        transactionRepository.updateTransaction(
            lendTx.copy(
                type = TransactionType.INCOME,
                amount = 900_000L,
                categoryId = catBorrowId,
                note = "قرض گرفتن از کاوه"
            )
        )

        val updatedAutoDebt = debtRepository.getBySourceTransactionId(lendTxId)!!
        assertEquals(autoDebt.id, updatedAutoDebt.id)
        assertEquals("کاوه", updatedAutoDebt.personName)
        assertEquals(DebtType.I_OWE, updatedAutoDebt.type)
        assertEquals(900_000L, updatedAutoDebt.amount)

        // Change category away from loan -> auto-debt removed, manual debt untouched
        val txAfterEdit = database.transactionDao().getByIdSync(lendTxId)!!
        transactionRepository.updateTransaction(txAfterEdit.copy(categoryId = catSalaryId))
        assertNull(debtRepository.getBySourceTransactionId(lendTxId))
        assertNotNull(database.debtDao().getByIdSync(manualDebtId))

        // Change category back to loan -> auto-debt recreated cleanly
        val txNonLoan = database.transactionDao().getByIdSync(lendTxId)!!
        transactionRepository.updateTransaction(txNonLoan.copy(categoryId = catBorrowId, note = "قرض از امیر"))
        val recreatedDebt = debtRepository.getBySourceTransactionId(lendTxId)
        assertNotNull(recreatedDebt)
        assertEquals("امیر", recreatedDebt!!.personName)

        // Deleting unsettled source transaction deletes linked auto-debt, manual debt untouched
        transactionRepository.deleteTransaction(database.transactionDao().getByIdSync(lendTxId)!!)
        assertNull(debtRepository.getBySourceTransactionId(lendTxId))
        assertEquals(1, allDebts().size)
        assertEquals(manualDebtId, allDebts().single().id)
    }

    @Test
    fun `already settled auto debt blocks destructive edit or deletion of source transaction until unsettled`() = runTest {
        val now = 1_730_400_000_000L
        val lendTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 750_000L,
                accountId = accMellatId,
                categoryId = catLendId,
                date = now,
                note = "قرض به نیما"
            )
        ).getOrThrow()

        val autoDebt = debtRepository.getBySourceTransactionId(lendTxId)!!
        val settlementTxId = debtRepository.settleDebtWithOptionalTransaction(
            debt = autoDebt,
            accountId = accSamanId,
            transactionRepository = transactionRepository
        )
        assertNotNull(settlementTxId)
        val settledDebt = database.debtDao().getByIdSync(autoDebt.id)!!
        assertTrue(settledDebt.isSettled)
        assertEquals(settlementTxId, settledDebt.settlementTransactionId)
        assertEquals(5_750_000L, balanceOf(accSamanId))

        // Attempting to change source tx amount while debt is settled must fail
        val sourceTx = database.transactionDao().getByIdSync(lendTxId)!!
        var blockedEdit = false
        try {
            transactionRepository.updateTransaction(sourceTx.copy(amount = 500_000L))
        } catch (_: FinancialValidationException) {
            blockedEdit = true
        }
        assertTrue(blockedEdit)

        // Attempting to delete source tx while debt is settled must fail
        var blockedDelete = false
        try {
            transactionRepository.deleteTransaction(sourceTx)
        } catch (_: FinancialValidationException) {
            blockedDelete = true
        }
        assertTrue(blockedDelete)
        assertNotNull(database.transactionDao().getByIdSync(lendTxId))

        // Unsettling debt atomically deletes its linked settlement tx and unlocks source tx deletion
        val deletedSettlement = debtRepository.unsettleDebt(autoDebt.id)
        assertTrue(deletedSettlement)
        assertNull(database.transactionDao().getByIdSync(settlementTxId!!))
        assertEquals(5_000_000L, balanceOf(accSamanId))

        val unsettledDebt = database.debtDao().getByIdSync(autoDebt.id)!!
        assertFalse(unsettledDebt.isSettled)
        assertNull(unsettledDebt.settlementTransactionId)

        // Now source tx can be deleted cleanly along with its unsettled auto-debt
        transactionRepository.deleteTransaction(sourceTx)
        assertNull(database.transactionDao().getByIdSync(lendTxId))
        assertNull(database.debtDao().getByIdSync(autoDebt.id))
    }

    @Test
    fun `editing or deleting debt settlement transaction reconciles debt and prevents concurrent double settlement`() = runTest {
        val debtId = debtRepository.insertDebt(
            DebtEntity(personName = "پویا", type = DebtType.I_OWE, amount = 400_000L)
        )
        val debt = database.debtDao().getByIdSync(debtId)!!

        // Concurrent settlement attempts: exactly ONE succeeds
        val results = (1..5).map {
            async(Dispatchers.IO) {
                runCatching {
                    debtRepository.settleDebtWithOptionalTransaction(
                        debt = debt,
                        accountId = accMellatId,
                        transactionRepository = transactionRepository
                    )
                }
            }
        }.awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(4, results.count { it.isFailure })
        assertEquals(9_600_000L, balanceOf(accMellatId))

        val settlementTxId = results.first { it.isSuccess }.getOrThrow()!!
        val settledDebt = database.debtDao().getByIdSync(debtId)!!
        assertTrue(settledDebt.isSettled)
        assertEquals(settlementTxId, settledDebt.settlementTransactionId)

        // Editing settlement transaction amount so it no longer matches debt atomically unsettles debt
        val settlementTx = database.transactionDao().getByIdSync(settlementTxId)!!
        transactionRepository.updateTransaction(settlementTx.copy(amount = 350_000L))
        val afterAmountMismatch = database.debtDao().getByIdSync(debtId)!!
        assertFalse(afterAmountMismatch.isSettled)
        assertNull(afterAmountMismatch.settlementTransactionId)

        // Re-settle without transaction (manual settlement) -> no tx created, balance unchanged
        val manualTxId = debtRepository.settleDebtWithOptionalTransaction(
            debt = afterAmountMismatch,
            accountId = null,
            transactionRepository = transactionRepository
        )
        assertNull(manualTxId)
        val manualSettled = database.debtDao().getByIdSync(debtId)!!
        assertTrue(manualSettled.isSettled)
        assertNull(manualSettled.settlementTransactionId)
        assertEquals(9_650_000L, balanceOf(accMellatId))
    }

    // =========================================================================
    // PART 3 — Group Expense Validation, Safe Editing & Settlement Lifecycle
    // =========================================================================

    @Test
    fun `group expense rejects duplicate participants and calculates exact Rial equal shares`() = runTest {
        val now = 1_730_500_000_000L
        // Duplicate participant names (case/whitespace insensitive) must fail
        val dupResult = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now
            ),
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("علی" to 200_000L, " علی " to 200_000L)
        )
        assertTrue(dupResult.isFailure)
        assertTrue(dupResult.exceptionOrNull() is FinancialValidationException)
        assertEquals(0, allTransactions().size)

        // Equal share rounding check for non-divisible amount (100_000 / 3 people = 33_333 rem 1)
        val equalShares = TransactionValidator.calculateEqualShareAmounts(friendCount = 2, totalAmount = 100_000L)
        assertEquals(listOf(33_334L, 33_333L), equalShares)
        val personalShare = TransactionValidator.calculatePersonalShare(100_000L, equalShares)
        assertEquals(33_333L, personalShare)
        assertEquals(100_000L, equalShares.sum() + personalShare)
    }

    @Test
    fun `editing group expense preserves unchanged settled shares and reverses settlement when amount changes or participant removed`() = runTest {
        val now = 1_730_600_000_000L
        val created = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 900_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "رستوران"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("علی" to 300_000L, "رضا" to 300_000L)
        ).getOrThrow()

        val initialShares = database.groupExpenseDao().getByTransactionId(created.transactionId)!!.shares
        val aliShare = initialShares.first { it.personName == "علی" }
        val rezaShare = initialShares.first { it.personName == "رضا" }

        // Settle both Ali and Reza with income transactions into Saman
        groupExpenseRepository.settleShare(aliShare.id, incomeAccountId = accSamanId, categoryId = catSalaryId)
        groupExpenseRepository.settleShare(rezaShare.id, incomeAccountId = accSamanId, categoryId = catSalaryId)
        assertEquals(5_600_000L, balanceOf(accSamanId))

        val aliSettledTxId = database.groupExpenseDao().getShareById(aliShare.id)!!.settledTransactionId!!
        val rezaSettledTxId = database.groupExpenseDao().getShareById(rezaShare.id)!!.settledTransactionId!!

        // Edit group expense: keep Ali at 300_000 (unchanged), change Reza to 350_000, add Sara 100_000
        val parentTx = database.transactionDao().getByIdSync(created.transactionId)!!
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = parentTx.copy(amount = 950_000L),
            isGroupExpense = true,
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("علی" to 300_000L, "رضا" to 350_000L, "سارا" to 100_000L)
        )

        val updatedShares = database.groupExpenseDao().getByTransactionId(created.transactionId)!!.shares
        val newAli = updatedShares.first { it.personName == "علی" }
        val newReza = updatedShares.first { it.personName == "رضا" }
        val newSara = updatedShares.first { it.personName == "سارا" }

        // Ali unchanged -> settlement preserved
        assertTrue(newAli.isSettled)
        assertEquals(aliSettledTxId, newAli.settledTransactionId)
        assertNotNull(database.transactionDao().getByIdSync(aliSettledTxId))

        // Reza amount changed -> unsettled & old settlement tx deleted (no orphan!)
        assertFalse(newReza.isSettled)
        assertNull(newReza.settledTransactionId)
        assertNull(database.transactionDao().getByIdSync(rezaSettledTxId))

        // Sara new -> unsettled
        assertFalse(newSara.isSettled)
        assertEquals(5_300_000L, balanceOf(accSamanId))

        // Now remove Ali (who is settled) -> Ali's settlement tx must ALSO be deleted (no orphan!)
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = database.transactionDao().getByIdSync(created.transactionId)!!,
            isGroupExpense = true,
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("رضا" to 350_000L)
        )
        assertNull(database.transactionDao().getByIdSync(aliSettledTxId))
        assertEquals(5_000_000L, balanceOf(accSamanId))
    }

    @Test
    fun `group settlement prevents cross-person misuse over-settlement and merges partial shares on unsettle`() = runTest {
        val now = 1_730_700_000_000L
        val exp1 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "کافه"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("آرش" to 200_000L, "بهرام" to 200_000L)
        ).getOrThrow()

        val exp2 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 10_000L,
                note = "سینما"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("آرش" to 200_000L)
        ).getOrThrow()

        val shares1 = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares
        val arashShare1 = shares1.first { it.personName == "آرش" }
        val bahramShare1 = shares1.first { it.personName == "بهرام" }
        val arashShare2 = database.groupExpenseDao().getByTransactionId(exp2.transactionId)!!.shares.single()

        // Mixed-person settleMultipleShares must be rejected
        var rejectedMixed = false
        try {
            groupExpenseRepository.settleMultipleShares(
                shareIds = listOf(arashShare1.id, bahramShare1.id),
                totalAmount = 400_000L,
                incomeAccountId = accSamanId
            )
        } catch (_: FinancialValidationException) {
            rejectedMixed = true
        }
        assertTrue(rejectedMixed)

        // Mismatched totalAmount on settleMultipleShares must be rejected
        var rejectedMismatch = false
        try {
            groupExpenseRepository.settleMultipleShares(
                shareIds = listOf(arashShare1.id, arashShare2.id),
                totalAmount = 300_000L,
                incomeAccountId = accSamanId
            )
        } catch (_: FinancialValidationException) {
            rejectedMismatch = true
        }
        assertTrue(rejectedMismatch)

        // Over-settlement on partial share must be rejected
        var rejectedOverPartial = false
        try {
            groupExpenseRepository.settlePartialShare(
                shareId = bahramShare1.id,
                settleAmount = 250_000L,
                incomeAccountId = accSamanId
            )
        } catch (_: FinancialValidationException) {
            rejectedOverPartial = true
        }
        assertTrue(rejectedOverPartial)

        // Valid partial settlement (80_000 of 200_000) splits into 120_000 open + 80_000 settled
        groupExpenseRepository.settlePartialShare(
            shareId = bahramShare1.id,
            settleAmount = 80_000L,
            incomeAccountId = accSamanId,
            categoryId = catSalaryId
        )
        assertEquals(5_080_000L, balanceOf(accSamanId))
        val bahramRows = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares
            .filter { it.personName == "بهرام" }
        assertEquals(2, bahramRows.size)
        val settledBahram = bahramRows.first { it.isSettled }
        assertEquals(80_000L, settledBahram.amount)

        // Unsettling partial share removes income tx AND merges Bahram back into 1 single 200_000 open share!
        groupExpenseRepository.unsettleShare(settledBahram.id)
        assertEquals(5_000_000L, balanceOf(accSamanId))
        val bahramAfterUnsettle = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares
            .filter { it.personName == "بهرام" }
        assertEquals(1, bahramAfterUnsettle.size)
        assertEquals(200_000L, bahramAfterUnsettle.single().amount)
        assertFalse(bahramAfterUnsettle.single().isSettled)

        // Combined settlement across exp1 + exp2 for Arash -> blocks removing Arash from exp1 without unsettling first
        groupExpenseRepository.settleMultipleShares(
            shareIds = listOf(arashShare1.id, arashShare2.id),
            totalAmount = 400_000L,
            incomeAccountId = accSamanId,
            categoryId = catSalaryId
        )
        assertEquals(5_400_000L, balanceOf(accSamanId))

        var blockedCrossExpenseEdit = false
        try {
            val exp1Tx = database.transactionDao().getByIdSync(exp1.transactionId)!!
            transactionRepository.updateTransactionWithGroupExpense(
                transaction = exp1Tx,
                isGroupExpense = true,
                shareMode = GroupExpenseShareMode.CUSTOM,
                shares = listOf("بهرام" to 200_000L) // trying to drop settled Arash while shared with exp2
            )
        } catch (_: FinancialValidationException) {
            blockedCrossExpenseEdit = true
        }
        assertTrue(blockedCrossExpenseEdit)
        assertEquals(5_400_000L, balanceOf(accSamanId))

        // Editing the settlement transaction's amount unsettles BOTH linked shares atomically
        val combinedTxId = database.groupExpenseDao().getShareById(arashShare1.id)!!.settledTransactionId!!
        val combinedTx = database.transactionDao().getByIdSync(combinedTxId)!!
        transactionRepository.updateTransaction(combinedTx.copy(amount = 350_000L))
        assertFalse(database.groupExpenseDao().getShareById(arashShare1.id)!!.isSettled)
        assertFalse(database.groupExpenseDao().getShareById(arashShare2.id)!!.isSettled)
    }

    // =========================================================================
    // PART 1.2 — Complete Reversible Transaction Deletion & Undo
    // =========================================================================

    @Test
    fun `delete and undo restores transfer with companion fee and rejects duplicate undo`() = runTest {
        val now = 1_730_800_000_000L
        val inserted = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 1_200_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = now,
                smsHash = "undo_tr_1"
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_500L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = now,
                smsHash = "undo_tr_1_fee"
            )
        ).getOrThrow()

        assertEquals(8_792_500L, balanceOf(accMellatId))
        assertEquals(6_200_000L, balanceOf(accSamanId))

        val transfer = database.transactionDao().getByIdSync(inserted.transferId)!!
        val snapshot = transactionRepository.deleteTransactionWithSnapshot(transfer)!!
        assertEquals(1, snapshot.companionTransferFees.size)
        assertEquals(0, allTransactions().size)
        assertEquals(10_000_000L, balanceOf(accMellatId))
        assertEquals(5_000_000L, balanceOf(accSamanId))

        // First undo restores BOTH transfer and fee with exact original linkage & balances
        transactionRepository.restoreDeletedTransaction(snapshot)
        assertEquals(2, allTransactions().size)
        assertEquals(8_792_500L, balanceOf(accMellatId))
        assertEquals(6_200_000L, balanceOf(accSamanId))
        val restoredFee = database.transactionDao().getLinkedTransferFees(inserted.transferId).single()
        assertEquals(7_500L, restoredFee.amount)
        assertEquals(inserted.transferId, restoredFee.linkedTransferId)

        // Second undo on same snapshot must fail cleanly (no duplicates!)
        var duplicateUndoBlocked = false
        try {
            transactionRepository.restoreDeletedTransaction(snapshot)
        } catch (_: FinancialValidationException) {
            duplicateUndoBlocked = true
        }
        assertTrue(duplicateUndoBlocked)
        assertEquals(2, allTransactions().size)
    }

    @Test
    fun `delete and undo restores savings goal entry and completion status`() = runTest {
        val now = 1_730_850_000_000L
        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "سفر", targetAmount = 1_000_000L, color = 1, icon = "flight")
        )
        savingsGoalRepository.deposit(
            goalId = goalId,
            amount = 1_000_000L,
            accountId = accMellatId,
            transactionRepository = transactionRepository
        )
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)

        val depositTx = allTransactions().single()
        val snapshot = transactionRepository.deleteTransactionWithSnapshot(depositTx)!!
        assertFalse(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)
        assertEquals(0L, database.savingsGoalDao().getNetAmountForGoal(goalId))

        transactionRepository.restoreDeletedTransaction(snapshot)
        assertTrue(database.savingsGoalDao().getGoalByIdSync(goalId)!!.isCompleted)
        assertEquals(1_000_000L, database.savingsGoalDao().getNetAmountForGoal(goalId))
        assertEquals(9_000_000L, balanceOf(accMellatId))
    }

    @Test
    fun `delete and undo restores group expense shares auto debt and settlement links cleanly`() = runTest {
        val now = 1_730_900_000_000L
        // 1. Lending tx + auto-debt -> delete -> undo -> both restored!
        val lendTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = accMellatId,
                categoryId = catLendId,
                date = now,
                note = "قرض به کیان"
            )
        ).getOrThrow()

        val lendSnapshot = transactionRepository.deleteTransactionWithSnapshot(
            database.transactionDao().getByIdSync(lendTxId)!!
        )!!
        assertNull(debtRepository.getBySourceTransactionId(lendTxId))

        transactionRepository.restoreDeletedTransaction(lendSnapshot)
        val restoredAutoDebt = debtRepository.getBySourceTransactionId(lendTxId)
        assertNotNull(restoredAutoDebt)
        assertEquals("کیان", restoredAutoDebt!!.personName)
        assertEquals(500_000L, restoredAutoDebt.amount)

        // 2. Debt settlement tx -> delete (unsettles debt) -> undo (re-settles debt with link!)
        val debtSettlementTxId = debtRepository.settleDebtWithOptionalTransaction(
            debt = restoredAutoDebt,
            accountId = accSamanId,
            transactionRepository = transactionRepository
        )!!
        val debtSettleSnapshot = transactionRepository.deleteTransactionWithSnapshot(
            database.transactionDao().getByIdSync(debtSettlementTxId)!!
        )!!
        assertFalse(database.debtDao().getByIdSync(restoredAutoDebt.id)!!.isSettled)

        transactionRepository.restoreDeletedTransaction(debtSettleSnapshot)
        val reSettledDebt = database.debtDao().getByIdSync(restoredAutoDebt.id)!!
        assertTrue(reSettledDebt.isSettled)
        assertEquals(debtSettlementTxId, reSettledDebt.settlementTransactionId)

        // 3. Group expense with settled share -> delete settlement tx -> undo -> share re-settled!
        val groupCreated = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 5_000L,
                note = "ناهار تیم"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("نیلوفر" to 300_000L)
        ).getOrThrow()
        val share = database.groupExpenseDao().getByTransactionId(groupCreated.transactionId)!!.shares.single()
        groupExpenseRepository.settleShare(share.id, incomeAccountId = accSamanId, categoryId = catSalaryId)
        val groupSettleTxId = database.groupExpenseDao().getShareById(share.id)!!.settledTransactionId!!

        val groupSettleSnap = transactionRepository.deleteTransactionWithSnapshot(
            database.transactionDao().getByIdSync(groupSettleTxId)!!
        )!!
        assertFalse(database.groupExpenseDao().getShareById(share.id)!!.isSettled)

        transactionRepository.restoreDeletedTransaction(groupSettleSnap)
        val shareRestored = database.groupExpenseDao().getShareById(share.id)!!
        assertTrue(shareRestored.isSettled)
        assertEquals(groupSettleTxId, shareRestored.settledTransactionId)

        // 4. Delete parent group expense -> undo -> group expense + shares + settlement link restored!
        val parentSnap = transactionRepository.deleteTransactionWithSnapshot(
            database.transactionDao().getByIdSync(groupCreated.transactionId)!!
        )!!
        assertNull(database.groupExpenseDao().getByTransactionId(groupCreated.transactionId))

        transactionRepository.restoreDeletedTransaction(parentSnap)
        val restoredGroup = database.groupExpenseDao().getByTransactionId(groupCreated.transactionId)!!
        assertEquals(1, restoredGroup.shares.size)
        assertTrue(restoredGroup.shares.single().isSettled)
        assertEquals(groupSettleTxId, restoredGroup.shares.single().settledTransactionId)
    }

    @Test
    fun `TransactionsViewModel delete and repeated undo is race-safe and never duplicates`() = runTest {
        val now = 1_730_950_000_000L
        val txId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 200_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "خرید"
            )
        ).getOrThrow()

        val vm = TransactionsViewModel(transactionRepository, accountRepository, categoryRepository)
        val tx = database.transactionDao().getByIdSync(txId)!!

        vm.deleteTransaction(tx)
        // Wait for Room's background transaction executor to finish the delete
        val deleteDeadline = System.currentTimeMillis() + 3_000L
        while (!vm.hasPendingUndoSnapshot() && System.currentTimeMillis() < deleteDeadline) {
            Thread.sleep(10)
        }
        assertEquals(0, allTransactions().size)

        // Rapid repeated undo calls must restore at most ONCE
        vm.undoDelete()
        vm.undoDelete()
        vm.undoDelete()
        val undoDeadline = System.currentTimeMillis() + 3_000L
        while (vm.hasPendingUndoSnapshot() && System.currentTimeMillis() < undoDeadline) {
            Thread.sleep(10)
        }

        assertEquals(1, allTransactions().size)
        assertEquals(9_800_000L, balanceOf(accMellatId))
    }
}
