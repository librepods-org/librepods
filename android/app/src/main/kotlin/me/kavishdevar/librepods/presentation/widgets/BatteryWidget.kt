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

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.BatteryManager
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.activities.MainActivity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class BatteryWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val showPhone = prefs.getBoolean("show_phone_battery_in_widget", false)
        val useM3 = prefs.getBoolean("widget_material_style", false)

        val batteryManager = context.getSystemService(BatteryManager::class.java)
        val phoneLevel = if (showPhone && batteryManager != null) {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        } else 0
        val phoneCharging = if (showPhone && batteryManager != null) {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
        } else false

        val views = buildRemoteViews(
            context = context,
            useMaterialStyle = useM3,
            showPhoneBattery = showPhone,
            phoneLevel = phoneLevel,
            phoneCharging = phoneCharging,
            leftLevel = null,
            leftCharging = false,
            rightLevel = null,
            rightCharging = false,
            caseLevel = null,
            caseCharging = false
        )
        appWidgetManager.updateAppWidget(appWidgetIds, views)
    }

    companion object {
        fun buildRemoteViews(
            context: Context,
            useMaterialStyle: Boolean,
            showPhoneBattery: Boolean,
            phoneLevel: Int,
            phoneCharging: Boolean,
            leftLevel: Int?,
            leftCharging: Boolean,
            rightLevel: Int?,
            rightCharging: Boolean,
            caseLevel: Int?,
            caseCharging: Boolean
        ): RemoteViews {
            val layoutId = if (useMaterialStyle) R.layout.battery_widget_m3 else R.layout.battery_widget
            val views = RemoteViews(context.packageName, layoutId)

            val openActivityIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.battery_widget, openActivityIntent)

            views.setViewVisibility(
                R.id.phone_battery_widget_container,
                if (showPhoneBattery) View.VISIBLE else View.GONE
            )

            if (useMaterialStyle) {
                val colors = resolveM3Colors(context)
                val density = context.resources.displayMetrics.density
                val sizePx = (78 * density).toInt().coerceAtLeast(120)

                val tintIconIds = intArrayOf(
                    R.id.phone_main_icon,
                    R.id.left_main_icon,
                    R.id.right_main_icon,
                    R.id.case_main_icon
                )
                tintIconIds.forEach { id ->
                    views.setInt(id, "setColorFilter", colors.onSurface)
                }

                val chargingIconIds = intArrayOf(
                    R.id.phone_charging_icon,
                    R.id.left_charging_icon,
                    R.id.right_charging_icon,
                    R.id.case_charging_icon
                )
                chargingIconIds.forEach { id ->
                    views.setInt(id, "setColorFilter", colors.primary)
                }

                val textIds = intArrayOf(
                    R.id.phone_battery_widget,
                    R.id.left_battery_widget,
                    R.id.right_battery_widget,
                    R.id.case_battery_widget
                )
                textIds.forEach { id ->
                    views.setTextColor(id, colors.onSurface)
                }

                bindM3Entry(
                    views = views,
                    ringId = R.id.phone_battery_ring,
                    textId = R.id.phone_battery_widget,
                    chargingId = R.id.phone_charging_icon,
                    level = if (showPhoneBattery) phoneLevel else null,
                    charging = phoneCharging,
                    sizePx = sizePx,
                    density = density,
                    colors = colors
                )
                bindM3Entry(
                    views = views,
                    ringId = R.id.left_battery_ring,
                    textId = R.id.left_battery_widget,
                    chargingId = R.id.left_charging_icon,
                    level = leftLevel,
                    charging = leftCharging,
                    sizePx = sizePx,
                    density = density,
                    colors = colors
                )
                bindM3Entry(
                    views = views,
                    ringId = R.id.right_battery_ring,
                    textId = R.id.right_battery_widget,
                    chargingId = R.id.right_charging_icon,
                    level = rightLevel,
                    charging = rightCharging,
                    sizePx = sizePx,
                    density = density,
                    colors = colors
                )
                bindM3Entry(
                    views = views,
                    ringId = R.id.case_battery_ring,
                    textId = R.id.case_battery_widget,
                    chargingId = R.id.case_charging_icon,
                    level = caseLevel,
                    charging = caseCharging,
                    sizePx = sizePx,
                    density = density,
                    colors = colors
                )
            } else {
                views.setTextViewText(R.id.left_battery_widget, leftLevel?.let { "$it%" } ?: "")
                views.setProgressBar(R.id.left_battery_progress, 100, leftLevel ?: 0, false)
                views.setViewVisibility(R.id.left_charging_icon, if (leftCharging) View.VISIBLE else View.GONE)

                views.setTextViewText(R.id.right_battery_widget, rightLevel?.let { "$it%" } ?: "")
                views.setProgressBar(R.id.right_battery_progress, 100, rightLevel ?: 0, false)
                views.setViewVisibility(R.id.right_charging_icon, if (rightCharging) View.VISIBLE else View.GONE)

                views.setTextViewText(R.id.case_battery_widget, caseLevel?.let { "$it%" } ?: "")
                views.setProgressBar(R.id.case_battery_progress, 100, caseLevel ?: 0, false)
                views.setViewVisibility(R.id.case_charging_icon, if (caseCharging) View.VISIBLE else View.GONE)

                if (showPhoneBattery) {
                    views.setTextViewText(R.id.phone_battery_widget, "$phoneLevel%")
                    views.setViewVisibility(R.id.phone_charging_icon, if (phoneCharging) View.VISIBLE else View.GONE)
                    views.setProgressBar(R.id.phone_battery_progress, 100, phoneLevel, false)
                }
            }

            return views
        }

        private data class M3WidgetColors(
            val primary: Int,
            val track: Int,
            val onSurface: Int
        )

        private fun resolveM3Colors(context: Context): M3WidgetColors {
            val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (isNight) {
                    M3WidgetColors(
                        primary = ContextCompat.getColor(context, android.R.color.system_accent1_200),
                        track = ContextCompat.getColor(context, android.R.color.system_neutral2_700),
                        onSurface = ContextCompat.getColor(context, android.R.color.system_neutral1_50)
                    )
                } else {
                    M3WidgetColors(
                        primary = ContextCompat.getColor(context, android.R.color.system_accent1_600),
                        track = ContextCompat.getColor(context, android.R.color.system_accent2_100),
                        onSurface = ContextCompat.getColor(context, android.R.color.system_neutral1_900)
                    )
                }
            } else {
                if (isNight) {
                    M3WidgetColors(
                        primary = Color.parseColor("#D0BCFF"),
                        track = Color.parseColor("#49454F"),
                        onSurface = Color.parseColor("#E6E0E9")
                    )
                } else {
                    M3WidgetColors(
                        primary = Color.parseColor("#6750A4"),
                        track = Color.parseColor("#E8DEF8"),
                        onSurface = Color.parseColor("#1D1B20")
                    )
                }
            }
        }

        private fun bindM3Entry(
            views: RemoteViews,
            ringId: Int,
            textId: Int,
            chargingId: Int,
            level: Int?,
            charging: Boolean,
            sizePx: Int,
            density: Float,
            colors: M3WidgetColors
        ) {
            val clamped = (level ?: 0).coerceIn(0, 100)
            views.setTextViewText(textId, level?.let { "$it%" } ?: "--")
            views.setViewVisibility(chargingId, if (charging) View.VISIBLE else View.GONE)
            views.setImageViewBitmap(
                ringId,
                drawM3ProgressRing(
                    sizePx = sizePx,
                    density = density,
                    progress = clamped / 100f,
                    isCharging = charging,
                    primaryColor = colors.primary,
                    trackColor = colors.track
                )
            )
        }

        private fun drawM3ProgressRing(
            sizePx: Int,
            density: Float,
            progress: Float,
            isCharging: Boolean,
            primaryColor: Int,
            trackColor: Int
        ): Bitmap {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val strokeWidth = 5f * density
            val waveAmplitude = if (isCharging) 2.2f * density else 0f
            val margin = strokeWidth / 2f + waveAmplitude + 2f * density
            val center = sizePx / 2f
            val radius = (sizePx / 2f - margin).coerceAtLeast(10f)

            val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
                strokeCap = Paint.Cap.ROUND
                color = trackColor
            }
            val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
                strokeCap = Paint.Cap.ROUND
                color = primaryColor
            }

            val rect = RectF(center - radius, center - radius, center + radius, center + radius)
            val sweepAngle = (progress * 360f).coerceIn(0f, 360f)

            if (sweepAngle < 360f) {
                val trackStart = -90f + sweepAngle
                val trackSweep = 360f - sweepAngle
                canvas.drawArc(rect, trackStart, trackSweep, false, trackPaint)
            }

            if (sweepAngle > 0f) {
                if (!isCharging) {
                    canvas.drawArc(rect, -90f, sweepAngle, false, activePaint)
                } else {
                    val path = Path()
                    val waves = 10f
                    val steps = (sweepAngle * 1.5f).toInt().coerceAtLeast(24)
                    for (i in 0..steps) {
                        val frac = i.toFloat() / steps
                        val angleRad = (-90.0 + frac * sweepAngle) * PI / 180.0
                        val r = radius + waveAmplitude * sin(frac * (sweepAngle / 360f) * waves * 2.0 * PI)
                        val x = (center + r * cos(angleRad)).toFloat()
                        val y = (center + r * sin(angleRad)).toFloat()
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    if (sweepAngle >= 360f) path.close()
                    canvas.drawPath(path, activePaint)
                }
            }

            return bitmap
        }
    }
}
