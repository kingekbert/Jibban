package com.example.domain.group

import com.example.data.local.dao.GroupExpenseDao
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionType
import com.example.domain.validation.FinancialValidationException

/**
 * Shared atomic helper for safe group expense updates, removal, and partial-share merging.
 *
 * Policy for settled participants during group expense editing:
 * - If a previously settled participant remains with the exact same total share amount, their
 *   existing settlement state (`isSettled`, `settledTransactionId`, and any remaining open portion
 *   from partial settlements) is preserved cleanly.
 * - If a settled participant's share amount changes, or the participant is removed/renamed, or the
 *   group expense is disabled/converted away from EXPENSE:
 *   - We NEVER preserve `isSettled = true` for a mismatched amount and NEVER leave an orphan
 *     settlement transaction behind.
 *   - If the invalidated settlement transaction is exclusively tied to this group expense, it is
 *     atomically deleted so bank balances stay exact.
 *   - If the invalidated settlement transaction is shared with another group expense (from a
 *     multi-expense person settlement), the edit is rejected with a clear validation error asking
 *     the user to unsettle that combined settlement first.
 */
object GroupExpenseSyncHelper {

    suspend fun replaceGroupExpenseSafely(
        transactionId: Long,
        shareMode: GroupExpenseShareMode,
        newShares: List<Pair<String, Long>>,
        groupDao: GroupExpenseDao,
        transactionDao: TransactionDao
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
        val invalidatedTxIds = mutableSetOf<Long>()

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
                        tx != null && tx.type == TransactionType.INCOME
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
                                settledTransactionId = txId
                            )
                        )
                        if (txId != null) preservedTxIds.add(txId)
                        settledSum += settledRow.amount
                    } else {
                        // Underlying settlement tx no longer valid -> restore as open amount
                        // (will be merged into remainingOpen below)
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
                            settledTransactionId = null
                        )
                    )
                }
            } else {
                prevSettled.mapNotNull { it.settledTransactionId }.forEach { invalidatedTxIds.add(it) }
                plannedShares.add(
                    GroupExpenseShareEntity(
                        groupExpenseId = 0L,
                        personName = trimmed,
                        amount = newAmount,
                        isSettled = false,
                        settledTransactionId = null
                    )
                )
            }
        }

        // Any remaining participants were removed or renamed -> invalidate their settled transactions
        existingByKey.values.flatten()
            .filter { it.isSettled }
            .mapNotNull { it.settledTransactionId }
            .forEach { invalidatedTxIds.add(it) }

        // Ensure no invalidated settlement tx is shared with another group expense or still preserved
        validateInvalidatedSettlementTransactions(
            invalidatedTxIds = invalidatedTxIds,
            preservedTxIds = preservedTxIds,
            currentGroupExpenseId = existingGroupId,
            groupDao = groupDao
        )

        // Atomically replace group expense + shares and remove invalidated unshared settlement txs
        groupDao.deleteByTransactionId(transactionId)
        for (txId in invalidatedTxIds) {
            transactionDao.deleteById(txId)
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
     * Safely removes a group expense when disabled or converted away from EXPENSE, cleaning up
     * exclusive settlement transactions and rejecting if a combined cross-expense settlement exists.
     */
    suspend fun removeGroupExpenseSafely(
        transactionId: Long,
        groupDao: GroupExpenseDao,
        transactionDao: TransactionDao
    ) {
        val existingGroup = groupDao.getByTransactionId(transactionId) ?: return
        val invalidatedTxIds = existingGroup.shares
            .filter { it.isSettled }
            .mapNotNull { it.settledTransactionId }
            .toSet()

        validateInvalidatedSettlementTransactions(
            invalidatedTxIds = invalidatedTxIds,
            preservedTxIds = emptySet(),
            currentGroupExpenseId = existingGroup.groupExpense.id,
            groupDao = groupDao
        )

        groupDao.deleteByTransactionId(transactionId)
        for (txId in invalidatedTxIds) {
            transactionDao.deleteById(txId)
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
        groupDao.updateShare(primary.copy(amount = combinedAmount))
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
