package org.librepods.updates;

import android.content.*;
import android.content.pm.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.Arrays;

final class Packages {
    static boolean watch(Context c) {
        return c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH);
    }
    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("relayUpdater", Context.MODE_PRIVATE);
    }
    static long installed(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode(); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    static File file(Context c, boolean watch) {
        File dir = new File(c.getFilesDir(), "relay-updates");
        dir.mkdirs();
        return new File(dir, watch ? "watch.apk" : "phone.apk");
    }
    static long verify(Context c, File apk, boolean watch) throws Exception {
        PackageManager pm = c.getPackageManager();
        PackageInfo p = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_CONFIGURATIONS);
        PackageInfo own = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (p == null || !own.packageName.equals(p.packageName) || p.signingInfo == null ||
            !Arrays.equals(own.signingInfo.getApkContentsSigners(), p.signingInfo.getApkContentsSigners()))
            throw new IOException("Invalid package or signing certificate");
        boolean isWatch = false;
        if (p.reqFeatures != null) for (FeatureInfo f : p.reqFeatures)
            if (PackageManager.FEATURE_WATCH.equals(f.name)) isWatch = true;
        if (watch != isWatch) throw new IOException("Wrong device type");
        return p.getLongVersionCode();
    }
    static synchronized void stage(Context c, InputStream in, boolean watch, long code, String hash) throws Exception {
        File dest = file(c, watch);
        File tmp = File.createTempFile("relay", ".apk", c.getCacheDir());
        try {
            writeVerified(c,in,tmp,watch,code,hash);
            if (!tmp.renameTo(dest)) throw new IOException("Could not save APK");
        } finally { tmp.delete(); }
    }
    static void writeVerified(Context c, InputStream in, File tmp, boolean watch, long code, String hash) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = new FileOutputStream(tmp)) {
            byte[] buffer = new byte[65536];
            long size = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                size += n;
                if (size > (watch ? 24L : 200L)*1024*1024) throw new IOException("APK too large");
                out.write(buffer,0,n);
                md.update(buffer,0,n);
            }
        }
        StringBuilder digest = new StringBuilder();
        for (byte b : md.digest()) digest.append(String.format("%02x", b & 255));
        if (!hash.equals(digest.toString()) ||
            !ReleasePolicy.accept(installed(c),code,verify(c,tmp,watch),watch && !watch(c)))
            throw new IOException("Integrity or version check failed");
    }
}
