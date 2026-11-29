package com.example.di

import android.content.Context
import com.example.data.backup.BackupManager
import com.example.data.local.FinTrackDatabase
import com.example.data.repository.AccountRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.SettingsRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.usecase.GetDashboardDataUseCase
import com.example.util.Preferences

class AppModule(private val context: Context) {
    val database: FinTrackDatabase by lazy {
        FinTrackDatabase.getInstance(context)
    }

    val preferences: Preferences by lazy {
        Preferences(context)
    }

    val accountRepository: AccountRepository by lazy {
        AccountRepository(database.accountDao())
    }

    private val refreshWidgets: () -> Unit = {
        runCatching {
            com.example.widget.WidgetStatusHelper.updateAllWidgets(context.applicationContext)
        }
    }

    val categoryRepository: CategoryRepository by lazy {
        CategoryRepository(database.categoryDao(), onDataChanged = refreshWidgets)
    }

    val transactionRepository: TransactionRepository by lazy {
        TransactionRepository(database.transactionDao(), database, onDataChanged = refreshWidgets)
    }

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(preferences)
    }

    val appLockRepository: com.example.data.repository.AppLockRepository by lazy {
        com.example.data.repository.AppLockRepository(preferences)
    }

    val backupManager: BackupManager by lazy {
        BackupManager(database)
    }

    val autoBackupStorage: com.example.data.backup.AutoBackupStorage by lazy {
        com.example.data.backup.AutoBackupStorage(context.applicationContext)
    }

    val debtRepository: com.example.data.repository.DebtRepository by lazy {
        com.example.data.repository.DebtRepository(database.debtDao(), database)
    }

    val smsPatternRepository: com.example.data.repository.SmsPatternRepository by lazy {
        com.example.data.repository.SmsPatternRepository(database.smsPatternDao())
    }

    val accountSmsSenderDao: com.example.data.local.dao.AccountSmsSenderDao by lazy {
        database.accountSmsSenderDao()
    }

    val accountSmsSenderRepository: com.example.data.repository.AccountSmsSenderRepository by lazy {
        com.example.data.repository.AccountSmsSenderRepository(accountSmsSenderDao)
    }

    val chequeDao: com.example.data.local.dao.ChequeDao by lazy {
        database.chequeDao()
    }

    val chequeRepository: com.example.data.repository.ChequeRepository by lazy {
        com.example.data.repository.ChequeRepository(database.chequeDao(), database)
    }

    val recurringDao: com.example.data.local.dao.RecurringDao by lazy {
        database.recurringDao()
    }

    val recurringRepository: com.example.data.repository.RecurringRepository by lazy {
        com.example.data.repository.RecurringRepository(database.recurringDao(), database)
    }

    val savingsGoalDao: com.example.data.local.dao.SavingsGoalDao by lazy {
        database.savingsGoalDao()
    }

    val savingsGoalRepository: com.example.data.repository.SavingsGoalRepository by lazy {
        com.example.data.repository.SavingsGoalRepository(database.savingsGoalDao(), database)
    }

    val groupExpenseRepository: com.example.data.repository.GroupExpenseRepository by lazy {
        com.example.data.repository.GroupExpenseRepository(database)
    }

    val addTransactionUseCase: AddTransactionUseCase by lazy {
        AddTransactionUseCase(
            transactionRepository = transactionRepository,
            categoryRepository = categoryRepository,
            debtRepository = debtRepository,
            groupExpenseRepository = groupExpenseRepository
        )
    }

    val reconciliationRepository: com.example.data.repository.ReconciliationRepository by lazy {
        com.example.data.repository.ReconciliationRepository(database)
    }

    val getDashboardDataUseCase: GetDashboardDataUseCase by lazy {
        GetDashboardDataUseCase(accountRepository, transactionRepository)
    }
}
