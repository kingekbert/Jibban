package com.example.util

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.example.data.local.FinTrackDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

class FinancialReminderJobService : JobService() {

    private var reminderJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val appContext = applicationContext
        val prefs = Preferences(appContext)
        if (!prefs.isFinancialRemindersEnabled) {
            jobFinished(params, false)
            return false
        }

        reminderJob?.cancel()
        reminderJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                FinancialReminderChecker.checkAndNotify(appContext)
            } catch (_: Throwable) {
                // Swallow background reminder errors cleanly
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        reminderJob?.cancel()
        reminderJob = null
        return true
    }
}

object FinancialReminderChecker {
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private val checkMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun checkAndNotify(
        context: Context,
        databaseOverride: FinTrackDatabase? = null
    ) {
        if (!checkMutex.tryLock()) return
        try {
            val appContext = context.applicationContext
            val prefs = Preferences(appContext)
            if (!prefs.isFinancialRemindersEnabled) return

            val daysBefore = prefs.reminderDaysBefore
            val cutoff = System.currentTimeMillis() + (daysBefore * DAY_MS)
            val dayStamp = LocalDate.now(ZoneId.systemDefault()).toString()
            val alreadyNotified = prefs.getNotifiedReminderKeysForDay(dayStamp).toMutableSet()
            var keysUpdated = false

            val db = databaseOverride ?: FinTrackDatabase.getInstance(appContext)

            val dueCheques = runCatching {
                db.chequeDao().getDueBefore(cutoff).first()
            }.getOrDefault(emptyList())

            if (dueCheques.isEmpty()) {
                ReminderNotificationHelper.cancelChequeReminders(appContext)
            } else {
                val freshCheques = dueCheques.filter { cheque ->
                    val key = "cheque_${cheque.id}_${cheque.dueDate}"
                    key !in alreadyNotified
                }
                if (freshCheques.isNotEmpty() &&
                    ReminderNotificationHelper.showChequeReminders(appContext, freshCheques)
                ) {
                    freshCheques.forEach { alreadyNotified.add("cheque_${it.id}_${it.dueDate}") }
                    keysUpdated = true
                }
            }

            val dueRecurring = runCatching {
                db.recurringDao().getDueBefore(cutoff).first()
            }.getOrDefault(emptyList())

            val activeDueRecurring = dueRecurring.filter { item ->
                val rec = item.recurring
                val isCompletedInstallment = rec.isInstallment &&
                    rec.totalInstallments != null &&
                    rec.paidInstallments >= rec.totalInstallments
                rec.isActive && !isCompletedInstallment
            }
            if (activeDueRecurring.isEmpty()) {
                ReminderNotificationHelper.cancelRecurringReminders(appContext)
            } else {
                val freshRecurring = activeDueRecurring.filter { item ->
                    val rec = item.recurring
                    val key = "recurring_${rec.id}_${rec.nextDueDate}"
                    key !in alreadyNotified
                }
                if (freshRecurring.isNotEmpty() &&
                    ReminderNotificationHelper.showRecurringReminders(appContext, freshRecurring)
                ) {
                    freshRecurring.forEach {
                        alreadyNotified.add("recurring_${it.recurring.id}_${it.recurring.nextDueDate}")
                    }
                    keysUpdated = true
                }
            }

            if (keysUpdated) {
                prefs.saveNotifiedReminderKeysForDay(dayStamp, alreadyNotified)
            }
        } finally {
            checkMutex.unlock()
        }
    }
}

object FinancialReminderScheduler {
    const val JOB_ID = 7302
    private const val INTERVAL_MS = 12L * 60L * 60L * 1000L

    fun schedule(context: Context, forceReschedule: Boolean = false) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val componentName = ComponentName(context, FinancialReminderJobService::class.java)
        if (!forceReschedule) {
            val existing = runCatching { scheduler.getPendingJob(JOB_ID) }.getOrNull()
            if (existing != null &&
                existing.service == componentName &&
                existing.intervalMillis == INTERVAL_MS
            ) {
                return
            }
        }
        val jobInfo = JobInfo.Builder(JOB_ID, componentName)
            .setPeriodic(INTERVAL_MS)
            .setPersisted(true)
            .build()

        runCatching {
            scheduler.cancel(JOB_ID)
            scheduler.schedule(jobInfo)
        }
    }

    fun cancel(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        runCatching {
            scheduler.cancel(JOB_ID)
        }
    }

    fun syncSchedule(context: Context, forceReschedule: Boolean = false) {
        val appContext = context.applicationContext
        val prefs = Preferences(appContext)
        if (prefs.isFinancialRemindersEnabled) {
            schedule(appContext, forceReschedule = forceReschedule)
        } else {
            cancel(appContext)
        }
    }
}
