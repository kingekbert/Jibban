package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.FinTrackDatabase
import com.example.data.local.dao.ChequeDao
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.domain.transaction.TransactionDependencyHelper
import com.example.domain.validation.FinancialValidationException
import com.example.domain.validation.FinancialWriteLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Single consistent financial policy for Cheques:
 * - PENDING, BOUNCED, and CANCELLED cheques do NOT affect account balances or reports directly.
 * - Transitioning to CLEARED is allowed ONLY via [clearChequeAndRegisterTransaction], which
 *   atomically creates a single linked transaction (`clearedTransactionId`) and marks the cheque
 *   CLEARED. Repeated clearing of an already CLEARED cheque or clearing a CANCELLED cheque is rejected.
 * - Reversing a CLEARED cheque back to PENDING, BOUNCED, or CANCELLED via [updateStatus] atomically
 *   deletes the linked clearing transaction (preserving all Phase 2 dependency rules) and clears
 *   `clearedDate` and `clearedTransactionId` so re-clearing later never double-counts.
 */
class ChequeRepository(
    private val chequeDao: ChequeDao,
    private val database: FinTrackDatabase
) {
    fun getAll(): Flow<List<ChequeEntity>> =
        chequeDao.getAll().flowOn(Dispatchers.IO)

    fun getByType(type: ChequeType): Flow<List<ChequeEntity>> =
        chequeDao.getByType(type).flowOn(Dispatchers.IO)

    fun getPending(): Flow<List<ChequeEntity>> =
        chequeDao.getPending().flowOn(Dispatchers.IO)

    fun getDueBefore(timestamp: Long): Flow<List<ChequeEntity>> =
        chequeDao.getDueBefore(timestamp).flowOn(Dispatchers.IO)

    fun getById(id: Long): Flow<ChequeEntity?> =
        chequeDao.getById(id).flowOn(Dispatchers.IO)

    suspend fun insert(cheque: ChequeEntity): Long =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    validateChequeFieldsAgainstDatabase(cheque)

                    if (cheque.status == ChequeStatus.CLEARED) {
                        val linkedTxId = cheque.clearedTransactionId
                            ?: throw FinancialValidationException(
                                "چک پاس‌شده بدون تراکنش تسویه معتبر قابل ثبت مستقیم نیست؛ ابتدا چک را در انتظار ثبت کرده و سپس تسویه کنید"
                            )
                        validateLinkedClearingTransaction(cheque, linkedTxId, excludingChequeId = null)
                    } else if (cheque.clearedTransactionId != null) {
                        throw FinancialValidationException("چک تسویه‌نشده نباید به تراکنش تسویه متصل باشد")
                    }

                    val normalized = cheque.copy(
                        sayadNumber = cheque.sayadNumber.trim(),
                        partyName = cheque.partyName.trim(),
                        bankName = cheque.bankName.trim(),
                        note = cheque.note?.trim()?.ifBlank { null },
                        clearedDate = if (cheque.status == ChequeStatus.CLEARED) {
                            cheque.clearedDate ?: System.currentTimeMillis()
                        } else {
                            null
                        },
                        clearedTransactionId = if (cheque.status == ChequeStatus.CLEARED) {
                            cheque.clearedTransactionId
                        } else {
                            null
                        }
                    )

                    val id = chequeDao.insert(normalized)
                    if (id <= 0L) {
                        throw IllegalStateException("خطا در ثبت چک در پایگاه داده")
                    }
                    id
                }
            }
        }

    /**
     * Safely restores a previously deleted cheque (e.g., from Undo), validating idempotency,
     * sanitizing deleted account links, and downgrading to PENDING if its clearing transaction
     * no longer exists.
     */
    suspend fun restore(cheque: ChequeEntity): Long =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    if (cheque.id > 0L && chequeDao.getByIdSync(cheque.id) != null) {
                        throw FinancialValidationException("این چک قبلاً بازگردانی شده است")
                    }

                    val existingAccountId = cheque.accountId?.takeIf { accId ->
                        accId > 0L && database.accountDao().getAccountById(accId) != null
                    }

                    val expectedTxType = expectedTransactionTypeFor(cheque.type)
                    val linkedTxId = cheque.clearedTransactionId
                    val canKeepCleared = cheque.status == ChequeStatus.CLEARED &&
                        linkedTxId != null &&
                        chequeDao.getByClearedTransactionId(linkedTxId) == null &&
                        database.transactionDao().getByIdSync(linkedTxId)?.let { tx ->
                            tx.type == expectedTxType && tx.amount == cheque.amount
                        } == true

                    val normalized = cheque.copy(
                        sayadNumber = cheque.sayadNumber.trim(),
                        partyName = cheque.partyName.trim(),
                        bankName = cheque.bankName.trim(),
                        accountId = existingAccountId,
                        status = if (cheque.status == ChequeStatus.CLEARED && !canKeepCleared) {
                            ChequeStatus.PENDING
                        } else {
                            cheque.status
                        },
                        clearedDate = if (canKeepCleared) cheque.clearedDate else null,
                        clearedTransactionId = if (canKeepCleared) linkedTxId else null,
                        note = cheque.note?.trim()?.ifBlank { null }
                    )

                    validateChequeFieldsAgainstDatabase(normalized)
                    val id = chequeDao.insert(normalized)
                    if (id <= 0L) {
                        throw IllegalStateException("خطا در بازگردانی چک")
                    }
                    id
                }
            }
        }

    suspend fun update(cheque: ChequeEntity) =
        withContext(Dispatchers.IO) {
            if (cheque.id <= 0L) {
                throw FinancialValidationException("شناسه چک برای ویرایش معتبر نیست")
            }
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val existing = chequeDao.getByIdSync(cheque.id)
                        ?: throw FinancialValidationException("چک مورد نظر برای ویرایش یافت نشد")

                    validateChequeFieldsAgainstDatabase(cheque)

                    if (cheque.status != existing.status) {
                        throw FinancialValidationException(
                            "تغییر وضعیت چک باید از طریق عملیات وضعیت یا تسویه چک انجام شود"
                        )
                    }

                    if (existing.status == ChequeStatus.CLEARED) {
                        if (cheque.amount != existing.amount ||
                            cheque.type != existing.type ||
                            cheque.accountId != existing.accountId
                        ) {
                            throw FinancialValidationException(
                                "مبلغ، نوع یا حساب چک پاس‌شده قابل ویرایش مستقیم نیست؛ ابتدا وضعیت چک را به در انتظار برگردانید"
                            )
                        }
                    }

                    chequeDao.update(
                        cheque.copy(
                            sayadNumber = cheque.sayadNumber.trim(),
                            partyName = cheque.partyName.trim(),
                            bankName = cheque.bankName.trim(),
                            note = cheque.note?.trim()?.ifBlank { null },
                            status = existing.status,
                            clearedDate = existing.clearedDate,
                            clearedTransactionId = existing.clearedTransactionId
                        )
                    )
                }
            }
        }

    suspend fun delete(cheque: ChequeEntity) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    chequeDao.delete(cheque)
                }
            }
        }

    suspend fun deleteById(id: Long) =
        withContext(Dispatchers.IO) {
            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    chequeDao.deleteById(id)
                }
            }
        }

    suspend fun updateStatus(id: Long, status: ChequeStatus) =
        withContext(Dispatchers.IO) {
            if (id <= 0L) {
                throw FinancialValidationException("شناسه چک معتبر نیست")
            }
            if (status == ChequeStatus.CLEARED) {
                throw FinancialValidationException(
                    "برای پاس کردن چک باید از عملیات تسویه چک همراه با انتخاب حساب معتبر استفاده شود"
                )
            }

            FinancialWriteLock.withWriteLock {
                database.withTransaction {
                    val existing = chequeDao.getByIdSync(id)
                        ?: throw FinancialValidationException("چک مورد نظر یافت نشد")

                    if (existing.status == status) {
                        return@withTransaction
                    }

                    // Reversing a CLEARED cheque atomically deletes its linked clearing transaction
                    // so account balances & reports are accurately reversed and future clearing never double-counts.
                    if (existing.status == ChequeStatus.CLEARED) {
                        val linkedTxId = existing.clearedTransactionId
                        chequeDao.updateClearState(
                            id = existing.id,
                            status = status,
                            clearedDate = null,
                            clearedTransactionId = null
                        )
                        if (linkedTxId != null) {
                            val linkedTx = database.transactionDao().getByIdSync(linkedTxId)
                            if (linkedTx != null) {
                                TransactionDependencyHelper.deleteWithSnapshotInternal(linkedTx, database)
                            }
                        }
                    } else {
                        chequeDao.updateClearState(
                            id = existing.id,
                            status = status,
                            clearedDate = null,
                            clearedTransactionId = null
                        )
                    }
                }
            }
        }

    suspend fun clearChequeAndRegisterTransaction(
        chequeId: Long,
        accountId: Long,
        transactionRepository: TransactionRepository
    ): Long = withContext(Dispatchers.IO) {
        if (chequeId <= 0L) {
            throw FinancialValidationException("شناسه چک معتبر نیست")
        }
        if (accountId <= 0L) {
            throw FinancialValidationException("حساب معتبر برای پاس کردن چک انتخاب نشده است")
        }

        FinancialWriteLock.withWriteLock {
            database.withTransaction {
                val cheque = chequeDao.getByIdSync(chequeId)
                    ?: throw FinancialValidationException("چک مورد نظر یافت نشد")

                if (cheque.status == ChequeStatus.CLEARED || cheque.clearedTransactionId != null) {
                    throw FinancialValidationException("این چک قبلاً پاس شده است")
                }
                if (cheque.status == ChequeStatus.CANCELLED) {
                    throw FinancialValidationException(
                        "چک باطل‌شده قابل پاس کردن نیست؛ ابتدا وضعیت آن را به در انتظار تغییر دهید"
                    )
                }
                if (cheque.amount <= 0L) {
                    throw FinancialValidationException("مبلغ چک باید بزرگتر از صفر باشد")
                }
                if (cheque.sayadNumber.isBlank() || cheque.partyName.isBlank() || cheque.bankName.isBlank()) {
                    throw FinancialValidationException("مشخصات چک ناقص است و قابل تسویه نیست")
                }
                if (database.accountDao().getAccountById(accountId) == null) {
                    throw FinancialValidationException("حساب بانکی انتخاب‌شده برای تسویه چک وجود ندارد")
                }

                val now = System.currentTimeMillis()
                val txType = expectedTransactionTypeFor(cheque.type)
                val noteText = if (cheque.type == ChequeType.PAYABLE) {
                    "پاس شدن چک پرداختی: صیاد ${cheque.sayadNumber} به ${cheque.partyName} (${cheque.bankName})"
                } else {
                    "وصول چک دریافتی: صیاد ${cheque.sayadNumber} از ${cheque.partyName} (${cheque.bankName})"
                }

                val tx = TransactionEntity(
                    type = txType,
                    amount = cheque.amount,
                    accountId = accountId,
                    toAccountId = null,
                    categoryId = null,
                    date = now,
                    note = noteText
                )
                val txId = transactionRepository.insert(tx)

                val updatedCheque = cheque.copy(
                    status = ChequeStatus.CLEARED,
                    accountId = accountId,
                    clearedDate = now,
                    clearedTransactionId = txId
                )
                chequeDao.update(updatedCheque)

                txId
            }
        }
    }

    private suspend fun validateChequeFieldsAgainstDatabase(cheque: ChequeEntity) {
        if (cheque.sayadNumber.trim().isBlank()) {
            throw FinancialValidationException("شناسه صیاد یا شماره چک نمی‌تواند خالی باشد")
        }
        if (cheque.amount <= 0L) {
            throw FinancialValidationException("مبلغ چک باید بزرگتر از صفر باشد")
        }
        if (cheque.dueDate <= 0L) {
            throw FinancialValidationException("تاریخ سررسید چک معتبر نیست")
        }
        val issueDate = cheque.issueDate
        if (issueDate != null) {
            if (issueDate <= 0L) {
                throw FinancialValidationException("تاریخ صدور چک معتبر نیست")
            }
            if (issueDate > cheque.dueDate) {
                throw FinancialValidationException("تاریخ صدور چک نمی‌تواند بعد از تاریخ سررسید باشد")
            }
        }
        if (cheque.partyName.trim().isBlank()) {
            throw FinancialValidationException("نام طرف حساب چک نمی‌تواند خالی باشد")
        }
        if (cheque.bankName.trim().isBlank()) {
            throw FinancialValidationException("نام بانک صادرکننده چک نمی‌تواند خالی باشد")
        }
        val accId = cheque.accountId
        if (accId != null) {
            if (accId <= 0L) {
                throw FinancialValidationException("شناسه حساب بانکی چک معتبر نیست")
            }
            if (database.accountDao().getAccountById(accId) == null) {
                throw FinancialValidationException("حساب بانکی انتخاب‌شده برای چک وجود ندارد")
            }
        }
    }

    private suspend fun validateLinkedClearingTransaction(
        cheque: ChequeEntity,
        txId: Long,
        excludingChequeId: Long?
    ) {
        val tx = database.transactionDao().getByIdSync(txId)
            ?: throw FinancialValidationException("تراکنش تسویه مرتبط با چک یافت نشد")
        val expectedType = expectedTransactionTypeFor(cheque.type)
        if (tx.type != expectedType || tx.amount != cheque.amount) {
            throw FinancialValidationException("تراکنش تسویه با نوع یا مبلغ چک سازگار نیست")
        }
        val existingOwner = chequeDao.getByClearedTransactionId(txId)
        if (existingOwner != null && existingOwner.id != excludingChequeId) {
            throw FinancialValidationException("این تراکنش قبلاً به چک دیگری متصل شده است")
        }
    }

    private fun expectedTransactionTypeFor(type: ChequeType): TransactionType {
        return if (type == ChequeType.PAYABLE) TransactionType.EXPENSE else TransactionType.INCOME
    }
}
