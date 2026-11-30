package com.example.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Non-exported BroadcastReceiver dedicated to internal widget actions invoked
 * exclusively through immutable explicit PendingIntents created by this app.
 */
class WidgetActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TRIGGER_SCAN = "com.example.widget.ACTION_TRIGGER_SCAN"
        const val ACTION_SCAN_BUSY_NOOP = "com.example.widget.ACTION_SCAN_BUSY_NOOP"
        const val ACTION_ITEM_CLICK = "com.example.widget.ACTION_ITEM_CLICK"
        const val ACTION_REGISTER_ITEM = "com.example.widget.ACTION_REGISTER_ITEM"
        const val ACTION_NEXT_TX = "com.example.widget.ACTION_NEXT_TX"
        const val ACTION_PREV_TX = "com.example.widget.ACTION_PREV_TX"

        const val EXTRA_WIDGET_ACTION = "widget_action"
        const val EXTRA_SMS_HASH = "extra_sms_hash"
        const val EXTRA_CATEGORY_ID = "extra_category_id"
        const val WIDGET_ACTION_PICK_CATEGORY = "PICK_CATEGORY"
        const val WIDGET_ACTION_REGISTER_CATEGORY = "REGISTER_CATEGORY"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == ACTION_SCAN_BUSY_NOOP) {
            return
        }

        // Enforce App Lock for all sensitive widget operations
        if (WidgetQuickRegister.isAppLocked(context)) {
            WidgetStatusHelper.updateAllWidgets(context)
            WidgetQuickRegister.openAppForUnlock(context)
            return
        }

        when (action) {
            ACTION_NEXT_TX -> {
                WidgetStatusHelper.nextTransaction(context)
            }
            ACTION_PREV_TX -> {
                WidgetStatusHelper.prevTransaction(context)
            }
            ACTION_TRIGGER_SCAN -> {
                if (WidgetBackgroundScanner.isCurrentlyScanning(context)) {
                    return
                }
                val pendingResult = goAsync()
                val handler = CoroutineExceptionHandler { _, throwable ->
                    Log.e("WidgetActionReceiver", "Widget scan error: ${throwable.javaClass.simpleName}")
                }
                CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
                    try {
                        WidgetBackgroundScanner.performBackgroundScan(context)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.e("WidgetActionReceiver", "Widget scan failed: ${e.javaClass.simpleName}")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            ACTION_ITEM_CLICK, ACTION_REGISTER_ITEM -> {
                val actionType = intent.getStringExtra(EXTRA_WIDGET_ACTION)
                if (actionType == WIDGET_ACTION_PICK_CATEGORY) {
                    val smsHash = intent.getStringExtra(EXTRA_SMS_HASH)?.trim().orEmpty()
                    if (smsHash.isBlank()) return
                    val hasPending = WidgetDataStore.getItems(context)
                        .any { it.smsHash == smsHash && !it.isRegistered }
                    if (!hasPending) return

                    // Forward only the validated smsHash — never forward raw untrusted extras
                    val pickerIntent = Intent(context, WidgetCategoryPickerActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra(EXTRA_SMS_HASH, smsHash)
                    }
                    context.startActivity(pickerIntent)
                } else {
                    val pendingResult = goAsync()
                    val handler = CoroutineExceptionHandler { _, throwable ->
                        Log.e("WidgetActionReceiver", "Widget quick register error: ${throwable.javaClass.simpleName}")
                    }
                    CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
                        try {
                            WidgetQuickRegister.registerFromIntent(context, intent)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Log.e("WidgetActionReceiver", "Widget quick register failed: ${e.javaClass.simpleName}")
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }
}
