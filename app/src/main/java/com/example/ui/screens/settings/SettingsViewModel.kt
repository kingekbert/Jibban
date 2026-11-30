package com.example.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.backup.BackupManager
import com.example.data.local.entity.AccountEntity
import com.example.data.repository.AccountRepository
import com.example.data.repository.AppLockRepository
import com.example.data.repository.SettingsRepository
import com.example.util.Constants
import com.example.util.DateFormatter
import com.example.util.toPersianDigits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val themeMode: String = "SYSTEM",
    val lastBackupTime: Long = 0L,
    val lastBackupTimeFormatted: String = "هرگز",
    val hasAutoBackup: Boolean = false,
    val lastAutoBackupFormatted: String = "",
    val showRollbackAutoBackupDialog: Boolean = false,
    val isBiometricEnabled: Boolean = false,
    val isSecureScreenEnabled: Boolean = false,
    val lockGraceMs: Long = Constants.DEFAULT_LOCK_GRACE_MS,
    val isPeriodicSmsScanEnabled: Boolean = false,
    val periodicSmsScanIntervalHours: Int = Constants.DEFAULT_PERIODIC_SMS_SCAN_HOURS,
    val isFinancialRemindersEnabled: Boolean = false,
    val reminderDaysBefore: Int = Constants.DEFAULT_REMINDER_DAYS_BEFORE,
    val isLoading: Boolean = false,
    val userMessage: String? = null,
    val isErrorMessage: Boolean = false,
    val showRestoreDialog: Boolean = false,
    val pendingRestoreJson: String? = null
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val appLockRepository: AppLockRepository,
    private val backupManager: BackupManager,
    private val accountRepository: AccountRepository,
    private val autoBackupStorage: com.example.data.backup.AutoBackupStorage? = null,
    private val onThemeChanged: (String) -> Unit = {},
    private val onDataRestored: () -> Unit = {}
) : ViewModel() {

    val accounts: StateFlow<List<AccountEntity>> = accountRepository.allAccounts
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val initialAutoBackupTime: Long = run {
        val stored = settingsRepository.lastAutoBackupTime
        if (stored > 0L) stored else (autoBackupStorage?.getLastModifiedTime() ?: 0L)
    }

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            themeMode = settingsRepository.themeMode,
            lastBackupTime = settingsRepository.lastBackupTime,
            lastBackupTimeFormatted = DateFormatter.formatDateTime(settingsRepository.lastBackupTime),
            hasAutoBackup = autoBackupStorage?.hasAutoBackup() == true,
            lastAutoBackupFormatted = if (initialAutoBackupTime > 0L) DateFormatter.formatDateTime(initialAutoBackupTime) else "",
            isBiometricEnabled = appLockRepository.lockEnabled.value,
            isSecureScreenEnabled = appLockRepository.secureScreenEnabled.value,
            lockGraceMs = appLockRepository.lockGraceMs.value,
            isPeriodicSmsScanEnabled = settingsRepository.isPeriodicSmsScanEnabled,
            periodicSmsScanIntervalHours = settingsRepository.periodicSmsScanIntervalHours,
            isFinancialRemindersEnabled = settingsRepository.isFinancialRemindersEnabled,
            reminderDaysBefore = settingsRepository.reminderDaysBefore
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    fun setPeriodicSmsScanEnabled(context: android.content.Context, enabled: Boolean) {
        val appContext = context.applicationContext
        settingsRepository.isPeriodicSmsScanEnabled = enabled
        com.example.util.SmsScanScheduler.syncSchedule(appContext, forceReschedule = enabled)
        if (!enabled) {
            com.example.util.SmsScanNotificationHelper.cancelNotification(appContext)
        }
        _uiState.update {
            it.copy(
                isPeriodicSmsScanEnabled = enabled,
                userMessage = if (enabled) {
                    "اسکن خودکار هر ${it.periodicSmsScanIntervalHours} ساعت فعال شد".toPersianDigits()
                } else {
                    "اسکن خودکار دوره‌ای پیامک غیرفعال شد"
                },
                isErrorMessage = false
            )
        }
    }

    fun setPeriodicSmsScanIntervalHours(context: android.content.Context, hours: Int) {
        val clamped = hours.coerceIn(1, 24)
        settingsRepository.periodicSmsScanIntervalHours = clamped
        if (settingsRepository.isPeriodicSmsScanEnabled) {
            com.example.util.SmsScanScheduler.syncSchedule(context.applicationContext, forceReschedule = true)
        }
        _uiState.update {
            it.copy(
                periodicSmsScanIntervalHours = clamped,
                userMessage = "بازه اسکن خودکار روی هر $clamped ساعت تنظیم شد".toPersianDigits(),
                isErrorMessage = false
            )
        }
    }

    fun setFinancialRemindersEnabled(context: android.content.Context, enabled: Boolean) {
        val appContext = context.applicationContext
        settingsRepository.isFinancialRemindersEnabled = enabled
        com.example.util.FinancialReminderScheduler.syncSchedule(appContext, forceReschedule = enabled)
        if (!enabled) {
            com.example.util.ReminderNotificationHelper.cancelAll(appContext)
        }
        _uiState.update {
            it.copy(
                isFinancialRemindersEnabled = enabled,
                userMessage = if (enabled) {
                    "یادآور سررسید چک‌ها و اقساط (${it.reminderDaysBefore} روز قبل) فعال شد".toPersianDigits()
                } else {
                    "یادآور سررسید چک‌ها و اقساط غیرفعال شد"
                },
                isErrorMessage = false
            )
        }
        if (enabled) {
            viewModelScope.launch {
                runCatching {
                    com.example.util.FinancialReminderChecker.checkAndNotify(appContext)
                }
            }
        }
    }

    fun setReminderDaysBefore(context: android.content.Context, days: Int) {
        val clamped = days.coerceIn(1, 14)
        settingsRepository.reminderDaysBefore = clamped
        _uiState.update {
            it.copy(
                reminderDaysBefore = clamped,
                userMessage = "یادآور روی $clamped روز پیش از سررسید تنظیم شد".toPersianDigits(),
                isErrorMessage = false
            )
        }
        if (settingsRepository.isFinancialRemindersEnabled) {
            viewModelScope.launch {
                runCatching {
                    com.example.util.FinancialReminderChecker.checkAndNotify(context.applicationContext)
                }
            }
        }
    }

    fun setBiometricEnabled(enabled: Boolean) {
        appLockRepository.setLockEnabled(enabled)
        _uiState.update {
            it.copy(
                isBiometricEnabled = enabled,
                userMessage = if (enabled) "قفل امنیتی برنامه فعال شد" else "قفل امنیتی برنامه غیرفعال شد",
                isErrorMessage = false
            )
        }
    }

    fun setLockGraceMs(graceMs: Long) {
        appLockRepository.setLockGraceMs(graceMs)
        _uiState.update {
            it.copy(
                lockGraceMs = graceMs,
                userMessage = "مهلت قفل مجدد ذخیره شد",
                isErrorMessage = false
            )
        }
    }

    fun setSecureScreenEnabled(enabled: Boolean) {
        appLockRepository.setSecureScreenEnabled(enabled)
        _uiState.update {
            it.copy(
                isSecureScreenEnabled = enabled,
                userMessage = if (enabled) "حفاظت صفحه در برنامه‌های اخیر فعال شد" else "حفاظت صفحه در برنامه‌های اخیر غیرفعال شد",
                isErrorMessage = false
            )
        }
    }

    fun showSecurityError(message: String) {
        _uiState.update {
            it.copy(
                userMessage = message,
                isErrorMessage = true
            )
        }
    }

    fun setThemeMode(mode: String) {
        settingsRepository.themeMode = mode
        onThemeChanged(mode)
        _uiState.update {
            it.copy(
                themeMode = mode,
                userMessage = "پوسته برنامه تغییر یافت"
            )
        }
    }

    suspend fun generateBackupJson(): String {
        return generatePlainBackupJson()
    }

    suspend fun createEncryptedBackupBytes(): ByteArray {
        val json = backupManager.createBackupJson()
        return com.example.data.backup.BackupCrypto.encryptBackup(json)
    }

    suspend fun createPlainBackupJsonRaw(): String {
        return backupManager.createBackupJson()
    }

    fun recordBackupCompleted(message: String) {
        val now = System.currentTimeMillis()
        settingsRepository.lastBackupTime = now
        _uiState.update {
            it.copy(
                lastBackupTime = now,
                lastBackupTimeFormatted = DateFormatter.formatDateTime(now),
                userMessage = message,
                isErrorMessage = false
            )
        }
    }

    suspend fun generateEncryptedBackup(): ByteArray {
        val encrypted = createEncryptedBackupBytes()
        recordBackupCompleted("نسخه پشتیبان امن (.ftb) با موفقیت ایجاد شد")
        return encrypted
    }

    suspend fun generatePlainBackupJson(): String {
        val json = createPlainBackupJsonRaw()
        recordBackupCompleted("نسخه پشتیبان قابل حمل (JSON) با موفقیت ایجاد شد")
        return json
    }

    fun onBytesSelectedForRestore(bytes: ByteArray) {
        if (bytes.size > MAX_BACKUP_BYTES) {
            _uiState.update {
                it.copy(
                    userMessage = "حجم فایل انتخاب‌شده بیش از حد مجاز است.",
                    isErrorMessage = true
                )
            }
            return
        }

        when (val result = com.example.data.backup.BackupCrypto.decryptBackup(bytes)) {
            is com.example.data.backup.DecryptResult.Success -> {
                validateAndPrepareRestore(result.jsonString)
            }
            is com.example.data.backup.DecryptResult.LegacyPlainJson -> {
                validateAndPrepareRestore(result.jsonString)
            }
            is com.example.data.backup.DecryptResult.Error -> {
                _uiState.update {
                    it.copy(
                        userMessage = result.message,
                        isErrorMessage = true
                    )
                }
            }
        }
    }

    fun onFileSelectedForRestore(jsonString: String) {
        onTextSelectedForRestore(jsonString)
    }

    fun onTextSelectedForRestore(rawText: String) {
        if (rawText.length > MAX_BACKUP_BYTES) {
            _uiState.update {
                it.copy(
                    userMessage = "حجم متن وارد‌شده بیش از حد مجاز است.",
                    isErrorMessage = true
                )
            }
            return
        }

        when (val result = com.example.data.backup.BackupCrypto.decryptFromString(rawText)) {
            is com.example.data.backup.DecryptResult.Success -> {
                validateAndPrepareRestore(result.jsonString)
            }
            is com.example.data.backup.DecryptResult.LegacyPlainJson -> {
                validateAndPrepareRestore(result.jsonString)
            }
            is com.example.data.backup.DecryptResult.Error -> {
                _uiState.update {
                    it.copy(
                        userMessage = result.message,
                        isErrorMessage = true
                    )
                }
            }
        }
    }

    private fun validateAndPrepareRestore(jsonString: String) {
        when (val validation = backupManager.validateBackupDetailed(jsonString)) {
            is com.example.data.backup.BackupValidationResult.Invalid -> {
                _uiState.update {
                    it.copy(
                        userMessage = validation.reason,
                        isErrorMessage = true
                    )
                }
            }
            is com.example.data.backup.BackupValidationResult.Valid -> {
                _uiState.update {
                    it.copy(
                        pendingRestoreJson = jsonString,
                        showRestoreDialog = true
                    )
                }
            }
        }
    }

    fun confirmRestore() {
        val currentState = _uiState.value
        if (currentState.isLoading) return
        val jsonString = currentState.pendingRestoreJson ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, showRestoreDialog = false) }

            try {
                // 1. Actually persist pre-restore auto-backup snapshot to private storage
                val preRestoreJson = backupManager.createBackupJson()
                val autoSavedAt = autoBackupStorage?.saveAutoBackup(preRestoreJson) ?: 0L
                if (autoSavedAt > 0L) {
                    settingsRepository.lastAutoBackupTime = autoSavedAt
                }

                // 2. Perform validated atomic restoration
                when (val restoreResult = backupManager.restoreBackupDetailed(jsonString)) {
                    is com.example.data.backup.BackupRestoreResult.Success -> {
                        val now = System.currentTimeMillis()
                        settingsRepository.lastBackupTime = now
                        onDataRestored()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                lastBackupTime = now,
                                lastBackupTimeFormatted = DateFormatter.formatDateTime(now),
                                hasAutoBackup = autoBackupStorage?.hasAutoBackup() == true,
                                lastAutoBackupFormatted = if (autoSavedAt > 0L) DateFormatter.formatDateTime(autoSavedAt) else it.lastAutoBackupFormatted,
                                pendingRestoreJson = null,
                                userMessage = "اطلاعات با موفقیت بازیابی شدند و پشتیبان خودکار قبلی ذخیره شد",
                                isErrorMessage = false
                            )
                        }
                    }
                    is com.example.data.backup.BackupRestoreResult.Failure -> {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                hasAutoBackup = autoBackupStorage?.hasAutoBackup() == true,
                                lastAutoBackupFormatted = if (autoSavedAt > 0L) DateFormatter.formatDateTime(autoSavedAt) else it.lastAutoBackupFormatted,
                                pendingRestoreJson = null,
                                userMessage = restoreResult.reason,
                                isErrorMessage = true
                            )
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _uiState.update { it.copy(isLoading = false) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        pendingRestoreJson = null,
                        userMessage = "خطایی رخ داد: ${e.localizedMessage}",
                        isErrorMessage = true
                    )
                }
            }
        }
    }

    fun requestRollbackAutoBackup() {
        if (_uiState.value.isLoading || autoBackupStorage?.hasAutoBackup() != true) return
        _uiState.update { it.copy(showRollbackAutoBackupDialog = true) }
    }

    fun dismissRollbackAutoBackupDialog() {
        _uiState.update { it.copy(showRollbackAutoBackupDialog = false) }
    }

    fun confirmRollbackAutoBackup() {
        if (_uiState.value.isLoading) return
        val storage = autoBackupStorage ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, showRollbackAutoBackupDialog = false) }
            try {
                val savedJson = storage.readAutoBackup()
                if (savedJson.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            hasAutoBackup = false,
                            userMessage = "فایل پشتیبان خودکار یافت نشد.",
                            isErrorMessage = true
                        )
                    }
                    return@launch
                }

                when (val restoreResult = backupManager.restoreBackupDetailed(savedJson)) {
                    is com.example.data.backup.BackupRestoreResult.Success -> {
                        onDataRestored()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                userMessage = "اطلاعات با موفقیت به آخرین پشتیبان خودکار بازگردانده شد",
                                isErrorMessage = false
                            )
                        }
                    }
                    is com.example.data.backup.BackupRestoreResult.Failure -> {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                userMessage = restoreResult.reason,
                                isErrorMessage = true
                            )
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _uiState.update { it.copy(isLoading = false) }
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        userMessage = "خطا در بازگشت به پشتیبان خودکار: ${e.localizedMessage}",
                        isErrorMessage = true
                    )
                }
            }
        }
    }

    fun dismissRestoreDialog() {
        _uiState.update {
            it.copy(
                showRestoreDialog = false,
                pendingRestoreJson = null
            )
        }
    }

    fun clearUserMessage() {
        _uiState.update { it.copy(userMessage = null) }
    }

    class Factory(
        private val settingsRepository: SettingsRepository,
        private val appLockRepository: AppLockRepository,
        private val backupManager: BackupManager,
        private val accountRepository: AccountRepository,
        private val autoBackupStorage: com.example.data.backup.AutoBackupStorage? = null,
        private val onThemeChanged: (String) -> Unit,
        private val onDataRestored: () -> Unit = {}
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(
                settingsRepository = settingsRepository,
                appLockRepository = appLockRepository,
                backupManager = backupManager,
                accountRepository = accountRepository,
                autoBackupStorage = autoBackupStorage,
                onThemeChanged = onThemeChanged,
                onDataRestored = onDataRestored
            ) as T
        }
    }

    companion object {
        const val MAX_BACKUP_BYTES = 25_000_000
    }
}
