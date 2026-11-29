package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.DebtDao
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class DebtRepository(
    private val debtDao: DebtDao,
    private val database: FinTrackDatabase? = null
) {

    val allDebts: Flow<List<DebtEntity>> = debtDao.getAll()
    val totalOwedToMe: Flow<Long> = debtDao.getTotalOwedToMe()
    val totalIOwe: Flow<Long> = debtDao.getTotalIOwe()

    fun getDebtsByType(type: DebtType): Flow<List<DebtEntity>> = debtDao.getByType(type)

    fun getDebtById(id: Long): Flow<DebtEntity?> = debtDao.getById(id)

    suspend fun insertDebt(debt: DebtEntity): Long = withContext(Dispatchers.IO) {
        validateDebt(debt)
        debtDao.insert(debt)
    }

    suspend fun updateDebt(debt: DebtEntity) = withContext(Dispatchers.IO) {
        validateDebt(debt)
        debtDao.update(debt)
    }

    suspend fun deleteDebt(debt: DebtEntity) = withContext(Dispatchers.IO) {
        debtDao.delete(debt)
    }

    suspend fun getBySourceTransactionId(transactionId: Long): DebtEntity? = withContext(Dispatchers.IO) {
        debtDao.getBySourceTransactionId(transactionId)
    }

    suspend fun getBySettlementTransactionId(transactionId: Long): DebtEntity? = withContext(Dispatchers.IO) {
        debtDao.getBySettlementTransactionId(transactionId)
    }

    suspend fun markAsSettled(debt: DebtEntity, isSettled: Boolean) = withContext(Dispatchers.IO) {
        if (!isSettled && debt.id > 0L) {
            unsettleDebt(debt.id)
            return@withContext
        }
        FinancialWriteLock.withWriteLock {
            val performUpdate: suspend () -> Unit = {
                val fresh = if (debt.id > 0L) {
                    debtDao.getByIdSync(debt.id)
                        ?: throw FinancialValidationException("بدهی یا طلب مورد نظر یافت نشد")
                } else {
                    debt
                }
                if (isSettled && fresh.amount <= 0L) {
                    throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
                }
                val updated = fresh.copy(
                    isSettled = isSettled,
                    settledDate = if (isSettled) System.currentTimeMillis() else null,
                    settlementTransactionId = if (isSettled) fresh.settlementTransactionId else null
                )
                debtDao.update(updated)
            }
            if (database != null) {
                database.withTransaction { performUpdate() }
            } else {
                performUpdate()
            }
        }
    }

    /**
     * Atomically reverses settlement of a debt. If the debt was settled with a linked settlement
     * transaction, that settlement transaction is also deleted atomically so bank account balances
     * and debt state stay strictly consistent.
     */
    suspend fun unsettleDebt(debtId: Long): Boolean = withContext(Dispatchers.IO) {
        FinancialWriteLock.withWriteLock {
            val performUnsettle: suspend () -> Boolean = {
                val freshDebt = debtDao.getByIdSync(debtId)
                    ?: throw FinancialValidationException("بدهی یا طلب مورد نظر یافت نشد")
                if (!freshDebt.isSettled) {
                    false
                } else {
                    val linkedTxId = freshDebt.settlementTransactionId
                    debtDao.update(
                        freshDebt.copy(
                            isSettled = false,
                            settledDate = null,
                            settlementTransactionId = null
                        )
                    )
                    if (linkedTxId != null && database != null) {
                        database.transactionDao().deleteById(linkedTxId)
                        true
                    } else {
                        false
                    }
                }
            }

            if (database != null) {
                database.withTransaction { performUnsettle() }
            } else {
                performUnsettle()
            }
        }
    }

    /**
     * Atomically marks a debt as settled and optionally records the corresponding income/expense
     * transaction inside a single database transaction, linking `settlementTransactionId` to the
     * created transaction. If transaction validation or insertion fails, the debt settlement
     * status rolls back cleanly.
     */
    suspend fun settleDebtWithOptionalTransaction(
        debt: DebtEntity,
        accountId: Long?,
        transactionRepository: TransactionRepository?
    ): Long? = withContext(Dispatchers.IO) {
        FinancialWriteLock.withWriteLock {
            val performSettle: suspend () -> Long? = {
                val freshDebt = if (debt.id > 0L) {
                    debtDao.getByIdSync(debt.id)
                        ?: throw FinancialValidationException("بدهی یا طلب مورد نظر یافت نشد")
                } else {
                    debt
                }
                if (freshDebt.isSettled) {
                    throw FinancialValidationException("این مورد قبلاً تسویه شده است")
                }
                if (freshDebt.amount <= 0L) {
                    throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
                }

                val now = System.currentTimeMillis()
                var createdTxId: Long? = null

                if (accountId != null) {
                    if (transactionRepository == null) {
                        throw IllegalStateException("مخزن تراکنش برای ثبت تراکنش تسویه پیکربندی نشده است")
                    }
                    val txType = if (freshDebt.type == DebtType.OWED_TO_ME) {
                        TransactionType.INCOME
                    } else {
                        TransactionType.EXPENSE
                    }
                    val notePrefix = if (freshDebt.type == DebtType.OWED_TO_ME) {
                        "تسویه طلب از ${freshDebt.personName}"
                    } else {
                        "تسویه بدهی به ${freshDebt.personName}"
                    }
                    val fullNote = if (!freshDebt.note.isNullOrBlank()) {
                        "$notePrefix (${freshDebt.note})"
                    } else {
                        notePrefix
                    }

                    createdTxId = transactionRepository.insertTransaction(
                        TransactionEntity(
                            type = txType,
                            amount = freshDebt.amount,
                            accountId = accountId,
                            toAccountId = null,
                            categoryId = null,
                            date = now,
                            note = fullNote
                        )
                    )
                }

                debtDao.update(
                    freshDebt.copy(
                        isSettled = true,
                        settledDate = now,
                        settlementTransactionId = createdTxId
                    )
                )

                createdTxId
            }

            if (database != null) {
                database.withTransaction { performSettle() }
            } else {
                performSettle()
            }
        }
    }

    private fun validateDebt(debt: DebtEntity) {
        if (debt.personName.isBlank()) {
            throw FinancialValidationException("نام شخص برای بدهی یا طلب باید مشخص باشد")
        }
        if (debt.amount <= 0L) {
            throw FinancialValidationException("مبلغ بدهی یا طلب باید بزرگتر از صفر باشد")
        }
    }
}
