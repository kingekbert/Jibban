package com.example.domain.validation

import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Thrown whenever a financial transaction or related operation violates domain integrity rules.
 * Extends [IllegalArgumentException] for compatibility with existing callers and tests.
 */
class FinancialValidationException(message: String) : IllegalArgumentException(message)

/**
 * Process-wide reentrant coroutine write lock that strictly serializes financial write operations
 * (such as duplicate SMS hash checks + inserts, transfers with fees, edits, and deletes).
 *
 * Always acquired BEFORE `database.withTransaction` so there is a single lock acquisition order
 * (`FinancialWriteLock -> Room Transaction`), eliminating AB-BA deadlocks while preventing
 * concurrent duplicate financial inserts.
 */
object FinancialWriteLock {
    private val mutex = Mutex()

    private object LockHeldKey : CoroutineContext.Key<LockHeldElement>
    private object LockHeldElement : AbstractCoroutineContextElement(LockHeldKey)

    suspend fun <T> withWriteLock(block: suspend () -> T): T {
        return if (coroutineContext[LockHeldKey] != null) {
            block()
        } else {
            mutex.withLock {
                withContext(LockHeldElement) {
                    block()
                }
            }
        }
    }
}

/**
 * Single source of truth for financial transaction validation across all creation, editing,
 * transfer, recurring, reconciliation, widget, and SMS-import code paths.
 */
object TransactionValidator {

    fun isCategoryCompatible(
        transactionType: TransactionType,
        categoryType: CategoryType
    ): Boolean = when (transactionType) {
        TransactionType.EXPENSE -> categoryType == CategoryType.EXPENSE || categoryType == CategoryType.BOTH
        TransactionType.INCOME -> categoryType == CategoryType.INCOME || categoryType == CategoryType.BOTH
        TransactionType.TRANSFER -> false
    }

    /**
     * Validates structural invariants of a single [TransactionEntity] without requiring DB access.
     */
    fun validateTransactionStructure(transaction: TransactionEntity) {
        if (transaction.amount <= 0L) {
            throw FinancialValidationException("مبلغ تراکنش باید بزرگتر از صفر باشد")
        }
        if (transaction.date <= 0L) {
            throw FinancialValidationException("تاریخ تراکنش معتبر نیست")
        }
        val sourceAccountId = transaction.accountId
        if (sourceAccountId == null || sourceAccountId <= 0L) {
            throw FinancialValidationException("حساب مبدأ معتبر انتخاب نشده است")
        }

        when (transaction.type) {
            TransactionType.TRANSFER -> {
                val destAccountId = transaction.toAccountId
                if (destAccountId == null || destAccountId <= 0L) {
                    throw FinancialValidationException("حساب مقصد برای انتقال انتخاب نشده است")
                }
                if (destAccountId == sourceAccountId) {
                    throw FinancialValidationException("حساب مبدأ و مقصد نمی‌توانند یکسان باشند")
                }
                if (transaction.categoryId != null) {
                    throw FinancialValidationException("تراکنش انتقال نباید دارای دسته‌بندی باشد")
                }
            }
            TransactionType.EXPENSE, TransactionType.INCOME -> {
                if (transaction.toAccountId != null) {
                    throw FinancialValidationException("تراکنش عادی نباید دارای حساب مقصد باشد")
                }
                val catId = transaction.categoryId
                if (catId != null && catId <= 0L) {
                    throw FinancialValidationException("شناسه دسته‌بندی معتبر نیست")
                }
            }
        }
    }

    /**
     * Validates an existing transaction being edited/updated.
     */
    fun validateForUpdateStructure(transaction: TransactionEntity) {
        if (transaction.id <= 0L) {
            throw FinancialValidationException("شناسه تراکنش برای ویرایش معتبر نیست")
        }
        validateTransactionStructure(transaction)
    }

    /**
     * Validates a transfer transaction and its optional companion bank fee transaction.
     */
    fun validateTransferWithOptionalFeeStructure(
        transferTransaction: TransactionEntity,
        feeTransaction: TransactionEntity?
    ) {
        if (transferTransaction.type != TransactionType.TRANSFER) {
            throw FinancialValidationException("نوع تراکنش باید انتقال بین حساب‌ها باشد")
        }
        validateTransactionStructure(transferTransaction)

        if (feeTransaction != null) {
            if (feeTransaction.type != TransactionType.EXPENSE) {
                throw FinancialValidationException("نوع تراکنش کارمزد باید هزینه باشد")
            }
            validateTransactionStructure(feeTransaction)
            if (feeTransaction.accountId != transferTransaction.accountId) {
                throw FinancialValidationException("حساب کارمزد باید با حساب مبدأ یکسان باشد")
            }
            if (feeTransaction.toAccountId != null) {
                throw FinancialValidationException("تراکنش کارمزد نباید حساب مقصد داشته باشد")
            }
        }
    }

    /**
     * Validates a group expense transaction and its participant shares.
     */
    fun validateGroupExpenseStructure(
        expenseTransaction: TransactionEntity,
        shares: List<Pair<String, Long>>
    ) {
        if (expenseTransaction.type != TransactionType.EXPENSE) {
            throw FinancialValidationException("نوع تراکنش هزینه مشترک باید هزینه باشد")
        }
        validateTransactionStructure(expenseTransaction)
        validateGroupShares(expenseTransaction.amount, shares)
    }

