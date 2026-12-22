package org.librepods.updates;

import android.content.Context;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.*;
import java.io.*;
import java.util.concurrent.TimeUnit;

public final class WatchDelivery extends WearableListenerService {
    @Override public com.google.android.gms.tasks.Task<byte[]> onRequest(String nodeId, String path, byte[] request) {
        if (!WatchCheck.PATH.equals(path)) return null;
        return Tasks.forResult(WatchCheck.reply(this));
    }
    public void onDataChanged(DataEventBuffer events) {
        for (DataEvent e : events) if (e.getType() == DataEvent.TYPE_CHANGED)
            receive(this,e.getDataItem());
    }
    static void receive(Context c, DataItem item) {
        if (!"/relay/apk".equals(item.getUri().getPath())) return;
        try {
            DataMap map = DataMapItem.fromDataItem(item).getDataMap();
            long version = map.getLong("code");
            if (version <= Packages.installed(c)) return;
            DataClient.GetFdForAssetResponse result = Tasks.await(Wearable.getDataClient(c)
                .getFdForAsset(map.getAsset("apk")),45,TimeUnit.SECONDS);
            try (InputStream in = result.getInputStream()) {
                Packages.stage(c,in,true,version,map.getString("hash"));
            } finally { result.release(); }
            Packages.prefs(c).edit().putLong("ready", version)
                .putString("state","Ready to install " + version).apply();
        } catch (Exception ex) {
            Packages.prefs(c).edit().putString("state","Transfer failed. Retry from phone.").apply();
        }
    }
}
