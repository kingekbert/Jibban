package com.example.ui.screens.add_transaction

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
import com.example.data.repository.TransactionRepository
import com.example.domain.validation.TransactionValidator
import com.example.util.AmountFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class EditTransactionUiState(
    val transactionId: Long = 0L,
    val type: TransactionType = TransactionType.EXPENSE,
    val amount: Long = 0L,
    val selectedAccount: AccountEntity? = null,
    val selectedToAccount: AccountEntity? = null,
    val selectedCategory: CategoryEntity? = null,
    val dateTimestamp: Long = System.currentTimeMillis(),
    val selectedHour: Int = java.time.LocalTime.now().hour,
    val selectedMinute: Int = java.time.LocalTime.now().minute,
    val note: String = "",
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val isSuccess: Boolean = false,
    val isBookmarked: Boolean = false,
    // Group Expense (Dong)
    val isGroupExpenseEnabled: Boolean = false,
    val groupShareMode: GroupExpenseShareMode = GroupExpenseShareMode.EQUAL,
    val groupShares: List<GroupShareInput> = emptyList(),
    val recentPersonNames: List<String> = emptyList()
)

class EditTransactionViewModel(
    private val transactionId: Long,
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val groupExpenseRepository: GroupExpenseRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditTransactionUiState(transactionId = transactionId))
    val uiState: StateFlow<EditTransactionUiState> = _uiState.asStateFlow()

    private val isActionGuard = AtomicBoolean(false)
    private var loadedTransaction: TransactionEntity? = null
    private var hadInitialGroupExpense: Boolean = false

    init {
        loadData()
    }

    private fun loadData() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)

            val accounts = accountRepository.allAccounts.firstOrNull() ?: emptyList()
            val categories = categoryRepository.allCategories.firstOrNull() ?: emptyList()
            val recentNames = groupExpenseRepository.recentPersonNames.firstOrNull() ?: emptyList()

            val txWithDetails = transactionRepository.getTransactionByIdWithDetails(transactionId).firstOrNull()
            if (txWithDetails != null) {
                val tx = txWithDetails.transaction
                loadedTransaction = tx
                val selectedAcc = accounts.find { it.id == tx.accountId }
                val selectedToAcc = accounts.find { it.id == tx.toAccountId }

                val filteredCats = filterCategories(categories, tx.type)
                val selectedCat = categories.find { it.id == tx.categoryId }
                val (h, m) = com.example.util.DateFormatter.extractHourAndMinute(tx.date)

                val existingGroup = groupExpenseRepository.getByTransactionId(tx.id)
                hadInitialGroupExpense = existingGroup != null
                val groupEnabled = existingGroup != null && tx.type == TransactionType.EXPENSE
                val groupMode = existingGroup?.groupExpense?.shareMode ?: GroupExpenseShareMode.EQUAL
                // Aggregate shares per participant so partial settlements (split rows in DB)
                // load cleanly as a single editable total without triggering duplicate-name errors.
                val groupShares = existingGroup?.shares
                    ?.groupBy { it.personName.trim().lowercase() }
                    ?.values
                    ?.map { personRows ->
                        val first = personRows.first()
                        GroupShareInput(
                            id = "share_${first.id}",
                            name = first.personName.trim(),
                            amount = personRows.sumOf { it.amount }
                        )
                    } ?: emptyList()

                _uiState.value = EditTransactionUiState(
                    transactionId = tx.id,
                    type = tx.type,
                    amount = tx.amount,
                    selectedAccount = selectedAcc,
                    selectedToAccount = selectedToAcc,
                    selectedCategory = selectedCat,
                    dateTimestamp = tx.date,
                    selectedHour = h,
                    selectedMinute = m,
                    note = tx.note ?: "",
                    accounts = accounts,
                    categories = filteredCats,
                    isLoading = false,
                    isBookmarked = tx.isBookmarked,
                    isGroupExpenseEnabled = groupEnabled,
                    groupShareMode = groupMode,
                    groupShares = groupShares,
                    recentPersonNames = recentNames
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = "تراکنش یافت نشد"
                )
            }
        }
    }

    fun setTransactionType(type: TransactionType) {
        viewModelScope.launch {
            val allCats = categoryRepository.allCategories.firstOrNull() ?: emptyList()
            val filtered = filterCategories(allCats, type)
            val current = _uiState.value
            val selectedCat = if (type == TransactionType.TRANSFER) {
                null
            } else {
                filtered.find { it.id == current.selectedCategory?.id } ?: filtered.firstOrNull()
            }
            val resolvedToAccount = if (type == TransactionType.TRANSFER &&
                current.selectedToAccount?.id == current.selectedAccount?.id
            ) {
                current.accounts.firstOrNull { it.id != current.selectedAccount?.id }
            } else {
                current.selectedToAccount
            }

            _uiState.value = current.copy(
                type = type,
                categories = filtered,
                selectedCategory = selectedCat,
                selectedToAccount = resolvedToAccount,
                isGroupExpenseEnabled = if (type == TransactionType.EXPENSE) current.isGroupExpenseEnabled else false,
                errorMessage = null
            )
        }
    }

    fun setAmount(amount: Long) {
        val current = _uiState.value
        val updatedShares = if (current.isGroupExpenseEnabled && current.groupShareMode == GroupExpenseShareMode.EQUAL && current.groupShares.isNotEmpty()) {
            recalculateEqualShares(current.groupShares, amount)
        } else {
            current.groupShares
        }
        _uiState.value = current.copy(
            amount = amount,
            groupShares = updatedShares,
            errorMessage = null
        )
    }

    fun setSelectedAccount(account: AccountEntity) {
        val current = _uiState.value
        val adjustedToAccount = if (current.selectedToAccount?.id == account.id) {
            null
        } else {
            current.selectedToAccount
        }
        _uiState.value = current.copy(
            selectedAccount = account,
            selectedToAccount = adjustedToAccount,
            errorMessage = null
        )
    }

    fun setSelectedToAccount(account: AccountEntity) {
        _uiState.value = _uiState.value.copy(selectedToAccount = account, errorMessage = null)
    }

    fun swapTransferAccounts() {
        val current = _uiState.value
        val from = current.selectedAccount
        val to = current.selectedToAccount
        if (from == null && to == null) return
        _uiState.value = current.copy(
            selectedAccount = to,
            selectedToAccount = from,
            errorMessage = null
        )
    }

    fun setSelectedCategory(category: CategoryEntity) {
        _uiState.value = _uiState.value.copy(selectedCategory = category)
    }

    fun setDateTimestamp(timestamp: Long) {
        val hour = _uiState.value.selectedHour
        val minute = _uiState.value.selectedMinute
        val combined = com.example.util.DateFormatter.combineDateAndTime(timestamp, hour, minute)
        _uiState.value = _uiState.value.copy(dateTimestamp = combined)
    }

    fun setTime(hour: Int, minute: Int) {
        val combined = com.example.util.DateFormatter.combineDateAndTime(_uiState.value.dateTimestamp, hour, minute)
        _uiState.value = _uiState.value.copy(
            selectedHour = hour,
            selectedMinute = minute,
            dateTimestamp = combined
        )
    }

    fun setNote(note: String) {
        _uiState.value = _uiState.value.copy(note = note)
    }

    fun toggleBookmark() {
        val current = _uiState.value
        val newValue = !current.isBookmarked
        _uiState.value = current.copy(
            isBookmarked = newValue,
            statusMessage = if (newValue) "تراکنش نشان‌دار شد" else "از نشان‌دارها حذف شد"
        )
        loadedTransaction = loadedTransaction?.copy(isBookmarked = newValue)
        viewModelScope.launch {
            transactionRepository.updateBookmark(transactionId, newValue)
        }
    }

    // --- Group Expense (Dong) Functions ---
    fun setGroupExpenseEnabled(enabled: Boolean) {
        val current = _uiState.value
        val updatedShares = if (enabled && current.groupShareMode == GroupExpenseShareMode.EQUAL && current.groupShares.isNotEmpty() && current.amount > 0) {
            recalculateEqualShares(current.groupShares, current.amount)
        } else {
            current.groupShares
        }
        _uiState.value = current.copy(
            isGroupExpenseEnabled = enabled,
            groupShares = updatedShares,
            errorMessage = null
        )
    }

    fun setGroupShareMode(mode: GroupExpenseShareMode) {
        val current = _uiState.value
        val updatedShares = if (mode == GroupExpenseShareMode.EQUAL && current.groupShares.isNotEmpty() && current.amount > 0) {
            recalculateEqualShares(current.groupShares, current.amount)
        } else {
            current.groupShares
        }
        _uiState.value = current.copy(
            groupShareMode = mode,
            groupShares = updatedShares,
            errorMessage = null
        )
    }

    fun addGroupPerson(name: String) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return
        val current = _uiState.value
        if (current.groupShares.any { it.name.equals(trimmed, ignoreCase = true) }) {
            return
        }
        val newList = current.groupShares + GroupShareInput(name = trimmed)
        val updated = if (current.groupShareMode == GroupExpenseShareMode.EQUAL && current.amount > 0) {
            recalculateEqualShares(newList, current.amount)
        } else {
            newList
        }
        _uiState.value = current.copy(groupShares = updated, errorMessage = null)
    }

    fun removeGroupPerson(id: String) {
        val current = _uiState.value
        val newList = current.groupShares.filterNot { it.id == id }
        val updated = if (current.groupShareMode == GroupExpenseShareMode.EQUAL && current.amount > 0 && newList.isNotEmpty()) {
            recalculateEqualShares(newList, current.amount)
        } else {
            newList
        }
        _uiState.value = current.copy(groupShares = updated, errorMessage = null)
    }

    fun updateGroupPersonAmount(id: String, amount: Long) {
        val current = _uiState.value
        val newList = current.groupShares.map {
            if (it.id == id) it.copy(amount = amount) else it
        }
        _uiState.value = current.copy(groupShares = newList, errorMessage = null)
    }

    private fun recalculateEqualShares(shares: List<GroupShareInput>, totalAmount: Long): List<GroupShareInput> {
        if (shares.isEmpty()) return shares
        val equalAmounts = TransactionValidator.calculateEqualShareAmounts(shares.size, totalAmount)
        return shares.mapIndexed { index, item ->
            item.copy(amount = equalAmounts[index])
        }
    }

    fun clearErrorMessage() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    fun clearStatusMessage() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }

    fun deleteTransaction() {
        val tx = loadedTransaction
        if (tx == null) {
            _uiState.value = _uiState.value.copy(errorMessage = "تراکنش برای حذف یافت نشد")
            return
        }
        if (!isActionGuard.compareAndSet(false, true)) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)
            try {
                transactionRepository.deleteTransaction(tx)
                _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = e.message ?: "خطا در حذف تراکنش"
                )
            } finally {
                isActionGuard.set(false)
            }
        }
    }

    fun saveTransaction() {
        val state = _uiState.value
        if (state.isLoading || state.isSuccess) return
        val base = loadedTransaction
        if (base == null) {
            _uiState.value = state.copy(errorMessage = "تراکنش برای ویرایش یافت نشد")
            return
        }

        val validationError = validateFormState(state, validateGroupExpense = true)
        if (validationError != null) {
            _uiState.value = state.copy(errorMessage = validationError)
            return
        }

        val selectedAcc = state.selectedAccount ?: return
        val isGroupExpense = state.type == TransactionType.EXPENSE && state.isGroupExpenseEnabled

        if (!isActionGuard.compareAndSet(false, true)) return
        _uiState.value = state.copy(isLoading = true, errorMessage = null)

        viewModelScope.launch {
            try {
                val finalTimestamp = com.example.util.DateFormatter.combineDateAndTime(
                    state.dateTimestamp,
                    state.selectedHour,
                    state.selectedMinute
                )

                val updatedTransaction = base.copy(
                    type = state.type,
                    amount = state.amount,
                    accountId = selectedAcc.id,
                    toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccount?.id else null,
                    categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategory?.id else null,
                    date = finalTimestamp,
                    note = state.note.ifBlank { null },
                    isBookmarked = state.isBookmarked
                )

                val finalShares = if (isGroupExpense) {
                    if (state.groupShareMode == GroupExpenseShareMode.EQUAL) {
                        recalculateEqualShares(state.groupShares, state.amount)
                    } else {
                        state.groupShares
                    }.map { it.name to it.amount }
                } else {
                    emptyList()
                }

                transactionRepository.updateTransactionWithGroupExpense(
                    transaction = updatedTransaction,
                    isGroupExpense = isGroupExpense,
                    shareMode = state.groupShareMode,
                    shares = finalShares
                )

                loadedTransaction = updatedTransaction
                hadInitialGroupExpense = isGroupExpense
                _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true, errorMessage = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    isSuccess = false,
                    errorMessage = e.message ?: "خطا در ویرایش تراکنش"
                )
            } finally {
                isActionGuard.set(false)
            }
        }
    }

    fun duplicateAsNew() {
        val state = _uiState.value
        if (state.isLoading || state.isSuccess) return

        val validationError = validateFormState(state, validateGroupExpense = false)
        if (validationError != null) {
            _uiState.value = state.copy(errorMessage = validationError)
            return
        }
        val acc = state.selectedAccount ?: return

        if (!isActionGuard.compareAndSet(false, true)) return
        _uiState.value = state.copy(isLoading = true, errorMessage = null)

        viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                val newTx = TransactionEntity(
                    type = state.type,
                    amount = state.amount,
                    accountId = acc.id,
                    toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccount?.id else null,
                    categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategory?.id else null,
                    date = now,
                    note = state.note.ifBlank { null },
                    createdAt = now
                )
                transactionRepository.insertTransaction(newTx)
                _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true, errorMessage = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    isSuccess = false,
                    errorMessage = e.message ?: "خطا در تکرار تراکنش"
                )
            } finally {
                isActionGuard.set(false)
            }
        }
    }

    private fun validateFormState(
        state: EditTransactionUiState,
        validateGroupExpense: Boolean
    ): String? {
        if (state.amount <= 0L) {
            return "لطفاً مبلغ معتبری وارد کنید"
        }
        if (state.selectedAccount == null) {
            return "لطفاً حساب مبدأ را انتخاب کنید"
        }
        if (state.type == TransactionType.TRANSFER) {
            if (state.selectedToAccount == null) {
                return "لطفاً حساب مقصد را انتخاب کنید"
            }
            if (state.selectedAccount.id == state.selectedToAccount.id) {
                return "حساب مبدأ و مقصد نمی‌توانند یکسان باشند"
            }
        } else {
            val cat = state.selectedCategory
                ?: return "لطفاً دسته‌بندی را انتخاب کنید"
            if (!TransactionValidator.isCategoryCompatible(state.type, cat.type)) {
                return "دسته‌بندی انتخاب‌شده با نوع تراکنش سازگار نیست"
            }
        }

        if (validateGroupExpense && state.type == TransactionType.EXPENSE && state.isGroupExpenseEnabled) {
            if (state.groupShares.isEmpty()) {
                return "لطفاً حداقل نام یک دوست را برای هزینه مشترک وارد کنید"
            }
            if (state.groupShares.any { it.name.isBlank() }) {
                return "نام تمام افراد در هزینه مشترک باید مشخص باشد"
            }
            val uniqueNames = state.groupShares.map { it.name.trim().lowercase() }.distinct()
            if (uniqueNames.size != state.groupShares.size) {
                return "نام شرکت‌کنندگان در هزینه مشترک نمی‌تواند تکراری باشد"
            }
            if (state.groupShareMode == GroupExpenseShareMode.CUSTOM) {
                if (state.groupShares.any { it.amount < 0L }) {
                    return "مبلغ سهم افراد نمی‌تواند منفی باشد"
                }
                val sumFriendsShares = state.groupShares.sumOf { it.amount }
                if (sumFriendsShares > state.amount) {
                    val diff = sumFriendsShares - state.amount
                    val diffText = AmountFormatter.formatAmountWithCurrency(diff)
                    return "مجموع سهم دوستان بیشتر از کل مبلغ هزینه است ($diffText مازاد)"
                }
            }
        }
        return null
    }

    private fun filterCategories(categories: List<CategoryEntity>, type: TransactionType): List<CategoryEntity> {
        return when (type) {
            TransactionType.EXPENSE -> categories.filter { it.type == CategoryType.EXPENSE || it.type == CategoryType.BOTH }
            TransactionType.INCOME -> categories.filter { it.type == CategoryType.INCOME || it.type == CategoryType.BOTH }
            TransactionType.TRANSFER -> emptyList()
        }
    }

    class Factory(
        private val transactionId: Long,
        private val transactionRepository: TransactionRepository,
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository,
        private val groupExpenseRepository: GroupExpenseRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EditTransactionViewModel(
                transactionId,
                transactionRepository,
                accountRepository,
                categoryRepository,
                groupExpenseRepository
            ) as T
        }
    }
}
