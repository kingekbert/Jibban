package com.example.domain.transaction

import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.SavingsGoalEntryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.domain.debt.DebtSyncPolicy
import com.example.domain.group.GroupExpenseSyncHelper
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.TransactionValidator
import com.example.util.SmsHashUtil
import java.util.UUID

/**
 * Complete immutable snapshot captured immediately before an atomic transaction deletion,
 * enabling faithful, idempotent Undo restoration across all dependent financial tables.
 */
data class DeletedTransactionSnapshot(
    val snapshotId: String = UUID.randomUUID().toString(),
    val transaction: TransactionEntity,
    val companionTransferFees: List<TransactionEntity> = emptyList(),
    val savingsEntries: List<SavingsGoalEntryEntity> = emptyList(),
    val groupExpense: GroupExpenseEntity? = null,
    val groupShares: List<GroupExpenseShareEntity> = emptyList(),
    val unsettledGroupShareIds: List<Long> = emptyList(),
    val unsettledGroupShares: List<GroupExpenseShareEntity> = emptyList(),
    val deletedAutoDebt: DebtEntity? = null,
    val unsettledDebtSnapshot: DebtEntity? = null,
    val revertedClearedCheque: ChequeEntity? = null
)

/**
 * Coordinates all cross-table financial dependency lifecycles inside an active Room transaction
 * guarded by [com.example.domain.validation.FinancialWriteLock].
 */
internal object TransactionDependencyHelper {

    suspend fun resolveCompanionFees(
        transfer: TransactionEntity,
        db: FinTrackDatabase
    ): List<TransactionEntity> {
        val txDao = db.transactionDao()
        val linked = txDao.getLinkedTransferFees(transfer.id)
        if (linked.isNotEmpty()) return linked

        if (transfer.type == TransactionType.TRANSFER &&
            !transfer.smsHash.isNullOrBlank() &&
            transfer.accountId != null
        ) {
            val legacy = txDao.getLegacyLinkedTransferFee(
                feeSmsHash = "${transfer.smsHash}_fee",
                sourceAccountId = transfer.accountId
            )
            if (legacy != null && legacy.id != transfer.id) {
                return listOf(legacy)
            }
        }
        return emptyList()
    }

    suspend fun validateLinkedTransferBeforeInsert(
        transaction: TransactionEntity,
        db: FinTrackDatabase
    ) {
        val parentId = transaction.linkedTransferId ?: return
        if (transaction.type != TransactionType.EXPENSE) {
            throw FinancialValidationException("تراکنش کارمزد انتقال فقط می‌تواند از نوع هزینه باشد")
        }
        val txDao = db.transactionDao()
        val parent = txDao.getByIdSync(parentId)
            ?: throw FinancialValidationException("تراکنش انتقال مرتبط با کارمزد یافت نشد")
        if (parent.type != TransactionType.TRANSFER) {
            throw FinancialValidationException("تراکنش والد کارمزد باید از نوع انتقال باشد")
        }
        if (parent.accountId != transaction.accountId) {
            throw FinancialValidationException("حساب کارمزد باید با حساب مبدأ انتقال یکسان باشد")
        }
        val existingFees = txDao.getLinkedTransferFees(parentId)
        if (existingFees.any { it.id != transaction.id }) {
            throw FinancialValidationException("برای این انتقال قبلاً کارمزد ثبت شده است")
        }
    }

    suspend fun validateSmsHashForUpdate(
        existing: TransactionEntity,
        updated: TransactionEntity,
        db: FinTrackDatabase
    ) {
        val newHash = updated.smsHash
        if (newHash.isNullOrBlank() || newHash == existing.smsHash) return

        val otherHashes = db.transactionDao().getAllSmsHashesList().toMutableList()
        existing.smsHash?.let { otherHashes.remove(it) }

        val conflict = if (SmsHashUtil.isFeeHash(newHash)) {
            otherHashes.any { it == newHash }
        } else {
            SmsHashUtil.hasHashConflict(newHash, otherHashes)
        }
        if (conflict) {
            throw DuplicateSmsTransactionException()
        }
    }

