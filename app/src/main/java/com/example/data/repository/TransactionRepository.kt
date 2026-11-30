package com.example.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.domain.debt.DebtSyncPolicy
import com.example.domain.group.GroupExpenseSyncHelper
import com.example.domain.model.CategorySummary
import com.example.domain.transaction.DeletedTransactionSnapshot
import com.example.domain.transaction.TransactionDependencyHelper
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import com.example.domain.validation.TransactionValidator
import com.example.util.SmsHashUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class DuplicateSmsTransactionException(
    message: String = "این پیامک قبلاً ثبت شده است"
) : IllegalStateException(message)

data class TransferInsertResult(
    val transferId: Long,
    val feeTransactionId: Long? = null
)

class TransactionRepository(
    private val transactionDao: TransactionDao,
    private val database: FinTrackDatabase? = null,
    private val transactionRunner: (suspend (suspend () -> TransferInsertResult) -> TransferInsertResult)? = null,
    private val onDataChanged: () -> Unit = {}
) {
    internal val handlesAtomicDebtSync: Boolean
        get() = database != null

    val allTransactions: Flow<List<TransactionEntity>> = transactionDao.getAll()
    val allTransactionsWithDetails: Flow<List<TransactionWithDetails>> = transactionDao.getAllWithDetails()

    fun getTransactionById(id: Long): Flow<TransactionEntity?> =
        transactionDao.getById(id)

    fun getTransactionByIdWithDetails(id: Long): Flow<TransactionWithDetails?> =
        transactionDao.getByIdWithDetails(id)

    fun getRecentTransactions(limit: Int = 10): Flow<List<TransactionWithDetails>> =
        transactionDao.getRecent(limit)

    fun getTransactionsByAccount(accountId: Long): Flow<List<TransactionWithDetails>> =
        transactionDao.getByAccount(accountId)

    fun getTransactionsByDateRange(start: Long, end: Long): Flow<List<TransactionWithDetails>> =
        transactionDao.getByDateRange(start, end)

    fun getTodayIncome(todayStart: Long, todayEnd: Long): Flow<Long> =
        transactionDao.getTodayIncome(todayStart, todayEnd).map { it ?: 0L }

    fun getTodayExpense(todayStart: Long, todayEnd: Long): Flow<Long> =
        transactionDao.getTodayExpense(todayStart, todayEnd).map { it ?: 0L }

    fun getTotalIncome(start: Long, end: Long): Flow<Long> =
        transactionDao.getTotalIncome(start, end).map { it ?: 0L }

    fun getTotalExpense(start: Long, end: Long): Flow<Long> =
        transactionDao.getTotalExpense(start, end).map { it ?: 0L }

    fun getCategorySummary(start: Long, end: Long, type: TransactionType): Flow<List<CategorySummary>> {
        val totalFlow = if (type == TransactionType.EXPENSE) {
            getTotalExpense(start, end)
        } else {
            getTotalIncome(start, end)
        }
        val rawFlow = transactionDao.getCategorySummaryRaw(start, end, type)

        return combine(rawFlow, totalFlow) { rawList, total ->
            rawList.map { raw ->
                val percentage = if (total > 0) {
                    (raw.totalAmount.toFloat() / total.toFloat()) * 100f
                } else {
                    0f
                }
                CategorySummary(
                    category = raw.category,
                    totalAmount = raw.totalAmount,
                    transactionCount = raw.transactionCount,
                    percentage = percentage
                )
            }
        }
    }

    suspend fun isSmsHashRegistered(
        smsHash: String?,
        alternateSmsHashes: Set<String> = emptySet()
    ): Boolean = withContext(Dispatchers.IO) {
        val normalized = SmsHashUtil.normalizeSmsHash(smsHash)
        if (normalized == null && alternateSmsHashes.isEmpty()) return@withContext false
        val existingHashes = transactionDao.getAllSmsHashesList()
        SmsHashUtil.hasAnyHashConflict(normalized, alternateSmsHashes, existingHashes)
    }

    suspend fun insertTransaction(
        transaction: TransactionEntity,
        alternateSmsHashes: Set<String> = emptySet()
    ): Long = withContext(Dispatchers.IO) {
        val normalizedTx = transaction.copy(smsHash = SmsHashUtil.normalizeSmsHash(transaction.smsHash))
        TransactionValidator.validateTransactionStructure(normalizedTx)

        val insertedId = FinancialWriteLock.withWriteLock {
            val checkAndInsert: suspend () -> Long = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(normalizedTx, database)
                    TransactionDependencyHelper.validateLinkedTransferBeforeInsert(normalizedTx, database)
                }

                val hash = normalizedTx.smsHash
                if (hash != null || alternateSmsHashes.isNotEmpty()) {
                    val existingHashes = transactionDao.getAllSmsHashesList()
                    if (SmsHashUtil.hasAnyHashConflict(hash, alternateSmsHashes, existingHashes)) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val id = try {
                    transactionDao.insert(normalizedTx)
                } catch (e: SQLiteConstraintException) {
                    if (isSmsHashUniqueConstraint(e)) {
                        throw DuplicateSmsTransactionException()
                    }
                    throw e
                }
                if (id <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش در پایگاه داده")
                }

                if (database != null) {
                    DebtSyncPolicy.syncAutoDebtOnInsert(
                        transactionId = id,
                        transaction = normalizedTx,
                        db = database
                    )
                }

                id
            }

            if (database != null) {
                database.withTransaction { checkAndInsert() }
            } else {
                checkAndInsert()
            }
        }
        onDataChanged()
        insertedId
    }

    /**
     * Atomically persists a transfer transaction and its optional companion bank fee transaction
     * (explicitly linked via `linkedTransferId`) inside a single Room database transaction.
     * If either insert fails, the entire transaction rolls back.
     */
    suspend fun insertTransferWithFee(
        transferTransaction: TransactionEntity,
        feeTransaction: TransactionEntity? = null,
        alternateSmsHashes: Set<String> = emptySet()
    ): TransferInsertResult = withContext(Dispatchers.IO) {
        val normalizedTransfer = transferTransaction.copy(
            smsHash = SmsHashUtil.normalizeSmsHash(transferTransaction.smsHash)
        )
        val normalizedFee = feeTransaction?.copy(
            smsHash = SmsHashUtil.normalizeSmsHash(feeTransaction.smsHash)
        )
        TransactionValidator.validateTransferWithOptionalFeeStructure(
            transferTransaction = normalizedTransfer,
            feeTransaction = normalizedFee
        )

        val runAtomic: suspend (suspend () -> TransferInsertResult) -> TransferInsertResult = { block ->
            when {
                transactionRunner != null -> transactionRunner.invoke(block)
                database != null -> database.withTransaction { block() }
                else -> throw IllegalStateException("تراکنش اتمیک پایگاه داده پیکربندی نشده است")
            }
        }

        FinancialWriteLock.withWriteLock {
            runAtomic {
                if (database != null) {
                    TransactionValidator.validateTransferWithOptionalFeeAgainstDatabase(
                        transferTransaction = normalizedTransfer,
                        feeTransaction = normalizedFee,
                        database = database
                    )
                }

                val existingHashes = transactionDao.getAllSmsHashesList()
                val transferHash = normalizedTransfer.smsHash
                if ((transferHash != null && !SmsHashUtil.isFeeHash(transferHash)) || alternateSmsHashes.isNotEmpty()) {
                    if (SmsHashUtil.hasAnyHashConflict(transferHash, alternateSmsHashes, existingHashes)) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val feeHash = normalizedFee?.smsHash
                if (feeHash != null) {
                    if (SmsHashUtil.hasAnyHashConflict(feeHash, emptySet(), existingHashes)) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val transferId = try {
                    transactionDao.insert(normalizedTransfer.copy(linkedTransferId = null))
                } catch (e: SQLiteConstraintException) {
                    if (isSmsHashUniqueConstraint(e)) {
                        throw DuplicateSmsTransactionException()
                    }
                    throw e
                }
                if (transferId <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش انتقال")
                }

                val feeId = if (normalizedFee != null) {
                    val linkedFee = normalizedFee.copy(linkedTransferId = transferId)
                    val insertedFeeId = try {
                        transactionDao.insert(linkedFee)
                    } catch (e: SQLiteConstraintException) {
                        if (isSmsHashUniqueConstraint(e)) {
                            throw DuplicateSmsTransactionException()
                        }
                        throw e
                    }
                    if (insertedFeeId <= 0L) {
                        throw IllegalStateException("خطا در ثبت تراکنش کارمزد")
                    }
                    insertedFeeId
                } else {
                    null
                }

                TransferInsertResult(
                    transferId = transferId,
                    feeTransactionId = feeId
                )
            }
        }.also {
            onDataChanged()
        }
    }

    private fun isSmsHashUniqueConstraint(e: SQLiteConstraintException): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("smsHash", ignoreCase = true) || msg.contains("UNIQUE", ignoreCase = true)
    }

    suspend fun insert(transaction: TransactionEntity): Long = insertTransaction(transaction)

    suspend fun updateTransaction(transaction: TransactionEntity) = withContext(Dispatchers.IO) {
        val normalizedInput = transaction.copy(smsHash = SmsHashUtil.normalizeSmsHash(transaction.smsHash))
        TransactionValidator.validateForUpdateStructure(normalizedInput)

        FinancialWriteLock.withWriteLock {
            val performUpdate: suspend () -> Unit = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(normalizedInput, database)
                    val existing = transactionDao.getByIdSync(normalizedInput.id)
                        ?: throw FinancialValidationException("تراکنش مورد نظر برای ویرایش یافت نشد")

                    TransactionDependencyHelper.validateSmsHashForUpdate(existing, normalizedInput, database)
                    val normalizedUpdated = TransactionDependencyHelper.normalizeIfCompanionFeeEdit(
                        existing = existing,
                        updated = normalizedInput,
                        db = database
                    )

                    try {
                        transactionDao.update(normalizedUpdated)
                    } catch (e: SQLiteConstraintException) {
                        if (isSmsHashUniqueConstraint(e)) {
                            throw DuplicateSmsTransactionException()
                        }
                        throw e
                    }
                    TransactionDependencyHelper.reconcileDependentsAfterUpdate(
                        existing = existing,
                        updated = normalizedUpdated,
                        db = database
                    )
                } else {
                    transactionDao.update(normalizedInput)
                }
            }

            if (database != null) {
                database.withTransaction { performUpdate() }
            } else {
                performUpdate()
            }
        }
        onDataChanged()
    }

    /**
     * Atomically updates an existing transaction AND its optional group expense shares in a single
     * database transaction, synchronizing companion transfer fees, auto-generated debts, savings
     * entries, and group share settlement states safely.
     */
    suspend fun updateTransactionWithGroupExpense(
        transaction: TransactionEntity,
        isGroupExpense: Boolean,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ) = withContext(Dispatchers.IO) {
        val normalizedInput = transaction.copy(smsHash = SmsHashUtil.normalizeSmsHash(transaction.smsHash))
        TransactionValidator.validateForUpdateStructure(normalizedInput)
        if (isGroupExpense) {
            TransactionValidator.validateGroupExpenseStructure(normalizedInput, shares)
        }

        FinancialWriteLock.withWriteLock {
            val performAtomicUpdate: suspend () -> Unit = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(normalizedInput, database)
                    val existing = transactionDao.getByIdSync(normalizedInput.id)
                        ?: throw FinancialValidationException("تراکنش مورد نظر برای ویرایش یافت نشد")

                    TransactionDependencyHelper.validateSmsHashForUpdate(existing, normalizedInput, database)
                    val normalizedUpdated = TransactionDependencyHelper.normalizeIfCompanionFeeEdit(
                        existing = existing,
                        updated = normalizedInput,
                        db = database
                    )

                    try {
                        transactionDao.update(normalizedUpdated)
                    } catch (e: SQLiteConstraintException) {
                        if (isSmsHashUniqueConstraint(e)) {
                            throw DuplicateSmsTransactionException()
                        }
                        throw e
                    }
                    TransactionDependencyHelper.reconcileDependentsAfterUpdate(
                        existing = existing,
                        updated = normalizedUpdated,
                        db = database
                    )

                    val groupDao = database.groupExpenseDao()
                    if (isGroupExpense && normalizedUpdated.type == TransactionType.EXPENSE) {
                        GroupExpenseSyncHelper.replaceGroupExpenseSafely(
                            transactionId = normalizedUpdated.id,
                            shareMode = shareMode,
                            newShares = shares,
                            groupDao = groupDao,
                            transactionDao = transactionDao,
                            database = database
                        )
                    } else if (normalizedUpdated.type == TransactionType.EXPENSE) {
                        // Only need explicit removal when type remained EXPENSE (non-EXPENSE already removed above)
                        GroupExpenseSyncHelper.removeGroupExpenseSafely(
                            transactionId = normalizedUpdated.id,
                            groupDao = groupDao,
                            transactionDao = transactionDao,
                            database = database
                        )
                    }
                } else {
                    transactionDao.update(transaction)
                }
            }

            if (database != null) {
                database.withTransaction { performAtomicUpdate() }
            } else {
                performAtomicUpdate()
            }
        }
        onDataChanged()
    }

    /**
     * Atomically deletes a transaction, reconciles all dependent records (transfer fees, group
     * expenses/settlements, savings goals, auto-debts, debt settlements), and returns a complete
     * [DeletedTransactionSnapshot] suitable for faithful Undo restoration.
     */
    suspend fun deleteTransactionWithSnapshot(
        transaction: TransactionEntity
    ): DeletedTransactionSnapshot? = withContext(Dispatchers.IO) {
        val snapshot = FinancialWriteLock.withWriteLock {
            val performDelete: suspend () -> DeletedTransactionSnapshot? = {
                if (database != null) {
                    val existing = if (transaction.id > 0L) {
                        transactionDao.getByIdSync(transaction.id)
                    } else {
                        transaction
                    }
                    if (existing != null) {
                        TransactionDependencyHelper.deleteWithSnapshotInternal(existing, database)
                    } else {
                        null
                    }
                } else {
                    transactionDao.delete(transaction)
                    DeletedTransactionSnapshot(transaction = transaction)
                }
            }

            if (database != null) {
                database.withTransaction { performDelete() }
            } else {
                performDelete()
            }
        }
        if (snapshot != null) {
            onDataChanged()
        }
        snapshot
    }

    suspend fun deleteTransaction(transaction: TransactionEntity) {
        deleteTransactionWithSnapshot(transaction)
    }

    /**
     * Atomically restores a previously deleted transaction and all of its dependent records from
     * [snapshot]. Idempotent against repeated calls and safe if dependent rows changed in the meantime.
     */
    suspend fun restoreDeletedTransaction(snapshot: DeletedTransactionSnapshot): Long = withContext(Dispatchers.IO) {
        val restoredId = FinancialWriteLock.withWriteLock {
            if (database != null) {
                database.withTransaction {
                    TransactionDependencyHelper.restoreSnapshotInternal(snapshot, database)
                }
            } else {
                val id = transactionDao.insert(snapshot.transaction)
                if (id <= 0L) {
                    throw IllegalStateException("خطا در بازگردانی تراکنش")
                }
                id
            }
        }
        onDataChanged()
        restoredId
    }

    suspend fun updateBookmark(id: Long, isBookmarked: Boolean) = withContext(Dispatchers.IO) {
        transactionDao.updateBookmark(id, isBookmarked)
    }

    val allSmsHashes: Flow<List<String>> = transactionDao.getAllSmsHashes()

    suspend fun getAllSmsHashesList(): List<String> = withContext(Dispatchers.IO) {
        transactionDao.getAllSmsHashesList()
    }

    suspend fun getAllTransactionsWithDetailsList(): List<TransactionWithDetails> = withContext(Dispatchers.IO) {
        transactionDao.getAllWithDetailsList()
    }

    suspend fun findMatchingTransactions(amount: Long, dayStart: Long, dayEnd: Long): List<TransactionWithDetails> = withContext(Dispatchers.IO) {
        transactionDao.findMatchingTransactions(amount, dayStart, dayEnd)
    }

    suspend fun countByRecurringAndDate(recurringId: Long, executedForDate: Long): Int = withContext(Dispatchers.IO) {
        transactionDao.countByRecurringAndDate(recurringId, executedForDate)
    }
}
