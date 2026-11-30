package com.example.widget

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.example.FinTrackApp
import com.example.MainActivity
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.CategoryGuesser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

sealed class WidgetRegisterResult {
    data class Success(
        val transactionId: Long,
        val categoryName: String,
        val smsHash: String
    ) : WidgetRegisterResult()

    data object Locked : WidgetRegisterResult()
    data object Duplicate : WidgetRegisterResult()
    data object NotPending : WidgetRegisterResult()
    data object InvalidInput : WidgetRegisterResult()
    data object InvalidCategory : WidgetRegisterResult()
    data object NoAccountAvailable : WidgetRegisterResult()
    data object AccountNotMatched : WidgetRegisterResult()
    data object InProgress : WidgetRegisterResult()
    data class Failed(val reason: String? = null) : WidgetRegisterResult()
}

interface WidgetRegistrationGateway {
    fun isAppLocked(): Boolean
    fun findPendingItem(smsHash: String): ScannedSmsItem?
    fun removePendingItem(smsHash: String)
    suspend fun isSmsHashRegistered(smsHash: String): Boolean
    suspend fun isSmsHashRegistered(smsHash: String, alternateHashes: Set<String>): Boolean =
        isSmsHashRegistered(smsHash)
    suspend fun getAllAccounts(): List<AccountEntity>
    suspend fun getAllCategories(): List<CategoryEntity>
    fun resolveFallbackCategory(
        hintText: String,
        compatibleCategories: List<CategoryEntity>,
        txType: TransactionType
    ): CategoryEntity?
    fun rememberLastUsedCategory(txType: TransactionType, categoryId: Long)
    suspend fun trySettleMatchingDongShare(transaction: TransactionEntity): Boolean
    suspend fun trySettleMatchingDongShare(
        transaction: TransactionEntity,
        alternateHashes: Set<String>
    ): Boolean = trySettleMatchingDongShare(transaction)
    suspend fun insertTransaction(transaction: TransactionEntity): Result<Long>
    suspend fun insertTransaction(
        transaction: TransactionEntity,
        alternateHashes: Set<String>
    ): Result<Long> = insertTransaction(transaction)
    suspend fun recordBalanceSnapshot(accountId: Long, smsDate: Long, balance: Long, smsHash: String)
}

/**
 * Pure, framework-independent registration engine enforcing:
 * 1. App Lock enforcement before any DB access or mutation
 * 2. Authoritative pending-SMS lookup (never trusting Intent extras for amount/type/date/note/bank)
 * 3. Strict validation of amount, type, date, account existence, and category compatibility
 * 4. Per-hash concurrency guard + atomic DB duplicate protection
 */
