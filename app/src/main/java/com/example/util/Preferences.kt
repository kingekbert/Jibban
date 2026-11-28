package com.example.util

import android.content.Context
import android.content.SharedPreferences

class Preferences(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(
        Constants.PREFS_NAME,
        Context.MODE_PRIVATE
    )

    var lastAccountId: Long
        get() = prefs.getLong(Constants.KEY_LAST_ACCOUNT_ID, Constants.DEFAULT_ACCOUNT_ID)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_ACCOUNT_ID, value).apply()

    var lastToAccountId: Long
        get() = prefs.getLong(Constants.KEY_LAST_TO_ACCOUNT_ID, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_TO_ACCOUNT_ID, value).apply()

    var lastCategoryId: Long
        get() = prefs.getLong(Constants.KEY_LAST_CATEGORY_ID, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_CATEGORY_ID, value).apply()

    var lastExpenseCategoryId: Long
        get() = prefs.getLong(Constants.KEY_LAST_EXPENSE_CATEGORY_ID, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_EXPENSE_CATEGORY_ID, value).apply()

    var lastIncomeCategoryId: Long
        get() = prefs.getLong(Constants.KEY_LAST_INCOME_CATEGORY_ID, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_INCOME_CATEGORY_ID, value).apply()

    var themeMode: String
        get() = prefs.getString(Constants.KEY_THEME_MODE, "SYSTEM") ?: "SYSTEM"
        set(value) {
            prefs.edit().putString(Constants.KEY_THEME_MODE, value).apply()
            try {
                com.example.widget.WidgetStatusHelper.updateAllWidgets(context)
            } catch (e: Exception) {
                // Ignore widget update failures
            }
        }

    var lastBackupTime: Long
        get() = prefs.getLong(Constants.KEY_LAST_BACKUP_TIME, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_BACKUP_TIME, value).apply()

    var isBiometricEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_BIOMETRIC_ENABLED, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_BIOMETRIC_ENABLED, value).apply()

    var isSecureScreenEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_SECURE_SCREEN_ENABLED, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_SECURE_SCREEN_ENABLED, value).apply()

    var lockGraceMs: Long
        get() = prefs.getLong(Constants.KEY_LOCK_GRACE_MS, Constants.DEFAULT_LOCK_GRACE_MS)
        set(value) = prefs.edit().putLong(Constants.KEY_LOCK_GRACE_MS, value.coerceAtLeast(0L)).apply()

    var lastBackgroundAt: Long
        get() = prefs.getLong(Constants.KEY_LAST_BACKGROUND_AT, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_BACKGROUND_AT, value).apply()

    var isPeriodicSmsScanEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_PERIODIC_SMS_SCAN_ENABLED, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_PERIODIC_SMS_SCAN_ENABLED, value).apply()

    var periodicSmsScanIntervalHours: Int
        get() = prefs.getInt(
            Constants.KEY_PERIODIC_SMS_SCAN_INTERVAL_HOURS,
            Constants.DEFAULT_PERIODIC_SMS_SCAN_HOURS
        ).coerceIn(1, 24)
        set(value) = prefs.edit()
            .putInt(Constants.KEY_PERIODIC_SMS_SCAN_INTERVAL_HOURS, value.coerceIn(1, 24))
            .apply()

    var notifiedSmsHashes: Set<String>
        get() = prefs.getStringSet(Constants.KEY_NOTIFIED_SMS_HASHES, emptySet())?.toSet() ?: emptySet()
        set(value) {
            val trimmed = if (value.size > 200) value.toList().takeLast(200).toSet() else value
            prefs.edit().putStringSet(Constants.KEY_NOTIFIED_SMS_HASHES, trimmed).apply()
        }

    var smsScanDays: Int
        get() = prefs.getInt(Constants.KEY_SMS_SCAN_DAYS, Constants.DEFAULT_SMS_SCAN_DAYS).coerceIn(1, 365)
        set(value) = prefs.edit().putInt(Constants.KEY_SMS_SCAN_DAYS, value.coerceIn(1, 365)).apply()

    var lastAutoBackupTime: Long
        get() = prefs.getLong(Constants.KEY_LAST_AUTO_BACKUP_TIME, 0L)
        set(value) = prefs.edit().putLong(Constants.KEY_LAST_AUTO_BACKUP_TIME, value).apply()

    var isFinancialRemindersEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_FINANCIAL_REMINDERS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_FINANCIAL_REMINDERS_ENABLED, value).apply()

    var reminderDaysBefore: Int
        get() = prefs.getInt(
            Constants.KEY_REMINDER_DAYS_BEFORE,
            Constants.DEFAULT_REMINDER_DAYS_BEFORE
        ).coerceIn(1, 14)
        set(value) = prefs.edit()
            .putInt(Constants.KEY_REMINDER_DAYS_BEFORE, value.coerceIn(1, 14))
            .apply()

    fun getNotifiedReminderKeysForDay(dayStamp: String): Set<String> {
        val savedDay = prefs.getString(Constants.KEY_NOTIFIED_REMINDERS_DAY, null)
        if (savedDay != dayStamp) return emptySet()
        return prefs.getStringSet(Constants.KEY_NOTIFIED_REMINDER_KEYS, emptySet())?.toSet() ?: emptySet()
    }

    fun saveNotifiedReminderKeysForDay(dayStamp: String, keys: Set<String>) {
        prefs.edit()
            .putString(Constants.KEY_NOTIFIED_REMINDERS_DAY, dayStamp)
            .putStringSet(Constants.KEY_NOTIFIED_REMINDER_KEYS, keys)
            .apply()
    }
}

object BalancePrivacyState {
    private val _isBalanceHidden = kotlinx.coroutines.flow.MutableStateFlow(true)
    val isBalanceHidden: kotlinx.coroutines.flow.StateFlow<Boolean> = _isBalanceHidden

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = context.applicationContext.getSharedPreferences(
                Constants.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            _isBalanceHidden.value = prefs.getBoolean(Constants.KEY_BALANCE_HIDDEN, true)
            initialized = true
        }
    }

    fun toggle(context: Context) {
        setHidden(context, !_isBalanceHidden.value)
    }

    fun setHidden(context: Context, hidden: Boolean) {
        _isBalanceHidden.value = hidden
        initialized = true
        val prefs = context.applicationContext.getSharedPreferences(
            Constants.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        prefs.edit().putBoolean(Constants.KEY_BALANCE_HIDDEN, hidden).apply()
    }
}
