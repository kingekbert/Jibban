package com.example.ui.screens.recurring

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.RecurringRepository
import com.example.util.toEnglishDigits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AddRecurringUiState(
    val title: String = "",
    val type: TransactionType = TransactionType.EXPENSE,
    val amount: Long = 0L,
    val selectedAccountId: Long? = null,
    val selectedToAccountId: Long? = null,
    val selectedCategoryId: Long? = null,
    val period: RecurrencePeriod = RecurrencePeriod.MONTHLY,
    val nextDueDate: Long = System.currentTimeMillis(),
    val isInstallment: Boolean = false,
    val totalInstallments: String = "12",
    val note: String = "",
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val isEditing: Boolean = false,
    val isSaving: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null
)

class AddRecurringTransactionViewModel(
    private val recurringRepository: RecurringRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val editRecurringId: Long? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(AddRecurringUiState(isEditing = editRecurringId != null))
    val uiState: StateFlow<AddRecurringUiState> = _uiState.asStateFlow()
    private var existingRecurring: RecurringTransactionEntity? = null
    private val isSaving = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        viewModelScope.launch {
            val accountsList = accountRepository.getAll().firstOrNull() ?: emptyList()
            val categoriesList = categoryRepository.getAll().firstOrNull() ?: emptyList()
            val loaded = editRecurringId?.let { recurringRepository.getById(it).firstOrNull() }
            existingRecurring = loaded
            _uiState.update { current ->
                if (loaded != null) {
                    current.copy(
                        title = loaded.title,
                        type = loaded.type,
                        amount = loaded.amount,
                        selectedAccountId = loaded.accountId,
                        // Never silently substitute a missing/deleted destination account with the first other account
                        selectedToAccountId = loaded.toAccountId,
                        selectedCategoryId = loaded.categoryId,
                        period = loaded.period,
                        nextDueDate = loaded.nextDueDate,
                        isInstallment = loaded.isInstallment,
                        totalInstallments = (loaded.totalInstallments ?: 12).toString(),
                        note = loaded.note.orEmpty(),
                        accounts = accountsList,
                        categories = categoriesList,
                        isEditing = true
                    )
                } else {
                    current.copy(
                        accounts = accountsList,
                        categories = categoriesList,
                        selectedAccountId = accountsList.firstOrNull()?.id,
                        selectedToAccountId = accountsList.getOrNull(1)?.id,
                        selectedCategoryId = categoriesList.firstOrNull { c -> c.type.name == current.type.name }?.id,
                        isEditing = false
                    )
                }
            }
        }
    }

    fun setTitle(title: String) = _uiState.update { it.copy(title = title, errorMessage = null) }
    fun setAmount(amount: Long) = _uiState.update { it.copy(amount = amount, errorMessage = null) }
    fun setType(type: TransactionType) {
        _uiState.update { current ->
            val matchingCat = current.categories.firstOrNull { c -> c.type.name == type.name }?.id
            val resolvedToAccountId = if (type == TransactionType.TRANSFER) {
                if (current.selectedToAccountId != null && current.selectedToAccountId != current.selectedAccountId) {
                    current.selectedToAccountId
                } else {
                    current.accounts.firstOrNull { it.id != current.selectedAccountId }?.id
                }
            } else {
                current.selectedToAccountId
            }
            current.copy(
                type = type,
                selectedCategoryId = matchingCat,
                selectedToAccountId = resolvedToAccountId,
                errorMessage = null
            )
        }
    }
    fun setAccount(accountId: Long) {
        _uiState.update { current ->
            val nextToAccountId = if (current.type == TransactionType.TRANSFER && current.selectedToAccountId == accountId) {
                current.accounts.firstOrNull { it.id != accountId }?.id
            } else {
                current.selectedToAccountId
            }
            current.copy(
                selectedAccountId = accountId,
                selectedToAccountId = nextToAccountId,
                errorMessage = null
            )
        }
    }
    fun setToAccount(accountId: Long) = _uiState.update { it.copy(selectedToAccountId = accountId, errorMessage = null) }
    fun setCategory(categoryId: Long?) = _uiState.update { it.copy(selectedCategoryId = categoryId) }
    fun setPeriod(period: RecurrencePeriod) = _uiState.update { it.copy(period = period) }
    fun setDueDate(timestamp: Long) = _uiState.update { it.copy(nextDueDate = timestamp) }
    fun setIsInstallment(isInst: Boolean) = _uiState.update { it.copy(isInstallment = isInst) }
    fun setTotalInstallments(count: String) = _uiState.update { it.copy(totalInstallments = count) }
    fun setNote(note: String) = _uiState.update { it.copy(note = note) }

    fun save() {
        val state = _uiState.value
        if (state.isSaving || state.isSaved) return
        if (state.title.isBlank()) {
            _uiState.update { it.copy(errorMessage = "لطفاً عنوان را وارد کنید") }
            return
        }
        if (state.amount <= 0) {
            _uiState.update { it.copy(errorMessage = "مبلغ باید بیشتر از صفر باشد") }
            return
        }
        if (state.selectedAccountId == null) {
            _uiState.update { it.copy(errorMessage = "لطفاً حساب مورد نظر را انتخاب کنید") }
            return
        }
        if (state.type == TransactionType.TRANSFER) {
            if (state.selectedToAccountId == null) {
                _uiState.update { it.copy(errorMessage = "لطفاً حساب مقصد را انتخاب کنید") }
                return
            }
            if (state.selectedToAccountId == state.selectedAccountId) {
                _uiState.update { it.copy(errorMessage = "حساب مبدأ و مقصد نمی‌توانند یکسان باشند") }
                return
            }
        }
        val totalInst = if (state.isInstallment) {
            val parsed = state.totalInstallments.trim().toEnglishDigits().toIntOrNull()
            if (parsed == null || parsed <= 0) {
                _uiState.update { it.copy(errorMessage = "تعداد کل اقساط باید یک عدد صحیح بزرگتر از صفر باشد") }
                return
            }
            val paidSoFar = existingRecurring?.paidInstallments ?: 0
            if (parsed < paidSoFar) {
                _uiState.update { it.copy(errorMessage = "تعداد کل اقساط نمی‌تواند کمتر از اقساط پرداخت‌شده ($paidSoFar) باشد") }
                return
            }
            parsed
        } else {
            null
        }
        if (!isSaving.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSaving = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val currentExisting = existingRecurring
                val anchorDay = com.example.util.JalaliDate.fromTimestamp(state.nextDueDate).day
                if (currentExisting != null) {
                    recurringRepository.update(
                        currentExisting.copy(
                            title = state.title.trim(),
                            type = state.type,
                            amount = state.amount,
                            accountId = state.selectedAccountId,
                            toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccountId else null,
                            categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategoryId else null,
                            period = state.period,
                            nextDueDate = state.nextDueDate,
                            isInstallment = state.isInstallment,
                            totalInstallments = totalInst,
                            note = state.note.ifBlank { null },
                            anchorDay = if (state.nextDueDate != currentExisting.nextDueDate) anchorDay else currentExisting.anchorDay
                        )
                    )
                } else {
                    val entity = RecurringTransactionEntity(
                        title = state.title.trim(),
                        type = state.type,
                        amount = state.amount,
                        accountId = state.selectedAccountId,
                        toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccountId else null,
                        categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategoryId else null,
                        period = state.period,
                        startDate = state.nextDueDate,
                        nextDueDate = state.nextDueDate,
                        isInstallment = state.isInstallment,
                        totalInstallments = totalInst,
                        paidInstallments = 0,
                        isActive = true,
                        note = state.note.ifBlank { null },
                        anchorDay = anchorDay
                    )
                    recurringRepository.insert(entity)
                }
                _uiState.update { it.copy(isSaving = false, isSaved = true) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isSaving = false, errorMessage = e.message ?: "خطا در ذخیره تراکنش دوره‌ای") }
            } finally {
                isSaving.set(false)
            }
        }
    }

    class Factory(
        private val recurringRepository: RecurringRepository,
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository,
        private val editRecurringId: Long? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AddRecurringTransactionViewModel(
                recurringRepository,
                accountRepository,
                categoryRepository,
                editRecurringId
            ) as T
        }
    }
}
