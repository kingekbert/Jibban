package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.RecurringDao
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.RecurringWithDetails
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import com.example.domain.validation.TransactionValidator
import com.example.util.JalaliDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.time.ZoneId

data class RecurringBatchExecutionResult(
    val executedTransactionIds: List<Long> = emptyList(),
    val skippedDuplicateCount: Int = 0,
    val reachedPeriodCap: Boolean = false
)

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
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val normalized = validateAndNormalizeForSave(recurring, existing = null)
                    val id = recurringDao.insert(normalized)
                    if (id <= 0L) {
                        throw IllegalStateException("خطا در ثبت تراکنش دوره‌ای")
                    }
                    id
                }
            }
        }

    suspend fun update(recurring: RecurringTransactionEntity) =
        withContext(Dispatchers.IO) {
            if (recurring.id <= 0L) {
                throw FinancialValidationException("شناسه تراکنش دوره‌ای برای ویرایش معتبر نیست")
            }
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val existing = recurringDao.getByIdSync(recurring.id)
                        ?: throw FinancialValidationException("تراکنش دوره‌ای مورد نظر برای ویرایش یافت نشد")
                    val normalized = validateAndNormalizeForSave(recurring, existing = existing)
                    recurringDao.update(normalized)
                }
            }
        }

    suspend fun delete(recurring: RecurringTransactionEntity) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    recurringDao.delete(recurring)
                }
            }
        }

    suspend fun deleteById(id: Long) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    recurringDao.deleteById(id)
                }
            }
        }

    suspend fun executeRecurring(
        recurring: RecurringTransactionEntity,
        transactionRepository: TransactionRepository
    ): Long = withContext(Dispatchers.IO) {
        try {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    executeRecurringInternal(
                        recurringId = recurring.id,
                        expectedDueDate = recurring.nextDueDate,
                        transactionRepository = transactionRepository
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e(
                "RecurringRepo",
                "Error executing recurring transaction ${recurring.id}: ${recurring.title}",
                e
            )
            throw e
        }
    }

    /**
     * Sequentially executes all overdue occurrences (`nextDueDate <= asOfTimestamp`) of a single
     * recurring plan without skipping any missed period and without ever duplicating an already
     * executed due date. Stops immediately if the plan becomes inactive, completes its installments,
     * or hits [maxPeriodsPerRun].
     */
    suspend fun executeDueOccurrences(
        recurringId: Long,
        transactionRepository: TransactionRepository,
        asOfTimestamp: Long = System.currentTimeMillis(),
        maxPeriodsPerRun: Int = 24
    ): RecurringBatchExecutionResult = withContext(Dispatchers.IO) {
        if (recurringId <= 0L) {
            throw FinancialValidationException("شناسه تراکنش دوره‌ای معتبر نیست")
        }
        if (maxPeriodsPerRun <= 0) {
            throw FinancialValidationException("حداکثر تعداد دوره‌های اجرا باید بزرگتر از صفر باشد")
        }

        val executedIds = mutableListOf<Long>()
        var skippedDuplicates = 0
        var reachedCap = false

        FinancialWriteLock.withWriteLock {
            database.withTransaction {
                var iterations = 0
                while (iterations < maxPeriodsPerRun) {
                    val current = database.recurringDao().getByIdSync(recurringId)
                        ?: throw FinancialValidationException("تراکنش دوره‌ای مورد نظر یافت نشد")
                    if (!current.isActive) break
                    if (current.isInstallment &&
                        current.totalInstallments != null &&
                        current.paidInstallments >= current.totalInstallments
                    ) {
                        database.recurringDao().updateExecution(
                            id = current.id,
                            nextDueDate = current.nextDueDate,
                            lastExecutedDate = current.lastExecutedDate ?: System.currentTimeMillis(),
                            paidInstallments = current.paidInstallments,
                            isActive = false
                        )
                        break
                    }
                    if (current.nextDueDate > asOfTimestamp) break

                    val txId = executeRecurringInternal(
                        recurringId = current.id,
                        expectedDueDate = current.nextDueDate,
                        transactionRepository = transactionRepository
                    )
                    if (txId > 0L) {
                        executedIds.add(txId)
                    } else if (txId == -1L) {
                        skippedDuplicates++
                        break
                    }
                    iterations++
                }

                if (iterations >= maxPeriodsPerRun) {
                    val remaining = database.recurringDao().getByIdSync(recurringId)
                    if (remaining != null && remaining.isActive && remaining.nextDueDate <= asOfTimestamp) {
                        reachedCap = true
                    }
                }
            }
        }

        RecurringBatchExecutionResult(
            executedTransactionIds = executedIds,
            skippedDuplicateCount = skippedDuplicates,
            reachedPeriodCap = reachedCap
        )
    }

    private suspend fun executeRecurringInternal(
        recurringId: Long,
        expectedDueDate: Long?,
        transactionRepository: TransactionRepository
    ): Long {
        // Always reload authoritative state from DB inside the write lock + Room transaction
        val currentRecurring = database.recurringDao().getByIdSync(recurringId)
            ?: throw FinancialValidationException("تراکنش دوره‌ای مورد نظر یافت نشد")

        // Never execute an inactive recurring plan (whether normal recurring or installment)
        if (!currentRecurring.isActive) {
            throw FinancialValidationException("این تراکنش دوره‌ای غیرفعال است و قابل اجرا نیست")
        }

        // Guard completed installments even if legacy DB row still had isActive = true
        if (currentRecurring.isInstallment &&
            currentRecurring.totalInstallments != null &&
            currentRecurring.paidInstallments >= currentRecurring.totalInstallments
        ) {
            throw FinancialValidationException("تمام اقساط این مورد قبلاً پرداخت شده است")
        }

        // Optimistic concurrency & idempotency guard: if a prior or concurrent execution already
        // advanced nextDueDate past the caller's snapshot, do NOT execute the next cycle accidentally.
        if (expectedDueDate != null && currentRecurring.nextDueDate != expectedDueDate) {
            return -1L
        }

        if (currentRecurring.nextDueDate <= 0L) {
            throw FinancialValidationException("تاریخ سررسید تراکنش دوره‌ای معتبر نیست")
        }

        // Prevent duplicate execution atomically inside the transaction
        val existingCount = database.transactionDao()
            .countByRecurringAndDate(currentRecurring.id, currentRecurring.nextDueDate)
        if (existingCount > 0) {
            return -1L
        }

        if (currentRecurring.amount <= 0L) {
            throw FinancialValidationException("مبلغ تراکنش دوره‌ای باید بزرگتر از صفر باشد")
        }

        val accountDao = database.accountDao()
        val primaryAccount = accountDao.getAccountById(currentRecurring.accountId)
            ?: throw FinancialValidationException(
                "حساب مبدأ این تراکنش دوره‌ای وجود ندارد؛ ابتدا حساب معتبر را انتخاب کنید"
            )

        val resolvedToAccountId = if (currentRecurring.type == TransactionType.TRANSFER) {
            val destId = currentRecurring.toAccountId
                ?: throw FinancialValidationException("حساب مقصد برای انتقال دوره‌ای مشخص نشده است")
            val destAccount = accountDao.getAccountById(destId)
                ?: throw FinancialValidationException("حساب مقصد انتقال دوره‌ای وجود ندارد")
            if (destAccount.id == primaryAccount.id) {
                throw FinancialValidationException("حساب مبدأ و مقصد انتقال دوره‌ای نمی‌توانند یکسان باشند")
            }
            destAccount.id
        } else {
            null
        }

        val resolvedCategoryId = if (currentRecurring.type == TransactionType.TRANSFER) {
            null
        } else if (currentRecurring.categoryId != null) {
            val cat = database.categoryDao().getCategoryById(currentRecurring.categoryId)
                ?: throw FinancialValidationException("دسته‌بندی انتخاب‌شده برای تراکنش دوره‌ای وجود ندارد")
            if (!TransactionValidator.isCategoryCompatible(currentRecurring.type, cat.type)) {
                throw FinancialValidationException(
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

        val newPaidCount = currentRecurring.paidInstallments + 1
        val shouldDeactivate = currentRecurring.isInstallment &&
            currentRecurring.totalInstallments != null &&
            newPaidCount >= currentRecurring.totalInstallments

        val effectiveAnchorDay = currentRecurring.anchorDay
            ?: JalaliDate.fromTimestamp(currentRecurring.nextDueDate).day
        val nextDue = calculateNextDueDate(
            currentDueDate = currentRecurring.nextDueDate,
            period = currentRecurring.period,
            anchorDay = effectiveAnchorDay
        )

        database.recurringDao().updateExecution(
            id = currentRecurring.id,
            nextDueDate = nextDue,
            lastExecutedDate = now,
            paidInstallments = newPaidCount,
            isActive = !shouldDeactivate
        )

        return txId
    }

    private suspend fun validateAndNormalizeForSave(
        recurring: RecurringTransactionEntity,
        existing: RecurringTransactionEntity?
    ): RecurringTransactionEntity {
        val cleanTitle = recurring.title.trim()
        if (cleanTitle.isBlank()) {
            throw FinancialValidationException("عنوان تراکنش دوره‌ای نمی‌تواند خالی باشد")
        }
        if (recurring.amount <= 0L) {
            throw FinancialValidationException("مبلغ تراکنش دوره‌ای باید بزرگتر از صفر باشد")
        }
        if (recurring.startDate <= 0L) {
            throw FinancialValidationException("تاریخ شروع تراکنش دوره‌ای معتبر نیست")
        }
        if (recurring.nextDueDate <= 0L) {
            throw FinancialValidationException("تاریخ سررسید تراکنش دوره‌ای معتبر نیست")
        }
        if (recurring.accountId <= 0L) {
            throw FinancialValidationException("حساب مبدأ معتبر انتخاب نشده است")
        }

        val accountDao = database.accountDao()
        if (accountDao.getAccountById(recurring.accountId) == null) {
            throw FinancialValidationException("حساب مبدأ انتخاب‌شده وجود ندارد")
        }

        val normalizedToAccountId: Long?
        val normalizedCategoryId: Long?

        if (recurring.type == TransactionType.TRANSFER) {
            val destId = recurring.toAccountId
            if (destId == null || destId <= 0L) {
                throw FinancialValidationException("حساب مقصد برای انتقال دوره‌ای انتخاب نشده است")
            }
            if (destId == recurring.accountId) {
                throw FinancialValidationException("حساب مبدأ و مقصد انتقال دوره‌ای نمی‌توانند یکسان باشند")
            }
            if (accountDao.getAccountById(destId) == null) {
                throw FinancialValidationException("حساب مقصد انتخاب‌شده وجود ندارد")
            }
            if (recurring.categoryId != null) {
                throw FinancialValidationException("انتقال دوره‌ای نباید دارای دسته‌بندی باشد")
            }
            normalizedToAccountId = destId
            normalizedCategoryId = null
        } else {
            if (recurring.toAccountId != null) {
                throw FinancialValidationException("تراکنش دوره‌ای عادی نباید دارای حساب مقصد باشد")
            }
            val catId = recurring.categoryId
            if (catId != null) {
                if (catId <= 0L) {
                    throw FinancialValidationException("شناسه دسته‌بندی معتبر نیست")
                }
                val cat = database.categoryDao().getCategoryById(catId)
                    ?: throw FinancialValidationException("دسته‌بندی انتخاب‌شده وجود ندارد")
                if (!TransactionValidator.isCategoryCompatible(recurring.type, cat.type)) {
                    throw FinancialValidationException("دسته‌بندی «${cat.name}» با نوع تراکنش دوره‌ای سازگار نیست")
                }
            }
            normalizedToAccountId = null
            normalizedCategoryId = catId
        }

        if (recurring.paidInstallments < 0) {
            throw FinancialValidationException("تعداد اقساط پرداخت‌شده نمی‌تواند منفی باشد")
        }

        var normalizedActive = recurring.isActive
        val normalizedTotalInstallments: Int?
        if (recurring.isInstallment) {
            val total = recurring.totalInstallments
            if (total != null && total <= 0) {
                throw FinancialValidationException("تعداد کل اقساط باید بزرگتر از صفر باشد")
            }
            if (total != null && recurring.paidInstallments > total) {
                throw FinancialValidationException(
                    "تعداد کل اقساط نمی‌تواند کمتر از اقساط پرداخت‌شده (${recurring.paidInstallments}) باشد"
                )
            }
            if (total != null && recurring.paidInstallments >= total) {
                // Reject explicitly trying to reactivate an already-completed installment plan
                if (existing != null && !existing.isActive && recurring.isActive) {
                    throw FinancialValidationException(
                        "تمام اقساط این مورد پرداخت شده است؛ برای فعال‌سازی مجدد، تعداد کل اقساط را افزایش دهید"
                    )
                }
                normalizedActive = false
            }
            normalizedTotalInstallments = total
        } else {
            normalizedTotalInstallments = null
        }

        val rawAnchorDay = recurring.anchorDay
        if (rawAnchorDay != null && rawAnchorDay !in 1..31) {
            throw FinancialValidationException("روز مبنای تکرار معتبر نیست")
        }
        val normalizedAnchorDay = when {
            existing == null -> rawAnchorDay ?: JalaliDate.fromTimestamp(recurring.nextDueDate).day
            recurring.nextDueDate != existing.nextDueDate -> JalaliDate.fromTimestamp(recurring.nextDueDate).day
            else -> rawAnchorDay ?: existing.anchorDay ?: JalaliDate.fromTimestamp(recurring.nextDueDate).day
        }

        return recurring.copy(
            title = cleanTitle,
            toAccountId = normalizedToAccountId,
            categoryId = normalizedCategoryId,
            totalInstallments = normalizedTotalInstallments,
            isActive = normalizedActive,
            note = recurring.note?.trim()?.ifBlank { null },
            anchorDay = normalizedAnchorDay
        )
    }

    companion object {
        /**
         * Computes the next due date timestamp using timezone/DST-safe calendar arithmetic.
         *
         * When [anchorDay] is supplied (e.g., 31st of a month or 30th of Esfand in a leap year),
         * [RecurrencePeriod.MONTHLY] and [RecurrencePeriod.YEARLY] preserve the anchor day across
         * shorter months/non-leap years instead of permanently drifting downward (31 -> 30 -> 29).
         */
        fun calculateNextDueDate(
            currentDueDate: Long,
            period: RecurrencePeriod,
            anchorDay: Int? = null,
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Long {
            val baseDate = if (currentDueDate > 0L) currentDueDate else System.currentTimeMillis()
            val jalali = JalaliDate.fromTimestamp(baseDate, zoneId)
            val preferredDay = (anchorDay ?: jalali.day).coerceIn(1, 31)

            return when (period) {
                RecurrencePeriod.DAILY -> {
                    val localDate = jalali.toLocalDate().plusDays(1)
                    localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
                }
                RecurrencePeriod.WEEKLY -> {
                    val localDate = jalali.toLocalDate().plusWeeks(1)
                    localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
                }
                RecurrencePeriod.MONTHLY -> {
                    var nextYear = jalali.year
                    var nextMonth = jalali.month + 1
                    if (nextMonth > 12) {
                        nextYear += 1
                        nextMonth = 1
                    }
                    val maxDays = JalaliDate.getJalaliMonthLength(nextYear, nextMonth)
                    val nextDay = preferredDay.coerceAtMost(maxDays)
                    JalaliDate(nextYear, nextMonth, nextDay).toStartOfDayTimestamp(zoneId)
                }
                RecurrencePeriod.YEARLY -> {
                    val nextYear = jalali.year + 1
                    val maxDays = JalaliDate.getJalaliMonthLength(nextYear, jalali.month)
                    val nextDay = preferredDay.coerceAtMost(maxDays)
                    JalaliDate(nextYear, jalali.month, nextDay).toStartOfDayTimestamp(zoneId)
                }
            }
        }
    }
}
