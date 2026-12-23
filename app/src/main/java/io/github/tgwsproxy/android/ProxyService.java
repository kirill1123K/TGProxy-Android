package io.github.tgwsproxy.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Keeps the proxy alive while the app is in the background. */
public class ProxyService extends Service {
    static final String START = "start";
    static final String STOP = "stop";
    static final String RESTART = "restart";
    static volatile boolean busy;

    // One thread for every start/stop/update, so they never overlap
    private static final ScheduledExecutorService WORK = Executors.newSingleThreadScheduledExecutor();

    private ScheduledFuture<?> updates;
    private PowerManager.WakeLock wakeLock;

    static void send(Context c, String action) {
        Intent i = new Intent(c, ProxyService.class).setAction(action);
        c.startForegroundService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        showNotification();
        String action = intent == null ? START : intent.getAction();
        boolean wanted = Prefs.get(this).getBoolean("on", false);
        if (STOP.equals(action) || (intent == null && !wanted)) {
            Prefs.get(this).edit().putBoolean("on", false).apply();
            WORK.execute(() -> {
                App.core().callAttr("stop");
                stopSelf(startId);
            });
            return START_NOT_STICKY;
        }
        Prefs.get(this).edit().putBoolean("on", true).apply();
        busy = true;
        boolean restart = RESTART.equals(action);
        WORK.execute(() -> {
            if (restart) App.core().callAttr("stop");
            startCore(startId);
        });
        if (updates == null) {
            updates = WORK.scheduleWithFixedDelay(this::update, 1, 360, TimeUnit.MINUTES);
        }
        return START_STICKY;
    }

    private void startCore(int startId) {
        try {
            String error = App.core().callAttr("start", Prefs.settings(this).toString()).toString();
            if (error.isEmpty()) {
                holdWakeLock();
            } else {
                Prefs.get(this).edit().putBoolean("on", false).apply();
                stopSelf(startId);
            }
        } finally {
            busy = false;
        }
    }

    private void update() {
        if (!Prefs.settings(this).optBoolean("auto_update")) return;
        try {
            App.core().callAttr("check_update", true);
            JSONObject state = new JSONObject(App.core().callAttr("state").toString());
            // Switch to the new core only when nobody is connected
            if (!state.optString("pending").isEmpty() && state.optInt("active") == 0) {
                App.core().callAttr("stop");
                App.core().callAttr("start", Prefs.settings(this).toString());
            }
        } catch (JSONException | RuntimeException e) {
            android.util.Log.w("tgws", "update failed", e);
        }
    }

    private void holdWakeLock() {
        if (wakeLock != null) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tgws:proxy");
        wakeLock.acquire();
    }

    private void showNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "proxy", "Работа прокси", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ProxyService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "proxy")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("TG WS Proxy")
                .setContentText("Прокси для Telegram активен")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Выключить", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
    }

    @Override
    public void onDestroy() {
        if (updates != null) updates.cancel(false);
        if (wakeLock != null) wakeLock.release();
        busy = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
