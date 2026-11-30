package com.example.ui.screens.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.relation.AccountWithBalance
import com.example.data.repository.AccountRepository
import com.example.data.repository.SmsPatternRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AccountsViewModel(
    private val accountRepository: AccountRepository,
    private val smsPatternRepository: SmsPatternRepository
) : ViewModel() {

    val accountsWithBalance: StateFlow<List<AccountWithBalance>> = accountRepository.allAccountsWithBalance
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val allPatterns: StateFlow<List<SmsPatternEntity>> = smsPatternRepository.allPatterns
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun deleteAccount(account: AccountEntity) {
        viewModelScope.launch {
            try {
                accountRepository.deleteAccount(account)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("AccountsViewModel", "Failed to delete account: ${e.javaClass.simpleName}")
            }
        }
    }

    fun moveAccountUp(item: AccountWithBalance) {
        val currentList = accountsWithBalance.value
        val index = currentList.indexOfFirst { it.account.id == item.account.id }
        if (index > 0) {
            val prev = currentList[index - 1]
            val updatedCurrent = item.account.copy(sortOrder = index - 1)
            val updatedPrev = prev.account.copy(sortOrder = index)
            viewModelScope.launch {
                try {
                    accountRepository.updateAccounts(listOf(updatedCurrent, updatedPrev))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    android.util.Log.w("AccountsViewModel", "Failed to move account up: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun moveAccountDown(item: AccountWithBalance) {
        val currentList = accountsWithBalance.value
        val index = currentList.indexOfFirst { it.account.id == item.account.id }
        if (index in 0 until currentList.size - 1) {
            val next = currentList[index + 1]
            val updatedCurrent = item.account.copy(sortOrder = index + 1)
            val updatedNext = next.account.copy(sortOrder = index)
            viewModelScope.launch {
                try {
                    accountRepository.updateAccounts(listOf(updatedCurrent, updatedNext))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    android.util.Log.w("AccountsViewModel", "Failed to move account down: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun reorderAccounts(reordered: List<AccountWithBalance>) {
        if (reordered.isEmpty()) return
        val updated = reordered.mapIndexed { index, item ->
            item.account.copy(sortOrder = index)
        }
        viewModelScope.launch {
            try {
                accountRepository.updateAccounts(updated)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("AccountsViewModel", "Failed to reorder accounts: ${e.javaClass.simpleName}")
            }
        }
    }

    class Factory(
        private val accountRepository: AccountRepository,
        private val smsPatternRepository: SmsPatternRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AccountsViewModel(accountRepository, smsPatternRepository) as T
        }
    }
}
