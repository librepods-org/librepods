package org.librepods.updates;

import android.app.job.*;
import android.app.*;
import android.content.*;
import android.net.*;
import java.util.concurrent.TimeUnit;

public final class CheckJob extends JobService {
    static void schedule(Context c) {
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (!Packages.prefs(c).getBoolean("auto",true)) { jobs.cancel(57220); return; }
        if (jobs.getPendingJob(57220) == null)
            jobs.schedule(new JobInfo.Builder(57220,new ComponentName(c,CheckJob.class))
                .setRequiredNetwork(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build())
                .setPersisted(true).setPeriodic(TimeUnit.HOURS.toMillis(24)).build());
    }
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            try {
                String state = Updates.check(this,Packages.prefs(this).getBoolean("download",true),false);
                if ((state.contains("ready") || state.contains("available")) &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == 0) {
                    NotificationManager nm = getSystemService(NotificationManager.class);
                    nm.createNotificationChannel(new NotificationChannel("updates","Relay updates",
                        NotificationManager.IMPORTANCE_DEFAULT));
                    nm.notify(57220,new Notification.Builder(this,"updates")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("LibrePods update").setContentText(state)
                        .setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,UpdateActivity.class),
                            PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build());
                }
                Packages.prefs(this).edit().putString("state",state).apply();
            } catch (Exception ex) {
                Packages.prefs(this).edit().putString("state","Check failed. Retry manually.").apply();
            } finally { jobFinished(params,false); }
        }).start();
        return true;
    }
    public boolean onStopJob(JobParameters params) { return false; }
}
