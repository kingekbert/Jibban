package com.example.domain.group

import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.GroupExpenseDao
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionType
import com.example.domain.validation.FinancialValidationException

/**
 * Shared atomic helper for safe group expense updates, removal, ownership-verified settlement
 * cleanup, and partial-share merging.
 *
 * Ownership & safety policy for settlement transactions:
 * - Pre-existing or externally supplied income transactions linked as settlement references
 *   (`settlementTransactionOwned == false`) are NEVER deleted when a share is edited, renamed,
 *   removed, or unsettled; they are only detached safely.
 * - Synthetic income transactions explicitly created by a group settlement operation
 *   (`settlementTransactionOwned == true`) are deleted ONLY after verifying that:
 *     1. Every share referencing the transaction marks `settlementTransactionOwned == true`,
 *     2. No other group expense or preserved share still references it, and
 *     3. It has no incompatible financial dependencies (SMS hash, recurring link, transfer link,
 *        savings goal entries, debt source/settlement links, or owned group expense).
 * - If an invalidated settlement transaction (owned or external) is shared with another group
 *   expense or preserved share, the edit is rejected with a clear validation error so combined
 *   cross-expense settlements are never corrupted.
 */
object GroupExpenseSyncHelper {

    /**
     * Verifies that a detached settlement transaction is safe to delete without removing any
     * user-owned financial record or cascade-deleting unrelated savings, debt, transfer, or
     * group expense dependencies.
     *
     * Must be called AFTER detaching the invalidated shares from [txId] inside the active DB
     * transaction.
     */
    suspend fun canSafelyDeleteOwnedSettlementTransaction(
        txId: Long,
        groupDao: GroupExpenseDao,
        transactionDao: TransactionDao,
        database: FinTrackDatabase? = null
    ): Boolean {
        val tx = transactionDao.getByIdSync(txId) ?: return false
        if (tx.type != TransactionType.INCOME) return false
        if (!tx.smsHash.isNullOrBlank()) return false
        if (tx.recurringId != null) return false
        if (tx.linkedTransferId != null) return false
        if (transactionDao.getLinkedTransferFees(txId).isNotEmpty()) return false
        if (groupDao.getByTransactionId(txId) != null) return false
        if (groupDao.getSharesBySettledTransactionId(txId).isNotEmpty()) return false
        if (database != null) {
            if (database.savingsGoalDao().getEntriesByTransactionId(txId).isNotEmpty()) return false
            if (database.debtDao().getBySourceTransactionId(txId) != null) return false
            if (database.debtDao().getBySettlementTransactionId(txId) != null) return false
            if (database.chequeDao().getByClearedTransactionId(txId) != null) return false
        }
        return true
    }

