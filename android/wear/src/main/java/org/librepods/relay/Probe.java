package org.librepods.relay;

import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.*;
import android.util.Log;
import org.librepods.updates.RelayPacket;
import java.util.*;
import static android.bluetooth.BluetoothGatt.*;

public class Probe extends Service {
    static boolean active;
    static String status = "Start from your phone";
    BluetoothAdapter adapter;
    boolean advertisingNow;
    boolean watchingAdapter;
    final BroadcastReceiver adapterState = new BroadcastReceiver() {
        public void onReceive(Context context, Intent intent) {
            if (running && intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    != BluetoothAdapter.STATE_ON) fail("Watch Bluetooth was turned off");
        }
    };
    int bpm;
    static UUID uuid(String id) {
        return UUID.fromString("0000" + id + "-0000-1000-8000-00805f9b34fb");
    }
    final Handler handler = new Handler(Looper.getMainLooper());
    final Set<BluetoothDevice> clients = new HashSet<>();
    final BluetoothGattCharacteristic hr = new BluetoothGattCharacteristic(
        uuid("2a37"), BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0);
    final BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(uuid("2902"),
        BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
    BluetoothGattServer server;
    BluetoothLeAdvertiser advertiser;
    PowerManager.WakeLock lock;
    long start;
    boolean running;
    int sent;
    int failed;
    boolean subscribed;

    void startForegroundNotification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel("live", "AirPods heart rate", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "live")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("AirPods Pro 3 • Live relay")
            .setContentText("Tap to view or stop")
            .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, Main.class),
                PendingIntent.FLAG_IMMUTABLE)).setOngoing(true).build());
    }

    boolean isCccd(BluetoothGattDescriptor desc) {
        return desc != null && cccd.getUuid().equals(desc.getUuid())
            && desc.getCharacteristic() != null && hr.getUuid().equals(desc.getCharacteristic().getUuid());
    }

    public IBinder onBind(Intent intent) { return null; }

    public int onStartCommand(Intent intent, int flags, int id) {
        if (active) return START_NOT_STICKY;
        if (!LiveListener.pending()) {
            startForegroundNotification();
            stopSelf();
            return START_NOT_STICKY;
        }
        LiveListener.service = this;
        LiveListener.starting = false;
        active = running = true;
        status = "Starting…";
        try {
            startForegroundNotification();
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            adapter = manager.getAdapter();
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) throw new IllegalStateException("Bluetooth unavailable");
            if (LiveListener.rename) BluetoothName.request(this,adapter);
            else BluetoothName.restore(this,adapter);
            registerReceiver(adapterState,
                new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_NOT_EXPORTED);
            watchingAdapter = true;
            server = manager.openGattServer(this, callbacks);
            hr.addDescriptor(cccd);
            BluetoothGattService service = new BluetoothGattService(uuid("180d"),
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
            service.addCharacteristic(hr);
            if (server == null || !server.addService(service)) {
                fail("GATT unavailable");
                return START_NOT_STICKY;
            }
            // Renew only during an active session. OS timeout limits an abandoned lock.
            lock = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "LibrePods:Probe");
            lock.setReferenceCounted(false);
            lock.acquire(75000);
            start = SystemClock.elapsedRealtime();
            tick();
        } catch (RuntimeException ex) {
            fail(ex instanceof IllegalStateException ? "Check Bluetooth" : ex.getClass().getSimpleName());
        }
        return START_NOT_STICKY;
    }

    void fail(String reason) {
        running = false;
        status = reason;
        LiveListener.stopReason = reason;
        stopSelf();
    }

    void post(Runnable action) {
        handler.post(() -> {
            if (!running) return;
            try { action.run(); }
            catch (RuntimeException ex) { fail(ex.getClass().getSimpleName()); }
        });
    }

    final AdvertiseCallback advertising = new AdvertiseCallback() {
        public void onStartFailure(int code) { post(() -> fail("BLE error " + code)); }
        public void onStartSuccess(AdvertiseSettings settings) { post(() -> advertisingNow = true); }
    };

    final BluetoothGattServerCallback callbacks = new BluetoothGattServerCallback() {
        public void onServiceAdded(int result, BluetoothGattService service) {
            post(() -> {
                if (result != GATT_SUCCESS) { fail("GATT error " + result); return; }
                advertise(0);
            });
        }
        public void onConnectionStateChange(BluetoothDevice device, int result, int state) {
            if (state == BluetoothProfile.STATE_DISCONNECTED) post(() -> clients.remove(device));
        }
        public void onDescriptorReadRequest(BluetoothDevice device, int request,
                int offset, BluetoothGattDescriptor desc) {
            post(() -> {
                if (!isCccd(desc)) {
                    server.sendResponse(device, request, GATT_REQUEST_NOT_SUPPORTED, offset, null);
                    return;
                }
                byte[] value = clients.contains(device) ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
                boolean valid = offset >= 0 && offset <= value.length;
                server.sendResponse(device, request, valid ? GATT_SUCCESS : GATT_INVALID_OFFSET,
                    offset, valid ? Arrays.copyOfRange(value, offset, value.length) : null);
            });
        }
        public void onDescriptorWriteRequest(BluetoothDevice device, int request,
                BluetoothGattDescriptor desc, boolean prepared, boolean respond, int offset, byte[] value) {
            post(() -> {
                int result = GATT_SUCCESS;
                if (!isCccd(desc) || prepared) result = GATT_REQUEST_NOT_SUPPORTED;
                else if (offset != 0) result = GATT_INVALID_OFFSET;
                else if (Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                    subscribed = true;
                    clients.add(device);
                }
                else if (Arrays.equals(value, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE))
                    clients.remove(device);
                else result = GATT_REQUEST_NOT_SUPPORTED;
                if (respond) server.sendResponse(device, request, result, 0, null);
            });
        }
        public void onNotificationSent(BluetoothDevice device, int result) {
            post(() -> {
                if (result == GATT_SUCCESS) sent++;
                else {
                    failed++;
                    Log.w("Probe", "onNotificationSent failed: status=" + result);
                }
            });
        }
    };

    void advertise(int attempt) {
        boolean named = LiveListener.rename && BluetoothName.LABEL.equals(adapter.getName());
        if (LiveListener.rename && !named && attempt < 6) {
            handler.postDelayed(() -> post(() -> advertise(attempt + 1)),250);
            return;
        }
        advertiser.startAdvertising(new AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build(),
            new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(uuid("180d"))).build(),
            named ? new AdvertiseData.Builder().setIncludeDeviceName(true).build() : null,
            advertising);
    }

    void forward(RelayPacket packet) {
        if (!running) return;
        bpm = packet.bpm;
        byte[] value = packet.measurement();
        for (BluetoothDevice device : clients) {
            try {
                int result = server.notifyCharacteristicChanged(device, hr, false, value);
                if (result != BluetoothStatusCodes.SUCCESS) {
                    failed++;
                    Log.w("Probe", "notifyCharacteristicChanged failed: status=" + result);
                }
            } catch (RuntimeException ex) {
                failed++;
                Log.w("Probe", "notifyCharacteristicChanged failed: " + ex.getClass().getSimpleName());
            }
        }
        status = describe();
    }

    String describe() {
        if (!running) return "END " + status;
        if (!advertisingNow) return "Starting Bluetooth…";
        long quiet = SystemClock.elapsedRealtime() - LiveListener.lastReading;
        String reading = bpm == 0 ? "Waiting for AirPods" : quiet > 5000
            ? "AirPods signal lost for " + quiet / 1000 + "s • retrying" : bpm + " BPM";
        String label = LiveListener.rename && !BluetoothName.LABEL.equals(adapter.getName())
            ? "\nUsing watch name" : "";
        String sub = clients.isEmpty() ? (subscribed ? "Waiting to reconnect" : "Waiting for app")
            : "Subscribed • sent " + sent + (failed > 0 ? " • failed " + failed : "");
        return reading + "\n" + sub + label;
    }

    long renewAt;
    void tick() {
        long now = SystemClock.elapsedRealtime();
        if (!LiveListener.pending()) { fail("Phone disconnected"); return; }
        if (org.librepods.updates.Readings.expired(LiveListener.previous != 0, now - LiveListener.lastReading)) {
            fail("No recent BPM");
            return;
        }
        if (now - start >= 4*3600000L) { fail("Session limit"); return; }
        if (now >= renewAt) {
            if (renewAt != 0) lock.acquire(75000);
            renewAt = now + 45000;
        }
        status = describe();
        handler.postDelayed(() -> post(this::tick),1000);
    }

    public void onDestroy() {
        LiveListener.service = null;
        LiveListener.clear();
        if (running) status = "Stopped";
        if (start > 0) {
            String summary = !subscribed ? "No app subscribed" :
                (sent == 0 ? "Subscribed • none sent" : "Sent " + sent + " notifications");
            getSharedPreferences("probe",MODE_PRIVATE).edit().putString("last",summary).apply();
            if (status.equals("Stopped"))
                status = "Last relay\n" + summary;
        }
        active = running = false;
        handler.removeCallbacksAndMessages(null);
        if (watchingAdapter) { unregisterReceiver(adapterState); watchingAdapter = false; }
        try { if (advertiser != null) advertiser.stopAdvertising(advertising); }
        catch (SecurityException ignored) {}
        try { if (server != null) server.close(); }
        catch (SecurityException ignored) {}
        if (lock != null && lock.isHeld()) lock.release();
        BluetoothName.restore(this,adapter);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
