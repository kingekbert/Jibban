package com.example.ui.screens.scan_sms

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.GroupExpenseRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.validation.TransactionValidator
import com.example.ui.screens.add_transaction.GroupShareInput
import com.example.util.AmountFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class MatchedDong(
    val shareId: Long,
    val personName: String,
    val amount: Long,
    val parentNote: String,
    val isExact: Boolean = true,
    val diffPercent: Double = 0.0
)

data class PreConfirmUiState(
    val amount: Long = 0L,
    val transactionType: TransactionType = TransactionType.EXPENSE,
    val dateTimestamp: Long = System.currentTimeMillis(),
    val bankName: String? = null,
    val accountIdent: String? = null,
    val smsHash: String = "",
    val rawSmsText: String = "",
    val note: String = "",
    val selectedAccountId: Long? = null,
    val selectedCategoryId: Long? = null,
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val errorMessage: String? = null,
    val isSaving: Boolean = false,
    val isSavedSuccess: Boolean = false,
    // Group Expense (Dong)
    val isGroupExpenseEnabled: Boolean = false,
    val groupShareMode: GroupExpenseShareMode = GroupExpenseShareMode.EQUAL,
    val groupShares: List<GroupShareInput> = emptyList(),
    val recentPersonNames: List<String> = emptyList(),
    // Dong Settlement for Income
    val matchedDongs: List<MatchedDong> = emptyList(),
    val selectedMatchedDongId: Long? = null,
    val settleDongEnabled: Boolean = true,
    // Transfer between accounts
    val selectedToAccountId: Long? = null,
    val transferFeeAmount: Long = 0L,
    val detectedTransfer: com.example.util.DetectedTransfer? = null,
    // Balance Reconciliation
    val balance: Long? = null,
    val balanceDiff: Long? = null
)

