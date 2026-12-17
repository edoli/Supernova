package com.supernova.agent

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Keep prompts, results and account details off the home screen. */
class AgentWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.agent_widget)
        fun target(id: Int, activity: Class<*>) {
            views.setOnClickPendingIntent(id, PendingIntent.getActivity(context, id,
                Intent(context, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        }
        target(R.id.widgetTask, TaskActivity::class.java)
        target(R.id.widgetTools, AgentSettingsActivity::class.java)
        manager.updateAppWidget(ids, views)
    }
}
