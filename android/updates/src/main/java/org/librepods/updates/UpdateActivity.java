package org.librepods.updates;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.*;
import androidx.core.content.FileProvider;
import java.io.File;

public final class UpdateActivity extends Activity {
    TextView state, watchStatus;
    boolean watch;
    LinearLayout box;
    Button check;
    final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs,key) -> {
        if ("state".equals(key)) showState();
    };
    void showState() {
        long ready = Packages.prefs(this).getLong("ready",0);
        long queued = Packages.prefs(this).getLong("sent",0);
        if (!watch && queued > 0 && queued <= Packages.installed(this) &&
            Packages.prefs(this).getString("state","").contains("ready")) {
            state.setText("Phone up to date");
            return;
        }
        if (watch && ready > 0 && ready <= Packages.installed(this)) {
            Packages.prefs(this).edit().remove("ready").putString("state","Update installed").apply();
        }
        state.setText(Packages.prefs(this).getString("state", watch ? "Waiting for phone" : "No checks yet"));
    }
    void button(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> action.run());
        box.addView(b);
        check = b;
    }
    void option(String label,String key) {
        CheckBox b = new CheckBox(this);
        b.setText(label);
        b.setChecked(Packages.prefs(this).getBoolean(key,true));
        b.setOnCheckedChangeListener((v,checked) -> {
            Packages.prefs(this).edit().putBoolean(key,checked).apply();
            CheckJob.schedule(this);
        });
        box.addView(b);
    }
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        watch = Packages.watch(this);
        ScrollView scroll = new ScrollView(this);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(17);
        int pad = getResources().getDisplayMetrics().widthPixels / (watch ? 7 : 15);
        box.setPadding(pad,pad,pad,pad);
        TextView title = new TextView(this);
        title.setText((watch ? "Watch " : "LibrePods • Phone ") + Packages.installed(this));
        title.setTextSize(watch ? 17 : 23);
        box.addView(title);
        if (!watch) {
            watchStatus = new TextView(this);
            watchStatus.setText("Check the watch app without starting a workout.");
            watchStatus.setPadding(0,pad,0,12);
            box.addView(watchStatus);
            Button ping = new Button(this);
            ping.setText("Check watch connection");
            ping.setOnClickListener(v -> {
                ping.setEnabled(false);
                watchStatus.setText("Waiting for watch…");
                new Thread(() -> {
                    String result = WatchCheck.run(getApplicationContext());
                    runOnUiThread(() -> {
                        watchStatus.setText(result);
                        ping.setEnabled(true);
                    });
                }).start();
            });
            box.addView(ping);
        }
        state = new TextView(this);
        state.setGravity(17);
        state.setPadding(0,18,0,18);
        box.addView(state);
        button(watch ? "Install" : "Install phone update",this::install);
        if (!watch) {
            option("Daily Wi-Fi check","auto");
            option("Auto-download and send to watch","download");
            button("Download both / resend watch",this::download);
            TextView note = new TextView(this);
            note.setText("Source: MenachemErps/librepods • GitHub Releases\nManual downloads use your current connection. Confirm installation separately on each device.");
            box.addView(note);
        }
        scroll.addView(box);
        setContentView(scroll);
        showState();
        Packages.prefs(this).registerOnSharedPreferenceChangeListener(listener);
    }
    protected void onDestroy() {
        Packages.prefs(this).unregisterOnSharedPreferenceChangeListener(listener);
        super.onDestroy();
    }
    void download() {
        check.setEnabled(false);
        state.setText("Checking GitHub…");
        new Thread(() -> {
            String result;
            try { result = Updates.check(getApplicationContext(),true,true); }
            catch (Exception e) { result = "Update failed: " + e.getMessage(); }
            Packages.prefs(this).edit().putString("state",result).apply();
            runOnUiThread(() -> { showState(); check.setEnabled(true); });
        }).start();
    }
    void install() {
        File file = Packages.file(this,watch);
        if (!file.exists()) { state.setText("No update downloaded"); return; }
        try {
            if (Packages.verify(this,file,watch) <= Packages.installed(this)) {
                state.setText("Already installed"); return;
            }
            if (!getPackageManager().canRequestPackageInstalls()) {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
                state.setText("After allowing this source, tap Install again");
                return;
            }
            Uri uri = FileProvider.getUriForFile(this,getPackageName()+".relayupdates",file);
            startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri,"application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException | SecurityException ex) {
            state.setText("Installer unavailable. Use ADB for this device.");
        } catch (Exception ex) { state.setText("Could not verify update"); }
    }
}
