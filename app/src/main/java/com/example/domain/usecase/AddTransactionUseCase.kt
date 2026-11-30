package com.example.domain.usecase

import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.CategoryRepository
import com.example.data.repository.DebtRepository
import com.example.data.repository.GroupExpenseInsertResult
import com.example.data.repository.GroupExpenseRepository
import com.example.data.repository.TransactionRepository
import com.example.data.repository.TransferInsertResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull

class AddTransactionUseCase(
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository? = null,
    private val debtRepository: DebtRepository? = null,
    private val groupExpenseRepository: GroupExpenseRepository? = null
) {
    suspend fun isSmsAlreadyRegistered(
        smsHash: String?,
        alternateSmsHashes: Set<String> = emptySet()
    ): Boolean {
        return transactionRepository.isSmsHashRegistered(smsHash, alternateSmsHashes)
    }

    suspend operator fun invoke(
        transaction: TransactionEntity,
        alternateSmsHashes: Set<String> = emptySet()
    ): Result<Long> {
        return try {
            com.example.domain.validation.TransactionValidator.validateTransactionStructure(transaction)
            val id = transactionRepository.insertTransaction(transaction, alternateSmsHashes)

            // When TransactionRepository has a FinTrackDatabase, auto-debt sync already ran
            // atomically inside the same Room transaction. Only fall back for non-DB unit mocks.
            if (!transactionRepository.handlesAtomicDebtSync) {
                syncDebtLoanFallback(id, transaction)
            }

            Result.success(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun addTransferWithOptionalFee(
        transferTransaction: TransactionEntity,
        feeTransaction: TransactionEntity? = null,
        alternateSmsHashes: Set<String> = emptySet()
    ): Result<TransferInsertResult> {
        return try {
            com.example.domain.validation.TransactionValidator.validateTransferWithOptionalFeeStructure(
                transferTransaction = transferTransaction,
                feeTransaction = feeTransaction
            )
            val result = transactionRepository.insertTransferWithFee(
                transferTransaction = transferTransaction,
                feeTransaction = feeTransaction,
                alternateSmsHashes = alternateSmsHashes
            )
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun addGroupExpenseWithShares(
        expenseTransaction: TransactionEntity,
        shareMode: GroupExpenseShareMode,
        shares: List<Pair<String, Long>>,
        repositoryOverride: GroupExpenseRepository? = null,
        alternateSmsHashes: Set<String> = emptySet()
    ): Result<GroupExpenseInsertResult> {
        val targetRepo = repositoryOverride ?: groupExpenseRepository
            ?: return Result.failure(IllegalStateException("مخزن هزینه مشترک پیکربندی نشده است"))

        return try {
            com.example.domain.validation.TransactionValidator.validateGroupExpenseStructure(
                expenseTransaction = expenseTransaction,
                shares = shares
            )
            val result = targetRepo.saveExpenseWithSharesAtomic(
                expenseTransaction = expenseTransaction,
                shareMode = shareMode,
                shares = shares,
                alternateSmsHashes = alternateSmsHashes
            )
            if (!targetRepo.handlesAtomicDebtSync) {
                syncDebtLoanFallback(result.transactionId, expenseTransaction)
            }
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun syncDebtLoanFallback(transactionId: Long, transaction: TransactionEntity) {
        val catRepo = categoryRepository ?: return
        val dRepo = debtRepository ?: return
        val catId = transaction.categoryId ?: return

        val cat = catRepo.getCategoryById(catId).firstOrNull() ?: return
        val spec = com.example.domain.debt.DebtSyncPolicy.resolveAutoDebtSpec(transaction, cat) ?: return
        dRepo.insertDebt(
            DebtEntity(
                personName = spec.personName,
                type = spec.type,
                amount = transaction.amount,
                note = spec.note,
                createdAt = transaction.date,
                sourceTransactionId = transactionId
            )
        )
    }
}
