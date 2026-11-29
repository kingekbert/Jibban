package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.GroupExpenseDao
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.GroupExpenseWithShares
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import com.example.domain.validation.TransactionValidator
import com.example.util.SmsHashUtil
import kotlinx.coroutines.flow.Flow

data class GroupExpenseInsertResult(
    val transactionId: Long,
    val groupExpenseId: Long,
    val shareIds: List<Long>
)

class GroupExpenseRepository private constructor(
    private val groupExpenseDao: GroupExpenseDao,
    private val transactionDao: TransactionDao,
    private val database: FinTrackDatabase?,
    private val transactionRunner: (suspend (suspend () -> Any?) -> Any?)?
) {
    constructor(database: FinTrackDatabase) : this(
        groupExpenseDao = database.groupExpenseDao(),
        transactionDao = database.transactionDao(),
        database = database,
        transactionRunner = null
    )

    internal constructor(
        groupExpenseDao: GroupExpenseDao,
        transactionDao: TransactionDao,
        transactionRunner: suspend (suspend () -> Any?) -> Any?
    ) : this(
        groupExpenseDao = groupExpenseDao,
        transactionDao = transactionDao,
        database = null,
        transactionRunner = transactionRunner
    )

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> runAtomic(block: suspend () -> T): T {
        return FinancialWriteLock.withWriteLock {
            when {
                transactionRunner != null -> transactionRunner.invoke { block() } as T
                database != null -> database.withTransaction { block() }
                else -> throw IllegalStateException("تراکنش اتمیک پایگاه داده پیکربندی نشده است")
            }
        }
    }

    val allGroupExpenses: Flow<List<GroupExpenseWithShares>> = groupExpenseDao.getAllWithShares()
    val recentPersonNames: Flow<List<String>> = groupExpenseDao.getRecentPersonNames()

    suspend fun getByTransactionId(transactionId: Long): GroupExpenseWithShares? {
        return groupExpenseDao.getByTransactionId(transactionId)
    }

    fun observeByTransactionId(transactionId: Long): Flow<GroupExpenseWithShares?> {
        return groupExpenseDao.observeByTransactionId(transactionId)
    }

data class MatchedShareResult(
    val share: GroupExpenseShareEntity,
    val parentNote: String,
    val isExact: Boolean,
    val diffPercent: Double
)

    suspend fun findMatchingOpenShares(amount: Long): List<MatchedShareResult> {
        val openShares = groupExpenseDao.getAllOpenShares()
        if (openShares.isEmpty() || amount <= 0) return emptyList()

        val results = mutableListOf<MatchedShareResult>()
        for (share in openShares) {
            val isExact = share.amount == amount
            val diff = kotlin.math.abs(share.amount - amount)
            val diffRatio = diff.toDouble() / share.amount
            if (isExact) {
                val parentExpense = groupExpenseDao.getById(share.groupExpenseId)
                val parentNote = parentExpense?.transaction?.note?.ifBlank { "هزینه مشترک" } ?: "هزینه مشترک"
                results.add(MatchedShareResult(share, parentNote, isExact = true, diffPercent = 0.0))
            } else if (diffRatio < 0.10) {
                val parentExpense = groupExpenseDao.getById(share.groupExpenseId)
                val parentNote = parentExpense?.transaction?.note?.ifBlank { "هزینه مشترک" } ?: "هزینه مشترک"
                results.add(MatchedShareResult(share, parentNote, isExact = false, diffPercent = diffRatio * 100))
            }
        }
        return results.sortedWith(compareBy({ !it.isExact }, { it.diffPercent }))
    }

    suspend fun settleShareWithTransactionId(shareId: Long, transactionId: Long) {
        val share = groupExpenseDao.getShareById(shareId) ?: return
        groupExpenseDao.updateShare(
            share.copy(
                isSettled = true,
                settledTransactionId = transactionId
            )
        )
    }

    suspend fun settleShareWithIncomeTransaction(
        shareId: Long,
        incomeTransaction: TransactionEntity
    ): Long {
        if (incomeTransaction.type != TransactionType.INCOME) {
            throw FinancialValidationException("تراکنش تسویه دنگ باید از نوع درآمد باشد")
        }
        TransactionValidator.validateTransactionStructure(incomeTransaction)

        return runAtomic {
            if (database != null) {
                TransactionValidator.validateTransactionAgainstDatabase(incomeTransaction, database)
            }
            val share = groupExpenseDao.getShareById(shareId)
                ?: throw FinancialValidationException("سهم مورد نظر یافت نشد")
            if (share.isSettled) {
                throw FinancialValidationException("این سهم قبلاً تسویه شده است")
            }

            val smsHash = incomeTransaction.smsHash
            if (!smsHash.isNullOrBlank()) {
                val existingHashes = transactionDao.getAllSmsHashesList()
                val hasConflict = if (SmsHashUtil.isFeeHash(smsHash)) {
                    existingHashes.any { it == smsHash }
                } else {
                    SmsHashUtil.hasHashConflict(smsHash, existingHashes)
                }
                if (hasConflict) {
                    throw DuplicateSmsTransactionException()
                }
            }
            val txId = transactionDao.insert(incomeTransaction)
            if (txId <= 0L) {
                throw IllegalStateException("خطا در ثبت تراکنش تسویه دنگ")
            }
            groupExpenseDao.updateShare(
                share.copy(
                    isSettled = true,
                    settledTransactionId = txId
                )
            )
            txId
        }
    }

    /**
     * Atomically persists the main expense transaction, its [GroupExpenseEntity], and all
     * associated [GroupExpenseShareEntity] records inside a single Room database transaction.
     * If any step fails or returns an invalid row ID, the entire transaction is rolled back.
     */
    suspend fun saveExpenseWithSharesAtomic(
        expenseTransaction: TransactionEntity,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ): GroupExpenseInsertResult {
        TransactionValidator.validateGroupExpenseStructure(expenseTransaction, shares)

        return runAtomic {
            if (database != null) {
                TransactionValidator.validateTransactionAgainstDatabase(expenseTransaction, database)
            }
            val smsHash = expenseTransaction.smsHash
            if (!smsHash.isNullOrBlank()) {
                val existingHashes = transactionDao.getAllSmsHashesList()
                val hasConflict = if (SmsHashUtil.isFeeHash(smsHash)) {
                    existingHashes.any { it == smsHash }
                } else {
                    SmsHashUtil.hasHashConflict(smsHash, existingHashes)
                }
                if (hasConflict) {
                    throw DuplicateSmsTransactionException()
                }
            }

            val txId = transactionDao.insert(expenseTransaction)
            if (txId <= 0L) {
                throw IllegalStateException("خطا در ثبت تراکنش اصلی هزینه مشترک")
            }

            val (groupExpenseId, shareIds) = insertGroupExpenseAndSharesInternal(
                transactionId = txId,
                shareMode = shareMode,
                shares = shares
            )

            GroupExpenseInsertResult(
                transactionId = txId,
                groupExpenseId = groupExpenseId,
                shareIds = shareIds
            )
        }
    }

    suspend fun saveExpenseWithShares(
        expenseTransaction: TransactionEntity,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ): Long = saveExpenseWithSharesAtomic(
        expenseTransaction = expenseTransaction,
        shareMode = shareMode,
        shares = shares
    ).transactionId

    suspend fun saveGroupExpense(
        transactionId: Long,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ) {
        if (shares.isEmpty()) return

        runAtomic {
            insertGroupExpenseAndSharesInternal(
                transactionId = transactionId,
                shareMode = shareMode,
                shares = shares
            )
        }
    }

    /**
     * Updates an existing transaction's group expense while preserving settlement state
     * (`isSettled` and `settledTransactionId`) for matching participant entries.
     */
    suspend fun updateGroupExpensePreservingSettlements(
        transactionId: Long,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ) {
        if (shares.isEmpty()) {
            deleteGroupExpenseByTransaction(transactionId)
            return
        }

        runAtomic {
            val existing = groupExpenseDao.getByTransactionId(transactionId)
            val createdAt = existing?.groupExpense?.createdAt ?: System.currentTimeMillis()
            val previousByKey = mutableMapOf<String, ArrayDeque<GroupExpenseShareEntity>>()
            existing?.shares?.forEach { prevShare ->
                val key = prevShare.personName.trim().lowercase()
                previousByKey.getOrPut(key) { ArrayDeque() }.addLast(prevShare)
            }

            groupExpenseDao.deleteByTransactionId(transactionId)

            val groupExpenseId = groupExpenseDao.insertGroupExpense(
                GroupExpenseEntity(
                    transactionId = transactionId,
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

            val insertedShareIds = groupExpenseDao.insertShares(shareEntities)
            if (insertedShareIds.size != shareEntities.size || insertedShareIds.any { it <= 0L }) {
                throw IllegalStateException("خطا در ثبت سهم‌های هزینه مشترک")
            }
        }
    }

    private suspend fun insertGroupExpenseAndSharesInternal(
        transactionId: Long,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>
    ): Pair<Long, List<Long>> {
        // Remove existing if any (in case of edit)
        groupExpenseDao.deleteByTransactionId(transactionId)

        val groupExpenseId = groupExpenseDao.insertGroupExpense(
            GroupExpenseEntity(
                transactionId = transactionId,
                shareMode = shareMode,
                createdAt = System.currentTimeMillis()
            )
        )
        if (groupExpenseId <= 0L) {
            throw IllegalStateException("خطا در ثبت اطلاعات هزینه مشترک")
        }

        val shareEntities = shares.map { (name, amount) ->
            GroupExpenseShareEntity(
                groupExpenseId = groupExpenseId,
                personName = name.trim(),
                amount = amount,
                isSettled = false,
                settledTransactionId = null
            )
        }

        val insertedShareIds = groupExpenseDao.insertShares(shareEntities)
        if (insertedShareIds.size != shareEntities.size || insertedShareIds.any { it <= 0L }) {
            throw IllegalStateException("خطا در ثبت سهم‌های هزینه مشترک")
        }

        return groupExpenseId to insertedShareIds
    }

    suspend fun settleShare(
        shareId: Long,
        incomeAccountId: Long? = null,
        categoryId: Long? = null,
        customNote: String? = null
    ) {
        runAtomic {
            settleShareInternal(shareId, incomeAccountId, categoryId, customNote)
        }
    }

    private suspend fun settleShareInternal(
        shareId: Long,
        incomeAccountId: Long?,
        categoryId: Long?,
        customNote: String?
    ) {
        val share = groupExpenseDao.getShareById(shareId)
            ?: throw FinancialValidationException("سهم مورد نظر یافت نشد")
        if (share.isSettled) {
            throw FinancialValidationException("این سهم قبلاً تسویه شده است")
        }
        var createdIncomeId: Long? = null

        if (incomeAccountId != null) {
            if (share.amount <= 0L) {
                throw FinancialValidationException("مبلغ سهم برای ثبت تراکنش باید بزرگتر از صفر باشد")
            }
            val now = System.currentTimeMillis()
            val note = customNote ?: "تسویه دنگ ${share.personName}"
            val incomeTransaction = TransactionEntity(
                amount = share.amount,
                type = TransactionType.INCOME,
                accountId = incomeAccountId,
                categoryId = categoryId,
                date = now,
                note = note
            )
            if (database != null) {
                TransactionValidator.validateTransactionAgainstDatabase(incomeTransaction, database)
            } else {
                TransactionValidator.validateTransactionStructure(incomeTransaction)
            }
            createdIncomeId = transactionDao.insert(incomeTransaction)
        }

        groupExpenseDao.updateShare(
            share.copy(
                isSettled = true,
                settledTransactionId = createdIncomeId
            )
        )
    }

    suspend fun unsettleShare(shareId: Long) {
        runAtomic {
            val share = groupExpenseDao.getShareById(shareId) ?: return@runAtomic
            val incomeTxId = share.settledTransactionId
            if (incomeTxId != null) {
                // Unsettle all shares linked to this income transaction before deleting it
                groupExpenseDao.unsettleSharesByTransactionId(incomeTxId)
                transactionDao.deleteById(incomeTxId)
            } else {
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = false,
                        settledTransactionId = null
                    )
                )
            }
        }
    }

    suspend fun settleMultipleShares(
        shareIds: List<Long>,
        totalAmount: Long,
        incomeAccountId: Long? = null,
        categoryId: Long? = null,
        customNote: String? = null
    ) {
        if (shareIds.isEmpty()) return
        runAtomic {
            val openShares = shareIds.distinct().mapNotNull { groupExpenseDao.getShareById(it) }
                .filter { !it.isSettled }
            if (openShares.isEmpty()) {
                throw FinancialValidationException("سهم باز معتبری برای تسویه وجود ندارد")
            }

            var createdIncomeId: Long? = null
            if (incomeAccountId != null) {
                if (totalAmount <= 0L) {
                    throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
                }
                val now = System.currentTimeMillis()
                val note = customNote ?: "تسویه دنگ‌های مشترک"
                val incomeTransaction = TransactionEntity(
                    amount = totalAmount,
                    type = TransactionType.INCOME,
                    accountId = incomeAccountId,
                    categoryId = categoryId,
                    date = now,
                    note = note
                )
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(incomeTransaction, database)
                } else {
                    TransactionValidator.validateTransactionStructure(incomeTransaction)
                }
                createdIncomeId = transactionDao.insert(incomeTransaction)
            }

            for (share in openShares) {
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = true,
                        settledTransactionId = createdIncomeId
                    )
                )
            }
        }
    }

    suspend fun settlePartialShare(
        shareId: Long,
        settleAmount: Long,
        incomeAccountId: Long? = null,
        categoryId: Long? = null,
        customNote: String? = null
    ) {
        if (settleAmount <= 0L) {
            throw FinancialValidationException("مبلغ تسویه جزئی باید بزرگتر از صفر باشد")
        }
        runAtomic {
            val share = groupExpenseDao.getShareById(shareId)
                ?: throw FinancialValidationException("سهم مورد نظر یافت نشد")
            if (share.isSettled) {
                throw FinancialValidationException("این سهم قبلاً تسویه شده است")
            }
            if (settleAmount >= share.amount) {
                settleShareInternal(shareId, incomeAccountId, categoryId, customNote)
                return@runAtomic
            }

            var createdIncomeId: Long? = null
            if (incomeAccountId != null) {
                val now = System.currentTimeMillis()
                val note = customNote ?: "تسویه جزئی دنگ ${share.personName}"
                val incomeTransaction = TransactionEntity(
                    amount = settleAmount,
                    type = TransactionType.INCOME,
                    accountId = incomeAccountId,
                    categoryId = categoryId,
                    date = now,
                    note = note
                )
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(incomeTransaction, database)
                } else {
                    TransactionValidator.validateTransactionStructure(incomeTransaction)
                }
                createdIncomeId = transactionDao.insert(incomeTransaction)
            }

            val remainingAmount = share.amount - settleAmount
            groupExpenseDao.updateShare(
                share.copy(amount = remainingAmount)
            )

            val settledShare = GroupExpenseShareEntity(
                groupExpenseId = share.groupExpenseId,
                personName = share.personName,
                amount = settleAmount,
                isSettled = true,
                settledTransactionId = createdIncomeId
            )
            groupExpenseDao.insertShares(listOf(settledShare))
        }
    }

    suspend fun settlePartialPersonDebt(
        personName: String,
        amountToSettle: Long,
        incomeAccountId: Long? = null,
        categoryId: Long? = null,
        customNote: String? = null
    ) {
        if (personName.isBlank()) {
            throw FinancialValidationException("نام شخص برای تسویه مشخص نشده است")
        }
        if (amountToSettle <= 0L) {
            throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
        }
        runAtomic {
            val allExpenses = groupExpenseDao.getAllWithSharesList()
            val openSharesWithDate = allExpenses.flatMap { exp ->
                val date = exp.transaction?.date ?: exp.groupExpense.createdAt
                exp.shares.filter { !it.isSettled && it.personName.equals(personName, ignoreCase = true) }
                    .map { it to date }
            }.sortedBy { it.second }

            var remainingToSettle = amountToSettle
            var totalActuallySettled = 0L
            val fullySettledShareIds = mutableListOf<Long>()
            val partiallySettledShares = mutableListOf<Pair<GroupExpenseShareEntity, Long>>()

            for ((share, _) in openSharesWithDate) {
                if (remainingToSettle <= 0) break
                if (remainingToSettle >= share.amount) {
                    fullySettledShareIds.add(share.id)
                    remainingToSettle -= share.amount
                    totalActuallySettled += share.amount
                } else {
                    partiallySettledShares.add(share to remainingToSettle)
                    totalActuallySettled += remainingToSettle
                    remainingToSettle = 0
                }
            }

            if (totalActuallySettled <= 0L) {
                throw FinancialValidationException("سهم باز معتبری برای این شخص وجود ندارد")
            }

            var createdIncomeId: Long? = null
            if (incomeAccountId != null) {
                val now = System.currentTimeMillis()
                val note = customNote ?: "تسویه دنگ $personName"
                val incomeTransaction = TransactionEntity(
                    amount = totalActuallySettled,
                    type = TransactionType.INCOME,
                    accountId = incomeAccountId,
                    categoryId = categoryId,
                    date = now,
                    note = note
                )
                if (database != null) {
                    TransactionValidator.validateTransactionAgainstDatabase(incomeTransaction, database)
                } else {
                    TransactionValidator.validateTransactionStructure(incomeTransaction)
                }
                createdIncomeId = transactionDao.insert(incomeTransaction)
            }

            for (shareId in fullySettledShareIds) {
                val share = groupExpenseDao.getShareById(shareId) ?: continue
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = true,
                        settledTransactionId = createdIncomeId
                    )
                )
            }

            for ((share, paidAmount) in partiallySettledShares) {
                val remainingAmount = share.amount - paidAmount
                groupExpenseDao.updateShare(
                    share.copy(amount = remainingAmount)
                )
                val settledShare = GroupExpenseShareEntity(
                    groupExpenseId = share.groupExpenseId,
                    personName = share.personName,
                    amount = paidAmount,
                    isSettled = true,
                    settledTransactionId = createdIncomeId
                )
                groupExpenseDao.insertShares(listOf(settledShare))
            }
        }
    }

    suspend fun deleteGroupExpenseByTransaction(transactionId: Long) {
        groupExpenseDao.deleteByTransactionId(transactionId)
    }
}
