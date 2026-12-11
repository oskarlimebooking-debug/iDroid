// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * Keeps this app in the foreground, with a notification, while the iOS it booted runs. Out
 * of sight with no such service, the app's process is a cached one, the first that Android's
 * low-memory killer ends, and every iOS process goes with it (ApplicationExitInfo: "low
 * memory", a minute after the user went to another app). It stops when that system ends or
 * is powered off.
 */
public final class RunningService extends Service {
    private static final String TAG = "iDroid";
    private static final String CHANNEL = "running";
    private static final int NOTIFICATION = 2;
    private static final long CHECK_MS = 5000;

    private final Handler main = new Handler(Looper.getMainLooper());

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, RunningService.class));
        } catch (RuntimeException e) {  // not allowed from the background: iOS runs as before
            Log.w(TAG, "cannot keep iOS in the foreground", e);
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, RunningService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION, notification());
        main.removeCallbacks(check);
        main.postDelayed(check, CHECK_MS);
        return START_NOT_STICKY;
    }

    private final Runnable check = new Runnable() {
        @Override
        public void run() {
            if (!Kernel.started() || Kernel.ended()) {
                stopSelf();
                return;
            }
            main.postDelayed(this, CHECK_MS);
        }
    };

    @Override
    public void onDestroy() {
        main.removeCallbacks(check);
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.running_channel),
                NotificationManager.IMPORTANCE_MIN));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(getString(R.string.running_title))
                .setContentText(getString(R.string.running_text))
                .setOngoing(true)
                .setContentIntent(open)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
