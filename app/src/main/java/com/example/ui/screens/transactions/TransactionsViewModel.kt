package com.example.ui.screens.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.data.repository.TransactionRepository
import com.example.domain.transaction.DeletedTransactionSnapshot
import com.example.domain.validation.FinancialValidationException
import com.example.util.JalaliDate
import com.example.util.SafeMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

enum class DateFilterPeriod(val label: String) {
    TODAY("امروز"),
    WEEK("هفته"),
    MONTH("ماه"),
    ALL("همه"),
    CUSTOM("دلخواه")
}

enum class TransactionSortOrder(val label: String) {
    DATE_DESC("جدیدترین"),
    DATE_ASC("قدیمی‌ترین"),
    AMOUNT_DESC("بیشترین مبلغ"),
    AMOUNT_ASC("کمترین مبلغ")
}

data class TransactionsUiState(
    val selectedPeriod: DateFilterPeriod = DateFilterPeriod.ALL,
    val selectedDayTimestamp: Long? = null,
    val selectedSortOrder: TransactionSortOrder = TransactionSortOrder.DATE_DESC,
    val customStartTimestamp: Long? = null,
    val customEndTimestamp: Long? = null,
    val selectedType: TransactionType? = null, // null means ALL
    val selectedAccountId: Long? = null, // null means ALL ACCOUNTS
    val selectedCategoryIds: Set<Long> = emptySet(), // empty means ALL CATEGORIES
    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val isFullscreen: Boolean = false,
    val zoomLevel: Float = 1.0f,
    val accounts: List<AccountEntity> = emptyList(),
    val categories: List<CategoryEntity> = emptyList(),
    val rawFilteredTransactions: List<TransactionWithDetails> = emptyList(),
    val groupedTransactions: Map<String, List<TransactionWithDetails>> = emptyMap(),
    val totalTransactionsCount: Int = 0,
    val totalIncome: Long = 0L,
    val totalExpense: Long = 0L,
    val onlyBookmarked: Boolean = false,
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
            if (onlyBookmarked) count++
            return count
        }

    val hasActiveSearchOrFilters: Boolean
        get() = activeFilterCount > 0 || searchQuery.isNotBlank()
}

