package com.example.util

import com.example.data.local.entity.AccountBalanceAdjustmentEntity
import com.example.data.local.entity.AccountBalanceSnapshotEntity
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.ui.screens.scan_sms.ScannedSmsItem
import kotlin.math.abs

sealed class ReconciliationCause {
    /**
     * One or more unregistered transactions explain the discrepancy.
     */
    data class UnregisteredTransactions(
        val candidateItems: List<ScannedSmsItem>
    ) : ReconciliationCause()

    /**
     * Small deduction likely due to unrecorded bank fee (e.g. SMS alert fee, card maintenance).
     */
    data class BankFee(
        val feeAmount: Long
    ) : ReconciliationCause()

    /**
     * Initial balance was entered incorrectly and discrepancy was present from the first snapshot.
     */
    data class WrongInitialBalance(
        val diff: Long,
        val currentInitialBalance: Long,
        val proposedInitialBalance: Long
    ) : ReconciliationCause()

    /**
     * Fallback: manual adjustment transaction.
     */
    data class ManualAdjustment(
        val diff: Long
    ) : ReconciliationCause()
}

data class ReconciliationHistoryItem(
    val snapshot: AccountBalanceSnapshotEntity,
    val appBalance: Long,
    val diff: Long
)

data class ReconciliationDiagnosis(
    val account: AccountEntity,
    val latestSnapshot: AccountBalanceSnapshotEntity?,
    val appBalance: Long,
    val bankBalance: Long,
    val diff: Long,
    val isSynced: Boolean,
    val cause: ReconciliationCause?,
    val history: List<ReconciliationHistoryItem>,
    val adjustments: List<AccountBalanceAdjustmentEntity> = emptyList()
)

object BalanceReconciliationEngine {

    const val DEFAULT_BANK_FEE_MAX_AMOUNT = 100_000L // 100,000 Rials (~10,000 Tomans)
    const val DEFAULT_BANK_FEE_PERCENT = 0.02 // 2% of bank balance
    const val ABSOLUTE_BANK_FEE_CEILING = 300_000L // 300,000 Rials (~30,000 Tomans) hard cap

    /**
     * Calculates the app balance at a specific point in time (smsDate).
     * appBalance = initialBalance ± transactions + isolated balance adjustments up to timestamp.
     */
    fun calculateAppBalance(
        initialBalance: Long,
        accountId: Long,
        transactionsUpToDate: List<TransactionEntity>,
        adjustmentsUpToDate: List<AccountBalanceAdjustmentEntity> = emptyList()
    ): Long {
        var balance = initialBalance
        for (tx in transactionsUpToDate) {
            if (tx.accountId == accountId) {
                when (tx.type) {
                    TransactionType.EXPENSE -> balance -= tx.amount
                    TransactionType.INCOME -> balance += tx.amount
                    TransactionType.TRANSFER -> balance -= tx.amount
                }
            }
            if (tx.toAccountId == accountId && tx.type == TransactionType.TRANSFER) {
                balance += tx.amount
            }
        }
        for (adj in adjustmentsUpToDate) {
            if (adj.accountId == accountId) {
                balance += adj.amount
            }
        }
        return balance
    }

    /**
     * diff = bankBalance - appBalance
     * > 0: bank has more money (missing income in app)
     * < 0: app has more money (missing expense in app)
     */
    fun calculateDiff(bankBalance: Long, appBalance: Long): Long {
        return bankBalance - appBalance
    }

    /**
     * Computes the signed impact of a candidate SMS on the account balance.
     * Income adds to app balance, Expense subtracts from app balance.
     * Returns 0L for invalid amounts or non-EXPENSE/INCOME types.
     */
    fun getCandidateSignedEffect(item: ScannedSmsItem): Long {
        val amount = item.parsedSms.amount ?: return 0L
        if (amount <= 0L) return 0L
        return when (item.parsedSms.transactionType) {
            TransactionType.INCOME -> amount
            TransactionType.EXPENSE -> -amount
            else -> 0L
        }
    }

