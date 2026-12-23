package org.librepods.updates;

import android.app.Activity;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowInsets;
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
    int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    boolean dark() {
        return watch || (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    }
    int color(int light,int night) { return getColor(dark() ? night : light); }
    LinearLayout.LayoutParams wide(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1,-2);
        p.topMargin = dp(top);
        return p;
    }
    LinearLayout card(String heading) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(watch ? 10 : 20),dp(16),dp(watch ? 10 : 20),dp(16));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(24));
        shape.setColor(color(android.R.color.system_accent1_50,android.R.color.system_neutral1_800));
        card.setBackground(shape);
        box.addView(card,wide(12));
        TextView title = text(card,heading,watch ? 14 : 18);
        title.setTextColor(color(android.R.color.system_accent1_700,android.R.color.system_accent1_200));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        return card;
    }
    TextView text(LinearLayout parent,String value,int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        parent.addView(view,wide(6));
        return view;
    }
    Button button(LinearLayout parent,String label,Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setBackgroundTintList(new ColorStateList(
            new int[][]{{-android.R.attr.state_enabled},{}},
            new int[]{0xff777777,getColor(android.R.color.system_accent1_600)}));
        b.setTextColor(0xffffffff);
        b.setOnClickListener(v -> action.run());
        parent.addView(b,wide(8));
        return b;
    }
    void option(LinearLayout parent,String label,String key) {
        Switch b = new Switch(this);
        b.setText(label);
        b.setMinHeight(dp(48));
        b.setChecked(Packages.prefs(this).getBoolean(key,true));
        b.setOnCheckedChangeListener((v,checked) -> {
            Packages.prefs(this).edit().putBoolean(key,checked).apply();
            CheckJob.schedule(this);
        });
        parent.addView(b,wide(4));
    }
    void checkWatch(Button ping) {
        ping.setEnabled(false);
        watchStatus.setText("Waiting for watch…");
        new Thread(() -> {
            String result = WatchCheck.run(getApplicationContext());
            runOnUiThread(() -> {
                watchStatus.setText(result);
                ping.setEnabled(true);
            });
        }).start();
    }
    protected void onCreate(Bundle saved) {
        watch = Packages.watch(this);
        if (!watch) setTheme(android.R.style.Theme_DeviceDefault_DayNight);
        super.onCreate(saved);
        if (getActionBar() != null) getActionBar().hide();
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(watch ? 0xff000000
            : color(android.R.color.system_neutral1_10,android.R.color.system_neutral1_900));
        // Keep the content out from under the status and navigation bars.
        scroll.setOnApplyWindowInsetsListener((view,insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            return insets;
        });
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = watch ? getResources().getDisplayMetrics().widthPixels / 10 : dp(16);
        box.setPadding(pad,watch ? pad * 2 : pad,pad,watch ? pad * 3 : pad);
        TextView title = text(box,watch ? "Watch updates" : "Watch setup and updates",watch ? 16 : 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        text(box,"Installed version " + Packages.installed(this),watch ? 12 : 14);
        if (!watch) {
            LinearLayout setup = card("Set up your watch");
            text(setup,"1. Tap Download and send to watch.\n2. Tap Install phone update if one is ready.\n"
                + "3. On the watch, open LibrePods Relay, then Updates, then Install.\n"
                + "4. Check the connection. The versions should match.\n\n"
                + "First time on the watch? The app has to be installed with ADB.",14);
            button(setup,"Open watch install guide",() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/MenachemErps/librepods#install-the-pair")));
                } catch (ActivityNotFoundException ex) { state.setText("No browser found"); }
            });
            LinearLayout link = card("Watch");
            watchStatus = text(link,"Not checked yet",14);
            Button ping = button(link,"Check watch connection",() -> {});
            ping.setOnClickListener(v -> checkWatch(ping));
        }
        LinearLayout updates = card(watch ? "Update" : "Updates");
        state = text(updates,"",watch ? 13 : 14);
        if (watch) check = button(updates,"Install",this::install);
        else {
            check = button(updates,"Download and send to watch",this::download);
            button(updates,"Install phone update",this::install);
            LinearLayout automatic = card("Automatic");
            option(automatic,"Daily Wi-Fi check","auto");
            option(automatic,"Download and send to watch","download");
            text(box,"Updates come from MenachemErps/librepods on GitHub. "
                + "Manual downloads use your current connection.",12);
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