    fun validateGroupShares(
        totalAmount: Long,
        shares: List<Pair<String, Long>>
    ) {
        if (totalAmount <= 0L) {
            throw FinancialValidationException("مبلغ کل هزینه باید بزرگتر از صفر باشد")
        }
        if (shares.isEmpty()) {
            throw FinancialValidationException("لطفاً حداقل نام یک دوست را برای هزینه مشترک وارد کنید")
        }
        if (shares.any { it.first.isBlank() }) {
            throw FinancialValidationException("نام تمام افراد در هزینه مشترک باید مشخص باشد")
        }
        val seenNames = mutableSetOf<String>()
        for ((name, _) in shares) {
            val normalized = name.trim().lowercase()
            if (!seenNames.add(normalized)) {
                throw FinancialValidationException("نام شرکت‌کنندگان در هزینه مشترک نمی‌تواند تکراری باشد")
            }
        }
        if (shares.any { it.second < 0L }) {
            throw FinancialValidationException("مبلغ سهم افراد نمی‌تواند منفی باشد")
        }
        // Overflow-safe summation check against totalAmount
        var runningSum = 0L
        for ((_, shareAmount) in shares) {
            if (shareAmount > totalAmount - runningSum) {
                throw FinancialValidationException("مجموع سهم دوستان نمی‌تواند بیشتر از مبلغ کل هزینه باشد")
            }
            runningSum += shareAmount
        }
    }

    /**
     * Canonical equal-division helper for group expenses (user + [friendCount] friends).
     * Guarantees `friendShares.sum() + personalShare == totalAmount` to the exact Rial.
     */
    fun calculateEqualShareAmounts(friendCount: Int, totalAmount: Long): List<Long> {
        if (friendCount <= 0) return emptyList()
        if (totalAmount <= 0L) return List(friendCount) { 0L }
        val totalPeople = friendCount + 1
        val baseShare = totalAmount / totalPeople
        val remainder = totalAmount % totalPeople
        return List(friendCount) { index ->
            if (index == 0) baseShare + remainder else baseShare
        }
    }

    /**
     * Calculates the payer's own personal share from [totalAmount] and [friendShareAmounts].
     */
    fun calculatePersonalShare(totalAmount: Long, friendShareAmounts: List<Long>): Long {
        if (totalAmount <= 0L) return 0L
        return (totalAmount - friendShareAmounts.sum()).coerceAtLeast(0L)
    }

    /**
     * Validates category compatibility when an in-memory [CategoryEntity] is already loaded.
     */
    fun validateCategoryCompatibility(
        transactionType: TransactionType,
        category: CategoryEntity?
    ) {
        if (transactionType == TransactionType.TRANSFER) {
            if (category != null) {
                throw FinancialValidationException("تراکنش انتقال نباید دارای دسته‌بندی باشد")
            }
            return
        }
        if (category != null && !isCategoryCompatible(transactionType, category.type)) {
            throw FinancialValidationException("دسته‌بندی انتخاب‌شده با نوع تراکنش سازگار نیست")
        }
    }

    /**
     * Full validation (structural + database referential integrity) for a single transaction.
     * Ensures accounts exist, transfer destinations exist and differ, and category exists & matches type.
     */
    suspend fun validateTransactionAgainstDatabase(
        transaction: TransactionEntity,
        database: FinTrackDatabase
    ) {
        validateTransactionStructure(transaction)

        val accountDao = database.accountDao()
        val sourceAccountId = transaction.accountId!!
        if (accountDao.getAccountById(sourceAccountId) == null) {
            throw FinancialValidationException("حساب مبدأ انتخاب‌شده وجود ندارد")
        }

        if (transaction.type == TransactionType.TRANSFER) {
            val destAccountId = transaction.toAccountId!!
            if (accountDao.getAccountById(destAccountId) == null) {
                throw FinancialValidationException("حساب مقصد انتخاب‌شده وجود ندارد")
            }
        }

        val categoryId = transaction.categoryId
        if (categoryId != null) {
            val category = database.categoryDao().getCategoryById(categoryId)
                ?: throw FinancialValidationException("دسته‌بندی انتخاب‌شده وجود ندارد")
            if (!isCategoryCompatible(transaction.type, category.type)) {
                throw FinancialValidationException("دسته‌بندی «${category.name}» با نوع تراکنش سازگار نیست")
            }
        }
    }

    /**
     * Full validation (structural + database referential integrity) for transfer + optional fee.
     */
    suspend fun validateTransferWithOptionalFeeAgainstDatabase(
        transferTransaction: TransactionEntity,
        feeTransaction: TransactionEntity?,
        database: FinTrackDatabase
    ) {
        validateTransferWithOptionalFeeStructure(transferTransaction, feeTransaction)
        validateTransactionAgainstDatabase(transferTransaction, database)
        if (feeTransaction != null) {
            validateTransactionAgainstDatabase(feeTransaction, database)
        }
    }
}
