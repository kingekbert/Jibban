package com.example.ui.screens.savings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.repository.SavingsGoalRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AddSavingsGoalUiState(
    val title: String = "",
    val targetAmount: Long = 0L,
    val initialAmount: Long = 0L,
    val targetDate: Long? = null,
    val selectedColor: Int = -16738680, // #00897B
    val note: String = "",
    val isEditing: Boolean = false,
    val isSaving: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null
)

class AddSavingsGoalViewModel(
    private val savingsGoalRepository: SavingsGoalRepository,
    private val editGoalId: Long? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(AddSavingsGoalUiState(isEditing = editGoalId != null))
    val uiState: StateFlow<AddSavingsGoalUiState> = _uiState.asStateFlow()
    private var existingGoal: SavingsGoalEntity? = null
    private val isSaving = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        if (editGoalId != null) {
            viewModelScope.launch {
                val loaded = savingsGoalRepository.getById(editGoalId).firstOrNull()
                if (loaded != null) {
                    existingGoal = loaded.goal
                    _uiState.update {
                        it.copy(
                            title = loaded.goal.title,
                            targetAmount = loaded.goal.targetAmount,
                            targetDate = loaded.goal.targetDate,
                            selectedColor = loaded.goal.color,
                            note = loaded.goal.note.orEmpty(),
                            isEditing = true
                        )
                    }
                }
            }
        }
    }

    fun setTitle(title: String) = _uiState.update { it.copy(title = title, errorMessage = null) }
    fun setTargetAmount(amount: Long) = _uiState.update { it.copy(targetAmount = amount, errorMessage = null) }
    fun setInitialAmount(amount: Long) = _uiState.update { it.copy(initialAmount = amount, errorMessage = null) }
    fun setTargetDate(date: Long?) = _uiState.update { it.copy(targetDate = date) }
    fun setColor(color: Int) = _uiState.update { it.copy(selectedColor = color) }
    fun setNote(note: String) = _uiState.update { it.copy(note = note) }

    fun save() {
        val state = _uiState.value
        if (state.isSaving || state.isSaved) return
        if (state.title.isBlank()) {
            _uiState.update { it.copy(errorMessage = "لطفاً عنوان هدف را وارد کنید") }
            return
        }
        if (state.targetAmount <= 0) {
            _uiState.update { it.copy(errorMessage = "مبلغ هدف باید بیشتر از صفر باشد") }
            return
        }
        if (!state.isEditing && state.initialAmount < 0) {
            _uiState.update { it.copy(errorMessage = "مبلغ پس‌انداز اولیه نمی‌تواند منفی باشد") }
            return
        }
        if (!isSaving.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSaving = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val currentExisting = existingGoal
                if (currentExisting != null) {
                    savingsGoalRepository.update(
                        currentExisting.copy(
                            title = state.title.trim(),
                            targetAmount = state.targetAmount,
                            targetDate = state.targetDate,
                            color = state.selectedColor,
                            note = state.note.ifBlank { null }
                        )
                    )
                } else {
                    val goal = SavingsGoalEntity(
                        title = state.title.trim(),
                        targetAmount = state.targetAmount,
                        targetDate = state.targetDate,
                        color = state.selectedColor,
                        icon = "Savings",
                        note = state.note.ifBlank { null }
                    )
                    savingsGoalRepository.insertGoal(goal, state.initialAmount)
                }
                _uiState.update { it.copy(isSaving = false, isSaved = true) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isSaving = false, errorMessage = e.message ?: "خطا در ذخیره هدف پس‌انداز") }
            } finally {
                isSaving.set(false)
            }
        }
    }

    class Factory(
        private val savingsGoalRepository: SavingsGoalRepository,
        private val editGoalId: Long? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AddSavingsGoalViewModel(savingsGoalRepository, editGoalId) as T
        }
    }
}
