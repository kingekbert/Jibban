package com.example.domain.usecase

import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.model.DashboardSummary
import com.example.util.JalaliDate
import com.example.util.SafeMath
import com.example.util.SafeMath.safeSumOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import java.time.ZoneId

class GetDashboardDataUseCase(
    private val accountRepository: AccountRepository,
    private val transactionRepository: TransactionRepository,
    private val todayProvider: () -> JalaliDate = { JalaliDate.today() }
) {
    operator fun invoke(): Flow<DashboardSummary> {
        val accountsFlow = accountRepository.allAccountsWithBalance
        val recentTransactionsFlow = transactionRepository.getRecentTransactions(limit = 10)
        val allTransactionsFlow = transactionRepository.allTransactionsWithDetails

        return combine(
            accountsFlow,
            recentTransactionsFlow,
            allTransactionsFlow
        ) { accounts, recentTx, allTx ->
            val zoneId = ZoneId.systemDefault()
            val today = todayProvider()
            val todayStart = today.toStartOfDayTimestamp(zoneId)
            val todayEnd = today.toEndOfDayTimestamp(zoneId)

            var todayIncome = 0L
            var todayExpense = 0L
            for (item in allTx) {
                val tx = item.transaction
                if (tx.date in todayStart..todayEnd) {
                    when (tx.type) {
                        TransactionType.INCOME -> todayIncome = SafeMath.safeAdd(todayIncome, tx.amount)
                        TransactionType.EXPENSE -> todayExpense = SafeMath.safeAdd(todayExpense, tx.amount)
                        TransactionType.TRANSFER -> Unit
                    }
                }
            }

            val totalBalance = accounts.safeSumOf { it.currentBalance }
            DashboardSummary(
                totalBalance = totalBalance,
                todayIncome = todayIncome,
                todayExpense = todayExpense,
                recentTransactions = recentTx,
                accounts = accounts
            )
        }.flowOn(Dispatchers.Default)
    }
}
