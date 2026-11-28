package com.example.util

object Constants {
    const val DATABASE_NAME = "fintrack_database.db"
    const val PREFS_NAME = "fintrack_preferences"

    // Preference Keys
    const val KEY_LAST_ACCOUNT_ID = "key_last_account_id"
    const val KEY_LAST_TO_ACCOUNT_ID = "key_last_to_account_id"
    const val KEY_LAST_CATEGORY_ID = "key_last_category_id"
    const val KEY_LAST_EXPENSE_CATEGORY_ID = "key_last_expense_category_id"
    const val KEY_LAST_INCOME_CATEGORY_ID = "key_last_income_category_id"
    const val KEY_THEME_MODE = "key_theme_mode"
    const val KEY_LAST_BACKUP_TIME = "key_last_backup_time"
    const val KEY_BIOMETRIC_ENABLED = "key_biometric_enabled"
    const val KEY_SECURE_SCREEN_ENABLED = "key_secure_screen_enabled"
    const val KEY_LOCK_GRACE_MS = "key_lock_grace_ms"
    const val KEY_LAST_BACKGROUND_AT = "key_last_background_at"
    const val KEY_PERIODIC_SMS_SCAN_ENABLED = "key_periodic_sms_scan_enabled"
    const val KEY_PERIODIC_SMS_SCAN_INTERVAL_HOURS = "key_periodic_sms_scan_interval_hours"
    const val KEY_NOTIFIED_SMS_HASHES = "key_notified_sms_hashes"
    const val KEY_BALANCE_HIDDEN = "key_balance_hidden"
    const val KEY_SMS_SCAN_DAYS = "key_sms_scan_days"
    const val KEY_LAST_AUTO_BACKUP_TIME = "key_last_auto_backup_time"
    const val KEY_FINANCIAL_REMINDERS_ENABLED = "key_financial_reminders_enabled"
    const val KEY_REMINDER_DAYS_BEFORE = "key_reminder_days_before"
    const val KEY_NOTIFIED_REMINDERS_DAY = "key_notified_reminders_day"
    const val KEY_NOTIFIED_REMINDER_KEYS = "key_notified_reminder_keys"

    // Default Values
    const val DEFAULT_ACCOUNT_ID = 1L
    const val DEFAULT_LOCK_GRACE_MS = 30_000L
    const val DEFAULT_PERIODIC_SMS_SCAN_HOURS = 2
    const val DEFAULT_SMS_SCAN_DAYS = 30
    const val DEFAULT_REMINDER_DAYS_BEFORE = 3
}
