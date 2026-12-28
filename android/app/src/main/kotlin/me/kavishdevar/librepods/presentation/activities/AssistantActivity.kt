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

package me.kavishdevar.librepods.presentation.activities

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log

// Focus can arrive before Android considers the activity visible to showAssist.
class AssistantActivity : Activity() {
    private var requested = false

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        if (requested || isFinishing) return
        requested = true
        requestAssistant(retry = true)
    }

    private fun requestAssistant(retry: Boolean) {
        if (isFinishing || isDestroyed) return
        try {
            val accepted = showAssist(Bundle().apply {
                putBoolean(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false)
                putInt(Intent.EXTRA_ASSIST_INPUT_DEVICE_ID, -1)
                putInt("invocation_type", 2) // AOSP INVOCATION_TYPE_PHYSICAL_GESTURE
                putLong("invocation_time_ms", SystemClock.elapsedRealtime())
            })
            // A launcher transition can finish before the system marks us visible.
            if (!accepted && retry && window.decorView.postDelayed({
                if (hasWindowFocus()) requestAssistant(retry = false) else finish()
            }, 150L)) return
        } catch (e: SecurityException) {
            Log.w("AssistantActivity", "Assistant unavailable", e)
        }
        finish()
    }
}
