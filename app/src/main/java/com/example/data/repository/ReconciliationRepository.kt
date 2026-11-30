package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountBalanceAdjustmentEntity
import com.example.data.local.entity.AccountBalanceSnapshotEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.BalanceReconciliationEngine
import com.example.util.ReconciliationDiagnosis
import com.example.util.ReconciliationHistoryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class ReconciliationRepository(private val database: FinTrackDatabase) {

    fun getSnapshotsForAccount(accountId: Long): Flow<List<AccountBalanceSnapshotEntity>> {
        return database.accountBalanceSnapshotDao().getByAccountId(accountId)
    }

    fun getLatestSnapshotFlow(accountId: Long): Flow<AccountBalanceSnapshotEntity?> {
        return database.accountBalanceSnapshotDao().getLatestSnapshotFlow(accountId)
    }

    fun getAdjustmentsForAccount(accountId: Long): Flow<List<AccountBalanceAdjustmentEntity>> {
        return database.accountBalanceAdjustmentDao().getByAccountId(accountId)
    }

    suspend fun getLatestSnapshot(accountId: Long): AccountBalanceSnapshotEntity? = withContext(Dispatchers.IO) {
        database.accountBalanceSnapshotDao().getLatestSnapshot(accountId)
    }

    suspend fun calculateAppBalanceAtDate(accountId: Long, date: Long): Long? = withContext(Dispatchers.IO) {
        database.accountDao().calculateAppBalanceAtDate(accountId, date)
    }

    suspend fun calculateCurrentAppBalance(accountId: Long): Long? = withContext(Dispatchers.IO) {
        database.accountDao().calculateAppBalanceAtDate(accountId, Long.MAX_VALUE)
    }

    fun maxValidSnapshotTimestamp(): Long =
        System.currentTimeMillis() + com.example.util.PatternMatcher.MAX_FUTURE_DRIFT_MS

    suspend fun cleanupInvalidFutureSnapshots(accountId: Long? = null): Int = withContext(Dispatchers.IO) {
        val maxValid = maxValidSnapshotTimestamp()
        if (accountId != null) {
            database.accountBalanceSnapshotDao().deleteFutureSnapshotsForAccount(accountId, maxValid)
        } else {
            database.accountBalanceSnapshotDao().deleteFutureSnapshots(maxValid)
        }
    }

    suspend fun recordSnapshot(
        accountId: Long,
        smsDate: Long,
        balance: Long,
        smsHash: String
    ): Long = withContext(Dispatchers.IO) {
        val normalizedHash = com.example.util.SmsHashUtil.normalizeSmsHash(smsHash)
            ?: return@withContext -1L
        val maxValid = maxValidSnapshotTimestamp()
        if (accountId <= 0L ||
            balance < 0L ||
            smsDate < com.example.util.PatternMatcher.MIN_VALID_SMS_TIMESTAMP_MS ||
            smsDate > maxValid
        ) {
            return@withContext -1L
        }
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                if (database.accountDao().getAccountById(accountId) == null) {
                    return@withTransaction -1L
                }
                database.accountBalanceSnapshotDao().deleteFutureSnapshotsForAccount(accountId, maxValid)
                val existing = database.accountBalanceSnapshotDao().getByHash(accountId, normalizedHash)
                if (existing != null) {
                    if (existing.balance != balance || existing.smsDate != smsDate) {
                        database.accountBalanceSnapshotDao().update(
                            existing.copy(balance = balance, smsDate = smsDate)
                        )
                    }
                    return@withTransaction existing.id
                }
                val entity = AccountBalanceSnapshotEntity(
                    accountId = accountId,
                    smsDate = smsDate,
                    balance = balance,
                    smsHash = normalizedHash
                )
                try {
                    database.accountBalanceSnapshotDao().insert(entity)
                } catch (e: android.database.sqlite.SQLiteConstraintException) {
                    val raced = database.accountBalanceSnapshotDao().getByHash(accountId, normalizedHash)
                    if (raced != null) {
                        if (raced.balance != balance || raced.smsDate != smsDate) {
                            database.accountBalanceSnapshotDao().update(
                                raced.copy(balance = balance, smsDate = smsDate)
                            )
                        }
                        raced.id
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    suspend fun getReconciliationDiagnosis(
        accountId: Long,
        unregisteredCandidates: List<ScannedSmsItem>
    ): ReconciliationDiagnosis? = withContext(Dispatchers.IO) {
        val account = database.accountDao().getAccountById(accountId) ?: return@withContext null
        val maxValid = maxValidSnapshotTimestamp()
        database.accountBalanceSnapshotDao().deleteFutureSnapshotsForAccount(accountId, maxValid)
        val snapshotsDesc = database.accountBalanceSnapshotDao()
            .getListByAccountId(accountId)
            .filter { it.smsDate in 1L..maxValid }
        val adjustmentsDesc = database.accountBalanceAdjustmentDao().getListByAccountId(accountId)
        val latestSnapshot = snapshotsDesc.firstOrNull()
        val currentAppBalance = database.accountDao().calculateAppBalanceAtDate(accountId, Long.MAX_VALUE)
            ?: account.initialBalance

        if (latestSnapshot == null) {
            return@withContext ReconciliationDiagnosis(
                account = account,
                latestSnapshot = null,
                appBalance = currentAppBalance,
                bankBalance = currentAppBalance,
                diff = 0L,
                isSynced = true,
                cause = null,
                history = emptyList(),
                adjustments = adjustmentsDesc
            )
        }

        // Compute history items: EVERY snapshot (including latest) compares against app balance AT that snapshot's timestamp.
        // If a discrepancy exists solely due to minor bank-vs-phone clock skew (<= 5 min) or a shifted timestamp on the
        // exact same SMS's registered transaction (matching smsHash), verify exact 0-diff alignment bounded strictly before
        // any newer snapshot so real discrepancies and later transactions are never masked.
        val historyItems = mutableListOf<ReconciliationHistoryItem>()
        for (index in snapshotsDesc.indices) {
            val snap = snapshotsDesc[index]
            val newerSnapDate = snapshotsDesc.getOrNull(index - 1)?.smsDate
            val maxAllowedSkewBound = if (newerSnapDate != null) newerSnapDate - 1L else Long.MAX_VALUE

            var appBalForSnap = database.accountDao().calculateAppBalanceAtDate(accountId, snap.smsDate)
                ?: account.initialBalance
            var diffAtSnap = BalanceReconciliationEngine.calculateDiff(snap.balance, appBalForSnap)

            if (diffAtSnap != 0L) {
                // 1. Exact smsHash link: if the transaction from THIS exact snapshot SMS was saved at a slightly
                //    later timestamp (e.g., carrier delay or user time adjustment), include up to that tx's timestamp.
                if (snap.smsHash.isNotBlank()) {
                    val linkedTx = database.transactionDao().getBySmsHash(snap.smsHash)
                        .firstOrNull { tx ->
                            (tx.accountId == accountId || (tx.type == TransactionType.TRANSFER && tx.toAccountId == accountId)) &&
                                tx.date > snap.smsDate &&
                                tx.date <= snap.smsDate + 24L * 60L * 60L * 1000L &&
                                tx.date <= maxAllowedSkewBound
                        }
                    if (linkedTx != null) {
                        val alignedBal = database.accountDao().calculateAppBalanceAtDate(accountId, linkedTx.date)
                            ?: account.initialBalance
                        if (alignedBal == snap.balance) {
                            appBalForSnap = alignedBal
                            diffAtSnap = 0L
                        }
                    }
                }

                // 2. Bounded 5-minute bank-vs-phone clock/carrier skew check (strictly requires exact 0-diff match)
                if (diffAtSnap != 0L) {
                    val skewUpperBound = minOf(snap.smsDate + 5L * 60L * 1000L, maxAllowedSkewBound)
                    if (skewUpperBound > snap.smsDate) {
                        val skewBal = database.accountDao().calculateAppBalanceAtDate(accountId, skewUpperBound)
                            ?: account.initialBalance
                        if (skewBal == snap.balance) {
                            appBalForSnap = skewBal
                            diffAtSnap = 0L
                        }
                    }
                }
            }

            historyItems.add(
                ReconciliationHistoryItem(
                    snapshot = snap,
                    appBalance = appBalForSnap,
                    diff = diffAtSnap
                )
            )
        }

        val latestAppBalance = historyItems.first().appBalance
        val latestBankBalance = latestSnapshot.balance
        val latestDiff = BalanceReconciliationEngine.calculateDiff(latestBankBalance, latestAppBalance)
        val isSynced = latestDiff == 0L

        // Filter candidate SMS relevant strictly to this account (unregistered, valid date window)
        val cleanAccCard = com.example.util.TransferDetector.sanitizeDigits(account.cardNumber)
        val cleanAccShaba = com.example.util.TransferDetector.sanitizeDigits(account.shabaNumber)
        val accountCandidates = unregisteredCandidates.filter { candidate ->
            if (candidate.isRegistered) return@filter false
            if (candidate.date > latestSnapshot.smsDate + 3600_000L) return@filter false
            if (candidate.matchedAccountId != null) {
                return@filter candidate.matchedAccountId == accountId
            }

            val p = candidate.parsedSms
            val rawIdent = p.accountIdentifier?.trim().orEmpty()
            val cleanIdent = com.example.util.TransferDetector.sanitizeDigits(rawIdent)
            val matchesCard = cleanIdent.length >= 4 && cleanAccCard.isNotEmpty() && (
                cleanAccCard.contains(cleanIdent) ||
                    (cleanAccCard.length >= 4 && cleanIdent.contains(cleanAccCard.takeLast(4)))
                )
            val matchesShaba = cleanIdent.length >= 4 && cleanAccShaba.isNotEmpty() && (
                cleanAccShaba.contains(cleanIdent) || cleanIdent.contains(cleanAccShaba)
                )
            if (matchesCard || matchesShaba) return@filter true

            // If SMS has an explicit >=4-digit card/account identifier and this account has its own
            // configured card/shaba that does NOT match, reject bank-name-only matching.
            if (cleanIdent.length >= 4 && (cleanAccCard.length >= 4 || cleanAccShaba.length >= 4)) {
                return@filter false
            }

            val bankName = p.bankName?.trim().orEmpty()
            bankName.isNotBlank() && (
                account.name.contains(bankName, ignoreCase = true) ||
                    bankName.contains(account.name, ignoreCase = true)
                )
        }

        // Chronological diffs for checking constant initial discrepancy
        val chronologicalDiffs = historyItems.reversed().map { it.diff }

        val cause = if (!isSynced) {
            BalanceReconciliationEngine.diagnoseCause(
                diff = latestDiff,
                bankBalance = latestBankBalance,
                currentInitialBalance = account.initialBalance,
                candidates = accountCandidates,
                historyDiffsChronological = chronologicalDiffs
            )
        } else null

        ReconciliationDiagnosis(
            account = account,
            latestSnapshot = latestSnapshot,
            appBalance = latestAppBalance,
            bankBalance = latestBankBalance,
            diff = latestDiff,
            isSynced = isSynced,
            cause = cause,
            history = historyItems,
            adjustments = adjustmentsDesc
        )
    }

    /**
     * Resolves discrepancy by registering candidate transactions atomically in database.withTransaction.
     * Validates all candidate items upfront before inserting any row so an invalid item rolls back the entire batch.
     */
    suspend fun fixUnregisteredTransactions(
        accountId: Long,
        items: List<ScannedSmsItem>
    ): Boolean = withContext(Dispatchers.IO) {
        if (items.isEmpty() || accountId <= 0L) return@withContext false
        val maxValid = maxValidSnapshotTimestamp()
        var insertedCount = 0
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                if (database.accountDao().getAccountById(accountId) == null) {
                    throw com.example.domain.validation.FinancialValidationException("حساب انتخاب‌شده وجود ندارد")
                }

                // Upfront validation of every item in the batch before any insert
                for (item in items) {
                    val p = item.parsedSms
                    val amount = p.amount ?: 0L
                    if (amount <= 0L) {
                        throw com.example.domain.validation.FinancialValidationException(
                            "مبلغ یکی از تراکنش‌های پیشنهادی نامعتبر است"
                        )
                    }
                    val type = p.transactionType
                    if (type != TransactionType.EXPENSE && type != TransactionType.INCOME) {
                        throw com.example.domain.validation.FinancialValidationException(
                            "نوع یکی از تراکنش‌های پیشنهادی معتبر نیست"
                        )
                    }
                    if (item.matchedAccountId != null && item.matchedAccountId != accountId) {
                        throw com.example.domain.validation.FinancialValidationException(
                            "یکی از تراکنش‌های پیشنهادی متعلق به حساب دیگری است"
                        )
                    }
                    val effectiveDate = when {
                        p.date != null && p.date > 0L -> p.date
                        item.date > 0L -> item.date
                        else -> System.currentTimeMillis()
                    }
                    if (effectiveDate < com.example.util.PatternMatcher.MIN_VALID_SMS_TIMESTAMP_MS ||
                        effectiveDate > maxValid
                    ) {
                        throw com.example.domain.validation.FinancialValidationException(
                            "تاریخ یکی از تراکنش‌های پیشنهادی نامعتبر است"
                        )
                    }
                }

                val allCats = database.categoryDao().getAll().first()
                val defaultIncomeCat = allCats.firstOrNull {
                    it.type == CategoryType.INCOME || it.type == CategoryType.BOTH
                }
                val defaultExpenseCat = allCats.firstOrNull {
                    it.type == CategoryType.EXPENSE || it.type == CategoryType.BOTH
                }
                val existingHashes = database.transactionDao().getAllSmsHashesList().toMutableList()

                for (item in items) {
                    val p = item.parsedSms
                    val amount = p.amount!!
                    val type = p.transactionType!!
                    val effectiveDate = when {
                        p.date != null && p.date > 0L -> p.date
                        item.date > 0L -> item.date
                        else -> System.currentTimeMillis()
                    }
                    val cleanHash = com.example.util.SmsHashUtil.normalizeSmsHash(item.smsHash)
                    val legacyHashes = com.example.util.SmsHashUtil.buildLegacyHashes(
                        sender = item.sender,
                        amount = amount,
                        date = effectiveDate,
                        text = item.rawText,
                        accountIdentifier = p.accountIdentifier.orEmpty()
                    )
                    if (com.example.util.SmsHashUtil.hasAnyHashConflict(cleanHash, legacyHashes, existingHashes)) {
                        continue
                    }

                    val categoryId = if (type == TransactionType.INCOME) {
                        defaultIncomeCat?.id
                    } else {
                        defaultExpenseCat?.id
                    }

                    val tx = TransactionEntity(
                        type = type,
                        amount = amount,
                        accountId = accountId,
                        toAccountId = null,
                        categoryId = categoryId,
                        date = effectiveDate,
                        note = p.rawDescription?.trim()?.ifBlank { null } ?: "تطبیق مانده حساب",
                        smsHash = cleanHash
                    )
                    com.example.domain.validation.TransactionValidator.validateTransactionAgainstDatabase(tx, database)
                    try {
                        database.transactionDao().insert(tx)
                    } catch (e: android.database.sqlite.SQLiteConstraintException) {
                        val msg = e.message.orEmpty()
                        if (msg.contains("smsHash", ignoreCase = true) || msg.contains("UNIQUE", ignoreCase = true)) {
                            continue
                        }
                        throw e
                    }
                    if (!cleanHash.isNullOrBlank()) {
                        existingHashes.add(cleanHash)
                    }
                    insertedCount++
                }
            }
        }
        insertedCount > 0
    }

    /**
     * Resolves bank fee discrepancy by inserting an Expense transaction under "کارمزد".
     * Automatically creates category "کارمزد" if it does not exist.
     * Idempotent for the same (accountId, effectiveDate).
     */
    suspend fun fixBankFee(
        accountId: Long,
        feeAmount: Long,
        date: Long
    ): Boolean = withContext(Dispatchers.IO) {
        if (feeAmount <= 0L || accountId <= 0L) return@withContext false
        var inserted = false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                if (database.accountDao().getAccountById(accountId) == null) {
                    throw com.example.domain.validation.FinancialValidationException("حساب انتخاب‌شده وجود ندارد")
                }
                val effectiveDate = if (date > 0L) date else System.currentTimeMillis()
                val reconcileHash = "reconcile_fee_${accountId}_$effectiveDate"
                val existingHashes = database.transactionDao().getAllSmsHashesList()
                if (com.example.util.SmsHashUtil.hasHashConflict(reconcileHash, existingHashes)) {
                    return@withTransaction
                }

                val allCats = database.categoryDao().getAll().first()
                var feeCategory = allCats.find {
                    (it.type == CategoryType.EXPENSE || it.type == CategoryType.BOTH) &&
                        (it.name.contains("کارمزد") || it.name.contains("خدمات بانکی"))
                }
                if (feeCategory == null) {
                    val newCat = CategoryEntity(
                        name = "کارمزد",
                        type = CategoryType.EXPENSE,
                        icon = "Receipt",
                        color = 0xFF795548.toInt()
                    )
                    val newId = database.categoryDao().insert(newCat)
                    feeCategory = newCat.copy(id = newId)
                }

                val tx = TransactionEntity(
                    type = TransactionType.EXPENSE,
                    amount = feeAmount,
                    accountId = accountId,
                    toAccountId = null,
                    categoryId = feeCategory.id,
                    date = effectiveDate,
                    note = "کارمزد بانکی (تطبیق مانده)",
                    smsHash = reconcileHash
                )
                com.example.domain.validation.TransactionValidator.validateTransactionAgainstDatabase(tx, database)
                try {
                    database.transactionDao().insert(tx)
                    inserted = true
                } catch (e: android.database.sqlite.SQLiteConstraintException) {
                    val msg = e.message.orEmpty()
                    if (!msg.contains("smsHash", ignoreCase = true) && !msg.contains("UNIQUE", ignoreCase = true)) {
                        throw e
                    }
                }
            }
        }
        inserted
    }

    /**
     * Resolves incorrect initial balance by adjusting account.initialBalance by +diff.
     */
    suspend fun fixInitialBalance(
        accountId: Long,
        diff: Long
    ): Boolean = withContext(Dispatchers.IO) {
        if (accountId <= 0L || diff == 0L) return@withContext false
        var updated = false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val account = database.accountDao().getAccountById(accountId) ?: return@withTransaction
                val newInitial = account.initialBalance + diff
                database.accountDao().updateInitialBalance(accountId, newInitial)
                updated = true
            }
        }
        updated
    }

    /**
     * Inserts a manual adjustment transaction chosen by user.
     * Idempotent for the same (accountId, effectiveDate).
     */
    suspend fun fixManualAdjustment(
        accountId: Long,
        amount: Long,
        type: TransactionType,
        categoryId: Long,
        note: String,
        date: Long
    ): Boolean = withContext(Dispatchers.IO) {
        if (amount <= 0L || accountId <= 0L || type == TransactionType.TRANSFER) return@withContext false
        var inserted = false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val effectiveDate = if (date > 0L) date else System.currentTimeMillis()
                val reconcileHash = "reconcile_adj_${accountId}_$effectiveDate"
                val existingHashes = database.transactionDao().getAllSmsHashesList()
                if (com.example.util.SmsHashUtil.hasHashConflict(reconcileHash, existingHashes)) {
                    return@withTransaction
                }

                val tx = TransactionEntity(
                    type = type,
                    amount = amount,
                    accountId = accountId,
                    toAccountId = null,
                    categoryId = if (categoryId > 0L) categoryId else null,
                    date = effectiveDate,
                    note = note.ifBlank { "تراکنش اصلاحی تطبیق مانده" },
                    smsHash = reconcileHash
                )
                com.example.domain.validation.TransactionValidator.validateTransactionAgainstDatabase(tx, database)
                try {
                    database.transactionDao().insert(tx)
                    inserted = true
                } catch (e: android.database.sqlite.SQLiteConstraintException) {
                    val msg = e.message.orEmpty()
                    if (!msg.contains("smsHash", ignoreCase = true) && !msg.contains("UNIQUE", ignoreCase = true)) {
                        throw e
                    }
                }
            }
        }
        inserted
    }

    /**
     * Records an isolated balance adjustment (in Rials) directly in `account_balance_adjustments`.
     * Does NOT insert any Expense or Income row into `transactions`, so categorized reports,
     * charts, budgets, and spending statistics remain completely unaffected.
     * Prevents exact duplicate adjustments for the same (accountId, signedDelta, effectiveDate).
     */
    suspend fun reconcileBalanceIsolated(
        accountId: Long,
        signedDelta: Long,
        date: Long,
        note: String = "تراز مانده حساب (بدون اثر بر گزارش‌ها)"
    ): Boolean = withContext(Dispatchers.IO) {
        if (accountId <= 0L || signedDelta == 0L) return@withContext false
        val effectiveDate = if (date > 0L) date else System.currentTimeMillis()
        var inserted = false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val account = database.accountDao().getAccountById(accountId) ?: return@withTransaction
                val existingAdjustments = database.accountBalanceAdjustmentDao().getListByAccountId(account.id)
                val alreadyExists = existingAdjustments.any {
                    it.amount == signedDelta && it.date == effectiveDate
                }
                if (alreadyExists) return@withTransaction

                val adjustment = AccountBalanceAdjustmentEntity(
                    accountId = account.id,
                    amount = signedDelta,
                    date = effectiveDate,
                    note = note.trim().ifBlank { "تراز مانده حساب (بدون اثر بر گزارش‌ها)" }
                )
                database.accountBalanceAdjustmentDao().insert(adjustment)
                inserted = true
            }
        }
        inserted
    }

    /**
     * Atomically computes the signed delta required to match [targetBankBalance] (in Rials) AT [date]
     * and stores an isolated balance adjustment without creating any categorized expense/income.
     */
    suspend fun reconcileToTargetBankBalance(
        accountId: Long,
        targetBankBalance: Long,
        date: Long,
        note: String = "تراز مستقیم با مانده بانک"
    ): Boolean = withContext(Dispatchers.IO) {
        if (accountId <= 0L || targetBankBalance < 0L) return@withContext false
        val effectiveDate = if (date > 0L) date else System.currentTimeMillis()
        var inserted = false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val account = database.accountDao().getAccountById(accountId) ?: return@withTransaction
                val appBalAtDate = database.accountDao().calculateAppBalanceAtDate(account.id, effectiveDate)
                    ?: account.initialBalance
                val delta = BalanceReconciliationEngine.calculateDiff(
                    bankBalance = targetBankBalance,
                    appBalance = appBalAtDate
                )
                if (delta == 0L) return@withTransaction
                database.accountBalanceAdjustmentDao().insert(
                    AccountBalanceAdjustmentEntity(
                        accountId = account.id,
                        amount = delta,
                        date = effectiveDate,
                        note = note.trim().ifBlank { "تراز مستقیم با مانده بانک" }
                    )
                )
                inserted = true
            }
        }
        inserted
    }

    suspend fun deleteBalanceAdjustment(adjustmentId: Long): Boolean = withContext(Dispatchers.IO) {
        if (adjustmentId <= 0L) return@withContext false
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                database.accountBalanceAdjustmentDao().deleteById(adjustmentId)
            }
        }
        true
    }

    suspend fun restoreBalanceAdjustment(adjustment: AccountBalanceAdjustmentEntity): Long = withContext(Dispatchers.IO) {
        if (adjustment.accountId <= 0L || adjustment.amount == 0L) return@withContext -1L
        com.example.domain.validation.FinancialWriteLock.withWriteLock {
            database.withTransaction {
                if (database.accountDao().getAccountById(adjustment.accountId) == null) {
                    return@withTransaction -1L
                }
                database.accountBalanceAdjustmentDao().insert(adjustment.copy(id = 0L))
            }
        }
    }
}
