/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.presentation.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.database.widget.WidgetConfigEntity
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.services.ListeningModes
import kotlin.io.encoding.ExperimentalEncodingApi

class NoiseControlWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val configs = (context.applicationContext as LibrePodsApplication).widgetConfigRepository.widgetConfigs.value
        for (id in appWidgetIds) {
            val address = configs.find { it.appWidgetId == id }?.macAddress
            update(context, appWidgetManager, id, LibrePodsService.listeningModes.value.find { it.address == address })
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        (context.applicationContext as LibrePodsApplication).widgetConfigRepository.removeWidgets(appWidgetIds)
    }

    companion object {
        internal suspend fun observe(context: Context, configs: Flow<List<WidgetConfigEntity>>) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, NoiseControlWidget::class.java)
            combine(configs, LibrePodsService.listeningModes) { widgets, modes ->
                widgets.associate { widget ->
                    widget.appWidgetId to modes.find { it.address == widget.macAddress }
                }
            }.collect { widgets ->
                if (widgets.isEmpty()) return@collect
                for (id in manager.getAppWidgetIds(component)) {
                    update(context, manager, id, widgets[id])
                }
            }
        }

        internal fun update(context: Context, manager: AppWidgetManager, id: Int, modes: ListeningModes?) {
            val views = RemoteViews(context.packageName, R.layout.listening_mode_widget)
            fun button(view: Int, mode: Int) {
                val background = if (modes?.current == mode) {
                    R.drawable.shape_widget_button_active
                } else {
                    R.drawable.shape_widget_button_middle
                }
                views.setInt(view, "setBackgroundResource", background)
                val intent = Intent(context, LibrePodsService::class.java).apply {
                    action = LibrePodsIntents.ACTION_SET_ANC_MODE
                    // Extras alone do not distinguish PendingIntents for two widgets.
                    identifier = "anc/$id/$mode"
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    putExtra(LibrePodsIntents.Extras.ANC_MODE, mode)
                }
                views.setOnClickPendingIntent(view, PendingIntent.getForegroundService(
                    context, mode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ))
            }
            button(R.id.widget_off_button, 1)
            button(R.id.widget_transparency_button, 3)
            button(R.id.widget_adaptive_button, 4)
            button(R.id.widget_anc_button, 2)
            views.setViewVisibility(R.id.widget_off_button, if (modes?.allowOff == true) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_adaptive_button, if (modes?.adaptive == true) View.VISIBLE else View.GONE)
            manager.updateAppWidget(id, views)
        }
    }
}