    suspend fun replaceGroupExpenseSafely(
        transactionId: Long,
        shareMode: GroupExpenseShareMode,
        newShares: List<Pair<String, Long>>,
        groupDao: GroupExpenseDao,
        transactionDao: TransactionDao,
        database: FinTrackDatabase? = null
    ) {
        val existingGroup = groupDao.getByTransactionId(transactionId)
        val existingGroupId = existingGroup?.groupExpense?.id
        val createdAt = existingGroup?.groupExpense?.createdAt ?: System.currentTimeMillis()

        val existingByKey = linkedMapOf<String, MutableList<GroupExpenseShareEntity>>()
        existingGroup?.shares?.forEach { prev ->
            val key = prev.personName.trim().lowercase()
            existingByKey.getOrPut(key) { mutableListOf() }.add(prev)
        }

        val plannedShares = mutableListOf<GroupExpenseShareEntity>()
        val preservedTxIds = mutableSetOf<Long>()
        val invalidatedSharesByTxId = linkedMapOf<Long, MutableList<GroupExpenseShareEntity>>()

        for ((rawName, newAmount) in newShares) {
            val trimmed = rawName.trim()
            val key = trimmed.lowercase()
            val prevRows = existingByKey.remove(key).orEmpty()
            val prevSettled = prevRows.filter { it.isSettled }
            val prevTotal = prevRows.sumOf { it.amount }

            if (prevSettled.isNotEmpty() && newAmount == prevTotal) {
                var settledSum = 0L
                for (settledRow in prevSettled) {
                    val txId = settledRow.settledTransactionId
                    val txStillValid = if (txId != null) {
                        val tx = transactionDao.getByIdSync(txId)
                        if (tx != null && tx.type == TransactionType.INCOME && tx.amount > 0L) {
                            val allLinked = groupDao.getSharesBySettledTransactionId(txId)
                            allLinked.sumOf { it.amount } == tx.amount
                        } else {
                            false
                        }
                    } else {
                        true
                    }

                    if (txStillValid) {
                        plannedShares.add(
                            GroupExpenseShareEntity(
                                groupExpenseId = 0L, // populated after groupExpense insert
                                personName = trimmed,
                                amount = settledRow.amount,
                                isSettled = true,
                                settledTransactionId = txId,
                                settlementTransactionOwned = settledRow.settlementTransactionOwned
                            )
                        )
                        if (txId != null) preservedTxIds.add(txId)
                        settledSum += settledRow.amount
                    } else {
                        // Underlying settlement tx no longer valid -> detach and restore as open
                    }
                }
                val remainingOpen = newAmount - settledSum
                if (remainingOpen > 0L) {
                    plannedShares.add(
                        GroupExpenseShareEntity(
                            groupExpenseId = 0L,
                            personName = trimmed,
                            amount = remainingOpen,
                            isSettled = false,
                            settledTransactionId = null,
                            settlementTransactionOwned = false
                        )
                    )
                }
            } else {
                prevSettled.forEach { settledRow ->
                    val txId = settledRow.settledTransactionId
                    if (txId != null) {
                        invalidatedSharesByTxId.getOrPut(txId) { mutableListOf() }.add(settledRow)
                    }
                }
                plannedShares.add(
                    GroupExpenseShareEntity(
                        groupExpenseId = 0L,
                        personName = trimmed,
                        amount = newAmount,
                        isSettled = false,
                        settledTransactionId = null,
                        settlementTransactionOwned = false
                    )
                )
            }
        }

        // Any remaining participants were removed or renamed -> invalidate their settlement links
        existingByKey.values.flatten()
            .filter { it.isSettled }
            .forEach { settledRow ->
                val txId = settledRow.settledTransactionId
                if (txId != null) {
                    invalidatedSharesByTxId.getOrPut(txId) { mutableListOf() }.add(settledRow)
                }
            }

        // Reject if any invalidated settlement tx is shared with another group expense or preserved share
        validateInvalidatedSettlementTransactions(
            invalidatedTxIds = invalidatedSharesByTxId.keys,
            preservedTxIds = preservedTxIds,
            currentGroupExpenseId = existingGroupId,
            groupDao = groupDao
        )

        // Atomically replace group expense + shares (detaching all previous share references)
        groupDao.deleteByTransactionId(transactionId)

        // Delete ONLY settlement transactions that are exclusively owned by the invalidated
        // settlement and have no incompatible dependencies (never delete pre-existing/external txs!)
        for ((txId, invalidatedShares) in invalidatedSharesByTxId) {
            val exclusivelyOwned = invalidatedShares.isNotEmpty() &&
                invalidatedShares.all { it.settlementTransactionOwned }
            if (exclusivelyOwned &&
                canSafelyDeleteOwnedSettlementTransaction(txId, groupDao, transactionDao, database)
            ) {
                transactionDao.deleteById(txId)
            }
        }

        val groupExpenseId = groupDao.insertGroupExpense(
            GroupExpenseEntity(
                transactionId = transactionId,
                shareMode = shareMode,
                createdAt = createdAt
            )
        )
        if (groupExpenseId <= 0L) {
            throw IllegalStateException("خطا در ثبت اطلاعات هزینه مشترک")
        }

        val shareEntities = plannedShares.map { it.copy(groupExpenseId = groupExpenseId) }
        val insertedShareIds = groupDao.insertShares(shareEntities)
        if (insertedShareIds.size != shareEntities.size || insertedShareIds.any { it <= 0L }) {
            throw IllegalStateException("خطا در ثبت سهم‌های هزینه مشترک")
        }
    }

