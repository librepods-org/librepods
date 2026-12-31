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

package me.kavishdevar.librepods.debug

import android.content.Context
import android.text.format.DateUtils
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.findmy.FindMyPython
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Der Standort-Abruf im Hintergrund.
 *
 * <p><b>WorkManager, nicht AlarmManager.</b> Der Abruf ist eine kleine HTTPS-Anfrage, die
 * auch nachgeholt werden darf: WorkManager schiebt sie durch Doze, wiederholt sie nach einem
 * Verbindungsabbruch und ueberlebt einen App-Neustart. Ein Wecker wuerde dagegen genau dann
 * feuern, wenn das Geraet im Tiefschlaf ist.
 *
 * <p><b>Alle 15 Minuten ist das Minimum</b>, das WorkManager fuer periodische Arbeit zulaesst -
 * und fuer diesen Zweck ausreichend: eine Sichtung entsteht erst, wenn ein fremdes Geraet
 * vorbeikommt, und die Punkte bleiben in der Ablage stehen.
 *
 * <p><b>Was hier nicht passiert:</b> Der Worker holt keinen Token und meldet sich nicht an.
 * Liegen keine Konto- und Schluesselablagen vor, endet er sofort - ohne Netzverkehr.
 */
object FindMyAutoRefresh {

    /** WorkManager verlangt mindestens 15 Minuten. */
    private const val INTERVAL_MINUTES = 15L
    private const val WORK_NAME = "librepods-findmy-refresh"

    private const val PREFS = "findmy_auto_refresh"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_RUN_AT = "last_run_at"
    private const val KEY_LAST_OUTCOME = "last_outcome"
    private const val TAG = "FindMyAutoRefresh"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    /** Schaltet die Automatik ein oder aus und plant bzw. entfernt die Arbeit. */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(context) else cancel(context)
    }

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<FindMyRefreshWorker>(
            INTERVAL_MINUTES, TimeUnit.MINUTES
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        // UPDATE: eine Intervall-Aenderung soll die bestehende Arbeit ersetzen, nicht eine
        // zweite anlegen - sonst laufen nach ein paar Umschaltungen mehrere Abrufe parallel.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** Forgets the last result, so an old "sign in again" does not outlive a new sign-in. */
    fun clearLastResult(context: Context) {
        prefs(context).edit().remove(KEY_LAST_RUN_AT).remove(KEY_LAST_OUTCOME).apply()
    }

    /** Stops background refresh and removes saved run metadata during iCloud sign-out. */
    fun clearForSignOut(context: Context) {
        cancel(context)
        prefs(context).edit().clear().apply()
    }

    /**
     * Fetches the last 24 hours, stores new sightings and remembers how it went.
     *
     * Shared by the background worker and the manual refresh, so both report the same thing.
     */
    suspend fun refresh(context: Context): FindMyRefreshResult {
        val result = try {
            withContext(Dispatchers.IO) { fetch(context.applicationContext) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Location refresh failed", t)
            FindMyRefreshResult.FAILED
        }
        recordRun(context, result)
        return result
    }

    private suspend fun fetch(context: Context): FindMyRefreshResult {
        val keys = FindMyKeyVault(context)
        val account = FindMyKeyVault.forAccount(context)
        // Nothing to ask for: return before starting Python or using the network.
        if (!keys.exists()) return FindMyRefreshResult.NO_KEYS
        if (!account.exists()) return FindMyRefreshResult.SIGN_IN_REQUIRED

        // Die Anisette-Quelle entsteht erst beim ersten Zugriff; ohne Header antwortet Apple 401.
        FindMyPython.ensureStarted(context)
        val importer = PythonFindMyCloudImporter(context)
        return CaseLocationFetcher(
            context,
            keys,
            account,
            FindMyKeyVault.forLocation(context),
            FindMyPython.anisette(),
            refreshToken = {
                val body = importer.refreshTokens()
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json?.optBoolean("ok") == true && json.optBoolean("hasToken")) {
                    account.save(body)
                    body
                } else {
                    null
                }
            }
        ).run(24) { }
    }

    private fun recordRun(context: Context, result: FindMyRefreshResult) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN_AT, System.currentTimeMillis())
            .putString(KEY_LAST_OUTCOME, result.name)
            .apply()
    }

    /** The result of the last refresh, or `null` if there has not been one yet. */
    fun lastResult(context: Context): FindMyRefreshResult? {
        val name = prefs(context).getString(KEY_LAST_OUTCOME, null)
        return FindMyRefreshResult.entries.firstOrNull { it.name == name }
    }

    /** For example "5 min. ago · Locations updated", or `null` if there has not been a refresh yet. */
    fun lastRun(context: Context): String? {
        val result = lastResult(context) ?: return null
        val now = System.currentTimeMillis()
        val lastRunAt = prefs(context).getLong(KEY_LAST_RUN_AT, 0L)
        val time = if (now - lastRunAt < DateUtils.MINUTE_IN_MILLIS) {
            context.getString(R.string.find_my_just_now)
        } else {
            DateUtils.getRelativeTimeSpanString(
                lastRunAt, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE
            )
        }
        return "$time · ${describe(context, result)}"
    }

    fun describe(context: Context, result: FindMyRefreshResult): String = context.getString(
        when (result) {
            FindMyRefreshResult.UPDATED -> R.string.find_my_refresh_updated
            FindMyRefreshResult.NO_SIGHTINGS -> R.string.find_my_refresh_no_sightings
            FindMyRefreshResult.NO_KEYS -> R.string.find_my_refresh_no_keys
            FindMyRefreshResult.SIGN_IN_REQUIRED -> R.string.find_my_refresh_sign_in
            FindMyRefreshResult.FAILED -> R.string.find_my_refresh_failed
        }
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Ein Hintergrundlauf: 24-Stunden-Fenster, alle drei Records, Ergebnis in die Ablage.
 */
class FindMyRefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result =
        when (FindMyAutoRefresh.refresh(applicationContext)) {
            // Ein Netzwerk- oder Emulatorfehler ist voruebergehend: WorkManager versucht es
            // mit Backoff erneut, statt die Automatik stillschweigend sterben zu lassen.
            FindMyRefreshResult.FAILED -> Result.retry()
            // Missing keys or an expired session need the user; retrying sooner does not help.
            else -> Result.success()
        }
}
