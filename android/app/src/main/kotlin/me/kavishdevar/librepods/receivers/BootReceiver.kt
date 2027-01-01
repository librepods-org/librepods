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

package me.kavishdevar.librepods.receivers

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import me.kavishdevar.librepods.services.LibrePodsService
import kotlin.io.encoding.ExperimentalEncodingApi

private const val TAG = "BootReceiver"
private val AACP_UUID: ParcelUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

class BootReceiver: BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return

        val hasBluetoothConnect = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasBluetoothConnect) {
            Log.d(TAG, "Ignoring ${intent.action}: BLUETOOTH_CONNECT permission not granted")
            return
        }

        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> startServiceSafely(
                context,
                Intent(context, LibrePodsService::class.java)
            )

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (LibrePodsService.isRunning) return

                val device = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                ) ?: return

                if (device.uuids?.contains(AACP_UUID) != true) return

                Log.i(TAG, "Bonded Apple device connected while service was stopped; waking LibrePodsService")
                val serviceIntent = Intent(context, LibrePodsService::class.java).apply {
                    action = BluetoothDevice.ACTION_ACL_CONNECTED
                    putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                }
                startServiceSafely(context, serviceIntent)
            }
        }
    }

    private fun startServiceSafely(context: Context, serviceIntent: Intent) {
        try {
            context.startForegroundService(serviceIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start LibrePodsService for ${serviceIntent.action}: ${e.message}")
        }
    }
}