class WidgetQuickRegisterEngine(
    private val gateway: WidgetRegistrationGateway,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val inFlightHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()
) {
    companion object {
        private const val MAX_FUTURE_SKEW_MS = 24L * 60L * 60L * 1000L
        private const val MIN_VALID_TIMESTAMP_MS = 946_684_800_000L // 2000-01-01T00:00:00Z
    }

    suspend fun register(
        smsHash: String?,
        requestedCategoryId: Long? = null
    ): WidgetRegisterResult {
        // 1. Enforce App Lock before touching pending data or DB
        if (gateway.isAppLocked()) {
            return WidgetRegisterResult.Locked
        }

        val normalizedHash = smsHash?.trim().orEmpty()
        if (normalizedHash.isBlank()) {
            return WidgetRegisterResult.InvalidInput
        }

        // 2. Prevent concurrent double-tap race conditions for the same SMS hash
        if (!inFlightHashes.add(normalizedHash)) {
            return WidgetRegisterResult.InProgress
        }

        try {
            // 3. Re-check App Lock inside critical section
            if (gateway.isAppLocked()) {
                return WidgetRegisterResult.Locked
            }

            // 4. Verify the SMS exists in the app's own pending SMS store (authoritative source)
            val pendingItem = gateway.findPendingItem(normalizedHash)
            if (pendingItem == null || pendingItem.isRegistered) {
                return if (gateway.isSmsHashRegistered(normalizedHash)) {
                    gateway.removePendingItem(normalizedHash)
                    WidgetRegisterResult.Duplicate
                } else {
                    WidgetRegisterResult.NotPending
                }
            }

            // 5. Extract & validate authoritative fields strictly from pendingItem (never from Intent)
            val parsed = pendingItem.parsedSms
            val amount = parsed.amount ?: 0L
            if (amount <= 0L) {
                return WidgetRegisterResult.InvalidInput
            }

            val txType = parsed.transactionType
            if (txType != TransactionType.EXPENSE && txType != TransactionType.INCOME) {
                return WidgetRegisterResult.InvalidInput
            }

            val resolvedDate = parsed.date ?: pendingItem.date
            val nowMs = clock()
            if (resolvedDate < MIN_VALID_TIMESTAMP_MS || resolvedDate > nowMs + MAX_FUTURE_SKEW_MS) {
                return WidgetRegisterResult.InvalidInput
            }

            val bankName = parsed.bankName?.trim().orEmpty()
            val accountIdent = parsed.accountIdentifier?.trim().orEmpty()
            val rawNote = parsed.rawDescription?.trim().orEmpty()
            val note = if (rawNote == "برداشت" || rawNote == "واریز") "" else rawNote

            // 6. Guard against duplicate registration across app/widget paths (primary + legacy hashes)
            val legacyHashes = com.example.util.SmsHashUtil.buildLegacyHashes(
                sender = pendingItem.sender,
                amount = amount,
                date = resolvedDate,
                text = pendingItem.rawText,
                accountIdentifier = accountIdent
            )
            if (gateway.isSmsHashRegistered(normalizedHash, legacyHashes)) {
                gateway.removePendingItem(normalizedHash)
                return WidgetRegisterResult.Duplicate
            }

            // 7. Resolve & strictly validate a reliable existing Account in the database
            val allAccounts = gateway.getAllAccounts()
            if (allAccounts.isEmpty()) {
                return WidgetRegisterResult.NoAccountAvailable
            }

            val matchedAccount = resolveAccount(
                allAccounts = allAccounts,
                preferredAccountId = pendingItem.matchedAccountId,
                accountIdent = accountIdent,
                bankName = bankName
            ) ?: return WidgetRegisterResult.AccountNotMatched

            // 8. Resolve & strictly validate Category compatibility with txType
            val allCategories = gateway.getAllCategories()
            val compatibleCategories = allCategories.filter { cat ->
                when (txType) {
                    TransactionType.EXPENSE -> cat.type == CategoryType.EXPENSE || cat.type == CategoryType.BOTH
                    TransactionType.INCOME -> cat.type == CategoryType.INCOME || cat.type == CategoryType.BOTH
                    TransactionType.TRANSFER -> false
                }
            }

            val selectedCategory = if (requestedCategoryId != null) {
                if (requestedCategoryId <= 0L) {
                    return WidgetRegisterResult.InvalidCategory
                }
                compatibleCategories.find { it.id == requestedCategoryId }
                    ?: return WidgetRegisterResult.InvalidCategory
            } else {
                val hintText = "$note $bankName $accountIdent"
                gateway.resolveFallbackCategory(hintText, compatibleCategories, txType)?.takeIf { resolved ->
                    compatibleCategories.any { it.id == resolved.id }
                }
            }

            val categoryId = selectedCategory?.id
            if (categoryId != null) {
                gateway.rememberLastUsedCategory(txType, categoryId)
            }

            // 9. Build authoritative TransactionEntity
            val transaction = TransactionEntity(
                type = txType,
                amount = amount,
                accountId = matchedAccount.id,
                categoryId = categoryId,
                date = resolvedDate,
                note = note.ifBlank { null },
                smsHash = normalizedHash
            )

            // 10. Persist atomically (preserving Dong settlement + atomic Room duplicate protection)
            var savedTransactionId: Long? = null
            if (txType == TransactionType.INCOME) {
                val settled = try {
                    gateway.trySettleMatchingDongShare(transaction, legacyHashes)
                } catch (_: DuplicateSmsTransactionException) {
                    gateway.removePendingItem(normalizedHash)
                    return WidgetRegisterResult.Duplicate
                }
                if (settled) {
                    savedTransactionId = 1L
                }
            }

            if (savedTransactionId == null) {
                val insertResult = try {
                    gateway.insertTransaction(transaction, legacyHashes)
                } catch (_: DuplicateSmsTransactionException) {
                    gateway.removePendingItem(normalizedHash)
                    return WidgetRegisterResult.Duplicate
                }
                if (insertResult.exceptionOrNull() is DuplicateSmsTransactionException) {
                    gateway.removePendingItem(normalizedHash)
                    return WidgetRegisterResult.Duplicate
                }
                if (insertResult.isFailure) {
                    return WidgetRegisterResult.Failed(insertResult.exceptionOrNull()?.message)
                }
                savedTransactionId = insertResult.getOrNull() ?: 0L
            }

            // 11. Record authoritative balance snapshot if available (including 0-Rial balance)
            val extractedBalance = parsed.balance
            if (extractedBalance != null && extractedBalance >= 0L) {
                try {
                    gateway.recordBalanceSnapshot(
                        accountId = matchedAccount.id,
                        smsDate = resolvedDate,
                        balance = extractedBalance,
                        smsHash = normalizedHash
                    )
                } catch (_: Exception) {
                    // Snapshot failure must not fail an already persisted transaction
                }
            }

            // 12. Remove registered item from pending store
            gateway.removePendingItem(normalizedHash)

            return WidgetRegisterResult.Success(
                transactionId = savedTransactionId,
                categoryName = selectedCategory?.name ?: "بدون دسته‌بندی",
                smsHash = normalizedHash
            )
        } catch (_: DuplicateSmsTransactionException) {
            gateway.removePendingItem(normalizedHash)
            return WidgetRegisterResult.Duplicate
        } catch (e: Exception) {
            return WidgetRegisterResult.Failed(e.message)
        } finally {
            inFlightHashes.remove(normalizedHash)
        }
    }

    private fun resolveAccount(
        allAccounts: List<AccountEntity>,
        preferredAccountId: Long?,
        accountIdent: String,
        bankName: String
    ): AccountEntity? {
        // 1. If a specific preferredAccountId was assigned, strictly require that exact account to exist.
        // Never reassign to another account if the preferred account was deleted or invalid.
        if (preferredAccountId != null) {
            if (preferredAccountId <= 0L) return null
            return allAccounts.find { it.id == preferredAccountId }
        }

        // 2. If an account/card identifier was extracted from the SMS, require an exact unambiguous match.
        val normalizedIdent = normalizeIdentifier(accountIdent)
        if (accountIdent.isNotBlank()) {
            if (normalizedIdent.length < 3 && accountIdent.length < 3) {
                return null
            }
            val identMatches = allAccounts.filter { acc ->
                val cardNorm = normalizeIdentifier(acc.cardNumber.orEmpty())
                val shabaNorm = normalizeIdentifier(acc.shabaNumber.orEmpty())
                val nameNorm = acc.name.trim()
                (normalizedIdent.length >= 3 && cardNorm.isNotEmpty() && cardNorm.contains(normalizedIdent)) ||
                    (normalizedIdent.length >= 3 && shabaNorm.isNotEmpty() && shabaNorm.contains(normalizedIdent)) ||
                    (accountIdent.length >= 3 && nameNorm.contains(accountIdent, ignoreCase = true))
            }
            return identMatches.singleOrNull()
        }

        // 3. If no account identifier exists, allow reliable unambiguous matching by known bank name only.
        val cleanedBankName = bankName.trim()
        if (cleanedBankName.isNotBlank() && !isGenericBankLabel(cleanedBankName)) {
            val bankMatches = allAccounts.filter { acc ->
                isReliableBankMatch(accountName = acc.name, bankName = cleanedBankName)
            }
            return bankMatches.singleOrNull()
        }

        // 4. Never fall back to an arbitrary account (such as allAccounts.firstOrNull()).
        return null
    }

    private fun normalizeIdentifier(value: String): String {
        if (value.isBlank()) return ""
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                in '0'..'9' -> sb.append(ch)
                in '۰'..'۹' -> sb.append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> sb.append(('0'.code + (ch.code - '٠'.code)).toChar())
            }
        }
        return sb.toString()
    }

    private fun isGenericBankLabel(label: String): Boolean {
        val normalized = label.trim().lowercase()
        return normalized.isEmpty() || normalized == "بانک" || normalized == "bank" || normalized == "حساب"
    }

    private fun isReliableBankMatch(accountName: String, bankName: String): Boolean {
        val accName = accountName.trim()
        if (accName.isBlank() || isGenericBankLabel(accName)) return false

        val normalizedAcc = stripBankPrefix(accName)
        val normalizedBank = stripBankPrefix(bankName)
        if (normalizedAcc.length < 2 || normalizedBank.length < 2) return false

        return normalizedAcc.equals(normalizedBank, ignoreCase = true) ||
            normalizedAcc.contains(normalizedBank, ignoreCase = true) ||
            normalizedBank.contains(normalizedAcc, ignoreCase = true)
    }

    private fun stripBankPrefix(name: String): String {
        return name.trim()
            .removePrefix("بانک ")
            .removePrefix("بانك ")
            .removePrefix("حساب ")
            .removePrefix("کارت ")
            .trim()
    }
}

