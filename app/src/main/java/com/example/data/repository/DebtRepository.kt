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
        debtDao.insert(debt)
    }

    suspend fun updateDebt(debt: DebtEntity) = withContext(Dispatchers.IO) {
        debtDao.update(debt)
    }

    suspend fun deleteDebt(debt: DebtEntity) = withContext(Dispatchers.IO) {
        debtDao.delete(debt)
    }

    suspend fun markAsSettled(debt: DebtEntity, isSettled: Boolean) = withContext(Dispatchers.IO) {
        val updated = debt.copy(
            isSettled = isSettled,
            settledDate = if (isSettled) System.currentTimeMillis() else null
        )
        debtDao.update(updated)
    }

    /**
     * Atomically marks a debt as settled and optionally records the corresponding income/expense
     * transaction inside a single database transaction. If transaction validation or insertion fails,
     * the debt settlement status rolls back cleanly.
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

                val now = System.currentTimeMillis()
                var createdTxId: Long? = null

                if (accountId != null && transactionRepository != null) {
                    if (freshDebt.amount <= 0L) {
                        throw FinancialValidationException("مبلغ تسویه باید بزرگتر از صفر باشد")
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
                        settledDate = now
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
}
