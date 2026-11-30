package com.example.ui.screens.import_sms

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.SmsPatternRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.validation.TransactionValidator
import com.example.util.ParsedSms
import com.example.util.SmsParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class ImportSmsUiState(
    val smsText: String = "",
    val parsedResult: ParsedSms? = null,
    val isAnalyzed: Boolean = false,
    val isRecognized: Boolean = false,
    val amount: Long = 0L,
    val transactionType: TransactionType = TransactionType.EXPENSE,
    val selectedAccountId: Long? = null,
    val selectedCategoryId: Long? = null,
    val note: String = "",
    val dateTimestamp: Long = System.currentTimeMillis(),
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
    val isSavedSuccess: Boolean = false
)

class ImportSmsViewModel(
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val smsPatternRepository: SmsPatternRepository,
    private val addTransactionUseCase: AddTransactionUseCase,
    private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ImportSmsUiState())
    val uiState: StateFlow<ImportSmsUiState> = _uiState.asStateFlow()
    private val saveInProgress = AtomicBoolean(false)

    init {
        loadData()
    }

    private fun loadData() {
        viewModelScope.launch {
            launch {
                accountRepository.allAccounts.collect { accs ->
                    _uiState.update { currentState ->
                        val validSelected = currentState.selectedAccountId?.takeIf { id ->
                            accs.any { it.id == id }
                        }
                        currentState.copy(
                            accounts = accs,
                            selectedAccountId = validSelected
                        )
                    }
                }
            }
            launch {
                categoryRepository.allCategories.collect { cats ->
                    updateFilteredCategories(cats, _uiState.value.transactionType)
                }
            }
        }
    }

    private fun updateFilteredCategories(allCategories: List<CategoryEntity>, type: TransactionType) {
        val filtered = allCategories.filter { TransactionValidator.isCategoryCompatible(type, it.type) }
        _uiState.update { currentState ->
            currentState.copy(
                categories = filtered,
                selectedCategoryId = if (filtered.any { it.id == currentState.selectedCategoryId }) {
                    currentState.selectedCategoryId
                } else {
                    filtered.firstOrNull()?.id
                }
            )
        }
    }

    fun onSmsTextChange(text: String) {
        _uiState.update {
            it.copy(
                smsText = text,
                isAnalyzed = if (it.isAnalyzed) false else it.isAnalyzed,
                parsedResult = if (it.isAnalyzed) null else it.parsedResult
            )
        }
    }

    fun setInitialSmsText(text: String, autoParse: Boolean = false) {
        if (text.isNotBlank()) {
            _uiState.update { it.copy(smsText = text) }
            if (autoParse) {
                parseSms()
            }
        }
    }

    fun parseSms() {
        val text = _uiState.value.smsText.trim()
        if (text.isBlank()) return

        viewModelScope.launch {
            if (SmsParser.isNonTransactionOrOtpSms(text)) {
                _uiState.update { currentState ->
                    currentState.copy(
                        parsedResult = ParsedSms(),
                        isAnalyzed = true,
                        isRecognized = false,
                        amount = 0L,
                        errorMessage = "این پیامک یک تراکنش بانکی معتبر نیست (رمز یکبار مصرف یا پیام اطلاع‌رسانی)"
                    )
                }
                return@launch
            }

            val patterns = smsPatternRepository.allPatterns.first()
            val result = SmsParser.parse(text, patterns)
            val recognized = result.amount != null && result.amount > 0L && result.transactionType != null

            val parsedAmt = result.amount ?: 0L
            val type = result.transactionType ?: TransactionType.EXPENSE
            val nowMs = System.currentTimeMillis()
            val timestamp = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                parsedDate = result.date,
                smsText = text,
                receivedAt = nowMs,
                nowMs = nowMs
            )
            val rawNote = result.rawDescription
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != "برداشت" && it != "واریز" }
                ?: ""

            val allAccs = accountRepository.allAccounts.first()
            val allSenders = try {
                accountSmsSenderRepository?.getAllSendersList() ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            val sharedSender = SharedSmsHolder.sharedSender?.trim().orEmpty()
            val extractedBalance = result.balance ?: com.example.util.PatternMatcher.extractBalanceFromText(text)
            var resolution = com.example.util.SmsAccountMatcher.resolveAccountWithCandidates(
                smsSender = sharedSender,
                accountIdent = result.accountIdentifier.orEmpty(),
                bankName = result.bankName.orEmpty(),
                allAccounts = allAccs,
                allSenders = allSenders
            )
            if (resolution.isAmbiguous &&
                resolution.candidateAccounts.size >= 2 &&
                extractedBalance != null &&
                parsedAmt > 0L
            ) {
                val candidateBalances = resolution.candidateAccounts.mapNotNull { candidate ->
                    accountRepository.calculateAppBalanceAtDate(candidate.id, timestamp)?.let { candidate.id to it }
                }.toMap()
                if (candidateBalances.isNotEmpty()) {
                    resolution = com.example.util.SmsAccountMatcher.resolveAccountWithCandidates(
                        smsSender = sharedSender,
                        accountIdent = result.accountIdentifier.orEmpty(),
                        bankName = result.bankName.orEmpty(),
                        allAccounts = allAccs,
                        allSenders = allSenders,
                        smsBalance = extractedBalance,
                        transactionAmount = parsedAmt,
                        transactionType = type,
                        candidateBalancesAtSmsDate = candidateBalances
                    )
                }
            }

            var matchedAccount: AccountEntity? = resolution.resolvedAccount

            if (matchedAccount == null && !resolution.isAmbiguous && sharedSender.isBlank() && allSenders.isNotEmpty()) {
                val matchedAccountIds = allSenders
                    .filter { senderEntity ->
                        senderEntity.address.isNotBlank() && text.contains(senderEntity.address, ignoreCase = true)
                    }
                    .map { it.accountId }
                    .toSet()
                if (matchedAccountIds.size == 1) {
                    matchedAccount = allAccs.find { it.id == matchedAccountIds.single() }
                }
            }

            // Never silently substitute an arbitrary first account when SMS could not be matched;
            // only preserve a valid user selection or matched account (or null to require explicit choice).
            val finalAccId = matchedAccount?.id ?: if (resolution.isAmbiguous) {
                null
            } else {
                _uiState.value.selectedAccountId?.takeIf { id -> allAccs.any { it.id == id } }
            }

            val allCats = categoryRepository.allCategories.first()
            val filteredCats = allCats.filter { TransactionValidator.isCategoryCompatible(type, it.type) }

            val ambiguityNotice = if (resolution.isAmbiguous && resolution.candidateAccounts.size >= 2) {
                val names = resolution.candidateAccounts.joinToString(" / ") { it.name }
                "چند حساب مرتبط یافت شد ($names)؛ لطفاً حساب مورد نظر را دستی انتخاب کنید"
            } else null

            _uiState.update { currentState ->
                currentState.copy(
                    parsedResult = result,
                    isAnalyzed = true,
                    isRecognized = recognized,
                    amount = parsedAmt,
                    transactionType = type,
                    dateTimestamp = timestamp,
                    note = rawNote,
                    selectedAccountId = finalAccId,
                    categories = filteredCats,
                    selectedCategoryId = filteredCats.firstOrNull()?.id,
                    errorMessage = ambiguityNotice
                )
            }
        }
    }

    fun setTransactionType(type: TransactionType) {
        viewModelScope.launch {
            val allCats = categoryRepository.allCategories.first()
            _uiState.update { currentState ->
                val filtered = allCats.filter { TransactionValidator.isCategoryCompatible(type, it.type) }
                currentState.copy(
                    transactionType = type,
                    categories = filtered,
                    selectedCategoryId = if (filtered.any { it.id == currentState.selectedCategoryId }) {
                        currentState.selectedCategoryId
                    } else {
                        filtered.firstOrNull()?.id
                    }
                )
            }
        }
    }

    fun setAmount(amount: Long) {
        _uiState.update { it.copy(amount = amount) }
    }

    fun setSelectedAccount(accountId: Long) {
        _uiState.update { it.copy(selectedAccountId = accountId) }
    }

    fun setSelectedCategory(categoryId: Long) {
        _uiState.update { it.copy(selectedCategoryId = categoryId) }
    }

    fun setDateTimestamp(timestamp: Long) {
        _uiState.update { it.copy(dateTimestamp = timestamp) }
    }

    fun setNote(note: String) {
        _uiState.update { it.copy(note = note) }
    }

    fun saveTransaction() {
        val currentState = _uiState.value
        if (currentState.isSaving || currentState.isSavedSuccess) return
        if (currentState.transactionType == TransactionType.TRANSFER) {
            _uiState.update { it.copy(errorMessage = "ثبت انتقال بین حساب‌ها از این صفحه پشتیبانی نمی‌شود") }
            return
        }
        if (currentState.amount <= 0L) {
            _uiState.update { it.copy(errorMessage = "مبلغ تراکنش باید بیشتر از صفر باشد") }
            return
        }

        val accId = currentState.selectedAccountId
        if (accId == null || accId <= 0L || currentState.accounts.none { it.id == accId }) {
            _uiState.update { it.copy(errorMessage = "لطفاً یک حساب بانکی معتبر انتخاب کنید") }
            return
        }

        val catId = currentState.selectedCategoryId
        val selectedCategory = currentState.categories.find { it.id == catId }
        if (catId == null || catId <= 0L || selectedCategory == null) {
            _uiState.update { it.copy(errorMessage = "لطفاً یک دسته‌بندی معتبر انتخاب کنید") }
            return
        }
        if (!TransactionValidator.isCategoryCompatible(currentState.transactionType, selectedCategory.type)) {
            _uiState.update { it.copy(errorMessage = "دسته‌بندی انتخاب‌شده با نوع تراکنش سازگار نیست") }
            return
        }

        if (!saveInProgress.compareAndSet(false, true)) return
        _uiState.update { it.copy(isSaving = true, errorMessage = null) }

        viewModelScope.launch {
            try {
                val selectedAccount = currentState.accounts.find { it.id == accId }
                val effectiveAccountIdent = currentState.parsedResult?.accountIdentifier?.takeIf { it.isNotBlank() }
                    ?: selectedAccount?.cardNumber?.takeLast(4)
                    ?: ""
                val smsHash = if (currentState.smsText.isNotBlank()) {
                    com.example.util.SmsHashUtil.calculateHash(
                        sender = SharedSmsHolder.sharedSender,
                        amount = currentState.amount,
                        date = currentState.dateTimestamp,
                        text = currentState.smsText,
                        transactionType = currentState.transactionType,
                        accountIdentifier = effectiveAccountIdent
                    )
                } else {
                    null
                }

                val alternateHashes = if (currentState.smsText.isNotBlank()) {
                    com.example.util.SmsHashUtil.buildLegacyHashes(
                        sender = SharedSmsHolder.sharedSender,
                        amount = currentState.amount,
                        date = currentState.dateTimestamp,
                        text = currentState.smsText,
                        accountIdentifier = effectiveAccountIdent
                    )
                } else {
                    emptySet()
                }

                val transaction = TransactionEntity(
                    type = currentState.transactionType,
                    amount = currentState.amount,
                    accountId = accId,
                    toAccountId = null,
                    categoryId = catId,
                    date = currentState.dateTimestamp,
                    note = currentState.note.ifBlank { null },
                    smsHash = smsHash
                )

                val res = addTransactionUseCase(transaction, alternateSmsHashes = alternateHashes)
                if (res.isSuccess) {
                    SharedSmsHolder.sharedSender = null
                    _uiState.update { it.copy(isSaving = false, isSavedSuccess = true) }
                } else {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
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
                        errorMessage = e.message ?: "خطا در ثبت تراکنش"
                    )
                }
            } finally {
                saveInProgress.set(false)
            }
        }
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    class Factory(
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository,
        private val smsPatternRepository: SmsPatternRepository,
        private val addTransactionUseCase: AddTransactionUseCase,
        private val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ImportSmsViewModel(accountRepository, categoryRepository, smsPatternRepository, addTransactionUseCase, accountSmsSenderRepository) as T
        }
    }
}