    /**
     * Validates direct edits on a companion fee transaction (`existing.linkedTransferId != null`)
     * and returns the normalized entity to persist.
     */
    suspend fun normalizeIfCompanionFeeEdit(
        existing: TransactionEntity,
        updated: TransactionEntity,
        db: FinTrackDatabase
    ): TransactionEntity {
        val linkedParentId = existing.linkedTransferId ?: updated.linkedTransferId ?: return updated
        val parent = db.transactionDao().getByIdSync(linkedParentId)
        if (parent == null || parent.type != TransactionType.TRANSFER) {
            return updated.copy(linkedTransferId = null)
        }
        if (updated.type != TransactionType.EXPENSE) {
            throw FinancialValidationException("تراکنش کارمزد انتقال فقط می‌تواند از نوع هزینه باشد")
        }
        if (updated.accountId != parent.accountId) {
            throw FinancialValidationException("حساب کارمزد باید با حساب مبدأ انتقال یکسان باشد")
        }
        return updated.copy(linkedTransferId = parent.id)
    }

    suspend fun reconcileDependentsAfterUpdate(
        existing: TransactionEntity,
        updated: TransactionEntity,
        db: FinTrackDatabase
    ) {
        // 1. Synchronize companion transfer fee(s) when editing a transfer
        syncCompanionFeesOnTransferUpdate(existing = existing, updated = updated, db = db)

        // 2. Group expenses can only belong to EXPENSE transactions
        if (updated.type != TransactionType.EXPENSE) {
            GroupExpenseSyncHelper.removeGroupExpenseSafely(
                transactionId = updated.id,
                groupDao = db.groupExpenseDao(),
                transactionDao = db.transactionDao(),
                database = db
            )
        }

        // 3. Reconcile group expense shares settled by this transaction if type or amount changed
        val groupDao = db.groupExpenseDao()
        val settledShares = groupDao.getSharesBySettledTransactionId(updated.id)
        if (settledShares.isNotEmpty()) {
            val settledTotal = settledShares.sumOf { it.amount }
            val invalidatedByType = updated.type != TransactionType.INCOME
            val invalidatedByAmount = updated.amount != existing.amount && updated.amount != settledTotal
            if (invalidatedByType || invalidatedByAmount) {
                groupDao.unsettleSharesByTransactionId(updated.id)
                settledShares
                    .map { it.groupExpenseId to it.personName }
                    .distinctBy { it.first to it.second.trim().lowercase() }
                    .forEach { (groupExpenseId, personName) ->
                        GroupExpenseSyncHelper.mergeOpenSharesForPerson(
                            groupExpenseId = groupExpenseId,
                            personName = personName,
                            groupDao = groupDao
                        )
                    }
            }
        }

        // 4. Sync linked savings goal entries, guard against negative net balance, and recompute completion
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
            for (goalId in affectedGoalIds) {
                val netAfterEdit = savingsDao.getNetAmountForGoal(goalId)
                if (netAfterEdit < 0L) {
                    throw FinancialValidationException(
                        "تغییر این تراکنش باعث منفی شدن موجودی هدف پس‌انداز می‌شود؛ ابتدا برداشت‌های مرتبط را اصلاح کنید"
                    )
                }
            }
            recomputeSavingsGoalsCompletion(affectedGoalIds, db)
        }

        // 5. Reconcile auto-generated debt (sourceTransactionId) and debt settlement (settlementTransactionId)
        DebtSyncPolicy.syncDebtsOnTransactionUpdate(updated = updated, db = db)

