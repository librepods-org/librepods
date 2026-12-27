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

package me.kavishdevar.librepods.presentation.widgets

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.util.SizeF
import android.util.TypedValue
import android.widget.RemoteViews
import kotlinx.coroutines.flow.MutableSharedFlow
import me.kavishdevar.librepods.R

class BatteryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        refresh.tryEmit(Unit)
    }

    companion object {
        internal val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        // The launcher picks a layout for each instance, including after a resize.
        internal fun layouts(compact: RemoteViews, showPhone: Boolean): RemoteViews {
            val large = RemoteViews(compact)
            fun square(id: Int, size: Float) {
                large.setViewLayoutWidth(id, size, TypedValue.COMPLEX_UNIT_DIP)
                large.setViewLayoutHeight(id, size, TypedValue.COMPLEX_UNIT_DIP)
            }
            for (id in intArrayOf(R.id.phone_battery_ring, R.id.left_battery_ring, R.id.right_battery_ring, R.id.case_battery_ring)) {
                square(id, 64f)
            }
            for (id in intArrayOf(R.id.phone_battery_icon, R.id.left_battery_icon, R.id.right_battery_icon, R.id.case_battery_icon)) {
                square(id, 30f)
            }
            for (id in intArrayOf(R.id.phone_battery_widget, R.id.left_battery_widget, R.id.right_battery_widget, R.id.case_battery_widget)) {
                large.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, 17f)
            }
            val columns = if (showPhone) 4 else 3
            return RemoteViews(mapOf(SizeF(1f, 1f) to compact, SizeF(72f * columns, 112f) to large))
        }
    }
}