    /**
     * Safely removes a group expense when disabled or converted away from EXPENSE:
     * - Rejects removal if any settled share belongs to a combined cross-expense settlement.
     * - Detaches external/pre-existing settlement references WITHOUT deleting those transactions.
     * - Deletes exclusively-owned synthetic settlement transactions only after verifying they have
     *   no incompatible financial dependencies.
     */
    suspend fun removeGroupExpenseSafely(
        transactionId: Long,
        groupDao: GroupExpenseDao,
        transactionDao: TransactionDao,
        database: FinTrackDatabase? = null
    ) {
        val existingGroup = groupDao.getByTransactionId(transactionId) ?: return
        val invalidatedSharesByTxId = linkedMapOf<Long, MutableList<GroupExpenseShareEntity>>()
        existingGroup.shares
            .filter { it.isSettled }
            .forEach { share ->
                val txId = share.settledTransactionId
                if (txId != null) {
                    invalidatedSharesByTxId.getOrPut(txId) { mutableListOf() }.add(share)
                }
            }

        validateInvalidatedSettlementTransactions(
            invalidatedTxIds = invalidatedSharesByTxId.keys,
            preservedTxIds = emptySet(),
            currentGroupExpenseId = existingGroup.groupExpense.id,
            groupDao = groupDao
        )

        groupDao.deleteByTransactionId(transactionId)

        for ((txId, invalidatedShares) in invalidatedSharesByTxId) {
            val exclusivelyOwned = invalidatedShares.isNotEmpty() &&
                invalidatedShares.all { it.settlementTransactionOwned }
            if (exclusivelyOwned &&
                canSafelyDeleteOwnedSettlementTransaction(txId, groupDao, transactionDao, database)
            ) {
                transactionDao.deleteById(txId)
            }
        }
    }

    /**
     * Merges fragmented open shares for the same participant within a single group expense
     * (e.g., after unsettling a partial payment) so duplicate open rows never accumulate.
     */
    suspend fun mergeOpenSharesForPerson(
        groupExpenseId: Long,
        personName: String,
        groupDao: GroupExpenseDao
    ) {
        val normalized = personName.trim().lowercase()
        val openRows = groupDao.getSharesByGroupExpenseId(groupExpenseId)
            .filter { !it.isSettled && it.personName.trim().lowercase() == normalized }
            .sortedBy { it.id }

        if (openRows.size <= 1) return

        val primary = openRows.first()
        val combinedAmount = openRows.sumOf { it.amount }
        groupDao.updateShare(primary.copy(amount = combinedAmount, settlementTransactionOwned = false))
        for (extra in openRows.drop(1)) {
            groupDao.deleteShareById(extra.id)
        }
    }

    private suspend fun validateInvalidatedSettlementTransactions(
        invalidatedTxIds: Set<Long>,
        preservedTxIds: Set<Long>,
        currentGroupExpenseId: Long?,
        groupDao: GroupExpenseDao
    ) {
        for (txId in invalidatedTxIds) {
            if (txId in preservedTxIds) {
                throw FinancialValidationException(
                    "تراکنش تسویه این سهم مشترک با سهم دیگری است؛ ابتدا وضعیت تسویه آن را لغو کنید"
                )
            }
            val linkedShares = groupDao.getSharesBySettledTransactionId(txId)
            val usedInOtherGroupExpense = linkedShares.any { it.groupExpenseId != currentGroupExpenseId }
            if (usedInOtherGroupExpense) {
                throw FinancialValidationException(
                    "سهم تسویه‌شده این شخص در یک تسویه جمعی با سایر هزینه‌های مشترک ثبت شده است؛ ابتدا آن تسویه را لغو کنید"
                )
            }
        }
    }
}
