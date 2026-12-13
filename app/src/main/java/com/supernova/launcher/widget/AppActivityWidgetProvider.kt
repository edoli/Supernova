package com.supernova.launcher.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import com.supernova.launcher.appGraph

class FrequentAppsWidget : AppActivityWidgetProvider()
class RecentAppsWidget : AppActivityWidgetProvider()
class NewAndUpdatedAppsWidget : AppActivityWidgetProvider()

abstract class AppActivityWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        sync(context, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        sync(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        context.appGraph.activityWidgets.appearance.remove(appWidgetIds)
        sync(context)
    }

    private fun sync(context: Context, forceIds: IntArray = intArrayOf()) {
        val pending = goAsync()
        context.appGraph.activityWidgets.syncHosts(forceIds) { pending?.finish() }
    }
}
