package com.example.ui.screens.scan_sms

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.repository.AccountRepository
import com.example.data.repository.SmsPatternRepository
import com.example.data.repository.TransactionRepository
import com.example.util.JalaliDate
import com.example.util.ParsedSms
import com.example.util.SmsParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ScannedSmsItem(
    val id: String,
    val parsedSms: ParsedSms,
    val rawText: String,
    val smsHash: String,
    val date: Long,
    val isRecognized: Boolean = true,
    val isRegistered: Boolean = false,
    val sender: String = "",
    val balanceDiff: Long? = null,
    val matchedAccountId: Long? = null,
    val receivedAt: Long = 0L,
    val ambiguousAccountIds: List<Long> = emptyList(),
    val isAccountAmbiguous: Boolean = false
)

data class AccountReconciliationAlert(
    val accountId: Long,
    val accountName: String,
    val appBalance: Long,
    val bankBalance: Long,
    val diff: Long,
    val latestSmsDate: Long
)

data class ScanSmsUiState(
    val selectedDays: Int = com.example.util.Constants.DEFAULT_SMS_SCAN_DAYS,
    val daysInputText: String = com.example.util.Constants.DEFAULT_SMS_SCAN_DAYS.toString(),
    val isLoading: Boolean = false,
    val scannedList: List<ScannedSmsItem> = emptyList(),
    val detectedTransfers: List<com.example.util.DetectedTransfer> = emptyList(),
    val reconciliationAlerts: List<AccountReconciliationAlert> = emptyList(),
    val hasPermission: Boolean = false,
    val isScanCompleted: Boolean = false,
    val errorMessage: String? = null,
    val ignoredCount: Int = 0
)