class PreConfirmViewModel(
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val addTransactionUseCase: AddTransactionUseCase,
    private val groupExpenseRepository: GroupExpenseRepository,
    private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null,
    private val reconciliationRepository: com.example.data.repository.ReconciliationRepository? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(PreConfirmUiState())
    val uiState: StateFlow<PreConfirmUiState> = _uiState.asStateFlow()
    private val isSavingGuard = AtomicBoolean(false)

    fun initFromItem(item: ScannedSmsItem?) {
        val targetItem = item ?: ScanSmsDataHolder.selectedItem ?: return
        val finalAmount = targetItem.parsedSms.amount ?: 0L
        val type = targetItem.parsedSms.transactionType ?: TransactionType.EXPENSE
        val rawDate = targetItem.parsedSms.date ?: targetItem.date
        val finalDate = if (rawDate > 0L) rawDate else System.currentTimeMillis()
        val finalBankName = targetItem.parsedSms.bankName
        val finalAccountIdent = targetItem.parsedSms.accountIdentifier
        val finalSmsHash = targetItem.smsHash
        val finalNote = targetItem.parsedSms.rawDescription
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "برداشت" && it != "واریز" }
            ?: ""

        val detectedTransfer = ScanSmsDataHolder.detectedTransfer
        val openAsTransfer = ScanSmsDataHolder.openAsTransfer

        val finalType = if (openAsTransfer && detectedTransfer != null) {
            TransactionType.TRANSFER
        } else type

        val transferAmount = if (openAsTransfer && detectedTransfer != null) {
            detectedTransfer.transferAmount
        } else finalAmount

        val transferFee = if (openAsTransfer && detectedTransfer != null) {
            detectedTransfer.feeAmount
        } else 0L

        val effectiveSmsHash = if (openAsTransfer && detectedTransfer != null) {
            "${detectedTransfer.withdrawalItem.smsHash}|${detectedTransfer.depositItem.smsHash}"
        } else finalSmsHash

        val effectiveNote = if (openAsTransfer && detectedTransfer != null) {
            "انتقال از ${detectedTransfer.sourceAccount?.name ?: "بانک مبدأ"} به ${detectedTransfer.destAccount?.name ?: "بانک مقصد"}"
        } else finalNote

        _uiState.update {
            it.copy(
                amount = transferAmount,
                transactionType = finalType,
                dateTimestamp = finalDate,
                bankName = finalBankName?.ifBlank { null },
                accountIdent = finalAccountIdent?.ifBlank { null },
                smsHash = effectiveSmsHash,
                rawSmsText = targetItem.rawText,
                note = effectiveNote,
                isGroupExpenseEnabled = false,
                groupShares = emptyList(),
                detectedTransfer = detectedTransfer,
                transferFeeAmount = transferFee,
                balance = targetItem.parsedSms.balance
                    ?: com.example.util.PatternMatcher.extractBalanceFromText(targetItem.rawText),
                balanceDiff = null
            )
        }

        if (finalType == TransactionType.INCOME && transferAmount > 0L) {
            checkForMatchingDongs(transferAmount)
        }

        viewModelScope.launch {
            try {
                val allAccs = try { accountRepository.allAccounts.first() } catch (e: Exception) { emptyList() }
                val allSenders = try { accountSmsSenderRepository?.getAllSendersList() ?: emptyList() } catch (e: Exception) { emptyList() }
                var matchedAccount: AccountEntity? = null

                if (targetItem.sender.isNotBlank() && allSenders.isNotEmpty()) {
                    matchedAccount = com.example.util.SmsAccountMatcher.findAccountForSender(targetItem.sender, allAccs, allSenders)
                }

                if (matchedAccount == null && !finalAccountIdent.isNullOrBlank()) {
                    matchedAccount = allAccs.find { acc ->
                        (acc.cardNumber != null && acc.cardNumber.contains(finalAccountIdent)) ||
                        (acc.shabaNumber != null && acc.shabaNumber.contains(finalAccountIdent)) ||
                        acc.name.contains(finalAccountIdent)
                    }
                }

                if (matchedAccount == null && !finalBankName.isNullOrBlank()) {
                    matchedAccount = allAccs.find { acc ->
                        acc.name.contains(finalBankName, ignoreCase = true) ||
                        (finalBankName.contains("ملی") && acc.name.contains("ملی")) ||
                        (finalBankName.contains("رسالت") && acc.name.contains("رسالت")) ||
                        (finalBankName.contains("تجارت") && acc.name.contains("تجارت")) ||
                        (finalBankName.contains("ملت") && acc.name.contains("ملت")) ||
                        (finalBankName.contains("دی") && acc.name.contains("دی"))
                    }
                }

                val actualDefaultAccId = if (openAsTransfer && detectedTransfer?.sourceAccount != null) {
                    detectedTransfer.sourceAccount.id
                } else {
                    // Never silently substitute an unrelated account when SMS didn't match one
                    matchedAccount?.id
                }

                val defaultToAccId = if (openAsTransfer && detectedTransfer?.destAccount != null) {
                    detectedTransfer.destAccount.id
                } else null

                val allCats = try { categoryRepository.allCategories.first() } catch (e: Exception) { emptyList() }
                val filteredCats = allCats.filter {
                    TransactionValidator.isCategoryCompatible(finalType, it.type)
                }
                val recentNames = try { groupExpenseRepository.recentPersonNames.first() } catch (e: Exception) { emptyList() }

                val selectedCatId = if (finalType == TransactionType.TRANSFER) {
                    null
                } else {
                    val fullText = "$finalNote ${targetItem.rawText}"
                    val guessedCatId = com.example.util.CategoryGuesser.guessCategoryId(fullText, filteredCats)
                    guessedCatId ?: filteredCats.firstOrNull()?.id
                }

                _uiState.update {
                    it.copy(
                        accounts = allAccs,
                        selectedAccountId = actualDefaultAccId,
                        selectedToAccountId = defaultToAccId,
                        categories = filteredCats,
                        selectedCategoryId = selectedCatId,
                        recentPersonNames = recentNames
                    )
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "خطا در بارگذاری حساب‌ها و دسته‌بندی‌ها") }
            }
        }
    }

    private fun checkForMatchingDongs(amount: Long) {
        viewModelScope.launch {
            try {
                val matches = groupExpenseRepository.findMatchingOpenShares(amount)
                val mapped = matches.map { result ->
                    MatchedDong(
                        shareId = result.share.id,
                        personName = result.share.personName,
                        amount = result.share.amount,
                        parentNote = result.parentNote,
                        isExact = result.isExact,
                        diffPercent = result.diffPercent
                    )
                }
                val exactMatches = mapped.filter { it.isExact }
                _uiState.update {
                    it.copy(
                        matchedDongs = exactMatches,
                        selectedMatchedDongId = exactMatches.firstOrNull()?.shareId,
                        settleDongEnabled = exactMatches.isNotEmpty()
                    )
                }
            } catch (e: Exception) {
                // Ignore matching error gracefully
            }
        }
    }

    fun setSelectedAccount(accountId: Long) {
        _uiState.update { current ->
            val adjustedToId = if (current.selectedToAccountId == accountId) null else current.selectedToAccountId
            current.copy(
                selectedAccountId = accountId,
                selectedToAccountId = adjustedToId,
                errorMessage = null
            )
        }
    }

    fun setSelectedToAccount(accountId: Long?) {
        _uiState.update { it.copy(selectedToAccountId = accountId, errorMessage = null) }
    }

    fun setTransferFeeAmount(fee: Long) {
        _uiState.update { it.copy(transferFeeAmount = maxOf(0L, fee)) }
    }

    fun applyDetectedTransfer() {
        val transfer = _uiState.value.detectedTransfer ?: return
        val srcAccId = transfer.sourceAccount?.id ?: _uiState.value.selectedAccountId
        val destAccId = transfer.destAccount?.id?.takeIf { it != srcAccId }

        _uiState.update {
            it.copy(
                transactionType = TransactionType.TRANSFER,
                amount = transfer.transferAmount,
                selectedAccountId = srcAccId,
                selectedToAccountId = destAccId,
                categories = emptyList(),
                selectedCategoryId = null,
                transferFeeAmount = transfer.feeAmount,
                smsHash = "${transfer.withdrawalItem.smsHash}|${transfer.depositItem.smsHash}",
                note = "انتقال از ${transfer.sourceAccount?.name ?: "بانک مبدأ"} به ${transfer.destAccount?.name ?: "بانک مقصد"}",
                isGroupExpenseEnabled = false,
                errorMessage = null
            )
        }
    }

    fun setSelectedCategory(categoryId: Long) {
        _uiState.update { it.copy(selectedCategoryId = categoryId, errorMessage = null) }
    }

    fun setNote(note: String) {
        _uiState.update { it.copy(note = note) }
    }

    fun setTransactionType(type: TransactionType) {
        viewModelScope.launch {
            val allCats = categoryRepository.allCategories.first()
            val filteredCats = allCats.filter {
                TransactionValidator.isCategoryCompatible(type, it.type)
            }
            _uiState.update { current ->
                val toAcc = if (type == TransactionType.TRANSFER) {
                    current.selectedToAccountId?.takeIf { it != current.selectedAccountId }
                } else null

                val defaultNote = if (type == TransactionType.TRANSFER && (current.note.isBlank() || current.note.contains("برداشت") || current.note.contains("واریز"))) {
                    "انتقال بین حساب‌ها"
                } else current.note

                current.copy(
                    transactionType = type,
                    selectedToAccountId = toAcc,
                    note = defaultNote,
                    categories = filteredCats,
                    selectedCategoryId = if (type == TransactionType.TRANSFER) {
                        null
                    } else if (filteredCats.any { c -> c.id == current.selectedCategoryId }) {
                        current.selectedCategoryId
                    } else {
                        filteredCats.firstOrNull()?.id
                    },
                    isGroupExpenseEnabled = if (type == TransactionType.EXPENSE) current.isGroupExpenseEnabled else false,
                    errorMessage = null
                )
            }

            if (type == TransactionType.INCOME && _uiState.value.amount > 0L) {
                checkForMatchingDongs(_uiState.value.amount)
            } else {
                _uiState.update { it.copy(matchedDongs = emptyList(), selectedMatchedDongId = null) }
            }
        }
    }

    fun setDateTimestamp(timestamp: Long) {
        _uiState.update { it.copy(dateTimestamp = timestamp) }
    }

    // --- Group Expense (Dong) Functions ---
    fun setGroupExpenseEnabled(enabled: Boolean) {
        _uiState.update { current ->
            val updatedShares = if (enabled && current.groupShareMode == GroupExpenseShareMode.EQUAL && current.groupShares.isNotEmpty() && current.amount > 0) {
                recalculateEqualShares(current.groupShares, current.amount)
            } else current.groupShares

            current.copy(
                isGroupExpenseEnabled = enabled,
                groupShares = updatedShares
            )
        }
    }

    fun setGroupShareMode(mode: GroupExpenseShareMode) {
        _uiState.update { current ->
            val updatedShares = if (mode == GroupExpenseShareMode.EQUAL && current.groupShares.isNotEmpty() && current.amount > 0) {
                recalculateEqualShares(current.groupShares, current.amount)
            } else current.groupShares

            current.copy(
                groupShareMode = mode,
                groupShares = updatedShares,
                errorMessage = null
            )
        }
    }

    fun addGroupPerson(name: String) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return

        _uiState.update { current ->
            if (current.groupShares.any { it.name.equals(trimmed, ignoreCase = true) }) {
                return@update current
            }
            val newList = current.groupShares + GroupShareInput(name = trimmed)
            val updated = if (current.groupShareMode == GroupExpenseShareMode.EQUAL && current.amount > 0) {
                recalculateEqualShares(newList, current.amount)
            } else newList

            current.copy(groupShares = updated, errorMessage = null)
        }
    }

    fun removeGroupPerson(id: String) {
        _uiState.update { current ->
            val newList = current.groupShares.filterNot { it.id == id }
            val updated = if (current.groupShareMode == GroupExpenseShareMode.EQUAL && current.amount > 0 && newList.isNotEmpty()) {
                recalculateEqualShares(newList, current.amount)
            } else newList

            current.copy(groupShares = updated, errorMessage = null)
        }
    }

    fun updateGroupPersonAmount(id: String, amount: Long) {
        _uiState.update { current ->
            val newList = current.groupShares.map {
                if (it.id == id) it.copy(amount = amount) else it
            }
            current.copy(groupShares = newList, errorMessage = null)
        }
    }

    private fun recalculateEqualShares(shares: List<GroupShareInput>, totalAmount: Long): List<GroupShareInput> {
        if (shares.isEmpty()) return shares
        val equalAmounts = TransactionValidator.calculateEqualShareAmounts(shares.size, totalAmount)
        return shares.mapIndexed { index, item ->
            item.copy(amount = equalAmounts[index])
        }
    }

    // --- Matched Dong Settlement Functions ---
    fun setSettleDongEnabled(enabled: Boolean) {
        _uiState.update { it.copy(settleDongEnabled = enabled) }
    }

    fun selectMatchedDong(shareId: Long) {
        _uiState.update { it.copy(selectedMatchedDongId = shareId) }
    }

    fun saveTransaction() {
        val currentState = _uiState.value
        if (currentState.isSaving || currentState.isSavedSuccess) {
            return
        }

        val amt = currentState.amount
        val accId = currentState.selectedAccountId
        val toAccId = currentState.selectedToAccountId
        val catId = currentState.selectedCategoryId

        if (amt <= 0L) {
            _uiState.update { it.copy(errorMessage = "مبلغ معتبر نیست") }
            return
        }

        if (currentState.transactionType == TransactionType.TRANSFER) {
            if (accId == null || accId <= 0L) {
                _uiState.update { it.copy(errorMessage = "لطفاً حساب مبدأ را انتخاب کنید") }
                return
            }
            if (toAccId == null || toAccId <= 0L) {
                _uiState.update { it.copy(errorMessage = "لطفاً حساب مقصد را انتخاب کنید") }
                return
            }
            if (accId == toAccId) {
                _uiState.update { it.copy(errorMessage = "حساب مبدأ و مقصد نمی‌توانند یکسان باشند") }
                return
            }

            if (!isSavingGuard.compareAndSet(false, true)) return
            _uiState.update { it.copy(isSaving = true, errorMessage = null) }

            viewModelScope.launch {
                try {
                    val transferTx = TransactionEntity(
                        type = TransactionType.TRANSFER,
                        amount = amt,
                        accountId = accId,
                        toAccountId = toAccId,
                        categoryId = null,
                        date = currentState.dateTimestamp,
                        note = currentState.note.ifBlank { "انتقال بین حساب‌ها" },
                        smsHash = currentState.smsHash.ifBlank { null }
                    )

                    val feeTx = if (currentState.transferFeeAmount > 0L) {
                        val allCats = try { categoryRepository.allCategories.first() } catch (e: Exception) { emptyList() }
                        val expenseCats = allCats.filter {
                            TransactionValidator.isCategoryCompatible(TransactionType.EXPENSE, it.type)
                        }
                        val feeCatId = expenseCats.find {
                            it.name.contains("کارمزد") || it.name.contains("خدمات")
                        }?.id ?: expenseCats.firstOrNull()?.id

                        TransactionEntity(
                            type = TransactionType.EXPENSE,
                            amount = currentState.transferFeeAmount,
                            accountId = accId,
                            toAccountId = null,
                            categoryId = feeCatId,
                            date = currentState.dateTimestamp,
                            note = "کارمزد انتقال بین حساب‌ها",
                            smsHash = if (currentState.smsHash.isNotBlank()) "${currentState.smsHash}_fee" else null
                        )
                    } else {
                        null
                    }

                    val transferResult = addTransactionUseCase.addTransferWithOptionalFee(
                        transferTransaction = transferTx,
                        feeTransaction = feeTx
                    )

                    if (transferResult.isSuccess) {
                        recordSnapshotIfPresent(accId, currentState.dateTimestamp, currentState.smsHash)
                        _uiState.update {
                            it.copy(
                                isSaving = false,
                                isSavedSuccess = true,
                                errorMessage = null
                            )
                        }
                    } else {
                        val errorText = transferResult.exceptionOrNull()?.localizedMessage
                            ?: transferResult.exceptionOrNull()?.message
                            ?: "خطا در ذخیره‌سازی انتقال"
                        _uiState.update {
                            it.copy(
                                isSaving = false,
                                isSavedSuccess = false,
                                errorMessage = errorText
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            isSavedSuccess = false,
                            errorMessage = e.localizedMessage ?: e.message ?: "خطا در ذخیره‌سازی انتقال"
                        )
                    }
                } finally {
                    isSavingGuard.set(false)
                }
            }
            return
        }

        if (accId == null || accId <= 0L) {
            _uiState.update { it.copy(errorMessage = "لطفاً حساب را انتخاب کنید") }
            return
        }
        if (catId == null || catId <= 0L) {
            _uiState.update { it.copy(errorMessage = "لطفاً دسته را انتخاب کنید") }
            return
        }
        val selectedCat = currentState.categories.find { it.id == catId }
        if (selectedCat != null && !TransactionValidator.isCategoryCompatible(currentState.transactionType, selectedCat.type)) {
            _uiState.update { it.copy(errorMessage = "دسته‌بندی انتخاب‌شده با نوع تراکنش سازگار نیست") }
            return
        }

        // Validate Group Expense
        if (currentState.transactionType == TransactionType.EXPENSE && currentState.isGroupExpenseEnabled) {
            if (currentState.groupShares.isEmpty()) {
                _uiState.update { it.copy(errorMessage = "لطفاً حداقل نام یک دوست را برای هزینه مشترک وارد کنید") }
                return
            }
            if (currentState.groupShares.any { it.name.isBlank() }) {
                _uiState.update { it.copy(errorMessage = "نام تمام افراد در هزینه مشترک باید مشخص باشد") }
                return
            }
            val uniqueNames = currentState.groupShares.map { it.name.trim().lowercase() }.distinct()
            if (uniqueNames.size != currentState.groupShares.size) {
                _uiState.update { it.copy(errorMessage = "نام شرکت‌کنندگان در هزینه مشترک نمی‌تواند تکراری باشد") }
                return
            }
            if (currentState.groupShareMode == GroupExpenseShareMode.CUSTOM) {
                if (currentState.groupShares.any { it.amount < 0L }) {
                    _uiState.update { it.copy(errorMessage = "مبلغ سهم افراد نمی‌تواند منفی باشد") }
                    return
                }
                val sumFriendsShares = currentState.groupShares.sumOf { it.amount }
                if (sumFriendsShares > currentState.amount) {
                    val diff = sumFriendsShares - currentState.amount
                    val diffText = AmountFormatter.formatAmountWithCurrency(diff)
                    _uiState.update { it.copy(errorMessage = "مجموع سهم دوستان بیشتر از کل مبلغ هزینه است ($diffText مازاد)") }
                    return
                }
            }
        }

        if (!isSavingGuard.compareAndSet(false, true)) return
        _uiState.update { it.copy(isSaving = true, errorMessage = null) }

        viewModelScope.launch {
            try {
                val transaction = TransactionEntity(
                    type = currentState.transactionType,
                    amount = amt,
                    accountId = accId,
                    toAccountId = null,
                    categoryId = catId,
                    date = currentState.dateTimestamp,
                    note = currentState.note.ifBlank { null },
                    smsHash = currentState.smsHash.ifBlank { null }
                )

                // If Income and Settle Dong is enabled with matched share, settle atomically
                if (currentState.transactionType == TransactionType.INCOME && currentState.settleDongEnabled && currentState.selectedMatchedDongId != null) {
                    if (currentState.smsHash.isNotBlank() && addTransactionUseCase.isSmsAlreadyRegistered(currentState.smsHash)) {
                        _uiState.update {
                            it.copy(
                                isSaving = false,
                                isSavedSuccess = false,
                                errorMessage = "این پیامک قبلاً ثبت شده است"
                            )
                        }
                        return@launch
                    }
                    groupExpenseRepository.settleShareWithIncomeTransaction(
                        shareId = currentState.selectedMatchedDongId,
                        incomeTransaction = transaction
                    )
                    recordSnapshotIfPresent(accId, currentState.dateTimestamp, currentState.smsHash)
                    _uiState.update { it.copy(isSaving = false, isSavedSuccess = true, errorMessage = null) }
                    return@launch
                }

                // If Group Expense is enabled for EXPENSE
                if (currentState.transactionType == TransactionType.EXPENSE && currentState.isGroupExpenseEnabled && currentState.groupShares.isNotEmpty()) {
                    val finalShares = if (currentState.groupShareMode == GroupExpenseShareMode.EQUAL) {
                        recalculateEqualShares(currentState.groupShares, currentState.amount)
                    } else currentState.groupShares

                    val res = addTransactionUseCase.addGroupExpenseWithShares(
                        expenseTransaction = transaction,
                        shareMode = currentState.groupShareMode,
                        shares = finalShares.map { it.name to it.amount },
                        repositoryOverride = groupExpenseRepository
                    )
                    if (res.isSuccess) {
                        recordSnapshotIfPresent(accId, currentState.dateTimestamp, currentState.smsHash)
                        _uiState.update { it.copy(isSaving = false, isSavedSuccess = true, errorMessage = null) }
                    } else {
                        _uiState.update {
                            it.copy(
                                isSaving = false,
                                isSavedSuccess = false,
                                errorMessage = res.exceptionOrNull()?.message ?: "خطا در ثبت هزینه مشترک"
                            )
                        }
                    }
                    return@launch
                }

                // Standard transaction registration (atomically guards smsHash inside repository)
                val res = addTransactionUseCase(transaction)
                if (res.isSuccess) {
                    recordSnapshotIfPresent(accId, currentState.dateTimestamp, currentState.smsHash)
                    _uiState.update { it.copy(isSaving = false, isSavedSuccess = true, errorMessage = null) }
                } else {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            isSavedSuccess = false,
                            errorMessage = res.exceptionOrNull()?.message ?: "خطا در ثبت تراکنش"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        isSavedSuccess = false,
                        errorMessage = e.localizedMessage ?: "خطا در ذخیره‌سازی تراکنش"
                    )
                }
            } finally {
                isSavingGuard.set(false)
            }
        }
    }

    private suspend fun recordSnapshotIfPresent(accId: Long?, date: Long, hash: String) {
        val bal = _uiState.value.balance
        if (bal != null && bal >= 0L && accId != null) {
            try {
                reconciliationRepository?.recordSnapshot(
                    accountId = accId,
                    smsDate = date,
                    balance = bal,
                    smsHash = hash
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun quickSaveTransaction() {
        val currentState = _uiState.value
        if (currentState.isSaving || currentState.isSavedSuccess) {
            return
        }
        // Never silently substitute source or destination accounts if none is selected
        if (currentState.transactionType != TransactionType.TRANSFER &&
            currentState.selectedCategoryId == null &&
            currentState.categories.isNotEmpty()
        ) {
            val guessed = com.example.util.CategoryGuesser.guessCategoryId(
                "${currentState.note} ${currentState.bankName}",
                currentState.categories
            )
            val finalCatId = guessed ?: currentState.categories.first().id
            _uiState.update { it.copy(selectedCategoryId = finalCatId) }
        }
        saveTransaction()
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    class Factory(
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository,
        private val addTransactionUseCase: AddTransactionUseCase,
        private val groupExpenseRepository: GroupExpenseRepository,
        private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null,
        private val reconciliationRepository: com.example.data.repository.ReconciliationRepository? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PreConfirmViewModel(
                accountRepository = accountRepository,
                categoryRepository = categoryRepository,
                addTransactionUseCase = addTransactionUseCase,
                groupExpenseRepository = groupExpenseRepository,
                accountSmsSenderRepository = accountSmsSenderRepository,
                reconciliationRepository = reconciliationRepository
            ) as T
        }
    }
}