class TransactionsViewModel(
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val restoreTransactionAction: suspend (DeletedTransactionSnapshot) -> Long = { snapshot ->
        transactionRepository.restoreDeletedTransaction(snapshot)
    }
) : ViewModel() {

    private val _selectedPeriod = MutableStateFlow(DateFilterPeriod.ALL)
    private val _selectedSortOrder = MutableStateFlow(TransactionSortOrder.DATE_DESC)
    private val _selectedType = MutableStateFlow<TransactionType?>(null)
    private val _selectedAccountId = MutableStateFlow<Long?>(null)
    private val _selectedCategoryIds = MutableStateFlow<Set<Long>>(emptySet())
    private val _searchQuery = MutableStateFlow("")
    private val _isSearchActive = MutableStateFlow(false)
    private val _customStartTimestamp = MutableStateFlow<Long?>(null)
    private val _customEndTimestamp = MutableStateFlow<Long?>(null)
    private val _selectedDayTimestamp = MutableStateFlow<Long?>(null)
    private val _isFullscreen = MutableStateFlow(false)
    private val _zoomLevel = MutableStateFlow(1.0f)
    private val _onlyBookmarked = MutableStateFlow(false)

    sealed class TransactionActionEvent {
        data class Deleted(val snapshotId: String, val message: String = "تراکنش حذف شد") : TransactionActionEvent()
        data class Info(val message: String) : TransactionActionEvent()
        data class Error(
            val message: String,
            val retrySnapshotId: String? = null
        ) : TransactionActionEvent()
    }

    private val _actionEvents = MutableSharedFlow<TransactionActionEvent>(extraBufferCapacity = 8)
    val actionEvents: SharedFlow<TransactionActionEvent> = _actionEvents.asSharedFlow()

    private val deleteUndoMutex = Mutex()
    private val pendingUndoSnapshot = AtomicReference<DeletedTransactionSnapshot?>(null)
    private val restoredSnapshotIds = mutableSetOf<String>()

    val uiState: StateFlow<TransactionsUiState> = combine(
        transactionRepository.allTransactionsWithDetails,
        accountRepository.allAccounts,
        categoryRepository.allCategories,
        _selectedPeriod,
        _selectedSortOrder,
        _selectedType,
        _selectedAccountId,
        _selectedCategoryIds,
        _searchQuery,
        _isSearchActive,
        _customStartTimestamp,
        _customEndTimestamp,
        _isFullscreen,
        _zoomLevel,
        _selectedDayTimestamp,
        _onlyBookmarked
    ) { flows: Array<Any?> ->
        @Suppress("UNCHECKED_CAST")
        val transactions = flows[0] as List<TransactionWithDetails>
        @Suppress("UNCHECKED_CAST")
        val accountsList = flows[1] as List<AccountEntity>
        @Suppress("UNCHECKED_CAST")
        val categoriesList = flows[2] as List<CategoryEntity>
        val period = flows[3] as DateFilterPeriod
        val sortOrder = flows[4] as TransactionSortOrder
        @Suppress("UNCHECKED_CAST")
        val type = flows[5] as TransactionType?
        val accountId = flows[6] as Long?
        @Suppress("UNCHECKED_CAST")
        val categoryIds = flows[7] as Set<Long>
        val query = flows[8] as String
        val isSearch = flows[9] as Boolean
        val customStart = flows[10] as Long?
        val customEnd = flows[11] as Long?
        val isFullscreen = flows[12] as Boolean
        val zoom = flows[13] as Float
        val selectedDay = flows[14] as Long?
        val onlyBookmarked = flows[15] as Boolean

        val zoneId = ZoneId.systemDefault()
        val todayJalali = JalaliDate.today(zoneId)

        // Precompute loop-invariant date bounds and normalized search query once
        val periodStart: Long
        val periodEnd: Long
        when (period) {
            DateFilterPeriod.TODAY -> {
                periodStart = todayJalali.toStartOfDayTimestamp(zoneId)
                periodEnd = todayJalali.toEndOfDayTimestamp(zoneId)
            }
            DateFilterPeriod.WEEK -> {
                periodStart = todayJalali.toLocalDate().minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli()
                periodEnd = todayJalali.toEndOfDayTimestamp(zoneId)
            }
            DateFilterPeriod.MONTH -> {
                periodStart = JalaliDate.getStartOfCurrentMonth(zoneId)
                periodEnd = JalaliDate.getEndOfCurrentMonth(zoneId)
            }
            DateFilterPeriod.CUSTOM -> {
                val rawStart = customStart ?: 0L
                val rawEnd = customEnd ?: Long.MAX_VALUE
                if (rawStart <= rawEnd) {
                    periodStart = rawStart
                    periodEnd = rawEnd
                } else {
                    periodStart = rawEnd
                    periodEnd = rawStart
                }
            }
            DateFilterPeriod.ALL -> {
                periodStart = Long.MIN_VALUE
                periodEnd = Long.MAX_VALUE
            }
        }

        val selectedDayRange = selectedDay?.let { ts ->
            val dayJalali = JalaliDate.fromTimestamp(ts, zoneId)
            dayJalali.toStartOfDayTimestamp(zoneId)..dayJalali.toEndOfDayTimestamp(zoneId)
        }

        val cleanQuery = query.trim()
        val numericQuery = if (cleanQuery.isNotEmpty()) {
            cleanQuery.replace(",", "")
                .replace("،", "")
                .replace("۰", "0").replace("۱", "1").replace("۲", "2").replace("۳", "3").replace("۴", "4")
                .replace("۵", "5").replace("۶", "6").replace("۷", "7").replace("۸", "8").replace("۹", "9")
        } else ""
        val isNumericSearch = numericQuery.isNotEmpty() && numericQuery.all { it.isDigit() }

        val filtered = transactions.filter { tx ->
            val date = tx.transaction.date

            val matchesDate = if (selectedDayRange != null) {
                date in selectedDayRange
            } else {
                period == DateFilterPeriod.ALL || (date in periodStart..periodEnd)
            }
            val matchesType = type == null || tx.transaction.type == type
            val matchesAccount = accountId == null || tx.transaction.accountId == accountId || tx.transaction.toAccountId == accountId
            val matchesCategory = categoryIds.isEmpty() || (tx.transaction.categoryId != null && categoryIds.contains(tx.transaction.categoryId))
            val matchesBookmarked = !onlyBookmarked || tx.transaction.isBookmarked

            val matchesQuery = if (cleanQuery.isBlank()) {
                true
            } else {
                val matchesAmount = isNumericSearch && (
                    tx.transaction.amount.toString().contains(numericQuery) ||
                        (tx.transaction.amount / 10).toString().contains(numericQuery)
                    )
                (tx.transaction.note?.contains(cleanQuery, ignoreCase = true) == true) ||
                    (tx.categoryName?.contains(cleanQuery, ignoreCase = true) == true) ||
                    (tx.accountName?.contains(cleanQuery, ignoreCase = true) == true) ||
                    (tx.toAccountName?.contains(cleanQuery, ignoreCase = true) == true) ||
                    matchesAmount
            }

            matchesDate && matchesType && matchesAccount && matchesCategory && matchesQuery && matchesBookmarked
        }

        // Compute total income and expense for filtered list (transfers excluded)
        var incomeSum = 0L
        var expenseSum = 0L
        filtered.forEach { item ->
            when (item.transaction.type) {
                TransactionType.INCOME -> incomeSum = SafeMath.safeAdd(incomeSum, item.transaction.amount)
                TransactionType.EXPENSE -> expenseSum = SafeMath.safeAdd(expenseSum, item.transaction.amount)
                TransactionType.TRANSFER -> {}
            }
        }

        // Sort transactions according to selectedSortOrder
        val sorted = when (sortOrder) {
            TransactionSortOrder.DATE_DESC -> filtered.sortedByDescending { it.transaction.date }
            TransactionSortOrder.DATE_ASC -> filtered.sortedBy { it.transaction.date }
            TransactionSortOrder.AMOUNT_DESC -> filtered.sortedByDescending { it.transaction.amount }
            TransactionSortOrder.AMOUNT_ASC -> filtered.sortedBy { it.transaction.amount }
        }

        // Group by Jalali Date String or Sort criteria
        val grouped = if (sortOrder == TransactionSortOrder.AMOUNT_DESC || sortOrder == TransactionSortOrder.AMOUNT_ASC) {
            sorted.groupBy { "مرتب‌سازی: ${sortOrder.label}" }
        } else {
            sorted.groupBy { item ->
                val jalali = JalaliDate.fromTimestamp(item.transaction.date, zoneId)
                if (jalali == todayJalali) {
                    "امروز - ${jalali.format()}"
                } else {
                    jalali.format(includeDayName = true)
                }
            }
        }

        TransactionsUiState(
            selectedPeriod = period,
            selectedDayTimestamp = selectedDay,
            selectedSortOrder = sortOrder,
            customStartTimestamp = customStart,
            customEndTimestamp = customEnd,
            selectedType = type,
            selectedAccountId = accountId,
            selectedCategoryIds = categoryIds,
            searchQuery = query,
            isSearchActive = isSearch,
            isFullscreen = isFullscreen,
            zoomLevel = zoom,
            accounts = accountsList,
            categories = categoriesList,
            rawFilteredTransactions = sorted,
            groupedTransactions = grouped,
            totalTransactionsCount = transactions.size,
            totalIncome = incomeSum,
            totalExpense = expenseSum,
            onlyBookmarked = onlyBookmarked,
            isLoading = false
        )
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = TransactionsUiState(isLoading = true)
    )

    fun setSortOrder(order: TransactionSortOrder) {
        _selectedSortOrder.value = order
    }

    fun exportTransactionsCsv(): String {
        return com.example.util.CsvExporter.generateTransactionsCsv(uiState.value.rawFilteredTransactions)
    }

    fun applyFilters(
        period: DateFilterPeriod,
        customStart: Long?,
        customEnd: Long?,
        accountId: Long?,
        categoryIds: Set<Long>,
        type: TransactionType?,
        onlyBookmarked: Boolean = false
    ) {
        _selectedPeriod.value = period
        _customStartTimestamp.value = customStart
        _customEndTimestamp.value = customEnd
        _selectedAccountId.value = accountId
        _selectedCategoryIds.value = categoryIds
        _selectedType.value = type
        _onlyBookmarked.value = onlyBookmarked
    }

    fun resetFilters() {
        _selectedPeriod.value = DateFilterPeriod.ALL
        _selectedDayTimestamp.value = null
        _customStartTimestamp.value = null
        _customEndTimestamp.value = null
        _selectedAccountId.value = null
        _selectedCategoryIds.value = emptySet()
        _selectedType.value = null
        _onlyBookmarked.value = false
    }

    fun clearSearchAndFilters() {
        resetFilters()
        _searchQuery.value = ""
        _isSearchActive.value = false
    }

    fun toggleBookmark(transaction: TransactionEntity) {
        viewModelScope.launch {
            transactionRepository.updateBookmark(transaction.id, !transaction.isBookmarked)
        }
    }

    fun setOnlyBookmarked(only: Boolean) {
        _onlyBookmarked.value = only
    }

    fun toggleOnlyBookmarked() {
        _onlyBookmarked.value = !_onlyBookmarked.value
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

    fun setType(type: TransactionType?) {
        _selectedType.value = type
    }

    fun setAccountFilter(accountId: Long?) {
        _selectedAccountId.value = accountId
    }

    fun setCategoryFilter(categoryIds: Set<Long>) {
        _selectedCategoryIds.value = categoryIds
    }

    fun setZoomLevel(zoom: Float) {
        _zoomLevel.value = zoom.coerceIn(0.7f, 1.5f)
    }

    fun zoomIn() {
        setZoomLevel(_zoomLevel.value + 0.1f)
    }

    fun zoomOut() {
        setZoomLevel(_zoomLevel.value - 0.1f)
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSearchActive(active: Boolean) {
        _isSearchActive.value = active
        if (!active) {
            _searchQuery.value = ""
        }
    }

    fun toggleFullscreen() {
        _isFullscreen.value = !_isFullscreen.value
    }

    fun setFullscreen(fullscreen: Boolean) {
        _isFullscreen.value = fullscreen
    }

    fun deleteTransaction(transaction: TransactionEntity) {
        viewModelScope.launch {
            deleteTransactionSuspending(transaction)
        }
    }

    internal suspend fun deleteTransactionSuspending(transaction: TransactionEntity): DeletedTransactionSnapshot? {
        return deleteUndoMutex.withLock {
            try {
                val snapshot = transactionRepository.deleteTransactionWithSnapshot(transaction)
                if (snapshot != null) {
                    pendingUndoSnapshot.set(snapshot)
                    _actionEvents.tryEmit(TransactionActionEvent.Deleted(snapshot.snapshotId))
                } else {
                    _actionEvents.tryEmit(TransactionActionEvent.Error("تراکنش مورد نظر یافت نشد"))
                }
                snapshot
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("TransactionsVM", "Failed to delete transaction ${transaction.id}", e)
                _actionEvents.tryEmit(
                    TransactionActionEvent.Error(e.message ?: "خطا در حذف تراکنش")
                )
                null
            }
        }
    }

    internal fun hasPendingUndoSnapshot(snapshotId: String? = null): Boolean {
        val current = pendingUndoSnapshot.get() ?: return false
        return snapshotId == null || current.snapshotId == snapshotId
    }

    internal fun currentPendingUndoSnapshotId(): String? = pendingUndoSnapshot.get()?.snapshotId

    fun undoDelete(expectedSnapshotId: String? = null) {
        viewModelScope.launch {
            undoDeleteSuspending(expectedSnapshotId)
        }
    }

    /**
     * Restores the pending deleted transaction snapshot reliably:
     * - Serialized via [deleteUndoMutex] so concurrent calls never race or duplicate.
     * - Preserves [pendingUndoSnapshot] until restoration actually succeeds in the database.
     * - Consumes [pendingUndoSnapshot] and records its identity ONLY after successful restoration.
     * - On coroutine cancellation, leaves [pendingUndoSnapshot] intact for a subsequent attempt.
     * - On conflict errors ([FinancialValidationException], [DuplicateSmsTransactionException]),
     *   reports a clear explanation without destroying the snapshot or existing records and
     *   without offering a blind auto-retry action (`retrySnapshotId = null`).
     * - On transient/unexpected failures, keeps the snapshot retryable (`retrySnapshotId` set).
     */
    internal suspend fun undoDeleteSuspending(expectedSnapshotId: String? = null): Boolean {
        return deleteUndoMutex.withLock {
            val snapshot = pendingUndoSnapshot.get() ?: return@withLock false
            if (expectedSnapshotId != null && snapshot.snapshotId != expectedSnapshotId) {
                return@withLock false
            }
            if (snapshot.snapshotId in restoredSnapshotIds) {
                pendingUndoSnapshot.compareAndSet(snapshot, null)
                return@withLock false
            }

            try {
                restoreTransactionAction(snapshot)
                restoredSnapshotIds.add(snapshot.snapshotId)
                pendingUndoSnapshot.compareAndSet(snapshot, null)
                _actionEvents.tryEmit(TransactionActionEvent.Info("تراکنش با موفقیت بازگردانی شد"))
                true
            } catch (e: CancellationException) {
                // Keep pendingUndoSnapshot intact so cancellation never loses user undo state
                throw e
            } catch (e: DuplicateSmsTransactionException) {
                android.util.Log.w("TransactionsVM", "Undo blocked by SMS conflict for ${snapshot.snapshotId}", e)
                _actionEvents.tryEmit(
                    TransactionActionEvent.Error(
                        message = e.message ?: "بازگردانی به دلیل ثبت مجدد این پیامک ممکن نیست",
                        retrySnapshotId = null
                    )
                )
                false
            } catch (e: FinancialValidationException) {
                android.util.Log.w("TransactionsVM", "Undo blocked by validation conflict for ${snapshot.snapshotId}", e)
                _actionEvents.tryEmit(
                    TransactionActionEvent.Error(
                        message = e.message ?: "بازگردانی به دلیل تداخل با داده‌های فعلی ممکن نیست",
                        retrySnapshotId = null
                    )
                )
                false
            } catch (e: Exception) {
                android.util.Log.e("TransactionsVM", "Failed to undo transaction delete", e)
                _actionEvents.tryEmit(
                    TransactionActionEvent.Error(
                        message = e.message ?: "بازگردانی تراکنش ناموفق بود؛ می‌توانید دوباره تلاش کنید",
                        retrySnapshotId = snapshot.snapshotId
                    )
                )
                false
            }
        }
    }

    class Factory(
        private val transactionRepository: TransactionRepository,
        private val accountRepository: AccountRepository,
        private val categoryRepository: CategoryRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return TransactionsViewModel(transactionRepository, accountRepository, categoryRepository) as T
        }
    }
}
