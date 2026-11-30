package com.example.ui.screens.reports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.model.CategorySummary
import com.example.ui.screens.transactions.DateFilterPeriod
import com.example.util.JalaliDate
import com.example.util.SafeMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import java.time.ZoneId

data class MonthlyTrend(
    val monthName: String,
    val year: Int,
    val month: Int,
    val income: Long,
    val expense: Long
)

data class CategoryBudgetProgress(
    val category: CategoryEntity,
    val spentThisMonth: Long,
    val budget: Long,
    val percentage: Float,
    val remaining: Long,
    val isOverBudget: Boolean
)

data class FinancialInsight(
    val currentMonthExpense: Long,
    val lastMonthExpense: Long,
    val expenseDiffPercent: Double?,
    val isExpenseIncreased: Boolean,
    val dailyAverageExpenseThisMonth: Long,
    val topSpendingCategoryName: String?,
    val topSpendingCategoryPercent: Float
)

data class ReportsUiState(
    val selectedPeriod: DateFilterPeriod = DateFilterPeriod.ALL,
    val selectedDayTimestamp: Long? = null,
    val customStartTimestamp: Long? = null,
    val customEndTimestamp: Long? = null,
    val selectedAccountId: Long? = null,
    val selectedCategoryIds: Set<Long> = emptySet(),
    val selectedType: TransactionType? = null,
    val chartType: TransactionType = TransactionType.EXPENSE,
    val isFullscreen: Boolean = false,
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val totalIncome: Long = 0L,
    val totalExpense: Long = 0L,
    val netBalance: Long = 0L,
    val categorySummaries: List<CategorySummary> = emptyList(),
    val monthlyTrends: List<MonthlyTrend> = emptyList(),
    val budgetProgressList: List<CategoryBudgetProgress> = emptyList(),
    val financialInsight: FinancialInsight? = null,
    val filteredTransactions: List<TransactionWithDetails> = emptyList(),
    val totalTransactionsCount: Int = 0,
    val currentStartTimestamp: Long = 0L,
    val currentEndTimestamp: Long = Long.MAX_VALUE,
    val isLoading: Boolean = false
) {
    val activeFilterCount: Int
        get() {
            var count = 0
            if (selectedPeriod != DateFilterPeriod.ALL) count++
            if (selectedDayTimestamp != null) count++
            if (selectedAccountId != null) count++
            if (selectedCategoryIds.isNotEmpty()) count++
            if (selectedType != null) count++
            return count
        }
}

