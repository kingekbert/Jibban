package com.example.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeType
import com.example.data.local.relation.RecurringWithDetails

object ReminderNotificationHelper {
    private const val CHANNEL_ID = "jeebban_reminders_channel"
    private const val CHANNEL_NAME = "یادآور چک‌ها و اقساط"
    private const val CHANNEL_DESC = "اعلان یادآوری سررسید چک‌های صیادی، اقساط وام و تراکنش‌های دوره‌ای"
    private const val CHEQUE_NOTIFICATION_ID = 4201
    private const val RECURRING_NOTIFICATION_ID = 4202

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = CHANNEL_DESC
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun buildRoutePendingIntent(context: Context, routeKey: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("navigate_to", routeKey)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(context, requestCode, intent, flags)
    }

    fun showChequeReminders(context: Context, dueCheques: List<ChequeEntity>): Boolean {
        if (dueCheques.isEmpty() || !hasNotificationPermission(context)) return false
        ensureChannel(context)

        val count = dueCheques.size
        val first = dueCheques.first()
        val typeText = if (first.type == ChequeType.PAYABLE) "پرداختی" else "دریافتی"
        val dueStr = DateFormatter.formatDate(first.dueDate)
        val amountStr = AmountFormatter.formatRial(first.amount)

        val title = if (count == 1) {
            "یادآور سررسید چک $typeText"
        } else {
            "یادآور سررسید ${count.toPersianDigits()} چک صیادی"
        }

        val contentText = if (count == 1) {
            val party = first.partyName.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            "چک $typeText$party به مبلغ $amountStr — سررسید: $dueStr"
        } else {
            val totalStr = AmountFormatter.formatRial(dueCheques.sumOf { it.amount })
            "نزدیک‌ترین مورد: چک $typeText به مبلغ $amountStr ($dueStr) — مجموع: $totalStr"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_wallet)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(buildRoutePendingIntent(context, "cheques", CHEQUE_NOTIFICATION_ID))
            .build()

        return notifySafely(context, CHEQUE_NOTIFICATION_ID, notification)
    }

    fun showRecurringReminders(context: Context, dueItems: List<RecurringWithDetails>): Boolean {
        if (dueItems.isEmpty() || !hasNotificationPermission(context)) return false
        ensureChannel(context)

        val count = dueItems.size
        val first = dueItems.first().recurring
        val dueStr = DateFormatter.formatDate(first.nextDueDate)
        val amountStr = AmountFormatter.formatRial(first.amount)

        val title = if (count == 1) {
            if (first.isInstallment) "یادآور سررسید قسط" else "یادآور تراکنش دوره‌ای"
        } else {
            "یادآور ${count.toPersianDigits()} قسط و تراکنش دوره‌ای"
        }

        val contentText = if (count == 1) {
            "«${first.title}» به مبلغ $amountStr — سررسید: $dueStr"
        } else {
            val totalStr = AmountFormatter.formatRial(dueItems.sumOf { it.recurring.amount })
            "نزدیک‌ترین مورد: «${first.title}» ($dueStr) — مجموع: $totalStr"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_wallet)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(buildRoutePendingIntent(context, "recurring", RECURRING_NOTIFICATION_ID))
            .build()

        return notifySafely(context, RECURRING_NOTIFICATION_ID, notification)
    }

    private fun notifySafely(
        context: Context,
        notificationId: Int,
        notification: android.app.Notification
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            true
        } catch (_: SecurityException) {
            // Permission may have been revoked between check and notify
            false
        }
    }
}
