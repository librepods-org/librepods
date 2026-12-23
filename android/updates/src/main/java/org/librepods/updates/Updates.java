package org.librepods.updates;

import android.content.Context;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

final class Updates {
    static final String API = "https://api.github.com/repos/MenachemErps/librepods/releases?per_page=30";
    static final String BASE = "https://github.com/MenachemErps/librepods/releases/download/";
    static InputStream open(String path) throws IOException {
        HttpURLConnection con = (HttpURLConnection)new URL(path).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent","LibrePods-Relay");
        if (con.getResponseCode() != 200) throw new IOException("GitHub HTTP " + con.getResponseCode());
        return con.getInputStream();
    }
    static synchronized String check(Context c, boolean download, boolean manual) throws Exception {
        JSONArray releases;
        try (InputStream in = open(API)) {
            releases = new JSONArray(new String(in.readAllBytes(), "UTF-8"));
        }
        long best = 0;
        for (int i=0; i<releases.length(); i++) {
            JSONObject r = releases.getJSONObject(i);
            String tag = r.optString("tag_name");
            if (!r.optBoolean("draft")) best = Math.max(best, ReleasePolicy.code(tag));
        }
        long current = Packages.installed(c);
        if (best == 0) return "No relay releases published yet";
        if (best < current) return "Installed version is newer";
        if (!ReleasePolicy.shouldTransfer(current,best,Packages.prefs(c).getLong("sent",0),manual))
            return best == current ? "Phone up to date" : "Phone update ready";
        if (!download) return best == current ? "Phone up to date" : "Release " + best + " available";
        String base = BASE + "relay-" + best + "/";
        JSONObject meta;
        try (InputStream in = open(base + "checksums.json")) {
            meta = new JSONObject(new String(in.readAllBytes(), "UTF-8"));
        }
        for (boolean watch : new boolean[]{false,true}) {
            if (!watch && best == current) continue;
            File apk = Packages.file(c, watch);
            String name = apk.getName();
            boolean cached = false;
            if (apk.exists()) try { cached = Packages.verify(c, apk, watch) == best; }
            catch (Exception ignored) { }
            if (!cached) try (InputStream in = open(base + name)) {
                Packages.stage(c,in,watch,best,meta.getString(name));
            }
        }
        File apk = Packages.file(c,true);
        PutDataMapRequest req = PutDataMapRequest.create("/relay/apk");
        DataMap map = req.getDataMap();
        map.putLong("code",best);
        map.putString("hash",meta.getString("watch.apk"));
        map.putAsset("apk",Asset.createFromBytes(Files.readAllBytes(apk.toPath())));
        map.putLong("attempt",System.currentTimeMillis());
        PutDataRequest data = req.asPutDataRequest();
        if (manual) data.setUrgent();
        Tasks.await(Wearable.getDataClient(c).putDataItem(data),30,TimeUnit.SECONDS);
        Packages.prefs(c).edit().putLong("sent",best).apply();
        return (best == current ? "Phone up to date" : "Phone ready to install") +
            " • Watch " + best + " queued. Open Updates on watch.";
    }

    // First install has no watch-side receiver. Fetch the phone's exact signed pair.
    static synchronized void exportWatch(Context c, android.net.Uri destination) throws Exception {
        if (Packages.watch(c)) throw new IOException("Phone only");
        long code = Packages.installed(c);
        String base = BASE + "relay-" + code + "/";
        String hash;
        try (InputStream in = open(base + "checksums.json")) {
            hash = new JSONObject(new String(in.readAllBytes(), "UTF-8")).getString("watch.apk");
        }
        File tmp = File.createTempFile("watch-", ".apk", c.getCacheDir());
        try {
            try (InputStream in = open(base + "watch.apk")) {
                Packages.writeVerified(c,in,tmp,true,code,hash);
            }
            try (OutputStream out = c.getContentResolver().openOutputStream(destination,"wt")) {
                if (out == null) throw new IOException("Choose Downloads and try again.");
                Files.copy(tmp.toPath(),out);
            }
        } finally { tmp.delete(); }
    }
}