class ReportsViewModel(
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    private val _selectedPeriod = MutableStateFlow(DateFilterPeriod.ALL)
    private val _selectedAccountId = MutableStateFlow<Long?>(null)
    private val _selectedCategoryIds = MutableStateFlow<Set<Long>>(emptySet())
    private val _selectedType = MutableStateFlow<TransactionType?>(null)
    private val _customStartTimestamp = MutableStateFlow<Long?>(null)
    private val _customEndTimestamp = MutableStateFlow<Long?>(null)
    private val _selectedDayTimestamp = MutableStateFlow<Long?>(null)
    private val _isFullscreen = MutableStateFlow(false)
    private val _chartType = MutableStateFlow(TransactionType.EXPENSE)

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<ReportsUiState> = combine(
        _selectedPeriod,
        _selectedAccountId,
        _selectedCategoryIds,
        _selectedType,
        _customStartTimestamp,
        _customEndTimestamp,
        _isFullscreen,
        _selectedDayTimestamp,
        _chartType,
        accountRepository.allAccounts,
        categoryRepository.allCategories,
        transactionRepository.allTransactionsWithDetails
    ) { flows: Array<Any?> ->
        val period = flows[0] as DateFilterPeriod
        val accountId = flows[1] as Long?
        @Suppress("UNCHECKED_CAST")
        val categoryIds = flows[2] as Set<Long>
        @Suppress("UNCHECKED_CAST")
        val filterType = flows[3] as TransactionType?
        val customStart = flows[4] as Long?
        val customEnd = flows[5] as Long?
        val isFullscreen = flows[6] as Boolean
        val selectedDay = flows[7] as Long?
        val requestedChartType = flows[8] as TransactionType
        @Suppress("UNCHECKED_CAST")
        val accountsList = flows[9] as List<AccountEntity>
        @Suppress("UNCHECKED_CAST")
        val categoriesList = flows[10] as List<CategoryEntity>
        @Suppress("UNCHECKED_CAST")
        val allTxWithDetails = flows[11] as List<TransactionWithDetails>

        val zoneId = ZoneId.systemDefault()
        val todayJalali = JalaliDate.today(zoneId)
        val (start, end) = when (period) {
            DateFilterPeriod.TODAY -> Pair(
                todayJalali.toStartOfDayTimestamp(zoneId),
                todayJalali.toEndOfDayTimestamp(zoneId)
            )
            DateFilterPeriod.WEEK -> Pair(
                todayJalali.toLocalDate().minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli(),
                todayJalali.toEndOfDayTimestamp(zoneId)
            )
            DateFilterPeriod.MONTH -> Pair(
                JalaliDate.getStartOfCurrentMonth(zoneId),
                JalaliDate.getEndOfCurrentMonth(zoneId)
            )
            DateFilterPeriod.ALL -> Pair(
                0L,
                Long.MAX_VALUE
            )
            DateFilterPeriod.CUSTOM -> {
                val rawStart = customStart ?: 0L
                val rawEnd = customEnd ?: Long.MAX_VALUE
                if (rawStart <= rawEnd) Pair(rawStart, rawEnd) else Pair(rawEnd, rawStart)
            }
        }

        val selectedDayRange = selectedDay?.let { ts ->
            val dayJalali = JalaliDate.fromTimestamp(ts, zoneId)
            dayJalali.toStartOfDayTimestamp(zoneId)..dayJalali.toEndOfDayTimestamp(zoneId)
        }
        val effectiveStart = selectedDayRange?.first ?: start
        val effectiveEnd = selectedDayRange?.last ?: end

        val inRange = allTxWithDetails.filter { item ->
            val d = item.transaction.date
            val inDateRange = d in effectiveStart..effectiveEnd
            val inAccount = (accountId == null || item.transaction.accountId == accountId || item.transaction.toAccountId == accountId)
            val inCategory = (categoryIds.isEmpty() || (item.transaction.categoryId != null && categoryIds.contains(item.transaction.categoryId)))
            val inType = (filterType == null || item.transaction.type == filterType)
            inDateRange && inAccount && inCategory && inType
        }

        var incomeSum = 0L
        var expenseSum = 0L
        val categoryAmountMap = mutableMapOf<Long, Long>()
        val categoryColorMap = mutableMapOf<Long, Int>()
        val categoryIconMap = mutableMapOf<Long, String>()
        val categoryNameMap = mutableMapOf<Long, String>()
        val categoryCountMap = mutableMapOf<Long, Int>()

        // Decide which transaction type to break down in the chart:
        // Explicit filterType takes priority; otherwise honor quick chartType toggle
        val chartType = when (filterType) {
            TransactionType.INCOME -> TransactionType.INCOME
            TransactionType.EXPENSE -> TransactionType.EXPENSE
            else -> if (requestedChartType == TransactionType.INCOME) TransactionType.INCOME else TransactionType.EXPENSE
        }

        inRange.forEach { item ->
            val tx = item.transaction
            if (tx.type == TransactionType.INCOME) {
                incomeSum = SafeMath.safeAdd(incomeSum, tx.amount)
            } else if (tx.type == TransactionType.EXPENSE) {
                expenseSum = SafeMath.safeAdd(expenseSum, tx.amount)
            }

            if (tx.type == chartType) {
                val catId = tx.categoryId ?: 0L
                categoryAmountMap[catId] = SafeMath.safeAdd(categoryAmountMap[catId] ?: 0L, tx.amount)
                categoryCountMap[catId] = (categoryCountMap[catId] ?: 0) + 1
                if (!categoryNameMap.containsKey(catId)) {
                    categoryNameMap[catId] = item.categoryName ?: "سایر"
                    categoryColorMap[catId] = item.categoryColor ?: 0xFF757575.toInt()
                    categoryIconMap[catId] = item.categoryIcon ?: "more_horiz"
                }
            }
        }

        val totalForType = if (chartType == TransactionType.EXPENSE) expenseSum else incomeSum

        val summaries = categoryAmountMap.map { (catId, totalAmt) ->
            val percentage = if (totalForType > 0) (totalAmt.toDouble() / totalForType * 100).toFloat() else 0f
            CategorySummary(
                category = CategoryEntity(
                    id = catId,
                    name = categoryNameMap[catId] ?: "سایر",
                    type = if (chartType == TransactionType.EXPENSE) CategoryType.EXPENSE else CategoryType.INCOME,
                    color = categoryColorMap[catId] ?: 0xFF757575.toInt(),
                    icon = categoryIconMap[catId] ?: "more_horiz"
                ),
                totalAmount = totalAmt,
                transactionCount = categoryCountMap[catId] ?: 0,
                percentage = percentage
            )
        }.sortedByDescending { it.totalAmount }

        // Calculate 6-month trends in a single pass over allTxWithDetails
        var curY = todayJalali.year
        var curM = todayJalali.month

        val monthsToInspect = mutableListOf<Pair<Int, Int>>()
        for (i in 0 until 6) {
            monthsToInspect.add(0, Pair(curY, curM))
            if (curM == 1) {
                curY -= 1
                curM = 12
            } else {
                curM -= 1
            }
        }

        val monthRanges = monthsToInspect.map { (y, m) ->
            JalaliDate(y, m, 1).toStartOfDayTimestamp(zoneId)..JalaliDate(y, m, JalaliDate.getJalaliMonthLength(y, m)).toEndOfDayTimestamp(zoneId)
        }
        val monthIncomes = LongArray(monthRanges.size)
        val monthExpenses = LongArray(monthRanges.size)

        // 1. Month-over-Month & Financial Insights (computed alongside 6-month pass)
        val curMonthRange = monthRanges.last()
        val prevMonthRange = monthRanges[monthRanges.size - 2]

        var curMonthExpense = 0L
        var prevMonthExpense = 0L
        val curMonthCategoryExpenses = mutableMapOf<Long, Long>()

        for (txItem in allTxWithDetails) {
            val tx = txItem.transaction
            if (accountId != null && tx.accountId != accountId) continue
            val txDate = tx.date

            // Update 6-month buckets
            for (idx in monthRanges.indices) {
                if (txDate in monthRanges[idx]) {
                    when (tx.type) {
                        TransactionType.INCOME -> monthIncomes[idx] = SafeMath.safeAdd(monthIncomes[idx], tx.amount)
                        TransactionType.EXPENSE -> monthExpenses[idx] = SafeMath.safeAdd(monthExpenses[idx], tx.amount)
                        else -> {}
                    }
                    break
                }
            }

            // Update current/previous month expense insights
            if (tx.type == TransactionType.EXPENSE) {
                if (txDate in curMonthRange) {
                    curMonthExpense = SafeMath.safeAdd(curMonthExpense, tx.amount)
                    val catId = tx.categoryId ?: 0L
                    curMonthCategoryExpenses[catId] = SafeMath.safeAdd(curMonthCategoryExpenses[catId] ?: 0L, tx.amount)
                } else if (txDate in prevMonthRange) {
                    prevMonthExpense = SafeMath.safeAdd(prevMonthExpense, tx.amount)
                }
            }
        }

        val sixMonthsTrends = monthsToInspect.mapIndexed { idx, (y, m) ->
            val mName = JalaliDate.MONTH_NAMES.getOrNull(m - 1) ?: "$m"
            MonthlyTrend(
                monthName = mName,
                year = y,
                month = m,
                income = monthIncomes[idx],
                expense = monthExpenses[idx]
            )
        }

        val diffPercent: Double? = if (prevMonthExpense > 0) {
            ((curMonthExpense.toDouble() - prevMonthExpense.toDouble()) / prevMonthExpense.toDouble()) * 100.0
        } else null

        val categoriesById = categoriesList.associateBy { it.id }
        val topCategoryEntry = curMonthCategoryExpenses.maxByOrNull { it.value }
        val topCategoryName = topCategoryEntry?.let { entry ->
            categoriesById[entry.key]?.name ?: "سایر"
        }
        val topCategoryPercent = if (curMonthExpense > 0L && topCategoryEntry != null) {
            ((topCategoryEntry.value.toDouble() / curMonthExpense.toDouble()) * 100.0).toFloat()
        } else 0f

        val insight = FinancialInsight(
            currentMonthExpense = curMonthExpense,
            lastMonthExpense = prevMonthExpense,
            expenseDiffPercent = diffPercent,
            isExpenseIncreased = curMonthExpense > prevMonthExpense,
            dailyAverageExpenseThisMonth = curMonthExpense / maxOf(1, todayJalali.day),
            topSpendingCategoryName = topCategoryName,
            topSpendingCategoryPercent = topCategoryPercent
        )

        // 2. Category Budget Progress (all amounts in base unit: Rial)
        val budgetProgressList = calculateCategoryBudgetProgress(
            categories = categoriesList,
            categoryExpenses = curMonthCategoryExpenses
        )

        ReportsUiState(
            selectedPeriod = period,
            customStartTimestamp = customStart,
            customEndTimestamp = customEnd,
            selectedAccountId = accountId,
            selectedCategoryIds = categoryIds,
            selectedType = filterType,
            chartType = chartType,
            selectedDayTimestamp = selectedDay,
            isFullscreen = isFullscreen,
            accounts = accountsList,
            categories = categoriesList,
            totalIncome = incomeSum,
            totalExpense = expenseSum,
            netBalance = SafeMath.safeSubtract(incomeSum, expenseSum),
            categorySummaries = summaries,
            monthlyTrends = sixMonthsTrends,
            budgetProgressList = budgetProgressList,
            financialInsight = insight,
            filteredTransactions = inRange,
            totalTransactionsCount = allTxWithDetails.size,
            currentStartTimestamp = effectiveStart,
            currentEndTimestamp = effectiveEnd,
            isLoading = false
        )
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReportsUiState(isLoading = true)
    )

    fun exportReportCsv(): String {
        return com.example.util.CsvExporter.generateTransactionsCsv(uiState.value.filteredTransactions)
    }

    fun updateCategoryBudget(categoryId: Long, budget: Long) {
        viewModelScope.launch {
            categoryRepository.updateBudget(categoryId, budget.coerceAtLeast(0L))
        }
    }

    fun applyFilters(
        period: DateFilterPeriod,
        customStart: Long?,
        customEnd: Long?,
        accountId: Long?,
        categoryIds: Set<Long>,
        type: TransactionType?
    ) {
        _selectedPeriod.value = period
        _customStartTimestamp.value = customStart
        _customEndTimestamp.value = customEnd
        _selectedAccountId.value = accountId
        _selectedCategoryIds.value = categoryIds
        _selectedType.value = type
        if (type == TransactionType.INCOME || type == TransactionType.EXPENSE) {
            _chartType.value = type
        }
    }

    fun resetFilters() {
        _selectedPeriod.value = DateFilterPeriod.ALL
        _selectedDayTimestamp.value = null
        _customStartTimestamp.value = null
        _customEndTimestamp.value = null
        _selectedAccountId.value = null
        _selectedCategoryIds.value = emptySet()
        _selectedType.value = null
        _chartType.value = TransactionType.EXPENSE
    }

    fun clearPeriodFilter() {
        _selectedPeriod.value = DateFilterPeriod.ALL
        _customStartTimestamp.value = null
        _customEndTimestamp.value = null
    }

    fun setChartType(type: TransactionType) {
        if (type != TransactionType.EXPENSE && type != TransactionType.INCOME) return
        _chartType.value = type
        if (_selectedType.value != null && _selectedType.value != type) {
            _selectedType.value = type
        }
    }

    fun setDayFilter(timestamp: Long) {
        _selectedDayTimestamp.value = timestamp
    }

    fun clearDayFilter() {
        _selectedDayTimestamp.value = null
    }

    fun setPeriod(period: DateFilterPeriod) {
        _selectedPeriod.value = period
    }

    fun setCustomDateRange(start: Long, end: Long) {
        _customStartTimestamp.value = start
        _customEndTimestamp.value = end
        _selectedPeriod.value = DateFilterPeriod.CUSTOM
    }

    fun setAccountFilter(accountId: Long?) {
        _selectedAccountId.value = accountId
    }

    fun setCategoryFilter(categoryIds: Set<Long>) {
        _selectedCategoryIds.value = categoryIds
    }

    fun setReportType(type: TransactionType?) {
        _selectedType.value = type
        if (type == TransactionType.INCOME || type == TransactionType.EXPENSE) {
            _chartType.value = type
        }
    }

    fun toggleFullscreen() {
        _isFullscreen.value = !_isFullscreen.value
    }

    fun setFullscreen(fullscreen: Boolean) {
        _isFullscreen.value = fullscreen
    }

    class Factory(
        private val transactionRepository: TransactionRepository,
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReportsViewModel(transactionRepository, accountRepository, categoryRepository) as T
        }
    }

    companion object {
        /**
         * Calculates monthly budget progress per category using Rials uniformly for both
         * [CategoryEntity.monthlyBudget] and [categoryExpenses], with zero implicit unit scaling.
         */
        fun calculateCategoryBudgetProgress(
            categories: List<CategoryEntity>,
            categoryExpenses: Map<Long, Long>
        ): List<CategoryBudgetProgress> {
            return categories.filter { it.monthlyBudget > 0L }.map { cat ->
                val spent = (categoryExpenses[cat.id] ?: 0L).coerceAtLeast(0L)
                val pct = (spent.toDouble() / cat.monthlyBudget.toDouble() * 100.0).toFloat()
                CategoryBudgetProgress(
                    category = cat,
                    spentThisMonth = spent,
                    budget = cat.monthlyBudget,
                    percentage = pct,
                    remaining = maxOf(0L, cat.monthlyBudget - spent),
                    isOverBudget = spent > cat.monthlyBudget
                )
            }
        }
    }
}
