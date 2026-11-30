package com.example.ui.screens.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountBalanceSnapshotEntity
import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.AccountWithBalance
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.SmsPatternRepository
import com.example.data.repository.TransactionRepository
import com.example.util.JalaliDate
import com.example.util.SafeMath
import com.example.util.toEnglishDigits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZoneId

enum class AccountDateRangeFilter(val label: String) {
    ALL("همه زمان‌ها"),
    THIS_MONTH("این ماه"),
    LAST_30_DAYS("۳۰ روز اخیر"),
    LAST_90_DAYS("۳ ماه اخیر")
}

data class AccountDetailUiState(
    val isLoading: Boolean = false,
    val accountWithBalance: AccountWithBalance? = null,
    val transactions: List<TransactionWithDetails> = emptyList(),
    val filteredTransactions: List<TransactionWithDetails> = emptyList(),
    val searchQuery: String = "",
    val selectedTypeFilter: TransactionType? = null,
    val selectedDateFilter: AccountDateRangeFilter = AccountDateRangeFilter.ALL,
    val patterns: List<SmsPatternEntity> = emptyList(),
    val totalIncome: Long = 0L,
    val totalExpense: Long = 0L,
    val transactionCount: Int = 0,
    val latestSnapshot: AccountBalanceSnapshotEntity? = null,
    val appBalanceAtSnapshot: Long = 0L,
    val reconciliationDiff: Long = 0L,
    val isReconciliationSynced: Boolean = true,
    val hasSnapshots: Boolean = false
) {
    val hasActiveFilters: Boolean
        get() = searchQuery.isNotBlank() ||
            selectedTypeFilter != null ||
            selectedDateFilter != AccountDateRangeFilter.ALL
}

private data class AccountTxFilterState(
    val searchQuery: String = "",
    val selectedTypeFilter: TransactionType? = null,
    val selectedDateFilter: AccountDateRangeFilter = AccountDateRangeFilter.ALL
)

