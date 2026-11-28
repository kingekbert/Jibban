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
import com.example.util.AmountFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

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
                val groupShares = existingGroup?.shares?.map { share ->
                    GroupShareInput(
                        id = "share_${share.id}",
                        name = share.personName,
                        amount = share.amount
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
            val selectedCat = filtered.find { it.id == _uiState.value.selectedCategory?.id } ?: filtered.firstOrNull()

            _uiState.value = _uiState.value.copy(
                type = type,
                categories = filtered,
                selectedCategory = selectedCat,
                isGroupExpenseEnabled = if (type == TransactionType.EXPENSE) _uiState.value.isGroupExpenseEnabled else false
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
        _uiState.value = _uiState.value.copy(selectedAccount = account)
    }

    fun setSelectedToAccount(account: AccountEntity) {
        _uiState.value = _uiState.value.copy(selectedToAccount = account)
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
        val count = shares.size + 1
        val baseShare = totalAmount / count
        val remainder = totalAmount % count
        return shares.mapIndexed { index, item ->
            val shareAmount = if (index == 0) baseShare + remainder else baseShare
            item.copy(amount = shareAmount)
        }
    }

    fun clearErrorMessage() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    fun clearStatusMessage() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }

    fun deleteTransaction() {
        val tx = loadedTransaction ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)
            transactionRepository.deleteTransaction(tx)
            _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true)
        }
    }

    fun saveTransaction() {
        val state = _uiState.value
        if (state.amount <= 0L) {
            _uiState.value = state.copy(errorMessage = "لطفاً مبلغ معتبری وارد کنید")
            return
        }
        if (state.selectedAccount == null) {
            _uiState.value = state.copy(errorMessage = "لطفاً حساب مبدأ را انتخاب کنید")
            return
        }
        if (state.type == TransactionType.TRANSFER && state.selectedToAccount == null) {
            _uiState.value = state.copy(errorMessage = "لطفاً حساب مقصد را انتخاب کنید")
            return
        }
        if (state.type == TransactionType.TRANSFER && state.selectedAccount.id == state.selectedToAccount?.id) {
            _uiState.value = state.copy(errorMessage = "حساب مبدأ و مقصد نمی‌توانند یکسان باشند")
            return
        }
        if (state.type != TransactionType.TRANSFER && state.selectedCategory == null) {
            _uiState.value = state.copy(errorMessage = "لطفاً دسته‌بندی را انتخاب کنید")
            return
        }

        val isGroupExpense = state.type == TransactionType.EXPENSE && state.isGroupExpenseEnabled
        if (isGroupExpense) {
            if (state.groupShares.isEmpty()) {
                _uiState.value = state.copy(errorMessage = "لطفاً حداقل نام یک دوست را برای هزینه مشترک وارد کنید")
                return
            }
            if (state.groupShares.any { it.name.isBlank() }) {
                _uiState.value = state.copy(errorMessage = "نام تمام افراد در هزینه مشترک باید مشخص باشد")
                return
            }
            if (state.groupShareMode == GroupExpenseShareMode.CUSTOM) {
                if (state.groupShares.any { it.amount < 0L }) {
                    _uiState.value = state.copy(errorMessage = "مبلغ سهم افراد نمی‌تواند منفی باشد")
                    return
                }
                val sumFriendsShares = state.groupShares.sumOf { it.amount }
                if (sumFriendsShares > state.amount) {
                    val diff = sumFriendsShares - state.amount
                    val diffText = AmountFormatter.formatAmountWithCurrency(diff)
                    _uiState.value = state.copy(errorMessage = "مجموع سهم دوستان بیشتر از کل مبلغ هزینه است ($diffText مازاد)")
                    return
                }
            }
        }

        viewModelScope.launch {
            _uiState.value = state.copy(isLoading = true, errorMessage = null)

            val finalTimestamp = com.example.util.DateFormatter.combineDateAndTime(
                state.dateTimestamp,
                state.selectedHour,
                state.selectedMinute
            )

            val base = loadedTransaction
            val updatedTransaction = if (base != null) {
                base.copy(
                    type = state.type,
                    amount = state.amount,
                    accountId = state.selectedAccount.id,
                    toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccount?.id else null,
                    categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategory?.id else null,
                    date = finalTimestamp,
                    note = state.note.ifBlank { null },
                    isBookmarked = state.isBookmarked
                )
            } else {
                TransactionEntity(
                    id = state.transactionId,
                    type = state.type,
                    amount = state.amount,
                    accountId = state.selectedAccount.id,
                    toAccountId = if (state.type == TransactionType.TRANSFER) state.selectedToAccount?.id else null,
                    categoryId = if (state.type != TransactionType.TRANSFER) state.selectedCategory?.id else null,
                    date = finalTimestamp,
                    note = state.note.ifBlank { null },
                    createdAt = System.currentTimeMillis(),
                    isBookmarked = state.isBookmarked
                )
            }

            transactionRepository.updateTransaction(updatedTransaction)

            if (isGroupExpense) {
                val finalShares = if (state.groupShareMode == GroupExpenseShareMode.EQUAL) {
                    recalculateEqualShares(state.groupShares, state.amount)
                } else {
                    state.groupShares
                }
                groupExpenseRepository.updateGroupExpensePreservingSettlements(
                    transactionId = state.transactionId,
                    shareMode = state.groupShareMode,
                    shares = finalShares.map { it.name to it.amount }
                )
            } else if (hadInitialGroupExpense) {
                groupExpenseRepository.deleteGroupExpenseByTransaction(state.transactionId)
            }

            _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true)
        }
    }

    fun duplicateAsNew() {
        val state = _uiState.value
        if (state.amount <= 0L) {
            _uiState.value = state.copy(errorMessage = "مبلغ باید بیشتر از صفر باشد")
            return
        }
        val acc = state.selectedAccount
        if (acc == null) {
            _uiState.value = state.copy(errorMessage = "لطفاً حساب را انتخاب کنید")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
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
            _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true)
        }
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
