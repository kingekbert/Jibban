package com.example.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context

/**
 * Exported AppWidgetProvider strictly limited to Android system AppWidget lifecycle events.
 * Internal widget actions are isolated in the non-exported [WidgetActionReceiver].
 */
class SmsScanWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        WidgetStatusHelper.updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetStatusHelper.updateAllWidgets(context)
    }
}