object WidgetQuickRegister {
    private val inFlightHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun isAppLocked(context: Context): Boolean {
        return try {
            val app = context.applicationContext as? FinTrackApp
            val appModule = app?.appModule ?: com.example.di.AppModule(context.applicationContext)
            appModule.appLockRepository.isEffectivelyLocked()
        } catch (_: Exception) {
            // Fail-closed if lock repository state cannot be evaluated safely
            true
        }
    }

    fun openAppForUnlock(context: Context) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        context.startActivity(intent)
    }

    fun openAppForAccountSelection(context: Context) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("extra_auto_scan", true)
            putExtra("navigate_to", "widget_scan")
        }
        context.startActivity(intent)
    }

    /**
     * Registers a pending SMS referenced by an internal widget Intent.
     * Only [WidgetActionReceiver.EXTRA_SMS_HASH] and optional [WidgetActionReceiver.EXTRA_CATEGORY_ID]
     * are read from the Intent; all financial details are loaded strictly from [WidgetDataStore].
     */
    suspend fun registerFromIntent(context: Context, intent: Intent): WidgetRegisterResult {
        val smsHash = intent.getStringExtra(WidgetActionReceiver.EXTRA_SMS_HASH)
        val requestedCategoryId = if (intent.hasExtra(WidgetActionReceiver.EXTRA_CATEGORY_ID)) {
            intent.getLongExtra(WidgetActionReceiver.EXTRA_CATEGORY_ID, -1L)
        } else {
            null
        }
        return registerPendingSms(
            context = context,
            smsHash = smsHash,
            requestedCategoryId = requestedCategoryId
        )
    }

    suspend fun registerPendingSms(
        context: Context,
        smsHash: String?,
        requestedCategoryId: Long? = null
    ): WidgetRegisterResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val app = appContext as? FinTrackApp
        val appModule = app?.appModule ?: com.example.di.AppModule(appContext)

        val gateway = object : WidgetRegistrationGateway {
            override fun isAppLocked(): Boolean = appModule.appLockRepository.isEffectivelyLocked()

            override fun findPendingItem(smsHash: String): ScannedSmsItem? =
                WidgetDataStore.getItems(appContext).find { it.smsHash == smsHash && !it.isRegistered }

            override fun removePendingItem(smsHash: String) {
                val remaining = WidgetDataStore.removeItem(appContext, smsHash)
                val curIdx = WidgetStatusHelper.getCurrentTransactionIndex(appContext)
                if (curIdx >= remaining.size) {
                    WidgetStatusHelper.setCurrentTransactionIndex(appContext, maxOf(0, remaining.size - 1))
                }
                WidgetStatusHelper.updateNewSmsCount(appContext, remaining.size)
                WidgetStatusHelper.updateAllWidgets(appContext)
            }

            override suspend fun isSmsHashRegistered(smsHash: String): Boolean =
                appModule.transactionRepository.isSmsHashRegistered(smsHash)

            override suspend fun isSmsHashRegistered(
                smsHash: String,
                alternateHashes: Set<String>
            ): Boolean =
                appModule.transactionRepository.isSmsHashRegistered(smsHash, alternateHashes)

            override suspend fun getAllAccounts(): List<AccountEntity> =
                appModule.accountRepository.getAllAccountsList()

            override suspend fun getAllCategories(): List<CategoryEntity> =
                appModule.categoryRepository.allCategories.firstOrNull() ?: emptyList()

            override fun resolveFallbackCategory(
                hintText: String,
                compatibleCategories: List<CategoryEntity>,
                txType: TransactionType
            ): CategoryEntity? =
                CategoryGuesser.resolveCategory(hintText, compatibleCategories, appContext, txType)

            override fun rememberLastUsedCategory(txType: TransactionType, categoryId: Long) {
                CategoryGuesser.saveLastUsedCategory(appContext, txType, categoryId)
            }

            override suspend fun trySettleMatchingDongShare(transaction: TransactionEntity): Boolean =
                trySettleMatchingDongShare(transaction, emptySet())

            override suspend fun trySettleMatchingDongShare(
                transaction: TransactionEntity,
                alternateHashes: Set<String>
            ): Boolean {
                val matchingShares = try {
                    appModule.groupExpenseRepository.findMatchingOpenShares(transaction.amount)
                } catch (_: Exception) {
                    emptyList()
                }
                val bestMatch = matchingShares.firstOrNull { it.isExact } ?: return false
                return try {
                    appModule.groupExpenseRepository.settleShareWithIncomeTransaction(
                        shareId = bestMatch.share.id,
                        incomeTransaction = transaction,
                        alternateSmsHashes = alternateHashes
                    )
                    true
                } catch (e: DuplicateSmsTransactionException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }

            override suspend fun insertTransaction(transaction: TransactionEntity): Result<Long> =
                appModule.addTransactionUseCase(transaction)

            override suspend fun insertTransaction(
                transaction: TransactionEntity,
                alternateHashes: Set<String>
            ): Result<Long> =
                appModule.addTransactionUseCase(transaction, alternateSmsHashes = alternateHashes)

            override suspend fun recordBalanceSnapshot(
                accountId: Long,
                smsDate: Long,
                balance: Long,
                smsHash: String
            ) {
                appModule.reconciliationRepository.recordSnapshot(
                    accountId = accountId,
                    smsDate = smsDate,
                    balance = balance,
                    smsHash = smsHash
                )
            }
        }

        val engine = WidgetQuickRegisterEngine(
            gateway = gateway,
            inFlightHashes = inFlightHashes
        )
        val result = engine.register(
            smsHash = smsHash,
            requestedCategoryId = requestedCategoryId
        )

        when (result) {
            is WidgetRegisterResult.Success -> {
                showToast(appContext, "ثبت شد — ${result.categoryName}")
            }
            WidgetRegisterResult.Duplicate -> {
                showToast(appContext, "این پیامک قبلاً ثبت شده است")
            }
            WidgetRegisterResult.Locked -> {
                WidgetStatusHelper.updateAllWidgets(appContext)
                Handler(Looper.getMainLooper()).post {
                    openAppForUnlock(appContext)
                }
            }
            WidgetRegisterResult.AccountNotMatched -> {
                showToast(appContext, "حساب بانکی این پیامک شناسایی نشد — لطفاً در برنامه انتخاب کنید")
                Handler(Looper.getMainLooper()).post {
                    openAppForAccountSelection(appContext)
                }
            }
            WidgetRegisterResult.InProgress -> {
                // Ignore rapid duplicate clicks silently
            }
            WidgetRegisterResult.NotPending,
            WidgetRegisterResult.InvalidInput,
            WidgetRegisterResult.InvalidCategory,
            WidgetRegisterResult.NoAccountAvailable,
            is WidgetRegisterResult.Failed -> {
                showErrorToast(appContext)
            }
        }

        result
    }

    private fun showToast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showErrorToast(context: Context) {
        showToast(context, "خطا در ثبت — اپ را باز کنید")
    }
}
