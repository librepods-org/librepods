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
    void checkWatch(Button ping,boolean openInstaller) {
        ping.setEnabled(false);
        watchStatus.setText("Waiting for watch…");
        new Thread(() -> {
            String result = WatchCheck.run(getApplicationContext(),openInstaller);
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
        if (!watch) {
            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.relay_wordmark);
            logo.setImportantForAccessibility(ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO);
            box.addView(logo,new LinearLayout.LayoutParams(-1,dp(62)));
        }
        TextView title = text(box,watch ? "Watch updates" : "Watch setup and updates",watch ? 16 : 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        text(box,"Installed version " + Packages.installed(this),watch ? 12 : 14);
        if (!watch) {
            LinearLayout link = card("Paired watch");
            watchStatus = text(link,"Check the installed version or set up a new watch below.",14);
            Button ping = button(link,"Check watch connection",() -> {});
            ping.setOnClickListener(v -> checkWatch(ping,false));
        }
        LinearLayout updates = card(watch ? "Update" : "Updates");
        state = text(updates,"",watch ? 13 : 14);
        if (watch) check = button(updates,"Install",this::install);
        else {
            text(updates,"Send the update first. Once it arrives, open the installer and confirm on your watch.",14);
            check = button(updates,"Download and send to watch",this::download);
            Button open = button(updates,"Open installer on watch",() -> {});
            open.setOnClickListener(v -> checkWatch(open,true));
            button(updates,"Install phone update",this::install);
            LinearLayout setup = card("First install or recovery");
            text(setup,"No computer needed. Save the signed watch app in Downloads. "
                + "Use Wear Installer 2, a separate phone app, to install it.",14);
            exportStatus = text(setup,"",14);
            save = button(setup,"Save watch APK",this::chooseDestination);
            text(setup,"On the same Wi-Fi, enable Wireless debugging on the watch. "
                + "In Wear Installer 2, pair the watch and select Custom APK. Choose the file you saved. "
                + "Turn off Wireless debugging afterward.",14);
            button(setup,"Open or get Wear Installer 2",this::openHelper);
            button(setup,"Open watch install guide",() -> browse("https://github.com/MenachemErps/librepods#install-the-pair"));
            button(setup,"Pairing instructions",() -> browse("https://freepoc.org/wear-installer-2-help-page/"));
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
    private static final int SAVE_APK = 457;
    private Button save;
    private TextView exportStatus;
    private String filename() { return "LibrePods-watch-" + Packages.installed(this) + ".apk"; }
    private void chooseDestination() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_TITLE,filename()),SAVE_APK);
        } catch (ActivityNotFoundException e) {
            browse("https://github.com/MenachemErps/librepods/releases/tag/relay-" + Packages.installed(this));
        }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (watch || request != SAVE_APK || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        save.setEnabled(false);
        exportStatus.setText("Downloading and checking the signature…");
        new Thread(() -> {
            String message;
            try {
                Updates.exportWatch(getApplicationContext(),uri);
                message = "Verified and saved " + filename() + ". Choose it under Custom APK.";
            } catch (Exception ex) {
                message = "Could not save a verified APK. Retry with an internet connection and choose Downloads.";
            }
            String resultText = message;
            runOnUiThread(() -> { save.setEnabled(true); exportStatus.setText(resultText); });
        }).start();
    }
    private void browse(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url))); }
        catch (ActivityNotFoundException e) { exportStatus.setText(url); }
    }
    private void openHelper() {
        String id = "org.freepoc.wearinstaller2";
        Intent launch = getPackageManager().getLaunchIntentForPackage(id);
        if (launch != null) {
            try { startActivity(launch); return; }
            catch (ActivityNotFoundException ignored) {}
        }
        browse("https://play.google.com/store/apps/details?id=" + id);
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
