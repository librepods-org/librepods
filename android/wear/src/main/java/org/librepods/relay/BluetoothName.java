package org.librepods.relay;

import android.bluetooth.BluetoothAdapter;
import android.content.*;

// Android supplies the adapter name in the scan response. Keep the previous
// name across a killed service and never overwrite a later manual rename.
final class BluetoothName {
    static final String LABEL = "AirPods Pro 3";
    static boolean request(Context c, BluetoothAdapter adapter) {
        try {
            String old = adapter.getName();
            if (LABEL.equals(old)) return true;
            if (old == null || old.isEmpty()) return false;
            SharedPreferences prefs = c.getSharedPreferences("bt-name",0);
            if (!prefs.edit().putString("old",old).commit()) return false;
            if (adapter.setName(LABEL)) return true;
            prefs.edit().remove("old").apply();
        } catch (RuntimeException ignored) {}
        return false;
    }
    static void restore(Context c, BluetoothAdapter adapter) {
        SharedPreferences prefs = c.getSharedPreferences("bt-name",0);
        String old = prefs.getString("old",null);
        if (old == null || adapter == null) return;
        try {
            if (!adapter.isEnabled() || adapter.getName() == null) return;
            if (!LABEL.equals(adapter.getName()) || adapter.setName(old))
                prefs.edit().remove("old").apply();
        } catch (RuntimeException ignored) {}
    }
}
