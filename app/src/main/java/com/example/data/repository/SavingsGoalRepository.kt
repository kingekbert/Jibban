package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.SavingsGoalDao
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.SavingsGoalEntryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.SavingsGoalWithDetails
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class SavingsGoalRepository(
    private val savingsGoalDao: SavingsGoalDao,
    private val database: FinTrackDatabase
) {
    fun getAll(): Flow<List<SavingsGoalWithDetails>> =
        savingsGoalDao.getAll().flowOn(Dispatchers.IO)

    fun getById(id: Long): Flow<SavingsGoalWithDetails?> =
        savingsGoalDao.getById(id).flowOn(Dispatchers.IO)

    fun getEntriesForGoal(goalId: Long): Flow<List<SavingsGoalEntryEntity>> =
        savingsGoalDao.getEntriesForGoal(goalId).flowOn(Dispatchers.IO)

    suspend fun insert(goal: SavingsGoalEntity): Long = insertGoal(goal, initialAmount = 0L)

    suspend fun insertGoal(goal: SavingsGoalEntity, initialAmount: Long = 0L): Long =
        withContext(Dispatchers.IO) {
            validateGoalFields(goal)
            if (initialAmount < 0L) {
                throw FinancialValidationException("مبلغ پس‌انداز اولیه نمی‌تواند منفی باشد")
            }

            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val normalizedGoal = goal.copy(
                        title = goal.title.trim(),
                        note = goal.note?.trim()?.ifBlank { null },
                        isCompleted = false
                    )
                    val goalId = savingsGoalDao.insert(normalizedGoal)
                    if (goalId <= 0L) {
                        throw IllegalStateException("خطا در ثبت هدف پس‌انداز")
                    }
                    if (initialAmount > 0L) {
                        val entry = SavingsGoalEntryEntity(
                            goalId = goalId,
                            transactionId = null,
                            amount = initialAmount,
                            type = SavingsEntryType.DEPOSIT,
                            date = System.currentTimeMillis()
                        )
                        val entryId = savingsGoalDao.insertEntry(entry)
                        if (entryId <= 0L) {
                            throw IllegalStateException("خطا در ثبت مبلغ اولیه پس‌انداز")
                        }
                    }
                    recomputeCompletionInternal(goalId, normalizedGoal.targetAmount)
                    goalId
                }
            }
        }

    suspend fun update(goal: SavingsGoalEntity) =
        withContext(Dispatchers.IO) {
            if (goal.id <= 0L) {
                throw FinancialValidationException("شناسه هدف پس‌انداز برای ویرایش معتبر نیست")
            }
            validateGoalFields(goal)

            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val existing = savingsGoalDao.getGoalByIdSync(goal.id)
                        ?: throw FinancialValidationException("هدف پس‌انداز مورد نظر برای ویرایش یافت نشد")

                    val currentNetBalance = savingsGoalDao.getNetAmountForGoal(existing.id)
                    if (currentNetBalance < 0L) {
                        throw FinancialValidationException("موجودی محاسبه‌شده هدف پس‌انداز نامعتبر است")
                    }
                    val computedCompleted = currentNetBalance >= goal.targetAmount
                    savingsGoalDao.update(
                        goal.copy(
                            title = goal.title.trim(),
                            note = goal.note?.trim()?.ifBlank { null },
                            isCompleted = computedCompleted
                        )
                    )
                }
            }
        }

    suspend fun delete(goal: SavingsGoalEntity) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    savingsGoalDao.delete(goal)
                }
            }
        }

    suspend fun deleteById(id: Long) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    savingsGoalDao.deleteById(id)
                }
            }
        }

    suspend fun restoreGoalWithEntries(
        goal: SavingsGoalEntity,
        entries: List<SavingsGoalEntryEntity>
    ) = withContext(Dispatchers.IO) {
        validateGoalFields(goal)

        FinancialWriteLock.withWriteLock {
            database.withTransaction {
                if (goal.id > 0L && savingsGoalDao.getGoalByIdSync(goal.id) != null) {
                    throw FinancialValidationException("این هدف پس‌انداز قبلاً بازگردانی شده است")
                }

                // Only restore entries with valid positive amounts and still-existing linked transactions
                val txDao = database.transactionDao()
                val validEntries = entries.filter { entry ->
                    if (entry.amount <= 0L) return@filter false
                    val txId = entry.transactionId
                    txId == null || txDao.getByIdSync(txId) != null
                }

                val restoredNet = validEntries.sumOf { entry ->
                    if (entry.type == SavingsEntryType.DEPOSIT) entry.amount else -entry.amount
                }
                if (restoredNet < 0L) {
                    throw FinancialValidationException(
                        "بازگردانی این هدف به دلیل حذف برخی تراکنش‌های واریز مرتبط امکان‌پذیر نیست (موجودی منفی می‌شود)"
                    )
                }

                val restoredId = savingsGoalDao.insert(
                    goal.copy(
                        title = goal.title.trim(),
                        note = goal.note?.trim()?.ifBlank { null },
                        isCompleted = false
                    )
                )
                if (restoredId <= 0L) {
                    throw IllegalStateException("خطا در بازگردانی هدف پس‌انداز")
                }

                validEntries.forEach { entry ->
                    val entryId = savingsGoalDao.insertEntry(entry.copy(id = 0L, goalId = restoredId))
                    if (entryId <= 0L) {
                        throw IllegalStateException("خطا در بازگردانی تاریخچه هدف پس‌انداز")
                    }
                }

                recomputeCompletionInternal(restoredId, goal.targetAmount)
            }
        }
    }

    suspend fun deposit(
        goalId: Long,
        amount: Long,
        accountId: Long,
        transactionRepository: TransactionRepository
    ) = withContext(Dispatchers.IO) {
        if (goalId <= 0L) {
            throw FinancialValidationException("هدف پس‌انداز معتبر نیست")
        }
        if (amount <= 0L) {
            throw FinancialValidationException("مبلغ واریز به پس‌انداز باید بزرگتر از صفر باشد")
        }
        if (accountId <= 0L) {
            throw FinancialValidationException("حساب معتبر انتخاب نشده است")
        }

        FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val goal = savingsGoalDao.getGoalByIdSync(goalId)
                    ?: throw FinancialValidationException("هدف پس‌انداز یافت نشد")
                if (database.accountDao().getAccountById(accountId) == null) {
                    throw FinancialValidationException("حساب بانکی انتخاب‌شده وجود ندارد")
                }

                val now = System.currentTimeMillis()

                // 1. Register expense transaction from selected account
                val tx = TransactionEntity(
                    type = TransactionType.EXPENSE,
                    amount = amount,
                    accountId = accountId,
                    toAccountId = null,
                    categoryId = null,
                    date = now,
                    note = "واریز به پس‌انداز: ${goal.title}"
                )
                val txId = transactionRepository.insert(tx)

                // 2. Register entry linked to this transaction atomically
                val entry = SavingsGoalEntryEntity(
                    goalId = goalId,
                    transactionId = txId,
                    amount = amount,
                    type = SavingsEntryType.DEPOSIT,
                    date = now
                )
                val entryId = savingsGoalDao.insertEntry(entry)
                if (entryId <= 0L) {
                    throw IllegalStateException("خطا در ثبت رکورد واریز به پس‌انداز")
                }

                // 3. Recompute exact completion state from DB entries (no clamping)
                recomputeCompletionInternal(goalId, goal.targetAmount)
            }
        }
    }

    suspend fun withdraw(
        goalId: Long,
        amount: Long,
        accountId: Long,
        transactionRepository: TransactionRepository
    ) = withContext(Dispatchers.IO) {
        if (goalId <= 0L) {
            throw FinancialValidationException("هدف پس‌انداز معتبر نیست")
        }
        if (amount <= 0L) {
            throw FinancialValidationException("مبلغ برداشت از پس‌انداز باید بزرگتر از صفر باشد")
        }
        if (accountId <= 0L) {
            throw FinancialValidationException("حساب معتبر انتخاب نشده است")
        }

        FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val goal = savingsGoalDao.getGoalByIdSync(goalId)
                    ?: throw FinancialValidationException("هدف پس‌انداز یافت نشد")
                if (database.accountDao().getAccountById(accountId) == null) {
                    throw FinancialValidationException("حساب بانکی انتخاب‌شده وجود ندارد")
                }

                val availableBalance = savingsGoalDao.getNetAmountForGoal(goalId)
                if (availableBalance <= 0L || amount > availableBalance) {
                    throw FinancialValidationException("موجودی قابل برداشت این هدف پس‌انداز کافی نیست")
                }

                val now = System.currentTimeMillis()

                // 1. Register income transaction back to selected account
                val tx = TransactionEntity(
                    type = TransactionType.INCOME,
                    amount = amount,
                    accountId = accountId,
                    toAccountId = null,
                    categoryId = null,
                    date = now,
                    note = "برداشت از پس‌انداز: ${goal.title}"
                )
                val txId = transactionRepository.insert(tx)

                // 2. Register withdrawal entry linked to this transaction atomically
                val entry = SavingsGoalEntryEntity(
                    goalId = goalId,
                    transactionId = txId,
                    amount = amount,
                    type = SavingsEntryType.WITHDRAW,
                    date = now
                )
                val entryId = savingsGoalDao.insertEntry(entry)
                if (entryId <= 0L) {
                    throw IllegalStateException("خطا در ثبت رکورد برداشت از پس‌انداز")
                }

                // 3. Verify resulting net balance is non-negative and recompute completion status
                val newNet = savingsGoalDao.getNetAmountForGoal(goalId)
                if (newNet < 0L) {
                    throw FinancialValidationException("موجودی هدف پس‌انداز نمی‌تواند منفی شود")
                }
                val isCompleted = goal.targetAmount > 0L && newNet >= goal.targetAmount
                savingsGoalDao.updateCompletedStatus(goalId, isCompleted)
            }
        }
    }

    private fun validateGoalFields(goal: SavingsGoalEntity) {
        if (goal.title.trim().isBlank()) {
            throw FinancialValidationException("عنوان هدف پس‌انداز نمی‌تواند خالی باشد")
        }
        if (goal.targetAmount <= 0L) {
            throw FinancialValidationException("مبلغ هدف پس‌انداز باید بزرگتر از صفر باشد")
        }
        val targetDate = goal.targetDate
        if (targetDate != null && targetDate <= 0L) {
            throw FinancialValidationException("تاریخ سررسید هدف پس‌انداز معتبر نیست")
        }
    }

    private suspend fun recomputeCompletionInternal(goalId: Long, targetAmount: Long) {
        val netBalance = savingsGoalDao.getNetAmountForGoal(goalId)
        val isCompleted = targetAmount > 0L && netBalance >= targetAmount
        savingsGoalDao.updateCompletedStatus(goalId, isCompleted)
    }
}