    /**
     * Bounded, ambiguity-safe subset-sum search: Finds a UNIQUE combination of up to 3 valid,
     * unregistered candidate SMS whose net signed impact equals targetDiff.
     * Returns the smallest unambiguous matching subset (size 1 first, then 2, then 3).
     * Returns null if multiple distinct subsets of the same minimal size match targetDiff.
     */
    fun findSubsetSumCandidates(
        candidates: List<ScannedSmsItem>,
        targetDiff: Long,
        maxSubsetSize: Int = 3
    ): List<ScannedSmsItem>? {
        if (targetDiff == 0L || candidates.isEmpty()) return null

        val validCandidates = candidates.filter { item ->
            !item.isRegistered &&
                (item.parsedSms.amount ?: 0L) > 0L &&
                (item.parsedSms.transactionType == TransactionType.EXPENSE ||
                    item.parsedSms.transactionType == TransactionType.INCOME)
        }
        if (validCandidates.isEmpty()) return null

        // 1. Single candidate match (size 1) — must be unambiguous
        val size1Matches = validCandidates.filter { getCandidateSignedEffect(it) == targetDiff }
        if (size1Matches.size == 1) return listOf(size1Matches.single())
        if (size1Matches.size > 1) return null

        if (maxSubsetSize < 2) return null

        // 2. Pair match (size 2) — must be unambiguous
        val n = validCandidates.size
        var foundPair: List<ScannedSmsItem>? = null
        for (i in 0 until n) {
            val effI = getCandidateSignedEffect(validCandidates[i])
            for (j in i + 1 until n) {
                val effJ = getCandidateSignedEffect(validCandidates[j])
                if (effI + effJ == targetDiff) {
                    if (foundPair != null) return null // Ambiguous pair match
                    foundPair = listOf(validCandidates[i], validCandidates[j])
                }
            }
        }
        if (foundPair != null) return foundPair

        if (maxSubsetSize < 3) return null

        // 3. Triplet match (size 3) — capped pool, must be unambiguous
        val boundedPool = if (n > 30) validCandidates.take(30) else validCandidates
        val boundedSize = boundedPool.size
        var foundTriplet: List<ScannedSmsItem>? = null
        for (i in 0 until boundedSize) {
            val effI = getCandidateSignedEffect(boundedPool[i])
            for (j in i + 1 until boundedSize) {
                val effJ = getCandidateSignedEffect(boundedPool[j])
                for (k in j + 1 until boundedSize) {
                    val effK = getCandidateSignedEffect(boundedPool[k])
                    if (effI + effJ + effK == targetDiff) {
                        if (foundTriplet != null) return null // Ambiguous triplet match
                        foundTriplet = listOf(boundedPool[i], boundedPool[j], boundedPool[k])
                    }
                }
            }
        }

        return foundTriplet
    }

    /**
     * Bank fee detection:
     * App balance is higher than bank balance (diff < 0), no candidate matched,
     * and |diff| is below threshold (<= maxFeeAmount, OR <= maxFeePercent of bankBalance capped at
     * [absoluteFeeCeiling] so large discrepancies on high-balance accounts are never misclassified as fees).
     */
    fun isBankFee(
        diff: Long,
        bankBalance: Long,
        maxFeeAmount: Long = DEFAULT_BANK_FEE_MAX_AMOUNT,
        maxFeePercent: Double = DEFAULT_BANK_FEE_PERCENT,
        absoluteFeeCeiling: Long = ABSOLUTE_BANK_FEE_CEILING
    ): Boolean {
        if (diff >= 0L) return false
        val absDiff = abs(diff)
        if (absDiff <= maxFeeAmount) return true
        val effectiveCeiling = maxOf(maxFeeAmount, absoluteFeeCeiling)
        if (bankBalance > 0L && absDiff <= effectiveCeiling && absDiff.toDouble() <= (bankBalance * maxFeePercent)) {
            return true
        }
        return false
    }

    /**
     * Checks if discrepancy has been constant since the earliest recorded snapshot.
     * Chronological order of diffs: [diff_1, diff_2, ...].
     * Returns true if all recorded diffs are equal to the latest non-zero diff.
     */
    fun isConstantDiffFromEarliest(historyDiffs: List<Long>): Boolean {
        if (historyDiffs.isEmpty()) return false
        val firstDiff = historyDiffs.first()
        if (firstDiff == 0L) return false
        return historyDiffs.all { it == firstDiff }
    }

    /**
     * Diagnoses root cause according to the strict priority order in specifications:
     * 1. Unregistered transactions (subset-sum up to 3 candidates)
     * 2. Bank fee (small diff < 0)
     * 3. Wrong initial balance (constant diff since earliest snapshot)
     * 4. Manual adjustment fallback
     */
    fun diagnoseCause(
        diff: Long,
        bankBalance: Long,
        currentInitialBalance: Long,
        candidates: List<ScannedSmsItem>,
        historyDiffsChronological: List<Long>
    ): ReconciliationCause? {
        if (diff == 0L) return null

        // 1. Unregistered transactions
        val matchedSubset = findSubsetSumCandidates(candidates, diff, maxSubsetSize = 3)
        if (!matchedSubset.isNullOrEmpty()) {
            return ReconciliationCause.UnregisteredTransactions(matchedSubset)
        }

        // 2. Bank fee
        if (isBankFee(diff, bankBalance)) {
            return ReconciliationCause.BankFee(abs(diff))
        }

        // 3. Wrong initial balance
        if (isConstantDiffFromEarliest(historyDiffsChronological)) {
            return ReconciliationCause.WrongInitialBalance(
                diff = diff,
                currentInitialBalance = currentInitialBalance,
                proposedInitialBalance = currentInitialBalance + diff
            )
        }

        // 4. Manual adjustment
        return ReconciliationCause.ManualAdjustment(diff)
    }
}
