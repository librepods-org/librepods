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

package me.kavishdevar.librepods.findmy

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/** Street and city for a location, or `null` if the device cannot look it up in time. */
internal suspend fun lookUpAddress(context: Context, latitude: Double, longitude: Double): String? =
    withContext(Dispatchers.IO) {
        if (!Geocoder.isPresent()) return@withContext null
        val geocoder = Geocoder(context, Locale.getDefault())
        withTimeoutOrNull(2_500L) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine<String?> { cont ->
                    runCatching {
                        geocoder.getFromLocation(
                            latitude,
                            longitude,
                            1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (cont.isActive) cont.resume(formatAddress(addresses.firstOrNull()))
                                }

                                override fun onError(errorMessage: String?) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        )
                    }.onFailure { if (cont.isActive) cont.resume(null) }
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    formatAddress(geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull())
                }.getOrNull()
            }
        }
    }

private fun formatAddress(addr: Address?): String? {
    if (addr == null) return null
    val street = listOfNotNull(addr.thoroughfare, addr.subThoroughfare).joinToString(" ").trim()
    val city = addr.locality ?: addr.subAdminArea
    return listOfNotNull(
        street.takeIf { it.isNotBlank() },
        city?.takeIf { it.isNotBlank() }
    ).joinToString(", ").takeIf { it.isNotBlank() }
        ?: addr.getAddressLine(0)?.takeIf { it.isNotBlank() }
}
