package com.example.data.repository

import android.database.sqlite.SQLiteConstraintException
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
import com.example.domain.group.GroupExpenseSyncHelper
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

    internal val handlesAtomicDebtSync: Boolean
        get() = database != null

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
            if (share.amount <= 0L) continue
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

    /**
     * Links an existing, user-owned INCOME transaction as a settlement reference for a single
     * open share. Enforces exact amount equality and marks `settlementTransactionOwned = false`
     * so editing, removing, or unsettling the share NEVER deletes the external transaction.
     */
    suspend fun settleShareWithTransactionId(shareId: Long, transactionId: Long) {
        if (shareId <= 0L || transactionId <= 0L) {
            throw FinancialValidationException("شناسه سهم یا تراکنش تسویه نامعتبر است")
        }
        runAtomic {
            val share = groupExpenseDao.getShareById(shareId)
                ?: throw FinancialValidationException("سهم مورد نظر یافت نشد")
            if (share.isSettled) {
                throw FinancialValidationException("این سهم قبلاً تسویه شده است")
            }
            if (share.amount <= 0L) {
                throw FinancialValidationException("مبلغ سهم برای تسویه باید بزرگتر از صفر باشد")
            }
            val tx = transactionDao.getByIdSync(transactionId)
                ?: throw FinancialValidationException("تراکنش تسویه انتخاب‌شده یافت نشد")
            if (tx.type != TransactionType.INCOME || tx.amount <= 0L) {
                throw FinancialValidationException("تراکنش تسویه دنگ باید یک درآمد معتبر باشد")
            }
            if (tx.amount != share.amount) {
                throw FinancialValidationException("مبلغ تراکنش انتخاب‌شده باید دقیقاً برابر مبلغ سهم باشد")
            }
            val alreadyLinked = groupExpenseDao.getSharesBySettledTransactionId(transactionId)
            if (alreadyLinked.isNotEmpty()) {
                throw FinancialValidationException("این تراکنش قبلاً به تسویه سهم دیگری متصل شده است")
            }
            if (database != null && database.debtDao().getBySettlementTransactionId(transactionId) != null) {
                throw FinancialValidationException("این تراکنش قبلاً برای تسویه یک بدهی ثبت شده است")
            }
            groupExpenseDao.updateShare(
                share.copy(
                    isSettled = true,
                    settledTransactionId = transactionId,
                    settlementTransactionOwned = false
                )
            )
        }
    }

    /**
     * Links an existing, user-owned INCOME transaction as a settlement reference across multiple
     * open shares belonging to the same participant. Enforces exact aggregate amount equality and
     * marks `settlementTransactionOwned = false` so the external transaction is never auto-deleted.
     */
    suspend fun settleMultipleSharesWithTransactionId(
        shareIds: List<Long>,
        transactionId: Long
    ) {
        if (shareIds.isEmpty()) {
            throw FinancialValidationException("هیچ سهمی برای تسویه انتخاب نشده است")
        }
        if (transactionId <= 0L) {
            throw FinancialValidationException("شناسه تراکنش تسویه نامعتبر است")
        }
        val uniqueIds = shareIds.distinct()
        if (uniqueIds.size != shareIds.size) {
            throw FinancialValidationException("شناسه سهم تکراری در لیست تسویه وجود دارد")
        }
        runAtomic {
            val requestedShares = uniqueIds.map { id ->
                groupExpenseDao.getShareById(id)
                    ?: throw FinancialValidationException("یکی از سهم‌های انتخاب‌شده یافت نشد")
            }
            if (requestedShares.any { it.isSettled }) {
                throw FinancialValidationException("یکی از سهم‌های انتخاب‌شده قبلاً تسویه شده است")
            }
            if (requestedShares.any { it.amount <= 0L }) {
                throw FinancialValidationException("مبلغ تمامی سهم‌ها برای تسویه باید بزرگتر از صفر باشد")
            }
            val distinctPeople = requestedShares.map { it.personName.trim().lowercase() }.distinct()
            if (distinctPeople.size > 1) {
                throw FinancialValidationException("تسویه یکجا فقط برای سهم‌های یک شخص مجاز است")
            }

            val tx = transactionDao.getByIdSync(transactionId)
                ?: throw FinancialValidationException("تراکنش تسویه انتخاب‌شده یافت نشد")
            if (tx.type != TransactionType.INCOME || tx.amount <= 0L) {
                throw FinancialValidationException("تراکنش تسویه دنگ باید یک درآمد معتبر باشد")
            }
            val exactTotal = requestedShares.sumOf { it.amount }
            if (tx.amount != exactTotal) {
                throw FinancialValidationException("مبلغ تراکنش انتخاب‌شده با مجموع سهم‌های انتخاب‌شده همخوانی ندارد")
            }
            if (groupExpenseDao.getSharesBySettledTransactionId(transactionId).isNotEmpty()) {
                throw FinancialValidationException("این تراکنش قبلاً به تسویه سهم دیگری متصل شده است")
            }
            if (database != null && database.debtDao().getBySettlementTransactionId(transactionId) != null) {
                throw FinancialValidationException("این تراکنش قبلاً برای تسویه یک بدهی ثبت شده است")
            }

            for (share in requestedShares) {
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = true,
                        settledTransactionId = transactionId,
                        settlementTransactionOwned = false
                    )
                )
            }
        }
    }

    /**
     * Atomically inserts a caller-supplied INCOME transaction (e.g., an incoming bank SMS deposit)
     * and links it to settle a single open share. Enforces exact amount equality and marks
     * `settlementTransactionOwned = false` so the user's independent income record is never
     * auto-deleted if the group expense is later edited or removed.
     */
    suspend fun settleShareWithIncomeTransaction(
        shareId: Long,
        incomeTransaction: TransactionEntity,
        alternateSmsHashes: Set<String> = emptySet()
    ): Long {
        if (shareId <= 0L) {
            throw FinancialValidationException("شناسه سهم نامعتبر است")
        }
        val normalizedTx = incomeTransaction.copy(
            smsHash = SmsHashUtil.normalizeSmsHash(incomeTransaction.smsHash)
        )
        if (normalizedTx.type != TransactionType.INCOME) {
            throw FinancialValidationException("تراکنش تسویه دنگ باید از نوع درآمد باشد")
        }
        TransactionValidator.validateTransactionStructure(normalizedTx)

        return runAtomic {
            if (database != null) {
                TransactionValidator.validateTransactionAgainstDatabase(normalizedTx, database)
            }
            val share = groupExpenseDao.getShareById(shareId)
                ?: throw FinancialValidationException("سهم مورد نظر یافت نشد")
            if (share.isSettled) {
                throw FinancialValidationException("این سهم قبلاً تسویه شده است")
            }
            if (share.amount <= 0L) {
                throw FinancialValidationException("مبلغ سهم برای تسویه باید بزرگتر از صفر باشد")
            }
            if (normalizedTx.amount != share.amount) {
                throw FinancialValidationException("مبلغ تراکنش واریز باید دقیقاً برابر مبلغ سهم باشد")
            }

            val smsHash = normalizedTx.smsHash
            if (smsHash != null || alternateSmsHashes.isNotEmpty()) {
                val existingHashes = transactionDao.getAllSmsHashesList()
                if (SmsHashUtil.hasAnyHashConflict(smsHash, alternateSmsHashes, existingHashes)) {
                    throw DuplicateSmsTransactionException()
                }
            }
            val txId = try {
                transactionDao.insert(normalizedTx)
            } catch (e: SQLiteConstraintException) {
                if (e.message.orEmpty().contains("smsHash", ignoreCase = true) ||
                    e.message.orEmpty().contains("UNIQUE", ignoreCase = true)
                ) {
                    throw DuplicateSmsTransactionException()
                }
                throw e
            }
            if (txId <= 0L) {
                throw IllegalStateException("خطا در ثبت تراکنش تسویه دنگ")
            }
            groupExpenseDao.updateShare(
                share.copy(
                    isSettled = true,
                    settledTransactionId = txId,
                    settlementTransactionOwned = false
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
        shares: List<Pair<String, Long>>,
        alternateSmsHashes: Set<String> = emptySet()
    ): GroupExpenseInsertResult {
        val normalizedTx = expenseTransaction.copy(
            smsHash = SmsHashUtil.normalizeSmsHash(expenseTransaction.smsHash)
        )
        TransactionValidator.validateGroupExpenseStructure(normalizedTx, shares)

        return runAtomic {
            if (database != null) {
                TransactionValidator.validateTransactionAgainstDatabase(normalizedTx, database)
            }
            val smsHash = normalizedTx.smsHash
            if (smsHash != null || alternateSmsHashes.isNotEmpty()) {
                val existingHashes = transactionDao.getAllSmsHashesList()
                if (SmsHashUtil.hasAnyHashConflict(smsHash, alternateSmsHashes, existingHashes)) {
                    throw DuplicateSmsTransactionException()
                }
            }

            val txId = try {
                transactionDao.insert(normalizedTx)
            } catch (e: SQLiteConstraintException) {
                if (e.message.orEmpty().contains("smsHash", ignoreCase = true) ||
                    e.message.orEmpty().contains("UNIQUE", ignoreCase = true)
                ) {
                    throw DuplicateSmsTransactionException()
                }
                throw e
            }
            if (txId <= 0L) {
                throw IllegalStateException("خطا در ثبت تراکنش اصلی هزینه مشترک")
            }

            val (groupExpenseId, shareIds) = insertGroupExpenseAndSharesInternal(
                transactionId = txId,
                shareMode = shareMode,
                shares = shares
            )

            if (database != null) {
                com.example.domain.debt.DebtSyncPolicy.syncAutoDebtOnInsert(
                    transactionId = txId,
                    transaction = normalizedTx,
                    db = database
                )
            }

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
     * Updates an existing transaction's group expense safely:
     * preserves settlement state ONLY when a participant remains with the exact same total share
     * amount; detaches external settlement transactions without deleting them; cleans up
     * exclusively-owned settlement transactions only when safe; rejects edits that would corrupt
     * cross-expense combined settlements.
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
            val parentTx = transactionDao.getByIdSync(transactionId)
            if (parentTx != null) {
                TransactionValidator.validateGroupExpenseStructure(parentTx, shares)
            } else {
                val sum = shares.sumOf { it.second }
                TransactionValidator.validateGroupShares(maxOf(sum, 1L), shares)
            }
            GroupExpenseSyncHelper.replaceGroupExpenseSafely(
                transactionId = transactionId,
                shareMode = shareMode,
                newShares = shares,
                groupDao = groupExpenseDao,
                transactionDao = transactionDao,
                database = database
            )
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
                settledTransactionId = null,
                settlementTransactionOwned = false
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
        if (share.amount <= 0L) {
            throw FinancialValidationException("مبلغ سهم برای تسویه باید بزرگتر از صفر باشد")
        }
        var createdIncomeId: Long? = null

        if (incomeAccountId != null) {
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
            if (createdIncomeId <= 0L) {
                throw IllegalStateException("خطا در ثبت تراکنش تسویه دنگ")
            }
        }

        groupExpenseDao.updateShare(
            share.copy(
                isSettled = true,
                settledTransactionId = createdIncomeId,
                settlementTransactionOwned = createdIncomeId != null
            )
        )
    }

    suspend fun unsettleShare(shareId: Long) {
        runAtomic {
            val share = groupExpenseDao.getShareById(shareId) ?: return@runAtomic
            if (!share.isSettled) return@runAtomic

            val incomeTxId = share.settledTransactionId
            val affectedPairs = if (incomeTxId != null) {
                val linkedShares = groupExpenseDao.getSharesBySettledTransactionId(incomeTxId)
                val isExclusivelyOwned = linkedShares.isNotEmpty() &&
                    linkedShares.all { it.settlementTransactionOwned }

                // Detach all shares referencing this settlement tx first
                groupExpenseDao.unsettleSharesByTransactionId(incomeTxId)

                // Delete ONLY if exclusively owned by this settlement and free of incompatible deps
                if (isExclusivelyOwned &&
                    GroupExpenseSyncHelper.canSafelyDeleteOwnedSettlementTransaction(
                        txId = incomeTxId,
                        groupDao = groupExpenseDao,
                        transactionDao = transactionDao,
                        database = database
                    )
                ) {
                    transactionDao.deleteById(incomeTxId)
                }

                linkedShares.map { it.groupExpenseId to it.personName }
            } else {
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = false,
                        settledTransactionId = null,
                        settlementTransactionOwned = false
                    )
                )
                listOf(share.groupExpenseId to share.personName)
            }

            // Merge fragmented open shares for the same person within each affected group expense
            affectedPairs
                .distinctBy { it.first to it.second.trim().lowercase() }
                .forEach { (groupExpenseId, personName) ->
                    GroupExpenseSyncHelper.mergeOpenSharesForPerson(
                        groupExpenseId = groupExpenseId,
                        personName = personName,
                        groupDao = groupExpenseDao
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
        if (shareIds.isEmpty()) {
            throw FinancialValidationException("هیچ سهمی برای تسویه انتخاب نشده است")
        }
        val uniqueIds = shareIds.distinct()
        if (uniqueIds.size != shareIds.size) {
            throw FinancialValidationException("شناسه سهم تکراری در لیست تسویه وجود دارد")
        }
        runAtomic {
            val requestedShares = uniqueIds.map { id ->
                groupExpenseDao.getShareById(id)
                    ?: throw FinancialValidationException("یکی از سهم‌های انتخاب‌شده یافت نشد")
            }
            if (requestedShares.any { it.isSettled }) {
                throw FinancialValidationException("یکی از سهم‌های انتخاب‌شده قبلاً تسویه شده است")
            }
            if (requestedShares.any { it.amount <= 0L }) {
                throw FinancialValidationException("مبلغ تمامی سهم‌ها برای تسویه باید بزرگتر از صفر باشد")
            }
            val distinctPeople = requestedShares.map { it.personName.trim().lowercase() }.distinct()
            if (distinctPeople.size > 1) {
                throw FinancialValidationException("تسویه یکجا فقط برای سهم‌های یک شخص مجاز است")
            }

            val exactTotal = requestedShares.sumOf { it.amount }
            if (exactTotal <= 0L) {
                throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
            }
            var createdIncomeId: Long? = null
            if (incomeAccountId != null) {
                if (totalAmount <= 0L) {
                    throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
                }
                if (totalAmount != exactTotal) {
                    throw FinancialValidationException("مبلغ تسویه با مجموع سهم‌های انتخاب‌شده همخوانی ندارد")
                }
                val now = System.currentTimeMillis()
                val note = customNote ?: "تسویه دنگ‌های مشترک"
                val incomeTransaction = TransactionEntity(
                    amount = exactTotal,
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
                if (createdIncomeId <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش تسویه دنگ‌ها")
                }
            } else if (totalAmount != 0L && totalAmount != exactTotal) {
                throw FinancialValidationException("مبلغ تسویه با مجموع سهم‌های انتخاب‌شده همخوانی ندارد")
            }

            for (share in requestedShares) {
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = true,
                        settledTransactionId = createdIncomeId,
                        settlementTransactionOwned = createdIncomeId != null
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
            if (share.amount <= 0L) {
                throw FinancialValidationException("مبلغ سهم برای تسویه باید بزرگتر از صفر باشد")
            }
            if (settleAmount > share.amount) {
                throw FinancialValidationException("مبلغ تسویه جزئی نمی‌تواند بیشتر از مبلغ سهم باشد")
            }
            if (settleAmount == share.amount) {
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
                if (createdIncomeId <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش تسویه جزئی")
                }
            }

            val remainingAmount = share.amount - settleAmount
            groupExpenseDao.updateShare(
                share.copy(
                    amount = remainingAmount,
                    isSettled = false,
                    settledTransactionId = null,
                    settlementTransactionOwned = false
                )
            )

            val settledShare = GroupExpenseShareEntity(
                groupExpenseId = share.groupExpenseId,
                personName = share.personName,
                amount = settleAmount,
                isSettled = true,
                settledTransactionId = createdIncomeId,
                settlementTransactionOwned = createdIncomeId != null
            )
            val insertedIds = groupExpenseDao.insertShares(listOf(settledShare))
            if (insertedIds.size != 1 || insertedIds.first() <= 0L) {
                throw IllegalStateException("خطا در ثبت سهم تسویه‌شده جزئی")
            }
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
                exp.shares.filter {
                    !it.isSettled &&
                        it.amount > 0L &&
                        it.personName.trim().equals(personName.trim(), ignoreCase = true)
                }.map { it to date }
            }.sortedBy { it.second }

            val totalOpenDebt = openSharesWithDate.sumOf { it.first.amount }
            if (totalOpenDebt <= 0L) {
                throw FinancialValidationException("سهم باز معتبری برای این شخص وجود ندارد")
            }
            if (amountToSettle > totalOpenDebt) {
                throw FinancialValidationException("مبلغ تسویه بیشتر از کل بدهی باز این شخص است")
            }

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

            if (totalActuallySettled != amountToSettle) {
                throw FinancialValidationException("مبلغ تسویه جزئی با سهم‌های باز شخص همخوانی ندارد")
            }

            var createdIncomeId: Long? = null
            if (incomeAccountId != null) {
                val now = System.currentTimeMillis()
                val note = customNote ?: "تسویه دنگ ${personName.trim()}"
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
                if (createdIncomeId <= 0L) {
                    throw IllegalStateException("خطا در ثبت تراکنش تسویه دنگ")
                }
            }

            for (shareId in fullySettledShareIds) {
                val share = groupExpenseDao.getShareById(shareId) ?: continue
                groupExpenseDao.updateShare(
                    share.copy(
                        isSettled = true,
                        settledTransactionId = createdIncomeId,
                        settlementTransactionOwned = createdIncomeId != null
                    )
                )
            }

            for ((share, paidAmount) in partiallySettledShares) {
                val remainingAmount = share.amount - paidAmount
                groupExpenseDao.updateShare(
                    share.copy(
                        amount = remainingAmount,
                        isSettled = false,
                        settledTransactionId = null,
                        settlementTransactionOwned = false
                    )
                )
                val settledShare = GroupExpenseShareEntity(
                    groupExpenseId = share.groupExpenseId,
                    personName = share.personName,
                    amount = paidAmount,
                    isSettled = true,
                    settledTransactionId = createdIncomeId,
                    settlementTransactionOwned = createdIncomeId != null
                )
                val insertedIds = groupExpenseDao.insertShares(listOf(settledShare))
                if (insertedIds.size != 1 || insertedIds.first() <= 0L) {
                    throw IllegalStateException("خطا در ثبت سهم تسویه‌شده جزئی")
                }
            }
        }
    }

    suspend fun deleteGroupExpenseByTransaction(transactionId: Long) {
        runAtomic {
            GroupExpenseSyncHelper.removeGroupExpenseSafely(
                transactionId = transactionId,
                groupDao = groupExpenseDao,
                transactionDao = transactionDao,
                database = database
            )
        }
    }
}
