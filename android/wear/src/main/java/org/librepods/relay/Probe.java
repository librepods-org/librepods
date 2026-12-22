package org.librepods.relay;

import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Intent;
import android.os.*;
import java.util.*;
import static android.bluetooth.BluetoothGatt.*;

public class Probe extends Service {
    static boolean active;
    static String status = "80 / 120 BPM";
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
    boolean subscribed;

    public IBinder onBind(Intent intent) { return null; }

    public int onStartCommand(Intent intent, int flags, int id) {
        if (active) return START_NOT_STICKY;
        active = running = true;
        status = "Starting…";
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("probe", "Simulated HR", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, new Notification.Builder(this, "probe")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Simulated HR test")
                .setContentText("Tap to view or stop")
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, Main.class),
                    PendingIntent.FLAG_IMMUTABLE)).setOngoing(true).build());
            BluetoothManager manager = getSystemService(BluetoothManager.class);
            advertiser = manager.getAdapter().getBluetoothLeAdvertiser();
            if (advertiser == null) throw new IllegalStateException("Bluetooth unavailable");
            server = manager.openGattServer(this, callbacks);
            hr.addDescriptor(cccd);
            BluetoothGattService service = new BluetoothGattService(uuid("180d"),
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
            service.addCharacteristic(hr);
            if (server == null || !server.addService(service)) {
                fail("GATT unavailable");
                return START_NOT_STICKY;
            }
            // Short, bounded lock for the screen-off diagnostic only.
            lock = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "LibrePods:Probe");
            lock.acquire(305000);
            start = SystemClock.elapsedRealtime();
            handler.postDelayed(() -> fail("Test finished"), 300000);
        } catch (RuntimeException ex) {
            fail(ex instanceof IllegalStateException ? "Check Bluetooth" : ex.getClass().getSimpleName());
        }
        return START_NOT_STICKY;
    }

    void fail(String reason) {
        running = false;
        status = reason;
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
        public void onStartSuccess(AdvertiseSettings settings) { post(Probe.this::tick); }
    };

    final BluetoothGattServerCallback callbacks = new BluetoothGattServerCallback() {
        public void onServiceAdded(int result, BluetoothGattService service) {
            post(() -> {
                if (result != GATT_SUCCESS) { fail("GATT error " + result); return; }
                advertiser.startAdvertising(new AdvertiseSettings.Builder().setConnectable(true)
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build(),
                    new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(uuid("180d"))).build(),
                    advertising);
            });
        }
        public void onConnectionStateChange(BluetoothDevice device, int result, int state) {
            if (state == BluetoothProfile.STATE_DISCONNECTED) post(() -> clients.remove(device));
        }
        public void onDescriptorReadRequest(BluetoothDevice device, int request,
                int offset, BluetoothGattDescriptor desc) {
            post(() -> {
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
                if (prepared) result = GATT_REQUEST_NOT_SUPPORTED;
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
            if (result == GATT_SUCCESS) post(() -> sent++);
        }
    };

    void tick() {
        long elapsed = SystemClock.elapsedRealtime() - start;
        if (elapsed >= 300000) { fail("Test finished"); return; }
        byte[] sample = Signal.measurement(elapsed);
        for (BluetoothDevice device : clients)
            server.notifyCharacteristicChanged(device, hr, false, sample);
        status = (sample[1] & 255) + " BPM • " + (300 - elapsed / 1000) + "s\n"
            + (clients.isEmpty() ? (subscribed ? "Lost subscriber" : "Waiting for app") : "Sent " + sent);
        handler.postDelayed(() -> post(this::tick), 1000);
    }

    public void onDestroy() {
        if (running) status = "Stopped";
        if (start > 0) {
            String summary = !subscribed ? "No app subscribed" :
                (sent == 0 ? "Subscribed • none sent" : "Sent " + sent + " notifications");
            getSharedPreferences("probe",MODE_PRIVATE).edit().putString("last",summary).apply();
            if (status.equals("Stopped") || status.equals("Test finished"))
                status = "Last test\n" + summary;
        }
        active = running = false;
        handler.removeCallbacksAndMessages(null);
        try { if (advertiser != null) advertiser.stopAdvertising(advertising); }
        catch (SecurityException ignored) {}
        try { if (server != null) server.close(); }
        catch (SecurityException ignored) {}
        if (lock != null && lock.isHeld()) lock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
