package com.example

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.data.local.SeedData
import com.example.di.AppModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

class FinTrackApp : Application() {
    lateinit var appModule: AppModule
        private set

    override fun onCreate() {
        super.onCreate()
        appModule = AppModule(this)
        com.example.util.SmsScanNotificationHelper.ensureChannel(this)
        com.example.util.SmsScanScheduler.syncSchedule(this)
        com.example.util.ReminderNotificationHelper.ensureChannel(this)
        com.example.util.FinancialReminderScheduler.syncSchedule(this)

        // Observe whole-process foreground/background lifecycle for App Lock
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    appModule.appLockRepository.onAppForegrounded()
                    com.example.widget.WidgetStatusHelper.updateAllWidgets(this@FinTrackApp)
                }

                override fun onStop(owner: LifecycleOwner) {
                    appModule.appLockRepository.onAppBackgrounded()
                    if (appModule.appLockRepository.lockEnabled.value) {
                        com.example.widget.WidgetStatusHelper.updateAllWidgets(this@FinTrackApp)
                    }
                }
            }
        )

        // Keep home-screen widgets synchronized whenever App Lock enablement or lock state changes
        CoroutineScope(Dispatchers.Default).launch {
            kotlinx.coroutines.flow.combine(
                appModule.appLockRepository.lockEnabled,
                appModule.appLockRepository.locked
            ) { enabled, locked -> enabled to locked }
                .collect {
                    com.example.widget.WidgetStatusHelper.updateAllWidgets(this@FinTrackApp)
                }
        }

        // Seed default categories and account on first launch if database is empty
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val existingCategories = appModule.database.categoryDao().getAll().firstOrNull()
                if (existingCategories.isNullOrEmpty()) {
                    SeedData.insertDefaults(
                        accountDao = appModule.database.accountDao(),
                        categoryDao = appModule.database.categoryDao()
                    )
                } else {
                    SeedData.ensureDebtCategories(appModule.database.categoryDao())
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