class ScanSmsViewModel(
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val smsPatternRepository: SmsPatternRepository,
    private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null,
    private val reconciliationRepository: com.example.data.repository.ReconciliationRepository? = null,
    private val preferences: com.example.util.Preferences? = null
) : ViewModel() {

    private val initialDays = (preferences?.smsScanDays ?: com.example.util.Constants.DEFAULT_SMS_SCAN_DAYS)
        .coerceIn(1, 365)

    private val _uiState = MutableStateFlow(
        ScanSmsUiState(
            selectedDays = initialDays,
            daysInputText = initialDays.toString()
        )
    )
    val uiState: StateFlow<ScanSmsUiState> = _uiState.asStateFlow()

    fun updatePermissionState(hasPermission: Boolean) {
        _uiState.update { it.copy(hasPermission = hasPermission) }
    }

    fun setSelectedDays(days: Int) {
        val clamped = days.coerceIn(1, 365)
        preferences?.smsScanDays = clamped
        _uiState.update {
            it.copy(
                selectedDays = clamped,
                daysInputText = clamped.toString()
            )
        }
    }

    fun onDaysInputChange(raw: String) {
        val normalized = normalizeDigitsToAscii(raw).filter { it.isDigit() }.take(3)
        if (normalized.isEmpty()) {
            _uiState.update { it.copy(daysInputText = "") }
            return
        }
        val parsed = normalized.toIntOrNull()
        if (parsed != null && parsed > 0) {
            val clamped = parsed.coerceIn(1, 365)
            preferences?.smsScanDays = clamped
            _uiState.update {
                it.copy(
                    selectedDays = clamped,
                    daysInputText = if (parsed > 365) clamped.toString() else normalized
                )
            }
        } else {
            _uiState.update { it.copy(daysInputText = normalized) }
        }
    }

    fun adjustSelectedDays(delta: Int) {
        val base = _uiState.value.daysInputText.toIntOrNull() ?: _uiState.value.selectedDays
        setSelectedDays(base + delta)
    }

    private fun normalizeDigitsToAscii(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '۰'..'۹' -> sb.append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> sb.append(('0'.code + (ch.code - '٠'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun scanSms(context: Context) {
        val parsedDays = (_uiState.value.daysInputText.toIntOrNull() ?: _uiState.value.selectedDays)
            .coerceIn(1, 365)
        preferences?.smsScanDays = parsedDays
        val days = parsedDays
        _uiState.update {
            it.copy(
                selectedDays = days,
                daysInputText = days.toString(),
                isLoading = true,
                errorMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val existingTransactions = transactionRepository.getAllTransactionsWithDetailsList()
                    val allAccounts = accountRepository.getAllAccountsList()
                    val allSenders = try {
                        accountSmsSenderRepository?.getAllSendersList() ?: emptyList()
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val accountMap = allAccounts.associateBy { it.id }

                    val patterns = try {
                        smsPatternRepository.getActivePatternsList()
                    } catch (e: Exception) {
                        emptyList()
                    }

                    val scannedResult = mutableListOf<ScannedSmsItem>()
                    val consumedManualTxIds = mutableSetOf<Long>()
                    val seenHashes = mutableSetOf<String>()
                    val ignoredHashes = com.example.util.IgnoredSmsStore.getIgnoredHashes(context)

                    val uri = Uri.parse("content://sms/inbox")
                    val projection = arrayOf("_id", "address", "body", "date")
                    val startTime = System.currentTimeMillis() - (days.toLong() * 24 * 60 * 60 * 1000)

                    val (selection, selectionArgs) = com.example.util.SmsAccountMatcher.buildSmsQuerySelection(
                        startTime, allAccounts, allSenders
                    )

                    val cursor = context.contentResolver.query(
                        uri, projection, selection, selectionArgs, "date DESC"
                    )

                    cursor?.use { c ->
                        val addressIndex = c.getColumnIndex("address")
                        val bodyIndex = c.getColumnIndex("body")
                        val dateIndex = c.getColumnIndex("date")

                        while (c.moveToNext()) {
                            val sender = if (addressIndex != -1) c.getString(addressIndex) ?: "" else ""
                            val body = if (bodyIndex != -1) c.getString(bodyIndex) else ""
                            val date = if (dateIndex != -1) c.getLong(dateIndex) else System.currentTimeMillis()

                            if (body.isBlank()) continue

                            // 1. Filter out OTP / Second Passwords / Verification codes
                            if (isOtpSms(body)) continue

                            // 2. Parse SMS with sender priority, exact-balance disambiguation, and ambiguity-safe account resolution
                            val (parsed, resolution) = com.example.util.SmsAccountMatcher.parseSmsWithSenderPriorityAndResolution(
                                body = body,
                                smsSender = sender,
                                allAccounts = allAccounts,
                                allSenders = allSenders,
                                patterns = patterns,
                                balanceProvider = { candidateIds ->
                                    val candidateTs = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                                        parsedDate = null,
                                        smsText = body,
                                        receivedAt = date
                                    )
                                    candidateIds.mapNotNull { candidateId ->
                                        accountRepository.calculateAppBalanceAtDate(candidateId, candidateTs)
                                            ?.let { candidateId to it }
                                    }.toMap()
                                }
                            )
                            val matchedAcc = resolution.resolvedAccount

                            // Strict check: only include SMS where amount, date, and transactionType are all non-null and amount > 0
                            val amt = parsed.amount
                            val smsDate = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                                parsedDate = parsed.date,
                                smsText = body,
                                receivedAt = date
                            )
                            val txType = parsed.transactionType
                            val isStrictlyMatched = (amt != null && amt > 0L && txType != null)

                            if (isStrictlyMatched) {
                                val accountIdent = parsed.accountIdentifier?.trim() ?: ""
                                val bankName = parsed.bankName?.trim() ?: ""

                                val effectiveAccountIdent = if (accountIdent.isNotBlank()) accountIdent else (matchedAcc?.cardNumber?.takeLast(4) ?: "")
                                val effectiveBankName = if (bankName.isNotBlank()) bankName else (matchedAcc?.name ?: "")
                                val extractedBalance = parsed.balance ?: com.example.util.PatternMatcher.extractBalanceFromText(body)
                                val effectiveParsed = parsed.copy(
                                    bankName = if (parsed.bankName.isNullOrBlank()) matchedAcc?.name else parsed.bankName,
                                    accountIdentifier = if (parsed.accountIdentifier.isNullOrBlank()) (matchedAcc?.cardNumber?.takeLast(4) ?: "") else parsed.accountIdentifier,
                                    date = smsDate,
                                    balance = extractedBalance
                                )

                                // Calculate canonical v2 SHA-256 hash including transactionType & accountIdentifier
                                val hash = com.example.util.SmsHashUtil.calculateHash(
                                    sender = sender,
                                    amount = amt,
                                    date = smsDate,
                                    text = body,
                                    transactionType = txType,
                                    accountIdentifier = effectiveAccountIdent
                                )

                                // Avoid duplicate within current scan list or user-ignored SMS
                                if (hash in ignoredHashes || !seenHashes.add(hash)) continue

                                val legacyHashes = com.example.util.SmsHashUtil.buildLegacyHashes(
                                    sender = sender,
                                    amount = amt,
                                    date = smsDate,
                                    text = body,
                                    accountIdentifier = effectiveAccountIdent
                                )

                                val isRegistered = com.example.util.SmsDeduplicator.isSmsRegistered(
                                    candidate = com.example.util.SmsDeduplicator.SmsCandidate(
                                        transactionType = txType,
                                        amount = amt,
                                        date = smsDate,
                                        primaryHash = hash,
                                        legacyHashes = legacyHashes,
                                        matchedAccountId = matchedAcc?.id,
                                        accountIdent = effectiveAccountIdent,
                                        bankName = effectiveBankName
                                    ),
                                    existingTransactions = existingTransactions,
                                    accountsById = accountMap,
                                    consumedManualTxIds = consumedManualTxIds
                                )

                                scannedResult.add(
                                    ScannedSmsItem(
                                        id = hash,
                                        parsedSms = effectiveParsed,
                                        rawText = body,
                                        smsHash = hash,
                                        date = smsDate,
                                        isRecognized = true,
                                        isRegistered = isRegistered,
                                        sender = sender,
                                        balanceDiff = null,
                                        matchedAccountId = matchedAcc?.id,
                                        receivedAt = date,
                                        ambiguousAccountIds = if (resolution.isAmbiguous) resolution.candidateAccounts.map { it.id } else emptyList(),
                                        isAccountAmbiguous = resolution.isAmbiguous
                                    )
                                )
                            }
                        }
                    }
                    val transfers = com.example.util.TransferDetector.findTransfers(scannedResult, allAccounts, existingTransactions)
                    val registeredTransferHashes = transfers.filter { it.isRegistered }
                        .flatMap { listOf(it.withdrawalItem.smsHash, it.depositItem.smsHash) }
                        .toSet()

                    val finalItems = if (registeredTransferHashes.isNotEmpty()) {
                        scannedResult.map { item ->
                            if (registeredTransferHashes.contains(item.smsHash)) item.copy(isRegistered = true) else item
                        }
                    } else {
                        scannedResult
                    }

                    val sortedItems = sortScannedItems(finalItems)
                    val sortedTransfers = sortDetectedTransfers(transfers)
                    val alerts = computeAccountReconciliationAlerts(sortedItems, allAccounts)

                    Triple(sortedItems, sortedTransfers, alerts)
                }

                val ignoredCount = com.example.util.IgnoredSmsStore.count(context)
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        scannedList = items.first,
                        detectedTransfers = items.second,
                        reconciliationAlerts = items.third,
                        isScanCompleted = true,
                        ignoredCount = ignoredCount
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "خطا در اسکن پیامک‌ها: ${e.message}",
                        isScanCompleted = true
                    )
                }
            }
        }
    }

    fun markItemAsRegistered(smsHash: String) {
        if (smsHash.isBlank()) return
        val targetTokens = com.example.util.SmsHashUtil.extractHashTokens(smsHash)
        if (targetTokens.isEmpty()) return
        _uiState.update { state ->
            val updated = state.scannedList.map { item ->
                val itemTokens = com.example.util.SmsHashUtil.extractHashTokens(item.smsHash)
                if (itemTokens.any { it in targetTokens }) {
                    item.copy(isRegistered = true)
                } else item
            }
            val updatedTransfers = state.detectedTransfers.map { tr ->
                val wTokens = com.example.util.SmsHashUtil.extractHashTokens(tr.withdrawalItem.smsHash)
                val dTokens = com.example.util.SmsHashUtil.extractHashTokens(tr.depositItem.smsHash)
                val matchesW = wTokens.any { it in targetTokens }
                val matchesD = dTokens.any { it in targetTokens }
                val updatedW = if (matchesW) tr.withdrawalItem.copy(isRegistered = true) else tr.withdrawalItem
                val updatedD = if (matchesD) tr.depositItem.copy(isRegistered = true) else tr.depositItem

                when {
                    tr.id == smsHash || (updatedW.isRegistered && updatedD.isRegistered) -> {
                        tr.copy(
                            withdrawalItem = updatedW.copy(isRegistered = true),
                            depositItem = updatedD.copy(isRegistered = true),
                            isRegistered = true,
                            isPartiallyRegistered = false
                        )
                    }
                    updatedW.isRegistered != updatedD.isRegistered -> {
                        tr.copy(
                            withdrawalItem = updatedW,
                            depositItem = updatedD,
                            isPartiallyRegistered = true,
                            ambiguityReason = tr.ambiguityReason ?: "یکی از دو پیامک این انتقال قبلاً ثبت شده است"
                        )
                    }
                    else -> tr
                }
            }
            state.copy(
                scannedList = sortScannedItems(updated),
                detectedTransfers = sortDetectedTransfers(updatedTransfers)
            )
        }
    }

    fun ignoreItem(context: Context, item: ScannedSmsItem) {
        if (item.smsHash.isBlank()) return
        com.example.util.IgnoredSmsStore.addIgnoredHash(context, item.smsHash)
        runCatching {
            com.example.widget.WidgetDataStore.removeItem(context, item.smsHash)
            com.example.widget.WidgetStatusHelper.updateAllWidgets(context)
        }
        val newIgnoredCount = com.example.util.IgnoredSmsStore.count(context)
        _uiState.update { state ->
            val updatedList = state.scannedList.filterNot { it.smsHash == item.smsHash || it.id == item.id }
            val updatedTransfers = state.detectedTransfers.filterNot {
                it.withdrawalItem.smsHash == item.smsHash || it.depositItem.smsHash == item.smsHash
            }
            state.copy(
                scannedList = updatedList,
                detectedTransfers = updatedTransfers,
                ignoredCount = newIgnoredCount
            )
        }
    }

    fun restoreIgnoredItem(context: Context, item: ScannedSmsItem) {
        if (item.smsHash.isBlank()) return
        com.example.util.IgnoredSmsStore.removeIgnoredHash(context, item.smsHash)
        val newIgnoredCount = com.example.util.IgnoredSmsStore.count(context)
        _uiState.update { state ->
            val merged = if (state.scannedList.any { it.smsHash == item.smsHash }) {
                state.scannedList
            } else {
                sortScannedItems(state.scannedList + item)
            }
            state.copy(
                scannedList = merged,
                ignoredCount = newIgnoredCount
            )
        }
    }

    fun clearIgnoredItems(context: Context) {
        com.example.util.IgnoredSmsStore.clearAll(context)
        _uiState.update { it.copy(ignoredCount = 0) }
        if (_uiState.value.hasPermission) {
            scanSms(context)
        }
    }

    fun refreshRegisteredStatus() {
        val currentScanned = _uiState.value.scannedList
        if (currentScanned.isEmpty()) return
        viewModelScope.launch {
            try {
                val (sortedItems, sortedTransfers, alerts) = withContext(Dispatchers.IO) {
                    val existingTransactions = transactionRepository.getAllTransactionsWithDetailsList()
                    val allAccounts = accountRepository.getAllAccountsList()
                    val accountMap = allAccounts.associateBy { it.id }
                    val consumedManualTxIds = mutableSetOf<Long>()

                    val updatedList = currentScanned.map { item ->
                        if (item.isRegistered) item
                        else {
                            val amt = item.parsedSms.amount ?: 0L
                            val smsDate = item.parsedSms.date ?: item.date
                            val txType = item.parsedSms.transactionType ?: com.example.data.local.entity.TransactionType.EXPENSE
                            val accountIdent = item.parsedSms.accountIdentifier?.trim() ?: ""
                            val bankName = item.parsedSms.bankName?.trim() ?: ""
                            val legacyHashes = com.example.util.SmsHashUtil.buildLegacyHashes(
                                sender = item.sender,
                                amount = amt,
                                date = smsDate,
                                text = item.rawText,
                                accountIdentifier = accountIdent
                            )

                            val isRegistered = com.example.util.SmsDeduplicator.isSmsRegistered(
                                candidate = com.example.util.SmsDeduplicator.SmsCandidate(
                                    transactionType = txType,
                                    amount = amt,
                                    date = smsDate,
                                    primaryHash = item.smsHash,
                                    legacyHashes = legacyHashes,
                                    matchedAccountId = item.matchedAccountId,
                                    accountIdent = accountIdent,
                                    bankName = bankName
                                ),
                                existingTransactions = existingTransactions,
                                accountsById = accountMap,
                                consumedManualTxIds = consumedManualTxIds
                            )
                            if (isRegistered) item.copy(isRegistered = true) else item
                        }
                    }

                    val transfers = com.example.util.TransferDetector.findTransfers(updatedList, allAccounts, existingTransactions)
                    val registeredTransferHashes = transfers.filter { it.isRegistered }
                        .flatMap { listOf(it.withdrawalItem.smsHash, it.depositItem.smsHash) }
                        .toSet()

                    val finalList = if (registeredTransferHashes.isNotEmpty()) {
                        updatedList.map { item ->
                            if (registeredTransferHashes.contains(item.smsHash)) item.copy(isRegistered = true) else item
                        }
                    } else {
                        updatedList
                    }

                    val sorted = sortScannedItems(finalList)
                    val alertsResult = computeAccountReconciliationAlerts(sorted, allAccounts)
                    Triple(sorted, sortDetectedTransfers(transfers), alertsResult)
                }

                _uiState.update { state ->
                    state.copy(
                        scannedList = sortedItems,
                        detectedTransfers = sortedTransfers,
                        reconciliationAlerts = alerts
                    )
                }
            } catch (e: Exception) {
                // Ignore refresh failure
            }
        }
    }

    /**
     * Checks account balance vs latest bank SMS balance ONLY for accounts where ALL recognized
     * SMS items in the scan are already registered. Also updates the latest bank balance snapshot.
     */
    private suspend fun computeAccountReconciliationAlerts(
        items: List<ScannedSmsItem>,
        allAccounts: List<com.example.data.local.entity.AccountEntity>
    ): List<AccountReconciliationAlert> {
        val repo = reconciliationRepository ?: return emptyList()
        if (items.isEmpty()) return emptyList()

        val accountMap = allAccounts.associateBy { it.id }
        val alerts = mutableListOf<AccountReconciliationAlert>()

        val grouped = items.filter { it.matchedAccountId != null }.groupBy { it.matchedAccountId!! }
        for ((accountId, accItems) in grouped) {
            // Only apply reconciliation when ALL recognized SMS for this account are registered
            if (accItems.isEmpty() || accItems.any { !it.isRegistered }) continue

            val latestWithBalance = accItems
                .filter { (it.parsedSms.balance ?: com.example.util.PatternMatcher.extractBalanceFromText(it.rawText)) != null }
                .maxWithOrNull(
                    compareBy<ScannedSmsItem> { if (it.receivedAt > 0L) it.receivedAt else it.date }
                        .thenBy { it.date }
                ) ?: continue

            val bankBalance = latestWithBalance.parsedSms.balance
                ?: com.example.util.PatternMatcher.extractBalanceFromText(latestWithBalance.rawText)
                ?: continue

            val reliableSmsDate = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                parsedDate = latestWithBalance.parsedSms.date ?: latestWithBalance.date,
                smsText = latestWithBalance.rawText,
                receivedAt = latestWithBalance.receivedAt
            )

            runCatching {
                repo.cleanupInvalidFutureSnapshots(accountId)
                repo.recordSnapshot(
                    accountId = accountId,
                    smsDate = reliableSmsDate,
                    balance = bankBalance,
                    smsHash = latestWithBalance.smsHash
                )
            }

            val appBalance = repo.calculateAppBalanceAtDate(accountId, reliableSmsDate) ?: continue
            val diff = bankBalance - appBalance
            if (diff != 0L) {
                val accountName = accountMap[accountId]?.name ?: "حساب بانکی"
                alerts.add(
                    AccountReconciliationAlert(
                        accountId = accountId,
                        accountName = accountName,
                        appBalance = appBalance,
                        bankBalance = bankBalance,
                        diff = diff,
                        latestSmsDate = reliableSmsDate
                    )
                )
            }
        }

        return alerts
    }

    private fun isOtpSms(text: String): Boolean {
        return SmsParser.isNonTransactionOrOtpSms(text)
    }

    companion object {

        fun sortScannedItems(items: List<ScannedSmsItem>): List<ScannedSmsItem> {
            return items.sortedWith(
                compareBy<ScannedSmsItem> { it.isRegistered }
                    .thenByDescending { it.date }
            )
        }

        fun sortDetectedTransfers(
            transfers: List<com.example.util.DetectedTransfer>
        ): List<com.example.util.DetectedTransfer> {
            return transfers.sortedWith(
                compareBy<com.example.util.DetectedTransfer> { it.isRegistered }
                    .thenByDescending { maxOf(it.withdrawalItem.date, it.depositItem.date) }
            )
        }
    }

    class Factory(
        private val transactionRepository: TransactionRepository,
        private val accountRepository: AccountRepository,
        private val smsPatternRepository: SmsPatternRepository,
        private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null,
        private val reconciliationRepository: com.example.data.repository.ReconciliationRepository? = null,
        private val preferences: com.example.util.Preferences? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ScanSmsViewModel(
                transactionRepository,
                accountRepository,
                smsPatternRepository,
                accountSmsSenderRepository,
                reconciliationRepository,
                preferences
            ) as T
        }
    }
}