class AccountDetailViewModel(
    val accountId: Long,
    accountRepository: AccountRepository,
    transactionRepository: TransactionRepository,
    smsPatternRepository: SmsPatternRepository,
    reconciliationRepository: com.example.data.repository.ReconciliationRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _selectedTypeFilter = MutableStateFlow<TransactionType?>(null)
    private val _selectedDateFilter = MutableStateFlow(AccountDateRangeFilter.ALL)

    private val _filterState = combine(
        _searchQuery,
        _selectedTypeFilter,
        _selectedDateFilter
    ) { query, typeFilter, dateFilter ->
        AccountTxFilterState(query, typeFilter, dateFilter)
    }

    init {
        viewModelScope.launch {
            runCatching { reconciliationRepository.cleanupInvalidFutureSnapshots(accountId) }
        }
    }

    private val _baseDataFlow = combine(
        accountRepository.getAccountWithBalance(accountId),
        transactionRepository.getTransactionsByAccount(accountId),
        smsPatternRepository.allPatterns,
        reconciliationRepository.getLatestSnapshotFlow(accountId)
    ) { accountWithBalance, transactions, allPatterns, latestSnapshot ->
        Pair(Pair(accountWithBalance, transactions), Pair(allPatterns, latestSnapshot))
    }

    val uiState: StateFlow<AccountDetailUiState> = combine(
        _baseDataFlow,
        reconciliationRepository.getAdjustmentsForAccount(accountId),
        _filterState
    ) { baseData, _, filters ->
        val accountWithBalance = baseData.first.first
        val transactions = baseData.first.second
        val allPatterns = baseData.second.first
        val latestSnapshot = baseData.second.second

        var incomeSum = 0L
        var expenseSum = 0L

        transactions.forEach { tx ->
            val t = tx.transaction
            if (t.accountId == accountId) {
                if (t.type == TransactionType.EXPENSE) {
                    expenseSum = SafeMath.safeAdd(expenseSum, t.amount)
                } else if (t.type == TransactionType.INCOME) {
                    incomeSum = SafeMath.safeAdd(incomeSum, t.amount)
                } else if (t.type == TransactionType.TRANSFER) {
                    expenseSum = SafeMath.safeAdd(expenseSum, t.amount)
                }
            }
            if (t.toAccountId == accountId && t.type == TransactionType.TRANSFER) {
                incomeSum = SafeMath.safeAdd(incomeSum, t.amount)
            }
        }

        val zoneId = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val minDate = when (filters.selectedDateFilter) {
            AccountDateRangeFilter.ALL -> 0L
            AccountDateRangeFilter.THIS_MONTH -> JalaliDate.getStartOfCurrentMonth(zoneId)
            AccountDateRangeFilter.LAST_30_DAYS -> now - (30L * 24L * 60L * 60L * 1000L)
            AccountDateRangeFilter.LAST_90_DAYS -> now - (90L * 24L * 60L * 60L * 1000L)
        }
        val normalizedQuery = filters.searchQuery.trim().toEnglishDigits().lowercase()

        val filtered = transactions.filter { item ->
            val tx = item.transaction
            val matchesDate = tx.date >= minDate
            val matchesType = filters.selectedTypeFilter == null || tx.type == filters.selectedTypeFilter
            val matchesQuery = if (normalizedQuery.isEmpty()) {
                true
            } else {
                val noteMatch = tx.note?.toEnglishDigits()?.lowercase()?.contains(normalizedQuery) == true
                val catMatch = item.categoryName?.toEnglishDigits()?.lowercase()?.contains(normalizedQuery) == true
                val toAccMatch = item.toAccountName?.toEnglishDigits()?.lowercase()?.contains(normalizedQuery) == true
                val amountMatch = tx.amount.toString().contains(normalizedQuery.replace(",", ""))
                noteMatch || catMatch || toAccMatch || amountMatch
            }
            matchesDate && matchesType && matchesQuery
        }

        val account = accountWithBalance?.account
        val accountPatterns = allPatterns.filter { p ->
            (account != null && p.bankName.equals(account.name, ignoreCase = true)) ||
                (account != null && p.accountIdentifier.isNotBlank() && (
                    account.cardNumber?.endsWith(p.accountIdentifier) == true ||
                        account.shabaNumber?.contains(p.accountIdentifier) == true
                    ))
        }

        val currentAppBal = accountWithBalance?.currentBalance ?: account?.initialBalance ?: 0L
        val validLatestSnapshot = latestSnapshot?.takeIf {
            it.smsDate in 1L..reconciliationRepository.maxValidSnapshotTimestamp()
        }

        val diff = if (validLatestSnapshot != null) {
            com.example.util.BalanceReconciliationEngine.calculateDiff(
                bankBalance = validLatestSnapshot.balance,
                appBalance = currentAppBal
            )
        } else 0L

        AccountDetailUiState(
            isLoading = false,
            accountWithBalance = accountWithBalance,
            transactions = transactions,
            filteredTransactions = filtered,
            searchQuery = filters.searchQuery,
            selectedTypeFilter = filters.selectedTypeFilter,
            selectedDateFilter = filters.selectedDateFilter,
            patterns = accountPatterns,
            totalIncome = incomeSum,
            totalExpense = expenseSum,
            transactionCount = transactions.size,
            latestSnapshot = validLatestSnapshot,
            appBalanceAtSnapshot = currentAppBal,
            reconciliationDiff = diff,
            isReconciliationSynced = diff == 0L,
            hasSnapshots = validLatestSnapshot != null
        )
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AccountDetailUiState(isLoading = true)
    )

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setTypeFilter(type: TransactionType?) {
        _selectedTypeFilter.value = if (_selectedTypeFilter.value == type) null else type
    }

    fun setDateFilter(filter: AccountDateRangeFilter) {
        _selectedDateFilter.value = filter
    }

    fun clearFilters() {
        _searchQuery.value = ""
        _selectedTypeFilter.value = null
        _selectedDateFilter.value = AccountDateRangeFilter.ALL
    }

    class Factory(
        private val accountId: Long,
        private val accountRepository: AccountRepository,
        private val transactionRepository: TransactionRepository,
        private val smsPatternRepository: SmsPatternRepository,
        private val reconciliationRepository: com.example.data.repository.ReconciliationRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AccountDetailViewModel(
                accountId,
                accountRepository,
                transactionRepository,
                smsPatternRepository,
                reconciliationRepository
            ) as T
        }
    }
}
