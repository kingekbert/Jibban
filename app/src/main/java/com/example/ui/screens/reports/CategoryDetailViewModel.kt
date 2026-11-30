package com.example.ui.screens.reports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.TransactionRepository
import com.example.util.SafeMath.safeSumOf
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class CategoryDetailUiState(
    val category: CategoryEntity? = null,
    val transactions: List<TransactionWithDetails> = emptyList(),
    val totalAmount: Long = 0L,
    val transactionCount: Int = 0,
    val isLoading: Boolean = false
)

class CategoryDetailViewModel(
    private val categoryId: Long,
    private val startDate: Long,
    private val endDate: Long,
    private val accountId: Long?,
    private val reportType: TransactionType,
    private val categoryRepository: CategoryRepository,
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository
) : ViewModel() {

    val uiState: StateFlow<CategoryDetailUiState> = combine(
        categoryRepository.getCategoryById(categoryId),
        transactionRepository.allTransactionsWithDetails
    ) { category, allTx ->
        val effectiveStart = minOf(startDate, endDate)
        val effectiveEnd = maxOf(startDate, endDate)
        val matchingTx = allTx.filter { item ->
            val tx = item.transaction
            val matchesCategory = if (categoryId == 0L) tx.categoryId == null else tx.categoryId == categoryId
            val matchesDate = tx.date in effectiveStart..effectiveEnd
            val matchesAccount = (accountId == null || tx.accountId == accountId || tx.toAccountId == accountId)
            val matchesType = tx.type == reportType
            matchesCategory && matchesDate && matchesAccount && matchesType
        }.sortedByDescending { it.transaction.date }

        val resolvedCategory = category ?: if (categoryId == 0L) {
            CategoryEntity(
                id = 0L,
                name = "سایر",
                type = if (reportType == TransactionType.INCOME) CategoryType.INCOME else CategoryType.EXPENSE,
                color = 0xFF757575.toInt(),
                icon = "more_horiz"
            )
        } else null

        val total = matchingTx.safeSumOf { it.transaction.amount }

        CategoryDetailUiState(
            category = resolvedCategory,
            transactions = matchingTx,
            totalAmount = total,
            transactionCount = matchingTx.size,
            isLoading = false
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = CategoryDetailUiState(isLoading = true)
    )

    class Factory(
        private val categoryId: Long,
        private val startDate: Long,
        private val endDate: Long,
        private val accountId: Long?,
        private val reportType: TransactionType,
        private val categoryRepository: CategoryRepository,
        private val transactionRepository: TransactionRepository,
        private val accountRepository: AccountRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return CategoryDetailViewModel(
                categoryId,
                startDate,
                endDate,
                accountId,
                reportType,
                categoryRepository,
                transactionRepository,
                accountRepository
            ) as T
        }
    }
}
