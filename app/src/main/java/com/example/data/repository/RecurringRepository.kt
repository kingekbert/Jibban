package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.RecurringDao
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.relation.RecurringWithDetails
import com.example.util.JalaliDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.time.ZoneId

class RecurringRepository(
    private val recurringDao: RecurringDao,
    private val database: FinTrackDatabase
) {
    fun getAll(): Flow<List<RecurringWithDetails>> =
        recurringDao.getAll().flowOn(Dispatchers.IO)

    fun getAllActive(): Flow<List<RecurringWithDetails>> =
        recurringDao.getAllActive().flowOn(Dispatchers.IO)

    fun getDueBefore(timestamp: Long): Flow<List<RecurringWithDetails>> =
        recurringDao.getDueBefore(timestamp).flowOn(Dispatchers.IO)

    fun getById(id: Long): Flow<RecurringTransactionEntity?> =
        recurringDao.getById(id).flowOn(Dispatchers.IO)

    suspend fun insert(recurring: RecurringTransactionEntity): Long =
        withContext(Dispatchers.IO) {
            recurringDao.insert(recurring)
        }

    suspend fun update(recurring: RecurringTransactionEntity) =
        withContext(Dispatchers.IO) {
            recurringDao.update(recurring)
        }

    suspend fun delete(recurring: RecurringTransactionEntity) =
        withContext(Dispatchers.IO) {
            recurringDao.delete(recurring)
        }

    suspend fun deleteById(id: Long) =
        withContext(Dispatchers.IO) {
            recurringDao.deleteById(id)
        }

    suspend fun executeRecurring(
        recurring: RecurringTransactionEntity,
        transactionRepository: TransactionRepository
    ): Long = withContext(Dispatchers.IO) {
        try {
            com.example.domain.validation.FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    // Fetch fresh recurring state from DB inside transaction
                    val currentRecurring = database.recurringDao().getByIdSync(recurring.id) ?: recurring
                    if (!currentRecurring.isActive && currentRecurring.isInstallment) {
                        return@withTransaction -1L
                    }

                    // Optimistic concurrency & idempotency guard: if a previous execution already
                    // advanced nextDueDate past the caller's snapshot, do not execute the next cycle!
                    if (currentRecurring.nextDueDate != recurring.nextDueDate) {
                        return@withTransaction -1L
                    }

                    // Prevent duplicate execution atomically inside the transaction
                    val existingCount = database.transactionDao()
                        .countByRecurringAndDate(currentRecurring.id, currentRecurring.nextDueDate)
                    if (existingCount > 0) {
                        return@withTransaction -1L
                    }

                    if (currentRecurring.amount <= 0L) {
                        throw com.example.domain.validation.FinancialValidationException(
                            "مبلغ تراکنش دوره‌ای باید بزرگتر از صفر باشد"
                        )
                    }

                    val accountDao = database.accountDao()
                    val primaryAccount = accountDao.getAccountById(currentRecurring.accountId)
                        ?: throw com.example.domain.validation.FinancialValidationException(
                            "حساب مبدأ این تراکنش دوره‌ای وجود ندارد؛ ابتدا حساب معتبر را انتخاب کنید"
                        )

                    val resolvedToAccountId = if (currentRecurring.type == com.example.data.local.entity.TransactionType.TRANSFER) {
                        val destId = currentRecurring.toAccountId
                            ?: throw com.example.domain.validation.FinancialValidationException(
                                "حساب مقصد برای انتقال دوره‌ای مشخص نشده است"
                            )
                        val destAccount = accountDao.getAccountById(destId)
                            ?: throw com.example.domain.validation.FinancialValidationException(
                                "حساب مقصد انتقال دوره‌ای وجود ندارد"
                            )
                        if (destAccount.id == primaryAccount.id) {
                            throw com.example.domain.validation.FinancialValidationException(
                                "حساب مبدأ و مقصد انتقال دوره‌ای نمی‌توانند یکسان باشند"
                            )
                        }
                        destAccount.id
                    } else {
                        null
                    }

                    val resolvedCategoryId = if (currentRecurring.type == com.example.data.local.entity.TransactionType.TRANSFER) {
                        null
                    } else if (currentRecurring.categoryId != null) {
                        val cat = database.categoryDao().getCategoryById(currentRecurring.categoryId)
                            ?: throw com.example.domain.validation.FinancialValidationException(
                                "دسته‌بندی انتخاب‌شده برای تراکنش دوره‌ای وجود ندارد"
                            )
                        if (!com.example.domain.validation.TransactionValidator.isCategoryCompatible(currentRecurring.type, cat.type)) {
                            throw com.example.domain.validation.FinancialValidationException(
                                "دسته‌بندی «${cat.name}» با نوع تراکنش دوره‌ای سازگار نیست"
                            )
                        }
                        cat.id
                    } else {
                        null
                    }

                    val now = System.currentTimeMillis()
                    val installmentPrefix = if (currentRecurring.isInstallment) {
                        val totalStr = currentRecurring.totalInstallments?.toString() ?: "نامشخص"
                        "قسط ${currentRecurring.paidInstallments + 1} از $totalStr: "
                    } else {
                        "تراکنش دوره‌ای: "
                    }
                    val noteText = (currentRecurring.note ?: "").trim()
                    val finalNote = if (noteText.isNotEmpty()) {
                        "$installmentPrefix${currentRecurring.title} - $noteText"
                    } else {
                        "$installmentPrefix${currentRecurring.title}"
                    }

                    val tx = TransactionEntity(
                        type = currentRecurring.type,
                        amount = currentRecurring.amount,
                        accountId = primaryAccount.id,
                        toAccountId = resolvedToAccountId,
                        categoryId = resolvedCategoryId,
                        date = now,
                        note = finalNote,
                        recurringId = currentRecurring.id,
                        executedForDate = currentRecurring.nextDueDate
                    )
                    val txId = transactionRepository.insert(tx)

                    // Calculate next state
                    val newPaidCount = currentRecurring.paidInstallments + 1
                    val shouldDeactivate = currentRecurring.isInstallment &&
                        currentRecurring.totalInstallments != null &&
                        newPaidCount >= currentRecurring.totalInstallments

                    val nextDue = calculateNextDueDate(currentRecurring.nextDueDate, currentRecurring.period)

                    database.recurringDao().updateExecution(
                        id = currentRecurring.id,
                        nextDueDate = nextDue,
                        lastExecutedDate = now,
                        paidInstallments = newPaidCount,
                        isActive = !shouldDeactivate
                    )

                    txId
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("RecurringRepo", "Error executing recurring transaction ${recurring.id}: ${recurring.title}", e)
            throw e
        }
    }

    companion object {
        fun calculateNextDueDate(currentDueDate: Long, period: RecurrencePeriod): Long {
            return try {
                val baseDate = if (currentDueDate > 0) currentDueDate else System.currentTimeMillis()
                val jalali = JalaliDate.fromTimestamp(baseDate)
                when (period) {
                    RecurrencePeriod.DAILY -> {
                        val localDate = jalali.toLocalDate().plusDays(1)
                        localDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }
                    RecurrencePeriod.WEEKLY -> {
                        val localDate = jalali.toLocalDate().plusWeeks(1)
                        localDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }
                    RecurrencePeriod.MONTHLY -> {
                        var nextYear = jalali.year
                        var nextMonth = jalali.month + 1
                        if (nextMonth > 12) {
                            nextYear += 1
                            nextMonth = 1
                        }
                        val maxDays = JalaliDate.getJalaliMonthLength(nextYear, nextMonth)
                        val nextDay = jalali.day.coerceAtMost(maxDays)
                        JalaliDate(nextYear, nextMonth, nextDay).toStartOfDayTimestamp()
                    }
                    RecurrencePeriod.YEARLY -> {
                        val nextYear = jalali.year + 1
                        val maxDays = JalaliDate.getJalaliMonthLength(nextYear, jalali.month)
                        val nextDay = jalali.day.coerceAtMost(maxDays)
                        JalaliDate(nextYear, jalali.month, nextDay).toStartOfDayTimestamp()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("RecurringRepo", "Error calculating next due date for $currentDueDate, period: $period", e)
                val fallbackMillis = when (period) {
                    RecurrencePeriod.DAILY -> 86400000L
                    RecurrencePeriod.WEEKLY -> 7 * 86400000L
                    RecurrencePeriod.MONTHLY -> 30 * 86400000L
                    RecurrencePeriod.YEARLY -> 365 * 86400000L
                }
                (if (currentDueDate > 0) currentDueDate else System.currentTimeMillis()) + fallbackMillis
            }
        }
    }
}