        // 6. Protect & synchronize any cleared cheque backed by this transaction
        val chequeDao = db.chequeDao()
        val linkedCheque = chequeDao.getByClearedTransactionId(updated.id)
        if (linkedCheque != null) {
            val expectedType = if (linkedCheque.type == ChequeType.PAYABLE) {
                TransactionType.EXPENSE
            } else {
                TransactionType.INCOME
            }
            if (updated.type != expectedType || updated.amount != linkedCheque.amount) {
                throw FinancialValidationException(
                    "این تراکنش مربوط به تسویه چک صیادی است؛ برای تغییر مبلغ یا نوع آن ابتدا وضعیت چک را به در انتظار برگردانید"
                )
            }
            if (updated.accountId != linkedCheque.accountId) {
                chequeDao.update(linkedCheque.copy(accountId = updated.accountId))
            }
        }
    }

    private suspend fun syncCompanionFeesOnTransferUpdate(
        existing: TransactionEntity,
        updated: TransactionEntity,
        db: FinTrackDatabase
    ) {
        if (existing.type != TransactionType.TRANSFER) return

        val companionFees = resolveCompanionFees(existing, db)
        if (companionFees.isEmpty()) return

        val txDao = db.transactionDao()
        if (updated.type != TransactionType.TRANSFER) {
            // Converting transfer -> EXPENSE/INCOME: delete companion fee(s) so no orphan fee remains
            for (fee in companionFees) {
                txDao.delete(fee)
            }
            return
        }

        // Transfer remains a TRANSFER: keep companion fee(s) synchronized with source account, date, and SMS hash
        for (fee in companionFees) {
            val newFeeSmsHash = when {
                existing.smsHash == updated.smsHash -> fee.smsHash
                updated.smsHash.isNullOrBlank() -> {
                    val expectedOldFeeHash = existing.smsHash?.let { "${it}_fee" }
                    if (fee.smsHash == expectedOldFeeHash) null else fee.smsHash
                }
                else -> "${updated.smsHash}_fee"
            }

            if (!newFeeSmsHash.isNullOrBlank() && newFeeSmsHash != fee.smsHash) {
                val existingWithSameHash = txDao.getBySmsHash(newFeeSmsHash).filter { it.id != fee.id }
                if (existingWithSameHash.isNotEmpty()) {
                    throw DuplicateSmsTransactionException("هش کارمزد انتقال با تراکنش دیگری تداخل دارد")
                }
            }

            val syncedFee = fee.copy(
                accountId = updated.accountId,
                toAccountId = null,
                date = updated.date,
                smsHash = newFeeSmsHash,
                linkedTransferId = updated.id
            )
            TransactionValidator.validateTransactionAgainstDatabase(syncedFee, db)
            txDao.update(syncedFee)
        }
    }

    suspend fun deleteWithSnapshotInternal(
        existing: TransactionEntity,
        db: FinTrackDatabase
    ): DeletedTransactionSnapshot {
        val txDao = db.transactionDao()
        val groupDao = db.groupExpenseDao()
        val savingsDao = db.savingsGoalDao()
        val debtDao = db.debtDao()

        // 1. Check auto-generated debt linked to this source transaction
        val linkedAutoDebt = debtDao.getBySourceTransactionId(existing.id)
        if (linkedAutoDebt != null && linkedAutoDebt.isSettled) {
            throw FinancialValidationException(
                "این تراکنش به یک بدهی/طلب تسویه‌شده متصل است؛ ابتدا وضعیت تسویه آن را لغو کنید"
            )
        }

        // 2. Capture & unsettle any debt settled by this transaction
        val settledDebt = debtDao.getBySettlementTransactionId(existing.id)
        if (settledDebt != null) {
            debtDao.update(
                settledDebt.copy(
                    isSettled = false,
                    settledDate = null,
                    settlementTransactionId = null
                )
            )
        }

        // 3. Delete unsettled auto-generated debt (captured in snapshot for Undo)
        if (linkedAutoDebt != null) {
            debtDao.delete(linkedAutoDebt)
        }

        // 4. Capture & unsettle any group expense shares settled by this transaction,
        //    and merge fragmented open shares so partial settlement deletion leaves no duplicates.
        val settledShares = groupDao.getSharesBySettledTransactionId(existing.id)
        val unsettledGroupShareIds = settledShares.map { it.id }
        if (unsettledGroupShareIds.isNotEmpty()) {
            groupDao.unsettleSharesByTransactionId(existing.id)
            settledShares
                .map { it.groupExpenseId to it.personName }
                .distinctBy { it.first to it.second.trim().lowercase() }
                .forEach { (groupExpenseId, personName) ->
                    GroupExpenseSyncHelper.mergeOpenSharesForPerson(
                        groupExpenseId = groupExpenseId,
                        personName = personName,
                        groupDao = groupDao
                    )
                }
        }

        // 5. Capture owned group expense + shares before FK CASCADE removes them
        val ownedGroup = groupDao.getByTransactionId(existing.id)

        // 6. Capture linked savings entries & goal IDs before FK CASCADE removes them
        val linkedSavingsEntries = savingsDao.getEntriesByTransactionId(existing.id)
        val affectedGoalIds = linkedSavingsEntries.map { it.goalId }.distinct()

        // 7. Capture & revert any cleared cheque backed by this transaction so cheque status stays honest
        val chequeDao = db.chequeDao()
        val linkedClearedCheque = chequeDao.getByClearedTransactionId(existing.id)
        if (linkedClearedCheque != null) {
            chequeDao.updateClearState(
                id = linkedClearedCheque.id,
                status = ChequeStatus.PENDING,
                clearedDate = null,
                clearedTransactionId = null
            )
        }

        // 8. Capture & delete companion transfer fee(s)
        val companionFees = if (existing.type == TransactionType.TRANSFER) {
            resolveCompanionFees(existing, db)
        } else {
            emptyList()
        }
        for (fee in companionFees) {
            txDao.delete(fee)
        }

        // 9. Delete the main transaction (FK CASCADE removes group_expenses, shares, savings entries)
        txDao.delete(existing)

        // 10. Guard against deleting a deposit tx when withdrawals exceed remaining deposits,
        //     then recompute savings goal completion status
        for (goalId in affectedGoalIds) {
            val remainingNet = savingsDao.getNetAmountForGoal(goalId)
            if (remainingNet < 0L) {
                throw FinancialValidationException(
                    "حذف این تراکنش باعث منفی شدن موجودی هدف پس‌انداز می‌شود؛ ابتدا برداشت‌های مرتبط را حذف کنید"
                )
            }
        }
        recomputeSavingsGoalsCompletion(affectedGoalIds, db)

        return DeletedTransactionSnapshot(
            transaction = existing,
            companionTransferFees = companionFees,
            savingsEntries = linkedSavingsEntries,
            groupExpense = ownedGroup?.groupExpense,
            groupShares = ownedGroup?.shares.orEmpty(),
            unsettledGroupShareIds = unsettledGroupShareIds,
            unsettledGroupShares = settledShares,
            deletedAutoDebt = linkedAutoDebt,
            unsettledDebtSnapshot = settledDebt,
            revertedClearedCheque = linkedClearedCheque
        )
    }

    suspend fun restoreSnapshotInternal(
        snapshot: DeletedTransactionSnapshot,
        db: FinTrackDatabase
    ): Long {
        val txDao = db.transactionDao()
        val groupDao = db.groupExpenseDao()
        val savingsDao = db.savingsGoalDao()
        val debtDao = db.debtDao()

        val mainTx = snapshot.transaction

        // 1. Idempotency & duplicate protection
        if (mainTx.id > 0L && txDao.getByIdSync(mainTx.id) != null) {
            throw FinancialValidationException("این تراکنش قبلاً بازگردانی شده است")
        }
        val existingHashes = txDao.getAllSmsHashesList()
        val mainHash = mainTx.smsHash
        if (!mainHash.isNullOrBlank()) {
            val conflict = if (SmsHashUtil.isFeeHash(mainHash)) {
                existingHashes.any { it == mainHash }
            } else {
                SmsHashUtil.hasHashConflict(mainHash, existingHashes)
            }
            if (conflict) {
                throw DuplicateSmsTransactionException()
            }
        }
        for (fee in snapshot.companionTransferFees) {
            if (fee.id > 0L && txDao.getByIdSync(fee.id) != null) {
                throw FinancialValidationException("تراکنش کارمزد مرتبط قبلاً بازگردانی شده است")
            }
            val feeHash = fee.smsHash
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
        }

        // 2. Validate that referenced accounts/categories still exist; normalize stale linkedTransferId
        val normalizedMainTx = if (mainTx.linkedTransferId != null) {
            val parent = txDao.getByIdSync(mainTx.linkedTransferId)
            if (parent != null && parent.type == TransactionType.TRANSFER && parent.accountId == mainTx.accountId) {
                mainTx
            } else {
                mainTx.copy(linkedTransferId = null)
            }
        } else {
            mainTx
        }
        TransactionValidator.validateTransactionAgainstDatabase(normalizedMainTx, db)
        for (fee in snapshot.companionTransferFees) {
            TransactionValidator.validateTransactionAgainstDatabase(fee, db)
        }

        // 3. Re-insert main transaction (preserving original ID when available)
        val restoredTxId = txDao.insert(normalizedMainTx)
        if (restoredTxId <= 0L) {
            throw IllegalStateException("خطا در بازگردانی تراکنش")
        }

        // 4. Restore companion transfer fees linked to the restored transfer
        for (fee in snapshot.companionTransferFees) {
            val feeToInsert = fee.copy(linkedTransferId = restoredTxId)
            val restoredFeeId = txDao.insert(feeToInsert)
            if (restoredFeeId <= 0L) {
                throw IllegalStateException("خطا در بازگردانی تراکنش کارمزد انتقال")
            }
        }

        // 5. Restore savings goal entries for goals that still exist & recompute completion
        if (snapshot.savingsEntries.isNotEmpty()) {
            val restoredGoalIds = mutableListOf<Long>()
            for (entry in snapshot.savingsEntries) {
                if (savingsDao.getGoalByIdSync(entry.goalId) != null) {
                    savingsDao.insertEntry(entry.copy(id = 0L, transactionId = restoredTxId))
                    restoredGoalIds.add(entry.goalId)
                }
            }
            recomputeSavingsGoalsCompletion(restoredGoalIds.distinct(), db)
        }

        // 6. Restore owned group expense & shares (re-validating any referenced settlement txs)
        if (snapshot.groupExpense != null) {
            val restoredGroupId = groupDao.insertGroupExpense(
                snapshot.groupExpense.copy(
                    id = 0L,
                    transactionId = restoredTxId
                )
            )
            if (restoredGroupId <= 0L) {
                throw IllegalStateException("خطا در بازگردانی اطلاعات هزینه مشترک")
            }
            if (snapshot.groupShares.isNotEmpty()) {
                val sharesToRestore = snapshot.groupShares.map { share ->
                    val settledTxId = share.settledTransactionId
                    val keepSettled = when {
                        !share.isSettled -> false
                        settledTxId == null -> true
                        else -> {
                            val settlementTx = txDao.getByIdSync(settledTxId)
                            settlementTx != null && settlementTx.type == TransactionType.INCOME
                        }
                    }
                    share.copy(
                        id = 0L,
                        groupExpenseId = restoredGroupId,
                        isSettled = keepSettled,
                        settledTransactionId = if (keepSettled) settledTxId else null,
                        settlementTransactionOwned = if (keepSettled) share.settlementTransactionOwned else false
                    )
                }
                groupDao.insertShares(sharesToRestore)
            }
        }

        // 7. Restore settlement links (and split back any merged partial shares) on group shares
        //    that were unsettled by this deletion
        if (snapshot.unsettledGroupShares.isNotEmpty()) {
            for (prevShare in snapshot.unsettledGroupShares) {
                val exactRow = groupDao.getShareById(prevShare.id)
                if (exactRow != null && !exactRow.isSettled && exactRow.settledTransactionId == null) {
                    if (exactRow.amount == prevShare.amount) {
                        groupDao.updateShare(
                            exactRow.copy(
                                isSettled = true,
                                settledTransactionId = restoredTxId,
                                settlementTransactionOwned = prevShare.settlementTransactionOwned
                            )
                        )
                    } else if (exactRow.amount > prevShare.amount) {
                        // This row absorbed a merged partial share on deletion -> split back cleanly
                        groupDao.updateShare(
                            exactRow.copy(
                                amount = exactRow.amount - prevShare.amount,
                                isSettled = false,
                                settledTransactionId = null,
                                settlementTransactionOwned = false
                            )
                        )
                        groupDao.insertShares(
                            listOf(
                                prevShare.copy(
                                    id = 0L,
                                    isSettled = true,
                                    settledTransactionId = restoredTxId,
                                    settlementTransactionOwned = prevShare.settlementTransactionOwned
                                )
                            )
                        )
                    }
                } else {
                    // Original row was merged into a sibling open row -> locate & restore cleanly
                    val normalizedPerson = prevShare.personName.trim().lowercase()
                    val openSibling = groupDao.getSharesByGroupExpenseId(prevShare.groupExpenseId)
                        .firstOrNull {
                            !it.isSettled &&
                                it.settledTransactionId == null &&
                                it.personName.trim().lowercase() == normalizedPerson &&
                                it.amount >= prevShare.amount
                        }
                    if (openSibling != null) {
                        if (openSibling.amount == prevShare.amount) {
                            groupDao.updateShare(
                                openSibling.copy(
                                    isSettled = true,
                                    settledTransactionId = restoredTxId,
                                    settlementTransactionOwned = prevShare.settlementTransactionOwned
                                )
                            )
                        } else {
                            groupDao.updateShare(
                                openSibling.copy(
                                    amount = openSibling.amount - prevShare.amount,
                                    isSettled = false,
                                    settledTransactionId = null,
                                    settlementTransactionOwned = false
                                )
                            )
                            groupDao.insertShares(
                                listOf(
                                    prevShare.copy(
                                        id = 0L,
                                        isSettled = true,
                                        settledTransactionId = restoredTxId,
                                        settlementTransactionOwned = prevShare.settlementTransactionOwned
                                    )
                                )
                            )
                        }
                    }
                }
            }
        } else {
            for (shareId in snapshot.unsettledGroupShareIds) {
                val currentShare = groupDao.getShareById(shareId)
                if (currentShare != null && !currentShare.isSettled && currentShare.settledTransactionId == null) {
                    groupDao.updateShare(
                        currentShare.copy(
                            isSettled = true,
                            settledTransactionId = restoredTxId
                        )
                    )
                }
            }
        }

        // 8. Restore deleted auto-generated debt (if not already present for this transaction)
        if (snapshot.deletedAutoDebt != null && debtDao.getBySourceTransactionId(restoredTxId) == null) {
            val targetId = if (snapshot.deletedAutoDebt.id > 0L && debtDao.getByIdSync(snapshot.deletedAutoDebt.id) == null) {
                snapshot.deletedAutoDebt.id
            } else {
                0L
            }
            val insertedDebtId = debtDao.insert(
                snapshot.deletedAutoDebt.copy(
                    id = targetId,
                    sourceTransactionId = restoredTxId,
                    settlementTransactionId = null,
                    isSettled = false,
                    settledDate = null
                )
            )
            if (insertedDebtId <= 0L) {
                throw IllegalStateException("خطا در بازگردانی بدهی/طلب خودکار")
            }
        }

        // 9. Restore debt settlement state if the deleted transaction was a debt settlement tx
        val prevSettledDebt = snapshot.unsettledDebtSnapshot
        if (prevSettledDebt != null) {
            val currentDebt = debtDao.getByIdSync(prevSettledDebt.id)
            if (currentDebt != null && !currentDebt.isSettled && currentDebt.settlementTransactionId == null) {
                debtDao.update(
                    currentDebt.copy(
                        isSettled = true,
                        settledDate = prevSettledDebt.settledDate ?: System.currentTimeMillis(),
                        settlementTransactionId = restoredTxId
                    )
                )
            }
        }

        // 10. Restore cleared cheque state if the deleted transaction was a cheque clearing transaction
        val prevClearedCheque = snapshot.revertedClearedCheque
        if (prevClearedCheque != null) {
            val chequeDao = db.chequeDao()
            val currentCheque = chequeDao.getByIdSync(prevClearedCheque.id)
            if (currentCheque != null &&
                currentCheque.status != ChequeStatus.CLEARED &&
                currentCheque.clearedTransactionId == null &&
                chequeDao.getByClearedTransactionId(restoredTxId) == null
            ) {
                chequeDao.updateClearState(
                    id = currentCheque.id,
                    status = ChequeStatus.CLEARED,
                    clearedDate = prevClearedCheque.clearedDate ?: System.currentTimeMillis(),
                    clearedTransactionId = restoredTxId
                )
            }
        }

        return restoredTxId
    }

    suspend fun recomputeSavingsGoalsCompletion(
        goalIds: List<Long>,
        db: FinTrackDatabase
    ) {
        val savingsDao = db.savingsGoalDao()
        for (goalId in goalIds) {
            val goal = savingsDao.getGoalByIdSync(goalId) ?: continue
            val netSaved = savingsDao.getNetAmountForGoal(goalId)
            val isCompleted = goal.targetAmount > 0L && netSaved >= goal.targetAmount
            if (goal.isCompleted != isCompleted) {
                savingsDao.updateCompletedStatus(goalId, isCompleted)
            }
        }
    }
}
