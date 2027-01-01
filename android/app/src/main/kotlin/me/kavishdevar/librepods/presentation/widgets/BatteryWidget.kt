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
import kotlinx.coroutines.flow.onSubscription
import me.kavishdevar.librepods.R

class BatteryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updates.tryEmit(Unit)
    }

    companion object {
        private val updates = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        internal val refresh = updates.onSubscription { emit(Unit) }

        internal fun layouts(views: RemoteViews, showPhone: Boolean): RemoteViews {
            val columns = if (showPhone) 4 else 3
            val large = RemoteViews(views)
            val compact = RemoteViews(views)
            compact.setSizes(28f, 14f, 16f)
            // A launcher can reapply either variant to the same views after a resize.
            views.setSizes(42f, 20f, 18f)
            large.setSizes(64f, 30f, 28f)
            return RemoteViews(mapOf(SizeF(1f, 1f) to compact, SizeF(48f * columns, 62f) to views, SizeF(72f * columns, 112f) to large))
        }

        private fun RemoteViews.setSizes(ring: Float, icon: Float, labelHeight: Float) {
            fun square(id: Int, size: Float) {
                setViewLayoutWidth(id, size, TypedValue.COMPLEX_UNIT_DIP)
                setViewLayoutHeight(id, size, TypedValue.COMPLEX_UNIT_DIP)
            }

            fun component(frame: Int, image: Int, label: Int) {
                square(frame, ring)
                square(image, icon)
                setViewLayoutHeight(label, labelHeight, TypedValue.COMPLEX_UNIT_DIP)
            }

            component(R.id.phone_battery_ring, R.id.phone_battery_icon, R.id.phone_battery_widget)
            component(R.id.left_battery_ring, R.id.left_battery_icon, R.id.left_battery_widget)
            component(R.id.right_battery_ring, R.id.right_battery_icon, R.id.right_battery_widget)
            component(R.id.case_battery_ring, R.id.case_battery_icon, R.id.case_battery_widget)
        }
    }
}
