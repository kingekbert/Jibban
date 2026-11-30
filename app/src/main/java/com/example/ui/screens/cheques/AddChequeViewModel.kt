package com.example.ui.screens.cheques

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.repository.AccountRepository
import com.example.data.repository.ChequeRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AddChequeUiState(
    val sayadNumber: String = "",
    val type: ChequeType = ChequeType.PAYABLE,
    val amount: Long = 0L,
    val dueDate: Long = System.currentTimeMillis() + (7 * 24 * 60 * 60 * 1000L),
    val partyName: String = "",
    val bankName: String = "ملی",
    val selectedAccountId: Long? = null,
    val note: String = "",
    val accounts: List<AccountEntity> = emptyList(),
    val isEditing: Boolean = false,
    val isSaving: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null
)

class AddChequeViewModel(
    private val chequeRepository: ChequeRepository,
    private val accountRepository: AccountRepository,
    private val editChequeId: Long? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(AddChequeUiState(isEditing = editChequeId != null))
    val uiState: StateFlow<AddChequeUiState> = _uiState.asStateFlow()
    private var existingCheque: ChequeEntity? = null
    private val isSaving = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        viewModelScope.launch {
            val accountsList = accountRepository.getAll().firstOrNull() ?: emptyList()
            val loadedCheque = editChequeId?.let { chequeRepository.getById(it).firstOrNull() }
            existingCheque = loadedCheque
            _uiState.update { current ->
                if (loadedCheque != null) {
                    current.copy(
                        accounts = accountsList,
                        sayadNumber = loadedCheque.sayadNumber,
                        type = loadedCheque.type,
                        amount = loadedCheque.amount,
                        dueDate = loadedCheque.dueDate,
                        partyName = loadedCheque.partyName,
                        bankName = loadedCheque.bankName,
                        // Do not silently bind a cheque with no/deleted account to the first account
                        selectedAccountId = loadedCheque.accountId,
                        note = loadedCheque.note.orEmpty(),
                        isEditing = true
                    )
                } else {
                    current.copy(
                        accounts = accountsList,
                        selectedAccountId = accountsList.firstOrNull()?.id,
                        isEditing = false
                    )
                }
            }
        }
    }

    fun setSayadNumber(number: String) = _uiState.update { it.copy(sayadNumber = number, errorMessage = null) }
    fun setType(type: ChequeType) = _uiState.update { it.copy(type = type) }
    fun setAmount(amount: Long) = _uiState.update { it.copy(amount = amount, errorMessage = null) }
    fun setDueDate(date: Long) = _uiState.update { it.copy(dueDate = date) }
    fun setPartyName(name: String) = _uiState.update { it.copy(partyName = name, errorMessage = null) }
    fun setBankName(bank: String) = _uiState.update { it.copy(bankName = bank) }
    fun setAccount(accountId: Long?) = _uiState.update { it.copy(selectedAccountId = accountId) }
    fun setNote(note: String) = _uiState.update { it.copy(note = note) }

    fun save() {
        val state = _uiState.value
        if (state.isSaving || state.isSaved) return
        if (state.sayadNumber.isBlank()) {
            _uiState.update { it.copy(errorMessage = "لطفاً شناسه ۱۶ رقمی صیاد یا شماره چک را وارد کنید") }
            return
        }
        if (state.amount <= 0) {
            _uiState.update { it.copy(errorMessage = "مبلغ چک باید بیشتر از صفر باشد") }
            return
        }
        if (state.partyName.isBlank()) {
            _uiState.update { it.copy(errorMessage = "لطفاً نام طرف حساب (در وجه یا صادرکننده) را وارد کنید") }
            return
        }
        if (state.bankName.isBlank()) {
            _uiState.update { it.copy(errorMessage = "لطفاً نام بانک صادرکننده چک را وارد کنید") }
            return
        }
        if (!isSaving.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSaving = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val currentExisting = existingCheque
                if (currentExisting != null) {
                    val safeIssueDate = currentExisting.issueDate?.let { minOf(it, state.dueDate) }
                    chequeRepository.update(
                        currentExisting.copy(
                            sayadNumber = state.sayadNumber.trim(),
                            type = state.type,
                            amount = state.amount,
                            dueDate = state.dueDate,
                            issueDate = safeIssueDate,
                            partyName = state.partyName.trim(),
                            bankName = state.bankName.trim(),
                            accountId = state.selectedAccountId,
                            note = state.note.ifBlank { null }
                        )
                    )
                } else {
                    val now = System.currentTimeMillis()
                    val cheque = ChequeEntity(
                        sayadNumber = state.sayadNumber.trim(),
                        type = state.type,
                        amount = state.amount,
                        dueDate = state.dueDate,
                        issueDate = minOf(now, state.dueDate),
                        partyName = state.partyName.trim(),
                        bankName = state.bankName.trim(),
                        accountId = state.selectedAccountId,
                        status = ChequeStatus.PENDING,
                        note = state.note.ifBlank { null }
                    )
                    chequeRepository.insert(cheque)
                }
                _uiState.update { it.copy(isSaving = false, isSaved = true) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isSaving = false, errorMessage = e.message ?: "خطا در ذخیره اطلاعات چک") }
            } finally {
                isSaving.set(false)
            }
        }
    }

    class Factory(
        private val chequeRepository: ChequeRepository,
        private val accountRepository: AccountRepository,
        private val editChequeId: Long? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AddChequeViewModel(chequeRepository, accountRepository, editChequeId) as T
        }
    }
}
