package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.example.FinTrackApp
import com.example.MainActivity
import com.example.R
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionType
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.AmountFormatter
import com.example.util.BankUtils
import com.example.util.DateFormatter
import com.example.util.JalaliDate
import com.example.util.toPersianDigits
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking

object WidgetStatusHelper {
    private const val PREFS_NAME = "jeebban_widget_prefs"
    private const val KEY_LAST_SCAN_TIME = "last_scan_time"
    private const val KEY_LAST_NEW_COUNT = "last_new_count"
    private const val KEY_CURRENT_TX_INDEX = "widget_current_tx_index"
    private const val KEY_SCAN_IN_PROGRESS_AT = "widget_scan_in_progress_at"
    private const val SCAN_LOCK_TIMEOUT_MS = 35_000L

    fun isScanInProgress(context: Context): Boolean {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val startedAt = prefs.getLong(KEY_SCAN_IN_PROGRESS_AT, 0L)
            startedAt > 0L && (System.currentTimeMillis() - startedAt) < SCAN_LOCK_TIMEOUT_MS
        } catch (_: Exception) {
            false
        }
    }

    fun setScanInProgress(context: Context, inProgress: Boolean) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val value = if (inProgress) System.currentTimeMillis() else 0L
            prefs.edit().putLong(KEY_SCAN_IN_PROGRESS_AT, value).commit()
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed setting scan state: ${e.javaClass.simpleName}")
        }
    }

    private fun buildScanPendingIntent(context: Context, isBusy: Boolean): PendingIntent {
        val action = if (isBusy) {
            WidgetActionReceiver.ACTION_SCAN_BUSY_NOOP
        } else {
            WidgetActionReceiver.ACTION_TRIGGER_SCAN
        }
        val requestCode = if (isBusy) 201 else 200
        val scanIntent = Intent(context, WidgetActionReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            scanIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun getCurrentTransactionIndex(context: Context): Int {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getInt(KEY_CURRENT_TX_INDEX, 0)
        } catch (e: Exception) {
            0
        }
    }

    fun setCurrentTransactionIndex(context: Context, index: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putInt(KEY_CURRENT_TX_INDEX, maxOf(0, index)).apply()
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed setting widget index: ${e.javaClass.simpleName}")
        }
    }

    fun nextTransaction(context: Context) {
        val items = WidgetDataStore.getItems(context)
        if (items.isEmpty()) return
        val current = getCurrentTransactionIndex(context)
        val next = (current + 1) % items.size
        setCurrentTransactionIndex(context, next)
        updateAllWidgets(context)
    }

    fun prevTransaction(context: Context) {
        val items = WidgetDataStore.getItems(context)
        if (items.isEmpty()) return
        val current = getCurrentTransactionIndex(context)
        val prev = if (current - 1 < 0) items.size - 1 else current - 1
        setCurrentTransactionIndex(context, prev)
        updateAllWidgets(context)
    }

    fun saveScanResult(context: Context, newSmsCount: Int, timestamp: Long = System.currentTimeMillis()) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putLong(KEY_LAST_SCAN_TIME, timestamp)
                .putInt(KEY_LAST_NEW_COUNT, newSmsCount)
                .apply()
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed saving scan result: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Updates the cached pending SMS count without overwriting KEY_LAST_SCAN_TIME.
     */
    fun updateNewSmsCount(context: Context, newSmsCount: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putInt(KEY_LAST_NEW_COUNT, maxOf(0, newSmsCount))
                .apply()
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed updating SMS count: ${e.javaClass.simpleName}")
        }
    }

    fun getLastScanTimestamp(context: Context): Long {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getLong(KEY_LAST_SCAN_TIME, 0L)
        } catch (e: Exception) {
            0L
        }
    }

    fun getLastNewSmsCount(context: Context): Int {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getInt(KEY_LAST_NEW_COUNT, 0)
        } catch (e: Exception) {
            0
        }
    }

    fun formatWidgetStatusText(
        lastScanTimestamp: Long,
        newSmsCount: Int,
        currentTimestamp: Long = System.currentTimeMillis()
    ): String {
        if (lastScanTimestamp <= 0L) {
            return "هنوز اسکن نشده"
        }

        val elapsedMs = maxOf(0L, currentTimestamp - lastScanTimestamp)
        val elapsedMinutes = elapsedMs / (60 * 1000)

        val timeStr = when {
            elapsedMinutes < 1 -> "الان"
            elapsedMinutes < 60 -> "${elapsedMinutes.toPersianDigits()} دقیقه پیش"
            elapsedMinutes < 1440 -> "${(elapsedMinutes / 60).toPersianDigits()} ساعت پیش"
            else -> "${(elapsedMinutes / 1440).toPersianDigits()} روز پیش"
        }

        val countStr = if (newSmsCount > 0) {
            "${newSmsCount.toPersianDigits()} پیامک جدید"
        } else {
            "بدون پیامک جدید"
        }

        return "آخرین اسکن: $timeStr — $countStr"
    }

    fun formatScanSummary(newSmsCount: Int, elapsedMinutes: Long): String {
        val countStr = if (newSmsCount > 0) {
            "${newSmsCount.toPersianDigits()} پیامک جدید"
        } else {
            "بدون پیامک جدید"
        }

        val timeStr = when {
            elapsedMinutes <= 0 -> "الان"
            elapsedMinutes < 60 -> "${elapsedMinutes.toPersianDigits()} دقیقه پیش"
            elapsedMinutes < 1440 -> "${(elapsedMinutes / 60).toPersianDigits()} ساعت پیش"
            else -> "${(elapsedMinutes / 1440).toPersianDigits()} روز پیش"
        }

        return "$countStr — $timeStr"
    }

    fun formatSmsDateTime(timestamp: Long): String {
        return try {
            val validTs = if (timestamp > 0L) timestamp else System.currentTimeMillis()
            val jalali = JalaliDate.fromTimestamp(validTs)
            val zonedDateTime = java.time.Instant.ofEpochMilli(validTs).atZone(java.time.ZoneId.systemDefault())
            val hour = zonedDateTime.hour.toString().padStart(2, '0').toPersianDigits()
            val minute = zonedDateTime.minute.toString().padStart(2, '0').toPersianDigits()
            val monthNames = arrayOf(
                "", "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
                "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند"
            )
            val monthStr = if (jalali.month in 1..12) monthNames[jalali.month] else ""
            val dayStr = jalali.day.toString().toPersianDigits()
            "$dayStr $monthStr — ساعت $hour:$minute"
        } catch (e: Exception) {
            DateFormatter.formatShort(timestamp)
        }
    }

    fun filterUnregisteredSms(items: List<ScannedSmsItem>): List<ScannedSmsItem> {
        return items.filter { !it.isRegistered }
    }

    fun setTemporaryStatus(context: Context, status: String) {
        if (WidgetQuickRegister.isAppLocked(context)) {
            updateAllWidgets(context)
            return
        }
        try {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, SmsScanWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
            if (appWidgetIds != null && appWidgetIds.isNotEmpty()) {
                val isDark = isDarkThemeActive(context)
                val titleColor = if (isDark) 0xFF6DD59B.toInt() else 0xFF145A32.toInt()
                val busyPendingIntent = buildScanPendingIntent(context, isBusy = true)
                for (id in appWidgetIds) {
                    val views = RemoteViews(context.packageName, R.layout.widget_sms_scan)
                    views.setTextViewText(R.id.widget_tv_status, status)
                    views.setInt(R.id.widget_btn_scan, "setBackgroundResource", R.drawable.widget_btn_scan_busy_bg)
                    views.setTextViewText(R.id.widget_tv_scan_label, "در حال اسکن...")
                    views.setOnClickPendingIntent(R.id.widget_btn_scan, busyPendingIntent)
                    views.setViewVisibility(R.id.widget_card_flipper, View.GONE)
                    views.setViewVisibility(R.id.widget_empty_view, View.VISIBLE)
                    views.setImageViewResource(R.id.iv_widget_empty_icon, R.drawable.ic_widget_check)
                    views.setTextViewText(R.id.widget_tv_empty_title, "در حال بررسی پیامک‌های بانکی...")
                    views.setTextColor(R.id.widget_tv_empty_title, titleColor)
                    views.setTextViewText(R.id.widget_tv_empty_sub, "لطفاً چند لحظه صبر کنید")
                    appWidgetManager.partiallyUpdateAppWidget(id, views)
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed setting temporary widget status: ${e.javaClass.simpleName}")
        }
    }

    fun updateAllWidgets(context: Context) {
        try {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, SmsScanWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
            if (appWidgetIds != null && appWidgetIds.isNotEmpty()) {
                updateWidgets(context, appWidgetManager, appWidgetIds)
            }
        } catch (e: Exception) {
            android.util.Log.w("WidgetStatusHelper", "Failed updating widgets: ${e.javaClass.simpleName}")
        }
    }

    fun isDarkThemeActive(context: Context): Boolean {
        return try {
            val prefs = context.getSharedPreferences(com.example.util.Constants.PREFS_NAME, Context.MODE_PRIVATE)
            val mode = prefs.getString(com.example.util.Constants.KEY_THEME_MODE, "SYSTEM") ?: "SYSTEM"
            when (mode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> {
                    val nightModeFlags = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
                    nightModeFlags == android.content.res.Configuration.UI_MODE_NIGHT_YES
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    fun updateWidgets(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val isDark = isDarkThemeActive(context)
        val app = context.applicationContext as? FinTrackApp
        val appModule = app?.appModule ?: com.example.di.AppModule(context.applicationContext)
        val isAppLocked = appModule.appLockRepository.isEffectivelyLocked()

        // Cohesive JeebBan palette tokens matching Color.kt
        val titleColor = if (isDark) 0xFF6DD59B.toInt() else 0xFF145A32.toInt()
        val subtitleColor = if (isDark) 0xFF9BA59E.toInt() else 0xFF5F6962.toInt()
        val emptySuccessColor = if (isDark) 0xFF66D195.toInt() else 0xFF1B7A43.toInt()
        val containerBgRes = if (isDark) R.drawable.widget_bg_dark else R.drawable.widget_bg_light
        val itemBgRes = if (isDark) R.drawable.widget_item_bg_dark else R.drawable.widget_item_bg_light
        val navPillBgRes = if (isDark) R.drawable.widget_nav_pill_bg_dark else R.drawable.widget_nav_pill_bg_light
        val catBtnBg = if (isDark) R.drawable.widget_cat_btn_bg_dark else R.drawable.widget_cat_btn_bg_light
        val catBtnTextColor = if (isDark) 0xFF6DD59B.toInt() else 0xFF145A32.toInt()
        val moreBtnBg = if (isDark) R.drawable.widget_cat_more_btn_bg_dark else R.drawable.widget_cat_more_btn_bg_light
        val moreBtnTextColor = if (isDark) 0xFFD5DDD7.toInt() else 0xFF3D4540.toInt()

        val appIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val appPendingIntent = PendingIntent.getActivity(
            context,
            100,
            appIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // When App Lock is active and locked, hide all sensitive financial details and require unlock
        if (isAppLocked) {
            for (appWidgetId in appWidgetIds) {
                val views = RemoteViews(context.packageName, R.layout.widget_sms_scan)
                views.setInt(R.id.widget_container, "setBackgroundResource", containerBgRes)
                views.setOnClickPendingIntent(R.id.widget_header, appPendingIntent)

                views.setInt(R.id.widget_btn_scan, "setBackgroundResource", R.drawable.widget_btn_scan_bg)
                views.setTextViewText(R.id.widget_tv_scan_label, "ورود")
                views.setOnClickPendingIntent(R.id.widget_btn_scan, appPendingIntent)

                views.setTextViewText(R.id.widget_tv_title, context.getString(R.string.app_name))
                views.setTextColor(R.id.widget_tv_title, titleColor)
                views.setTextViewText(R.id.widget_tv_status, "محافظت‌شده با قفل برنامه")
                views.setTextColor(R.id.widget_tv_status, subtitleColor)

                views.setViewVisibility(R.id.widget_card_flipper, View.GONE)
                views.setViewVisibility(R.id.widget_empty_view, View.VISIBLE)
                views.setInt(R.id.widget_empty_view, "setBackgroundResource", itemBgRes)
                views.setImageViewResource(R.id.iv_widget_empty_icon, R.drawable.ic_widget_lock)
                views.setInt(R.id.iv_widget_empty_icon, "setColorFilter", titleColor)
                views.setTextViewText(R.id.widget_tv_empty_title, "برنامه قفل است")
                views.setTextColor(R.id.widget_tv_empty_title, titleColor)
                views.setTextViewText(
                    R.id.widget_tv_empty_sub,
                    "برای مشاهده و ثبت پیامک‌های بانکی، قفل برنامه را باز کنید"
                )
                views.setTextColor(R.id.widget_tv_empty_sub, subtitleColor)
                views.setOnClickPendingIntent(R.id.widget_empty_view, appPendingIntent)

                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
            return
        }

        val lastTime = getLastScanTimestamp(context)
        val items = WidgetDataStore.getItems(context)
        val newCount = items.size
        updateNewSmsCount(context, newCount)
        val statusText = formatWidgetStatusText(lastTime, newCount)

        val allCategories = runBlocking {
            try {
                appModule.categoryRepository.allCategories.firstOrNull() ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
        }

        val catButtonIds = listOf(
            R.id.btn_cat_1, R.id.btn_cat_2, R.id.btn_cat_3, R.id.btn_cat_4, R.id.btn_cat_5
        )

        val currentIndex = if (items.isNotEmpty()) {
            getCurrentTransactionIndex(context).coerceIn(0, items.size - 1)
        } else 0
        val currentItem = items.getOrNull(currentIndex)

        for (appWidgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_sms_scan)

            // Outer Container background
            views.setInt(R.id.widget_container, "setBackgroundResource", containerBgRes)

            // 1. Header click opens MainActivity
            views.setOnClickPendingIntent(R.id.widget_header, appPendingIntent)

            // 2. Compact Scan Pill: 100% Background Scan via non-exported WidgetActionReceiver
            val isScanningNow = isScanInProgress(context)
            views.setInt(
                R.id.widget_btn_scan,
                "setBackgroundResource",
                if (isScanningNow) R.drawable.widget_btn_scan_busy_bg else R.drawable.widget_btn_scan_bg
            )
            views.setTextViewText(
                R.id.widget_tv_scan_label,
                if (isScanningNow) "در حال اسکن..." else "اسکن"
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_scan,
                buildScanPendingIntent(context, isBusy = isScanningNow)
            )

            // 3. Title & inline Status
            views.setTextViewText(R.id.widget_tv_title, context.getString(R.string.app_name))
            views.setTextColor(R.id.widget_tv_title, titleColor)
            views.setTextViewText(R.id.widget_tv_status, statusText)
            views.setTextColor(R.id.widget_tv_status, subtitleColor)

            // 4. Single Transaction Card or Empty State
            if (currentItem != null) {
                views.setViewVisibility(R.id.widget_card_flipper, View.VISIBLE)
                views.setViewVisibility(R.id.widget_empty_view, View.GONE)
                views.setInt(R.id.widget_card_single_transaction, "setBackgroundResource", itemBgRes)

                val parsed = currentItem.parsedSms
                val isIncome = (parsed.transactionType == TransactionType.INCOME)

                // Bank Logo
                views.setImageViewResource(R.id.iv_widget_bank_logo, BankUtils.getBankLogo(parsed.bankName))

                // Colored Amount
                val amountFormatted = AmountFormatter.formatAmountWithCurrency(parsed.amount ?: 0L)
                val amountPrefix = if (isIncome) "+" else "−"
                views.setTextViewText(R.id.tv_widget_tx_amount, "$amountPrefix$amountFormatted")
                val amountColor = if (isIncome) {
                    if (isDark) 0xFF66D195.toInt() else 0xFF1B7A43.toInt()
                } else {
                    if (isDark) 0xFFF06A6A.toInt() else 0xFFC62828.toInt()
                }
                views.setTextColor(R.id.tv_widget_tx_amount, amountColor)

                // Bank Name + Date/Time
                val dateTimeStr = formatSmsDateTime(parsed.date ?: currentItem.date)
                val bankPrefix = parsed.bankName?.trim()?.takeIf { it.isNotBlank() && it != "بانک" }
                val metaText = if (bankPrefix != null) "$bankPrefix · $dateTimeStr" else dateTimeStr
                views.setTextViewText(R.id.tv_widget_tx_datetime, metaText)
                views.setTextColor(R.id.tv_widget_tx_datetime, subtitleColor)

                // Minimal Vector Stepper Pill (Only shown when multiple pending SMS exist)
                if (items.size > 1) {
                    views.setViewVisibility(R.id.widget_nav_container, View.VISIBLE)
                    views.setInt(R.id.widget_nav_container, "setBackgroundResource", navPillBgRes)
                    views.setTextViewText(
                        R.id.tv_widget_tx_counter,
                        "${(currentIndex + 1).toPersianDigits()}/${items.size.toPersianDigits()}"
                    )
                    views.setTextColor(R.id.tv_widget_tx_counter, titleColor)
                    views.setInt(R.id.btn_widget_prev_tx, "setColorFilter", titleColor)
                    views.setInt(R.id.btn_widget_next_tx, "setColorFilter", titleColor)

                    val prevIntent = Intent(context, WidgetActionReceiver::class.java).apply {
                        action = WidgetActionReceiver.ACTION_PREV_TX
                    }
                    val prevPendingIntent = PendingIntent.getBroadcast(
                        context,
                        (appWidgetId * 10000) + 300,
                        prevIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(R.id.btn_widget_prev_tx, prevPendingIntent)

                    val nextIntent = Intent(context, WidgetActionReceiver::class.java).apply {
                        action = WidgetActionReceiver.ACTION_NEXT_TX
                    }
                    val nextPendingIntent = PendingIntent.getBroadcast(
                        context,
                        (appWidgetId * 10000) + 301,
                        nextIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(R.id.btn_widget_next_tx, nextPendingIntent)
                } else {
                    views.setViewVisibility(R.id.widget_nav_container, View.GONE)
                }

                // Only show note if a genuine non-generic description was parsed
                val cleanNote = parsed.rawDescription?.trim()
                    ?.takeIf { it.isNotBlank() && it != "برداشت" && it != "واریز" }
                if (cleanNote != null) {
                    views.setViewVisibility(R.id.tv_widget_tx_note, View.VISIBLE)
                    views.setTextViewText(R.id.tv_widget_tx_note, cleanNote)
                    views.setTextColor(R.id.tv_widget_tx_note, subtitleColor)
                } else {
                    views.setViewVisibility(R.id.tv_widget_tx_note, View.GONE)
                }

                // 2x3 Category Pill Grid (Top 5 Categories honoring custom sortOrder + "همه دسته‌ها")
                val matchingCats = allCategories.filter {
                    if (isIncome) it.type == CategoryType.INCOME || it.type == CategoryType.BOTH
                    else it.type == CategoryType.EXPENSE || it.type == CategoryType.BOTH
                }
                val topCats = matchingCats.take(catButtonIds.size)

                for (i in catButtonIds.indices) {
                    val btnId = catButtonIds[i]
                    if (i < topCats.size) {
                        val cat = topCats[i]
                        views.setViewVisibility(btnId, View.VISIBLE)
                        views.setTextViewText(btnId, cat.name)
                        views.setInt(btnId, "setBackgroundResource", catBtnBg)
                        views.setTextColor(btnId, catBtnTextColor)

                        val regIntent = Intent(context, WidgetActionReceiver::class.java).apply {
                            action = WidgetActionReceiver.ACTION_REGISTER_ITEM
                            putExtra(
                                WidgetActionReceiver.EXTRA_WIDGET_ACTION,
                                WidgetActionReceiver.WIDGET_ACTION_REGISTER_CATEGORY
                            )
                            putExtra(WidgetActionReceiver.EXTRA_SMS_HASH, currentItem.smsHash)
                            putExtra(WidgetActionReceiver.EXTRA_CATEGORY_ID, cat.id)
                        }
                        val regPi = PendingIntent.getBroadcast(
                            context,
                            (appWidgetId * 10000) + (currentIndex * 10) + i,
                            regIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        views.setOnClickPendingIntent(btnId, regPi)
                    } else {
                        views.setViewVisibility(btnId, View.INVISIBLE)
                    }
                }

                // "همه دسته‌ها" button -> opens smooth Compose bottom sheet picker
                views.setViewVisibility(R.id.btn_cat_more, View.VISIBLE)
                views.setInt(R.id.btn_cat_more, "setBackgroundResource", moreBtnBg)
                views.setTextColor(R.id.btn_cat_more, moreBtnTextColor)

                val pickerIntent = Intent(context, WidgetCategoryPickerActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(WidgetActionReceiver.EXTRA_SMS_HASH, currentItem.smsHash)
                }
                val pickerPi = PendingIntent.getActivity(
                    context,
                    (appWidgetId * 10000) + (currentIndex * 10) + 9,
                    pickerIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.btn_cat_more, pickerPi)
                views.setOnClickPendingIntent(R.id.widget_card_single_transaction, pickerPi)
            } else {
                views.setViewVisibility(R.id.widget_card_flipper, View.GONE)
                views.setViewVisibility(R.id.widget_empty_view, View.VISIBLE)
                views.setInt(R.id.widget_empty_view, "setBackgroundResource", itemBgRes)
                views.setImageViewResource(R.id.iv_widget_empty_icon, R.drawable.ic_widget_check)
                views.setInt(R.id.iv_widget_empty_icon, "setColorFilter", emptySuccessColor)

                if (lastTime <= 0L) {
                    views.setTextViewText(R.id.widget_tv_empty_title, "آماده اسکن پیامک‌های بانکی")
                    views.setTextColor(R.id.widget_tv_empty_title, titleColor)
                    views.setTextViewText(R.id.widget_tv_empty_sub, "برای شناسایی تراکنش‌های جدید، دکمه «اسکن» را بزنید")
                    views.setTextColor(R.id.widget_tv_empty_sub, subtitleColor)
                } else {
                    views.setTextViewText(R.id.widget_tv_empty_title, "همه تراکنش‌ها ثبت شده‌اند")
                    views.setTextColor(R.id.widget_tv_empty_title, emptySuccessColor)
                    views.setTextViewText(R.id.widget_tv_empty_sub, "هیچ پیامک بانکی ثبت‌نشده‌ای در ۷ روز اخیر وجود ندارد")
                    views.setTextColor(R.id.widget_tv_empty_sub, subtitleColor)
                }
                views.setOnClickPendingIntent(R.id.widget_empty_view, appPendingIntent)
            }

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
