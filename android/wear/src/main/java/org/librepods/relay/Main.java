package org.librepods.relay;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.*;
import static android.Manifest.permission.*;

public class Main extends Activity {
    final String[] permissions = {BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE};
    TextView status;
    Button toggle;
    final Runnable render = new Runnable() {
        public void run() {
            status.setText(Probe.status);
            toggle.setText(Probe.active ? "Stop test" : "Start 5 min");
            status.postDelayed(this, 500);
        }
    };

    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String last = getSharedPreferences("probe",MODE_PRIVATE).getString("last",null);
        if (last != null && !Probe.active && Probe.status.equals("80 / 120 BPM"))
            Probe.status = "Last test\n" + last;
        ScrollView scroller = new ScrollView(this);
        scroller.setFillViewport(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(17);
        int pad = getResources().getDisplayMetrics().widthPixels / 8;
        box.setPadding(pad,pad/2,pad,pad/2);
        TextView title = new TextView(this);
        title.setText("SIMULATED HR");
        title.setTextColor(0xffffb960);
        title.setTextSize(14);
        box.addView(title);
        status = new TextView(this);
        status.setGravity(17);
        status.setTextSize(16);
        status.setMinLines(2);
        box.addView(status);
        toggle = new Button(this);
        toggle.setOnClickListener(v -> {
            if (Probe.active) stopService(new Intent(this, Probe.class));
            else if (allowed()) startTest();
            else requestPermissions(permissions, 1);
        });
        box.addView(toggle);
        Button updates = new Button(this);
        updates.setText("Updates");
        updates.setOnClickListener(v -> startActivity(new Intent(this,
            org.librepods.updates.UpdateActivity.class)));
        box.addView(updates);
        scroller.addView(box);
        setContentView(scroller);
    }

    boolean allowed() {
        for (String p : permissions) if (checkSelfPermission(p) != 0) return false;
        return true;
    }
    void startTest() {
        startForegroundService(new Intent(this, Probe.class));
    }
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (allowed()) startTest();
        else Probe.status = "Nearby devices\nrequired";
    }
    protected void onResume() { super.onResume(); render.run(); }
    protected void onPause() { status.removeCallbacks(render); super.onPause(); }
}
