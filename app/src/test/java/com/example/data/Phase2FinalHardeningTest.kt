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
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.SavingsGoalEntryEntity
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
import com.example.ui.screens.transactions.TransactionsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 2 Final Hardening regression suite backed by a real in-memory Room [FinTrackDatabase]
 * (real SQLite foreign keys, cascades, indices, and transactions):
 * - Group expense settlement transaction ownership (external vs settlement-owned)
 * - Exact settlement amount validation (single, multiple, partial, SMS income)
 * - Cross-expense shared settlement protection
 * - Protection of unrelated savings entries and debt relationships during settlement cleanup/delete
 * - Reliable Undo retry on transient failures, coroutine cancellation, conflict preservation,
 *   snapshot consumption on success, and concurrent/repeated duplicate prevention.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2FinalHardeningTest {

    private lateinit var database: FinTrackDatabase
    private lateinit var transactionRepository: TransactionRepository
    private lateinit var accountRepository: AccountRepository
    private lateinit var categoryRepository: CategoryRepository
    private lateinit var groupExpenseRepository: GroupExpenseRepository
    private lateinit var debtRepository: DebtRepository
    private lateinit var savingsGoalRepository: SavingsGoalRepository
    private lateinit var addTransactionUseCase: AddTransactionUseCase

    private var accMellatId: Long = 0L
    private var accSamanId: Long = 0L
    private var catFoodId: Long = 0L
    private var catIncomeId: Long = 0L
    private var catFeeId: Long = 0L

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        transactionRepository = TransactionRepository(database.transactionDao(), database)
        accountRepository = AccountRepository(database.accountDao())
        categoryRepository = CategoryRepository(database.categoryDao())
        groupExpenseRepository = GroupExpenseRepository(database)
        debtRepository = DebtRepository(database.debtDao(), database)
        savingsGoalRepository = SavingsGoalRepository(database.savingsGoalDao(), database)
        addTransactionUseCase = AddTransactionUseCase(
            transactionRepository = transactionRepository,
            groupExpenseRepository = groupExpenseRepository,
            debtRepository = debtRepository,
            categoryRepository = categoryRepository
        )

        accMellatId = database.accountDao().insert(
            AccountEntity(name = "بانک ملت", type = AccountType.BANK, initialBalance = 10_000_000L, color = 1, icon = "bank")
        )
        accSamanId = database.accountDao().insert(
            AccountEntity(name = "بانک سامان", type = AccountType.BANK, initialBalance = 5_000_000L, color = 2, icon = "bank")
        )
        catFoodId = database.categoryDao().insert(
            CategoryEntity(name = "خوراک", type = CategoryType.EXPENSE, color = 1, icon = "food")
        )
        catIncomeId = database.categoryDao().insert(
            CategoryEntity(name = "درآمد", type = CategoryType.INCOME, color = 2, icon = "income")
        )
        catFeeId = database.categoryDao().insert(
            CategoryEntity(name = "کارمزد", type = CategoryType.EXPENSE, color = 3, icon = "fee")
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

    // =========================================================================
    // 1. Linking an existing income tx and editing share must NOT delete it
    // =========================================================================

    @Test
    fun `1 linking existing income tx to group share and editing share must not delete external income tx`() = runTest {
        val now = 1_733_000_000_000L
        val externalIncomeId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 300_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now,
                note = "واریز مستقل کاربر"
            )
        ).getOrThrow()
        assertEquals(5_300_000L, balanceOf(accSamanId))

        val created = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 1_000L,
                note = "شام تیم"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("علی" to 300_000L)
        ).getOrThrow()

        val aliShare = database.groupExpenseDao().getByTransactionId(created.transactionId)!!.shares.single()
        groupExpenseRepository.settleShareWithTransactionId(aliShare.id, externalIncomeId)

        val settledShare = database.groupExpenseDao().getShareById(aliShare.id)!!
        assertTrue(settledShare.isSettled)
        assertEquals(externalIncomeId, settledShare.settledTransactionId)
        assertFalse(settledShare.settlementTransactionOwned)

        // Edit Ali's share amount -> share reopens, external income tx MUST remain untouched!
        val parentTx = database.transactionDao().getByIdSync(created.transactionId)!!
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = parentTx,
            isGroupExpense = true,
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("علی" to 350_000L)
        )

        val externalStillExists = database.transactionDao().getByIdSync(externalIncomeId)
        assertNotNull("Pre-existing user income tx MUST NOT be deleted when share amount changes", externalStillExists)
        assertEquals(300_000L, externalStillExists!!.amount)
        assertEquals(5_300_000L, balanceOf(accSamanId))

        val reopenedAli = database.groupExpenseDao().getByTransactionId(created.transactionId)!!.shares.single()
        assertFalse(reopenedAli.isSettled)
        assertNull(reopenedAli.settledTransactionId)
        assertEquals(350_000L, reopenedAli.amount)

        // Link a second external income tx (350k), then rename/remove participant & unsettle -> MUST NOT delete!
        val externalIncome2Id = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 350_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 2_000L,
                note = "واریز مستقل ۲"
            )
        ).getOrThrow()
        groupExpenseRepository.settleShareWithTransactionId(reopenedAli.id, externalIncome2Id)
        groupExpenseRepository.unsettleShare(reopenedAli.id)

        assertNotNull("Unsettling external tx reference MUST NOT delete external income tx", database.transactionDao().getByIdSync(externalIncome2Id))
        assertFalse(database.groupExpenseDao().getShareById(reopenedAli.id)!!.isSettled)

        // Re-link and rename participant -> externalIncome2Id MUST STILL survive!
        groupExpenseRepository.settleShareWithTransactionId(reopenedAli.id, externalIncome2Id)
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = parentTx,
            isGroupExpense = true,
            shareMode = GroupExpenseShareMode.CUSTOM,
            shares = listOf("رضا" to 350_000L)
        )
        assertNotNull("Renaming participant MUST NOT delete external income tx", database.transactionDao().getByIdSync(externalIncome2Id))
        assertEquals(5_650_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // 2. Removing a group expense with external settlement ref must NOT delete it
    // =========================================================================

    @Test
    fun `2 removing group expense with external or SMS settlement reference must not delete external tx`() = runTest {
        val now = 1_733_050_000_000L
        val externalIncomeId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 250_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now,
                note = "واریز قبلی"
            )
        ).getOrThrow()

        val exp1 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 1_000L,
                note = "ناهار"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("سارا" to 250_000L)
        ).getOrThrow()
        val saraShare = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares.single()
        groupExpenseRepository.settleShareWithTransactionId(saraShare.id, externalIncomeId)

        // Disable group expense completely via updateTransactionWithGroupExpense(isGroupExpense = false)
        val exp1Tx = database.transactionDao().getByIdSync(exp1.transactionId)!!
        transactionRepository.updateTransactionWithGroupExpense(
            transaction = exp1Tx,
            isGroupExpense = false,
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = emptyList()
        )
        assertNull(database.groupExpenseDao().getByTransactionId(exp1.transactionId))
        assertNotNull("Disabling group expense MUST NOT delete external tx", database.transactionDao().getByIdSync(externalIncomeId))
        assertEquals(5_250_000L, balanceOf(accSamanId))

        // Also verify SMS-supplied settleShareWithIncomeTransaction is treated as external (non-owned)
        val exp2 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 2_000L,
                note = "کافه"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("مریم" to 200_000L)
        ).getOrThrow()
        val maryamShare = database.groupExpenseDao().getByTransactionId(exp2.transactionId)!!.shares.single()
        val smsIncomeId = groupExpenseRepository.settleShareWithIncomeTransaction(
            shareId = maryamShare.id,
            incomeTransaction = TransactionEntity(
                type = TransactionType.INCOME,
                amount = 200_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 3_000L,
                note = "واریز پیامکی بانک",
                smsHash = "bank_sms_income_hash_1"
            )
        )
        assertFalse(database.groupExpenseDao().getShareById(maryamShare.id)!!.settlementTransactionOwned)

        // Remove group expense via deleteGroupExpenseByTransaction -> SMS income tx MUST remain!
        groupExpenseRepository.deleteGroupExpenseByTransaction(exp2.transactionId)
        assertNull(database.groupExpenseDao().getByTransactionId(exp2.transactionId))
        assertNotNull("Removing group expense MUST NOT delete SMS-backed income tx", database.transactionDao().getByIdSync(smsIncomeId))
        assertEquals(5_450_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // 3 & 4. Invalid settlement amounts & mismatched single-share refs rejected
    // =========================================================================

    @Test
    fun `3 and 4 invalid settlement amounts mismatched single share and incompatible reuse are rejected`() = runTest {
        val now = 1_733_100_000_000L
        val exp = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "رستوران"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("امیر" to 200_000L, "نیما" to 200_000L)
        ).getOrThrow()

        val shares = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares
        val amirShare = shares.first { it.personName == "امیر" }
        val nimaShare = shares.first { it.personName == "نیما" }

        // Mismatched existing INCOME tx (150k != 200k) MUST be rejected
        val wrongAmountIncomeId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 150_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 1_000L,
                note = "واریز کمتر"
            )
        ).getOrThrow()

        assertThrowsValidation {
            groupExpenseRepository.settleShareWithTransactionId(amirShare.id, wrongAmountIncomeId)
        }
        assertFalse(database.groupExpenseDao().getShareById(amirShare.id)!!.isSettled)

        // Mismatched settleShareWithIncomeTransaction (210k != 200k) MUST be rejected
        assertThrowsValidation {
            groupExpenseRepository.settleShareWithIncomeTransaction(
                shareId = amirShare.id,
                incomeTransaction = TransactionEntity(
                    type = TransactionType.INCOME,
                    amount = 210_000L,
                    accountId = accSamanId,
                    categoryId = catIncomeId,
                    date = now + 2_000L,
                    note = "مبلغ نادرست"
                )
            )
        }

        // Zero and negative amounts MUST be rejected
        assertThrowsValidation {
            groupExpenseRepository.settleShareWithIncomeTransaction(
                shareId = amirShare.id,
                incomeTransaction = TransactionEntity(
                    type = TransactionType.INCOME,
                    amount = 0L,
                    accountId = accSamanId,
                    date = now + 2_000L
                )
            )
        }
        assertThrowsValidation {
            groupExpenseRepository.settlePartialShare(amirShare.id, -50_000L, incomeAccountId = accSamanId)
        }
        assertThrowsValidation {
            groupExpenseRepository.settlePartialShare(amirShare.id, 0L, incomeAccountId = accSamanId)
        }

        // Non-INCOME transaction MUST be rejected
        val expenseTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 200_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 3_000L,
                note = "خرید عادی"
            )
        ).getOrThrow()
        assertThrowsValidation {
            groupExpenseRepository.settleShareWithTransactionId(amirShare.id, expenseTxId)
        }

        // Exact-amount existing INCOME tx succeeds for Amir, then CANNOT be reused for Nima OR Amir again
        val exactIncomeId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 200_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 4_000L,
                note = "واریز دقیق امیر"
            )
        ).getOrThrow()
        groupExpenseRepository.settleShareWithTransactionId(amirShare.id, exactIncomeId)
        assertTrue(database.groupExpenseDao().getShareById(amirShare.id)!!.isSettled)

        // Already settled share MUST reject second settlement
        assertThrowsValidation {
            groupExpenseRepository.settleShare(amirShare.id, incomeAccountId = accSamanId)
        }
        // Already linked tx MUST reject reuse on Nima's share
        assertThrowsValidation {
            groupExpenseRepository.settleShareWithTransactionId(nimaShare.id, exactIncomeId)
        }

        // Transaction already used to settle a Debt MUST reject reuse on Nima's group share
        val debtId = debtRepository.insertDebt(
            DebtEntity(personName = "کاوه", type = DebtType.OWED_TO_ME, amount = 200_000L)
        )
        val debtObj = database.debtDao().getByIdSync(debtId)!!
        val debtSettleTxId = debtRepository.settleDebtWithOptionalTransaction(
            debt = debtObj,
            accountId = accSamanId,
            transactionRepository = transactionRepository
        )!!
        assertThrowsValidation {
            groupExpenseRepository.settleShareWithTransactionId(nimaShare.id, debtSettleTxId)
        }
    }

    // =========================================================================
    // 5. Multiple-share settlement validates exact aggregate amount atomically
    // =========================================================================

    @Test
    fun `5 multiple share settlement validates exact aggregate amount rejects duplicates and updates atomically`() = runTest {
        val now = 1_733_150_000_000L
        val exp1 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "شام ۱"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("پویا" to 200_000L)
        ).getOrThrow()

        val exp2 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 1_000L,
                note = "شام ۲"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("پویا" to 300_000L)
        ).getOrThrow()

        val s1 = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares.single()
        val s2 = database.groupExpenseDao().getByTransactionId(exp2.transactionId)!!.shares.single()

        // Duplicate share IDs rejected
        assertThrowsValidation {
            groupExpenseRepository.settleMultipleShares(
                shareIds = listOf(s1.id, s1.id),
                totalAmount = 400_000L,
                incomeAccountId = accSamanId
            )
        }

        // Wrong aggregate totalAmount rejected
        assertThrowsValidation {
            groupExpenseRepository.settleMultipleShares(
                shareIds = listOf(s1.id, s2.id),
                totalAmount = 450_000L,
                incomeAccountId = accSamanId
            )
        }

        // Existing tx with wrong aggregate amount (400k != 500k) rejected atomically (neither share settled!)
        val wrongAggTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 400_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 2_000L,
                note = "واریز ناقص"
            )
        ).getOrThrow()
        assertThrowsValidation {
            groupExpenseRepository.settleMultipleSharesWithTransactionId(listOf(s1.id, s2.id), wrongAggTxId)
        }
        assertFalse(database.groupExpenseDao().getShareById(s1.id)!!.isSettled)
        assertFalse(database.groupExpenseDao().getShareById(s2.id)!!.isSettled)

        // Exact aggregate existing tx (500k == 200k + 300k) succeeds atomically and marks non-owned
        val exactAggTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 500_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 3_000L,
                note = "واریز جمعی پویا"
            )
        ).getOrThrow()
        groupExpenseRepository.settleMultipleSharesWithTransactionId(listOf(s1.id, s2.id), exactAggTxId)

        val settledS1 = database.groupExpenseDao().getShareById(s1.id)!!
        val settledS2 = database.groupExpenseDao().getShareById(s2.id)!!
        assertTrue(settledS1.isSettled && settledS2.isSettled)
        assertEquals(exactAggTxId, settledS1.settledTransactionId)
        assertEquals(exactAggTxId, settledS2.settledTransactionId)
        assertFalse(settledS1.settlementTransactionOwned)
        assertFalse(settledS2.settlementTransactionOwned)
    }

    // =========================================================================
    // 6. Partial settlement preserves exact open/settled & clean direct delete + Undo
    // =========================================================================

    @Test
    fun `6 partial settlement preserves open and settled amounts and direct delete plus undo stays exact`() = runTest {
        val now = 1_733_200_000_000L
        val exp = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 1_000_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "سفر شمال"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("حسین" to 500_000L)
        ).getOrThrow()

        val share = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares.single()

        // Over-settlement rejected
        assertThrowsValidation {
            groupExpenseRepository.settlePartialShare(share.id, 600_000L, incomeAccountId = accSamanId)
        }

        // Valid partial settlement: 200k settled (owned), 300k open
        groupExpenseRepository.settlePartialShare(share.id, 200_000L, incomeAccountId = accSamanId, categoryId = catIncomeId)
        assertEquals(5_200_000L, balanceOf(accSamanId))

        val rowsAfterPartial = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares
        assertEquals(2, rowsAfterPartial.size)
        val openRow = rowsAfterPartial.single { !it.isSettled }
        val settledRow = rowsAfterPartial.single { it.isSettled }
        assertEquals(300_000L, openRow.amount)
        assertEquals(200_000L, settledRow.amount)
        assertTrue(settledRow.settlementTransactionOwned)
        val partialTxId = settledRow.settledTransactionId!!

        // Double-settling the already-settled partial row rejected
        assertThrowsValidation {
            groupExpenseRepository.settlePartialShare(settledRow.id, 100_000L, incomeAccountId = accSamanId)
        }

        // Direct deletion of the partial settlement tx via TransactionRepository merges open rows (no duplicate open rows!)
        val partialTx = database.transactionDao().getByIdSync(partialTxId)!!
        val snapshot = transactionRepository.deleteTransactionWithSnapshot(partialTx)!!
        assertEquals(5_000_000L, balanceOf(accSamanId))
        val rowsAfterDelete = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares
        assertEquals(1, rowsAfterDelete.size)
        assertEquals(500_000L, rowsAfterDelete.single().amount)
        assertFalse(rowsAfterDelete.single().isSettled)

        // Undoing deletion splits open row back into exact 300k open + 200k settled (with owned=true)!
        transactionRepository.restoreDeletedTransaction(snapshot)
        assertEquals(5_200_000L, balanceOf(accSamanId))
        val rowsAfterUndo = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares
        assertEquals(2, rowsAfterUndo.size)
        assertEquals(300_000L, rowsAfterUndo.single { !it.isSettled }.amount)
        val restoredSettled = rowsAfterUndo.single { it.isSettled }
        assertEquals(200_000L, restoredSettled.amount)
        assertEquals(partialTxId, restoredSettled.settledTransactionId)
        assertTrue(restoredSettled.settlementTransactionOwned)
    }

    // =========================================================================
    // 7. Editing one group expense must NOT corrupt a shared cross-expense settlement
    // =========================================================================

    @Test
    fun `7 editing or removing one group expense must not corrupt shared settlement across other group expenses`() = runTest {
        val now = 1_733_250_000_000L
        val exp1 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "شام اول"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("فرید" to 250_000L)
        ).getOrThrow()

        val exp2 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 1_000L,
                note = "شام دوم"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("فرید" to 250_000L)
        ).getOrThrow()

        val s1 = database.groupExpenseDao().getByTransactionId(exp1.transactionId)!!.shares.single()
        val s2 = database.groupExpenseDao().getByTransactionId(exp2.transactionId)!!.shares.single()

        // Shared external 500k settlement across exp1 + exp2
        val sharedExternalTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.INCOME,
                amount = 500_000L,
                accountId = accSamanId,
                categoryId = catIncomeId,
                date = now + 2_000L,
                note = "واریز جمعی فرید"
            )
        ).getOrThrow()
        groupExpenseRepository.settleMultipleSharesWithTransactionId(listOf(s1.id, s2.id), sharedExternalTxId)

        // Changing Farid's share in exp1 MUST be rejected so exp2's shared settlement isn't corrupted
        val exp1Tx = database.transactionDao().getByIdSync(exp1.transactionId)!!
        assertThrowsValidation {
            transactionRepository.updateTransactionWithGroupExpense(
                transaction = exp1Tx,
                isGroupExpense = true,
                shareMode = GroupExpenseShareMode.CUSTOM,
                shares = listOf("فرید" to 200_000L)
            )
        }
        // Removing exp1 group expense MUST also be rejected
        assertThrowsValidation {
            groupExpenseRepository.deleteGroupExpenseByTransaction(exp1.transactionId)
        }
        // Both exp1 & exp2 shares and sharedExternalTxId remain completely intact
        assertTrue(database.groupExpenseDao().getShareById(s1.id)!!.isSettled)
        assertTrue(database.groupExpenseDao().getShareById(s2.id)!!.isSettled)
        assertNotNull(database.transactionDao().getByIdSync(sharedExternalTxId))
    }

    // =========================================================================
    // 8. Owned settlement transactions ARE safely cleaned up when appropriate
    // =========================================================================

    @Test
    fun `8 exclusively owned settlement transactions are safely cleaned up on edit unsettle and removal`() = runTest {
        val now = 1_733_300_000_000L
        val exp = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 800_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "پیتزا"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("سهراب" to 400_000L)
        ).getOrThrow()

        val share = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares.single()
        groupExpenseRepository.settleShare(share.id, incomeAccountId = accSamanId, categoryId = catIncomeId)
        val ownedTxId = database.groupExpenseDao().getShareById(share.id)!!.settledTransactionId!!
        assertTrue(database.groupExpenseDao().getShareById(share.id)!!.settlementTransactionOwned)
        assertEquals(5_400_000L, balanceOf(accSamanId))

        // Unsettle owned share -> owned synthetic income tx IS safely deleted
        groupExpenseRepository.unsettleShare(share.id)
        assertNull(database.transactionDao().getByIdSync(ownedTxId))
        assertEquals(5_000_000L, balanceOf(accSamanId))

        // Settle again (owned), then remove group expense -> owned synthetic income tx IS safely deleted
        groupExpenseRepository.settleShare(share.id, incomeAccountId = accSamanId, categoryId = catIncomeId)
        val ownedTx2Id = database.groupExpenseDao().getShareById(share.id)!!.settledTransactionId!!
        assertEquals(5_400_000L, balanceOf(accSamanId))

        groupExpenseRepository.deleteGroupExpenseByTransaction(exp.transactionId)
        assertNull(database.transactionDao().getByIdSync(ownedTx2Id))
        assertEquals(5_000_000L, balanceOf(accSamanId))
    }

    // =========================================================================
    // 9. Settlement cleanup/delete must NOT delete savings entries or debt relationships
    // =========================================================================

    @Test
    fun `9 settlement cleanup and deletion must never unexpectedly delete savings entries or debt links`() = runTest {
        val now = 1_733_350_000_000L

        // Unrelated savings goal & unrelated debt
        val goalId = savingsGoalRepository.insertGoal(
            SavingsGoalEntity(title = "لپ‌تاپ", targetAmount = 2_000_000L, color = 1, icon = "laptop")
        )
        val unrelatedDebtId = debtRepository.insertDebt(
            DebtEntity(personName = "بابک", type = DebtType.I_OWE, amount = 400_000L)
        )

        // Group expense with an owned settlement transaction
        val exp = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "شام"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("میلاد" to 300_000L)
        ).getOrThrow()
        val miladShare = database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares.single()
        groupExpenseRepository.settleShare(miladShare.id, incomeAccountId = accSamanId, categoryId = catIncomeId)
        val settlementTxId = database.groupExpenseDao().getShareById(miladShare.id)!!.settledTransactionId!!

        // Attach a savings goal entry to settlementTxId (simulating an extra dependency that FK CASCADE would destroy!)
        database.savingsGoalDao().insertEntry(
            SavingsGoalEntryEntity(
                goalId = goalId,
                transactionId = settlementTxId,
                amount = 300_000L,
                type = SavingsEntryType.WITHDRAW,
                date = now + 1_000L
            )
        )

        // Even though settlementTransactionOwned == true, unsettling OR removing the group share MUST detect
        // the savings goal entry dependency and refuse to delete settlementTxId (detach only!)
        groupExpenseRepository.unsettleShare(miladShare.id)
        assertFalse(database.groupExpenseDao().getShareById(miladShare.id)!!.isSettled)
        assertNotNull("Settlement tx with savings dependency MUST NOT be auto-deleted", database.transactionDao().getByIdSync(settlementTxId))
        assertEquals(1, database.savingsGoalDao().getEntriesByTransactionId(settlementTxId).size)

        // Same check with a debt settlement link attached to an owned settlement tx
        val exp2 = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 800_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now + 2_000L,
                note = "نهار"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("حامد" to 400_000L)
        ).getOrThrow()
        val hamedShare = database.groupExpenseDao().getByTransactionId(exp2.transactionId)!!.shares.single()
        groupExpenseRepository.settleShare(hamedShare.id, incomeAccountId = accSamanId, categoryId = catIncomeId)
        val ownedTx2Id = database.groupExpenseDao().getShareById(hamedShare.id)!!.settledTransactionId!!

        // Link debt to ownedTx2Id in DB
        val debtBefore = database.debtDao().getByIdSync(unrelatedDebtId)!!
        database.debtDao().update(debtBefore.copy(isSettled = true, settledDate = now + 3_000L, settlementTransactionId = ownedTx2Id))

        // Removing group expense MUST NOT delete ownedTx2Id or disturb the settled debt!
        groupExpenseRepository.deleteGroupExpenseByTransaction(exp2.transactionId)
        assertNotNull("Settlement tx with debt dependency MUST NOT be auto-deleted", database.transactionDao().getByIdSync(ownedTx2Id))
        val debtAfter = database.debtDao().getByIdSync(unrelatedDebtId)!!
        assertTrue(debtAfter.isSettled)
        assertEquals(ownedTx2Id, debtAfter.settlementTransactionId)
    }

    // =========================================================================
    // 10, 11, 12. Reliable Undo Retry, Snapshot Consumption, Cancellation & Concurrency
    // =========================================================================

    @Test
    fun `10 and 11 undo restoration failure keeps snapshot retryable and successful retry consumes it`() = runTest {
        val now = 1_733_400_000_000L
        val inserted = addTransactionUseCase.addTransferWithOptionalFee(
            transferTransaction = TransactionEntity(
                type = TransactionType.TRANSFER,
                amount = 1_000_000L,
                accountId = accMellatId,
                toAccountId = accSamanId,
                date = now,
                smsHash = "retry_undo_tr_1"
            ),
            feeTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 7_200L,
                accountId = accMellatId,
                categoryId = catFeeId,
                date = now,
                smsHash = "retry_undo_tr_1_fee"
            )
        ).getOrThrow()

        val attempts = AtomicInteger(0)
        val vm = TransactionsViewModel(
            transactionRepository = transactionRepository,
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            restoreTransactionAction = { snapshot ->
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("خطای موقت پایگاه داده")
                }
                transactionRepository.restoreDeletedTransaction(snapshot)
            }
        )

        val events = mutableListOf<TransactionsViewModel.TransactionActionEvent>()
        val collectorJob = launch { vm.actionEvents.collect { events.add(it) } }

        val transfer = database.transactionDao().getByIdSync(inserted.transferId)!!
        val deletedSnap = vm.deleteTransactionSuspending(transfer)
        assertNotNull(deletedSnap)
        val snapshotId = vm.currentPendingUndoSnapshotId()
        assertNotNull(snapshotId)
        assertEquals(0, allTransactions().size)

        // First Undo attempt fails transiently -> snapshot MUST remain pending & retryable, NO success event emitted!
        val firstResult = vm.undoDeleteSuspending(snapshotId)
        assertFalse(firstResult)
        assertTrue("Snapshot must stay pending after transient restore failure", vm.hasPendingUndoSnapshot(snapshotId))
        assertEquals(0, allTransactions().size)
        val failEvent = events.last() as TransactionsViewModel.TransactionActionEvent.Error
        assertEquals(snapshotId, failEvent.retrySnapshotId)
        assertTrue(events.none { it is TransactionsViewModel.TransactionActionEvent.Info })

        // Second Undo attempt succeeds -> restores transfer + fee AND consumes snapshot!
        val secondResult = vm.undoDeleteSuspending(snapshotId)
        assertTrue(secondResult)
        assertFalse("Snapshot must be consumed after successful restore", vm.hasPendingUndoSnapshot())
        assertEquals(2, allTransactions().size)
        assertEquals(8_992_800L, balanceOf(accMellatId))
        assertEquals(6_000_000L, balanceOf(accSamanId))
        assertTrue(events.last() is TransactionsViewModel.TransactionActionEvent.Info)

        // Third Undo attempt after consumption is a safe no-op
        assertFalse(vm.undoDeleteSuspending(snapshotId))
        assertEquals(2, allTransactions().size)

        collectorJob.cancel()
    }

    @Test
    fun `12 repeated and concurrent undo calls cannot duplicate restored transactions or dependencies`() = runTest {
        val now = 1_733_450_000_000L
        val exp = addTransactionUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 600_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "ناهار مشترک"
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("کامران" to 300_000L)
        ).getOrThrow()

        val restoreExecutions = AtomicInteger(0)
        val vm = TransactionsViewModel(
            transactionRepository = transactionRepository,
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            restoreTransactionAction = { snapshot ->
                delay(25) // amplify concurrency window
                restoreExecutions.incrementAndGet()
                transactionRepository.restoreDeletedTransaction(snapshot)
            }
        )

        val tx = database.transactionDao().getByIdSync(exp.transactionId)!!
        assertNotNull(vm.deleteTransactionSuspending(tx))
        val snapshotId = vm.currentPendingUndoSnapshotId()!!
        assertEquals(0, allTransactions().size)

        // Fire 6 concurrent undo calls for the same snapshot
        val results = (1..6).map {
            async { vm.undoDeleteSuspending(snapshotId) }
        }.awaitAll()

        assertEquals(1, results.count { it })
        assertEquals(1, restoreExecutions.get())
        assertFalse(vm.hasPendingUndoSnapshot())
        assertEquals(1, allTransactions().size)
        assertEquals(1, database.groupExpenseDao().getByTransactionId(exp.transactionId)!!.shares.size)
        assertEquals(9_400_000L, balanceOf(accMellatId))
    }

    @Test
    fun `13 coroutine cancellation and conflict errors preserve snapshot without corrupting records`() = runTest {
        val now = 1_733_500_000_000L
        val txId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 180_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "خرید پیامکی",
                smsHash = "cancel_conflict_sms_hash"
            )
        ).getOrThrow()

        val enteredRestore = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val shouldSuspend = AtomicInteger(1)

        val vm = TransactionsViewModel(
            transactionRepository = transactionRepository,
            accountRepository = accountRepository,
            categoryRepository = categoryRepository,
            restoreTransactionAction = { snapshot ->
                if (shouldSuspend.getAndSet(0) == 1) {
                    enteredRestore.complete(Unit)
                    gate.await() // will be cancelled while suspended here!
                }
                transactionRepository.restoreDeletedTransaction(snapshot)
            }
        )

        val events = mutableListOf<TransactionsViewModel.TransactionActionEvent>()
        val collectorJob = launch { vm.actionEvents.collect { events.add(it) } }

        val origTx = database.transactionDao().getByIdSync(txId)!!
        assertNotNull(vm.deleteTransactionSuspending(origTx))
        val snapshotId = vm.currentPendingUndoSnapshotId()!!

        // 1. Start undo, wait until it enters restore, then cancel coroutine -> snapshot MUST remain intact!
        val cancelableJob = launch {
            try {
                vm.undoDeleteSuspending(snapshotId)
            } catch (_: CancellationException) {
                // expected
            }
        }
        enteredRestore.await()
        cancelableJob.cancel()
        cancelableJob.join()

        assertTrue("Coroutine cancellation must not silently drop pendingUndoSnapshot", vm.hasPendingUndoSnapshot(snapshotId))
        assertEquals(0, allTransactions().size)

        // 2. Introduce a conflict (same smsHash re-registered while deleted)
        val conflictingTxId = addTransactionUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 180_000L,
                accountId = accMellatId,
                categoryId = catFoodId,
                date = now,
                note = "ثبت مجدد پیامک",
                smsHash = "cancel_conflict_sms_hash"
            )
        ).getOrThrow()

        // Attempting undo under conflict must fail cleanly with retrySnapshotId=null, preserve snapshot,
        // and leave the existing conflicting record untouched!
        val conflictResult = vm.undoDeleteSuspending(snapshotId)
        assertFalse(conflictResult)
        assertTrue("Snapshot must be preserved without destroying it on conflict", vm.hasPendingUndoSnapshot(snapshotId))
        assertEquals(1, allTransactions().size)
        assertNotNull(database.transactionDao().getByIdSync(conflictingTxId))
        val conflictEvent = events.last() as TransactionsViewModel.TransactionActionEvent.Error
        assertNull("Conflict errors must not offer blind auto-retry", conflictEvent.retrySnapshotId)
        assertTrue(conflictEvent.message.isNotBlank())

        // 3. Once the conflict is resolved, retry with the preserved snapshot succeeds!
        transactionRepository.deleteTransaction(database.transactionDao().getByIdSync(conflictingTxId)!!)
        val retryResult = vm.undoDeleteSuspending(snapshotId)
        assertTrue(retryResult)
        assertFalse(vm.hasPendingUndoSnapshot())
        assertEquals(1, allTransactions().size)
        assertEquals(txId, allTransactions().single().id)
        assertEquals(9_820_000L, balanceOf(accMellatId))

        collectorJob.cancel()
    }

    private suspend fun assertThrowsValidation(block: suspend () -> Unit) {
        var thrown = false
        try {
            block()
        } catch (_: FinancialValidationException) {
            thrown = true
        }
        assertTrue("Expected FinancialValidationException to be thrown", thrown)
    }
}
