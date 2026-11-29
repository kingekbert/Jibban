package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.domain.model.CategorySummary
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

    suspend fun isSmsHashRegistered(smsHash: String?): Boolean = withContext(Dispatchers.IO) {
        if (smsHash.isNullOrBlank()) return@withContext false
        val existingHashes = transactionDao.getAllSmsHashesList()
        if (SmsHashUtil.isFeeHash(smsHash)) {
            existingHashes.any { it == smsHash }
        } else {
            SmsHashUtil.hasHashConflict(smsHash, existingHashes)
        }
    }

    suspend fun insertTransaction(transaction: TransactionEntity): Long = withContext(Dispatchers.IO) {
        // Fast structural validation before acquiring write lock or touching DB
        TransactionValidator.validateTransactionStructure(transaction)

        val insertedId = FinancialWriteLock.withWriteLock {
            val checkAndInsert: suspend () -> Long = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(transaction, database)
                }

                val hash = transaction.smsHash
                if (!hash.isNullOrBlank()) {
                    val existingHashes = transactionDao.getAllSmsHashesList()
                    val hasConflict = if (SmsHashUtil.isFeeHash(hash)) {
                        existingHashes.any { it == hash }
                    } else {
                        SmsHashUtil.hasHashConflict(hash, existingHashes)
                    }
                    if (hasConflict) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val id = transactionDao.insert(transaction)
                if (id <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش در پایگاه داده")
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
     * Atomically persists a transfer transaction and its optional bank fee transaction inside
     * a single Room database transaction. If either insert fails, the entire transaction rolls back.
     */
    suspend fun insertTransferWithFee(
        transferTransaction: TransactionEntity,
        feeTransaction: TransactionEntity? = null
    ): TransferInsertResult = withContext(Dispatchers.IO) {
        // Fast structural validation before acquiring lock or opening DB transaction
        TransactionValidator.validateTransferWithOptionalFeeStructure(
            transferTransaction = transferTransaction,
            feeTransaction = feeTransaction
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
                        transferTransaction = transferTransaction,
                        feeTransaction = feeTransaction,
                        database = database
                    )
                }

                val existingHashes = transactionDao.getAllSmsHashesList()
                val transferHash = transferTransaction.smsHash
                if (!transferHash.isNullOrBlank() && !SmsHashUtil.isFeeHash(transferHash)) {
                    if (SmsHashUtil.hasHashConflict(transferHash, existingHashes)) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val feeHash = feeTransaction?.smsHash
                if (!feeHash.isNullOrBlank()) {
                    val feeConflict = if (SmsHashUtil.isFeeHash(feeHash)) {
                        existingHashes.any { it == feeHash }
                    } else {
                        SmsHashUtil.hasHashConflict(feeHash, existingHashes)
                    }
                    if (feeConflict) {
                        throw DuplicateSmsTransactionException()
                    }
                }

                val transferId = transactionDao.insert(transferTransaction)
                if (transferId <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش انتقال")
                }

                val feeId = if (feeTransaction != null) {
                    val insertedFeeId = transactionDao.insert(feeTransaction)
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

    suspend fun insert(transaction: TransactionEntity): Long = insertTransaction(transaction)

    suspend fun updateTransaction(transaction: TransactionEntity) = withContext(Dispatchers.IO) {
        TransactionValidator.validateForUpdateStructure(transaction)

        FinancialWriteLock.withWriteLock {
            val performUpdate: suspend () -> Unit = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(transaction, database)
                    val existing = transactionDao.getByIdSync(transaction.id)
                        ?: throw FinancialValidationException("تراکنش مورد نظر برای ویرایش یافت نشد")

                    transactionDao.update(transaction)
                    reconcileDependentsAfterUpdate(existing = existing, updated = transaction, db = database)
                } else {
                    transactionDao.update(transaction)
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
     * database transaction. Preserves share settlement statuses for matching participant names,
     * removes group expenses when disabled or when type is not EXPENSE, and reconciles all
     * dependent savings/settlement records cleanly.
     */
    suspend fun updateTransactionWithGroupExpense(
        transaction: TransactionEntity,
        isGroupExpense: Boolean,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ) = withContext(Dispatchers.IO) {
        TransactionValidator.validateForUpdateStructure(transaction)
        if (isGroupExpense) {
            TransactionValidator.validateGroupExpenseStructure(transaction, shares)
        }

        FinancialWriteLock.withWriteLock {
            val performAtomicUpdate: suspend () -> Unit = {
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(transaction, database)
                    val existing = transactionDao.getByIdSync(transaction.id)
                        ?: throw FinancialValidationException("تراکنش مورد نظر برای ویرایش یافت نشد")

                    transactionDao.update(transaction)
                    reconcileDependentsAfterUpdate(existing = existing, updated = transaction, db = database)

                    val groupDao = database.groupExpenseDao()
                    if (isGroupExpense && transaction.type == TransactionType.EXPENSE) {
                        val existingGroup = groupDao.getByTransactionId(transaction.id)
                        val createdAt = existingGroup?.groupExpense?.createdAt ?: System.currentTimeMillis()
                        val previousByKey = mutableMapOf<String, ArrayDeque<GroupExpenseShareEntity>>()
                        existingGroup?.shares?.forEach { prevShare ->
                            val key = prevShare.personName.trim().lowercase()
                            previousByKey.getOrPut(key) { ArrayDeque() }.addLast(prevShare)
                        }

                        groupDao.deleteByTransactionId(transaction.id)
                        val groupExpenseId = groupDao.insertGroupExpense(
                            GroupExpenseEntity(
                                transactionId = transaction.id,
                                shareMode = shareMode,
                                createdAt = createdAt
                            )
                        )
                        if (groupExpenseId <= 0L) {
                            throw IllegalStateException("خطا در ثبت اطلاعات هزینه مشترک")
                        }

                        val shareEntities = shares.map { (name, amount) ->
                            val trimmed = name.trim()
                            val matchedPrev = previousByKey[trimmed.lowercase()]?.removeFirstOrNull()
                            GroupExpenseShareEntity(
                                groupExpenseId = groupExpenseId,
                                personName = trimmed,
                                amount = amount,
                                isSettled = matchedPrev?.isSettled ?: false,
                                settledTransactionId = matchedPrev?.settledTransactionId
                            )
                        }
                        val insertedShareIds = groupDao.insertShares(shareEntities)
                        if (insertedShareIds.size != shareEntities.size || insertedShareIds.any { it <= 0L }) {
                            throw IllegalStateException("خطا در ثبت سهم‌های هزینه مشترک")
                        }
                    } else {
                        groupDao.deleteByTransactionId(transaction.id)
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
     * Atomically deletes a transaction and reconciles all financially meaningful dependents:
     * 1. Unsettles any [GroupExpenseShareEntity] whose `settledTransactionId == tx.id` so it is
     *    never left marked `isSettled = true` with a null reference.
     * 2. Recomputes `isCompleted` for any savings goal affected by cascading deletion of its
     *    linked [com.example.data.local.entity.SavingsGoalEntryEntity].
     * 3. Removes any companion transfer fee transaction (`${tx.smsHash}_fee`) linked to a deleted
     *    transfer so no orphan fee remains on the source account.
     */
    suspend fun deleteTransaction(transaction: TransactionEntity) = withContext(Dispatchers.IO) {
        FinancialWriteLock.withWriteLock {
            val performDelete: suspend () -> Unit = {
                if (database != null) {
                    val existing = if (transaction.id > 0L) {
                        transactionDao.getByIdSync(transaction.id)
                    } else {
                        transaction
                    }

                    if (existing != null) {
                        // 1. Unsettle any group expense shares settled by this transaction
                        database.groupExpenseDao().unsettleSharesByTransactionId(existing.id)

                        // 2. Capture affected savings goals before FK cascade deletes their entries
                        val linkedSavingsEntries = database.savingsGoalDao().getEntriesByTransactionId(existing.id)
                        val affectedGoalIds = linkedSavingsEntries.map { it.goalId }.distinct()

                        // 3. Delete linked transfer fee transaction if deleting a transfer with smsHash
                        if (existing.type == TransactionType.TRANSFER &&
                            !existing.smsHash.isNullOrBlank() &&
                            existing.accountId != null
                        ) {
                            val expectedFeeHash = "${existing.smsHash}_fee"
                            transactionDao.deleteLinkedTransferFee(expectedFeeHash, existing.accountId)
                        }

                        // 4. Delete the transaction (FK CASCADE cleans up group_expenses & savings_goal_entries)
                        transactionDao.delete(existing)

                        // 5. Recompute savings goal completion status after entry removal
                        recomputeSavingsGoalsCompletion(affectedGoalIds, database)
                    }
                } else {
                    transactionDao.delete(transaction)
                }
            }

            if (database != null) {
                database.withTransaction { performDelete() }
            } else {
                performDelete()
            }
        }
        onDataChanged()
    }

    private suspend fun reconcileDependentsAfterUpdate(
        existing: TransactionEntity,
        updated: TransactionEntity,
        db: FinTrackDatabase
    ) {
        // Group expenses can only belong to EXPENSE transactions
        if (updated.type != TransactionType.EXPENSE) {
            db.groupExpenseDao().deleteByTransactionId(updated.id)
        }

        // If an INCOME settlement transaction is converted to non-INCOME, unsettle linked shares
        if (existing.type == TransactionType.INCOME && updated.type != TransactionType.INCOME) {
            db.groupExpenseDao().unsettleSharesByTransactionId(updated.id)
        }

        // Sync linked savings goal entries and recompute goal completion
        val savingsDao = db.savingsGoalDao()
        val linkedEntries = savingsDao.getEntriesByTransactionId(updated.id)
        if (linkedEntries.isNotEmpty()) {
            val affectedGoalIds = linkedEntries.map { it.goalId }.distinct()
            if (updated.type == TransactionType.TRANSFER) {
                savingsDao.deleteEntryByTransactionId(updated.id)
            } else {
                val newEntryType = if (updated.type == TransactionType.EXPENSE) {
                    SavingsEntryType.DEPOSIT
                } else {
                    SavingsEntryType.WITHDRAW
                }
                linkedEntries.forEach { entry ->
                    savingsDao.updateEntry(
                        entry.copy(
                            amount = updated.amount,
                            date = updated.date,
                            type = newEntryType
                        )
                    )
                }
            }
            recomputeSavingsGoalsCompletion(affectedGoalIds, db)
        }
    }

    private suspend fun recomputeSavingsGoalsCompletion(
        goalIds: List<Long>,
        db: FinTrackDatabase
    ) {
        val savingsDao = db.savingsGoalDao()
        for (goalId in goalIds) {
            val goal = savingsDao.getGoalByIdSync(goalId) ?: continue
            val netSaved = savingsDao.getNetAmountForGoal(goalId).coerceAtLeast(0L)
            val isCompleted = goal.targetAmount > 0L && netSaved >= goal.targetAmount
            if (goal.isCompleted != isCompleted) {
                savingsDao.updateCompletedStatus(goalId, isCompleted)
            }
        }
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
