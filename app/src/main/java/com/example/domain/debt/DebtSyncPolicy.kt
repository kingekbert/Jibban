package com.example.domain.debt

import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.domain.validation.FinancialValidationException

/**
 * Single source of truth for auto-generated Debt / Loan (بدهی و طلب) classification,
 * person name extraction, and atomic database synchronization across create, edit, and delete.
 */
object DebtSyncPolicy {

    data class AutoDebtSpec(
        val type: DebtType,
        val personName: String,
        val note: String
    )

    private val PERSON_PREFIXES = listOf(
        "بابت قرض دادن به",
        "بابت قرض گرفتن از",
        "قرض دادن به",
        "قرض گرفتن از",
        "بابت قرض به",
        "بابت قرض از",
        "بابت قرض",
        "قرض به",
        "قرض از",
        "قرض"
    )

    fun extractPersonName(note: String?): String? {
        if (note.isNullOrBlank()) return null
        var cleaned = note.trim()
        for (prefix in PERSON_PREFIXES) {
            if (cleaned.startsWith(prefix, ignoreCase = true)) {
                cleaned = cleaned.substring(prefix.length).trim()
                break
            }
        }
        return cleaned.ifBlank { null }
    }

    /**
     * Determines whether [transaction] with [category] should automatically manage a linked
     * [DebtEntity]. Transfers and non-loan categories always return `null`.
     */
    fun resolveAutoDebtSpec(
        transaction: TransactionEntity,
        category: CategoryEntity?
    ): AutoDebtSpec? {
        if (transaction.type == TransactionType.TRANSFER || category == null) return null
        val catName = category.name.trim()
        if (catName.isEmpty()) return null

        val isLending = transaction.type == TransactionType.EXPENSE &&
            (catName == "قرض دادن" || catName.contains("قرض دادن") || catName.contains("قرض"))
        val isBorrowing = transaction.type == TransactionType.INCOME &&
            (catName == "قرض گرفتن" || catName.contains("قرض گرفتن") || catName.contains("قرض"))

        return when {
            isLending -> AutoDebtSpec(
                type = DebtType.OWED_TO_ME,
                personName = extractPersonName(transaction.note) ?: "قرض داده شده",
                note = transaction.note?.ifBlank { "ثبت خودکار از تراکنش قرض دادن" }
                    ?: "ثبت خودکار از تراکنش قرض دادن"
            )
            isBorrowing -> AutoDebtSpec(
                type = DebtType.I_OWE,
                personName = extractPersonName(transaction.note) ?: "قرض گرفته شده",
                note = transaction.note?.ifBlank { "ثبت خودکار از تراکنش قرض گرفتن" }
                    ?: "ثبت خودکار از تراکنش قرض گرفتن"
            )
            else -> null
        }
    }

    /**
     * Atomically creates a linked auto-generated debt inside the caller's Room transaction
     * if [transaction] represents lending or borrowing. Throws on DB failure so the enclosing
     * transaction rolls back cleanly.
     */
    suspend fun syncAutoDebtOnInsert(
        transactionId: Long,
        transaction: TransactionEntity,
        db: FinTrackDatabase
    ): Long? {
        val catId = transaction.categoryId ?: return null
        val category = db.categoryDao().getCategoryById(catId) ?: return null
        val spec = resolveAutoDebtSpec(transaction, category) ?: return null

        val debtDao = db.debtDao()
        val existing = debtDao.getBySourceTransactionId(transactionId)
        if (existing != null) {
            return existing.id
        }

        val insertedDebtId = debtDao.insert(
            DebtEntity(
                personName = spec.personName,
                type = spec.type,
                amount = transaction.amount,
                note = spec.note,
                createdAt = transaction.date,
                sourceTransactionId = transactionId
            )
        )
        if (insertedDebtId <= 0L) {
            throw IllegalStateException("خطا در همگام‌سازی خودکار بدهی/طلب")
        }
        return insertedDebtId
    }

    /**
     * Atomically reconciles BOTH:
     * 1. Any auto-generated debt whose `sourceTransactionId == updated.id`
     * 2. Any settled debt whose `settlementTransactionId == updated.id`
     *
     * Safe policy for already-settled auto-debts:
     * - Changing amount, transaction type, or removing the lending/borrowing category while the
     *   auto-debt is already settled is rejected with [FinancialValidationException] so settlement
     *   history is never silently corrupted.
     * - Non-financial metadata edits (account, date, bookmark, note/person) preserve settlement.
     */
    suspend fun syncDebtsOnTransactionUpdate(
        updated: TransactionEntity,
        db: FinTrackDatabase
    ) {
        val debtDao = db.debtDao()

        // 1. Reconcile auto-generated debt originating from this transaction
        val existingAutoDebt = debtDao.getBySourceTransactionId(updated.id)
        val updatedCategory = updated.categoryId?.let { db.categoryDao().getCategoryById(it) }
        val targetSpec = resolveAutoDebtSpec(updated, updatedCategory)

        if (existingAutoDebt != null) {
            if (existingAutoDebt.isSettled) {
                val financialConflict = targetSpec == null ||
                    targetSpec.type != existingAutoDebt.type ||
                    updated.amount != existingAutoDebt.amount
                if (financialConflict) {
                    throw FinancialValidationException(
                        "این تراکنش به یک بدهی/طلب تسویه‌شده متصل است؛ ابتدا وضعیت تسویه آن را لغو کنید"
                    )
                }
                debtDao.update(
                    existingAutoDebt.copy(
                        personName = targetSpec.personName,
                        note = targetSpec.note
                    )
                )
            } else {
                if (targetSpec == null) {
                    debtDao.delete(existingAutoDebt)
                } else {
                    debtDao.update(
                        existingAutoDebt.copy(
                            personName = targetSpec.personName,
                            type = targetSpec.type,
                            amount = updated.amount,
                            note = targetSpec.note,
                            createdAt = updated.date
                        )
                    )
                }
            }
        } else if (targetSpec != null) {
            val insertedId = debtDao.insert(
                DebtEntity(
                    personName = targetSpec.personName,
                    type = targetSpec.type,
                    amount = updated.amount,
                    note = targetSpec.note,
                    createdAt = updated.date,
                    sourceTransactionId = updated.id
                )
            )
            if (insertedId <= 0L) {
                throw IllegalStateException("خطا در ثبت خودکار بدهی/طلب پس از ویرایش تراکنش")
            }
        }

        // 2. Reconcile any debt settled by this transaction
        val settledDebt = debtDao.getBySettlementTransactionId(updated.id)
        if (settledDebt != null) {
            val expectedTxType = if (settledDebt.type == DebtType.OWED_TO_ME) {
                TransactionType.INCOME
            } else {
                TransactionType.EXPENSE
            }
            if (updated.type != expectedTxType || updated.amount != settledDebt.amount) {
                debtDao.update(
                    settledDebt.copy(
                        isSettled = false,
                        settledDate = null,
                        settlementTransactionId = null
                    )
                )
            }
        }
    }
}
