package io.github.tgwsproxy.android;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Local-only VPN: listed apps -> tun2socks -> ByeDPI -> internet. No remote server. */
public class ZapretService extends VpnService {
    static final String START = "start";
    static final String STOP = "stop";
    static final String AUTO = "auto";
    static volatile boolean running;

    /** Only these apps enter the tunnel. Banks, Gosuslugi and Telegram never do. */
    static final String[] APPS = {
            "com.google.android.youtube", "app.revanced.android.youtube", "com.google.android.apps.youtube.music",
            "com.instagram.android", "com.instagram.barcelona", "com.facebook.katana", "com.facebook.orca",
            "com.whatsapp", "com.whatsapp.w4b", "com.discord", "org.thoughtcrime.securesms", "com.viber.voip",
            "com.snapchat.android", "im.vector.app", "io.element.android.x", "network.loki.messenger",
            "ch.threema.app", "com.twitter.android",
            "com.android.chrome", "org.mozilla.firefox", "com.sec.android.app.sbrowser", "com.opera.browser",
            "com.microsoft.emmx", "com.brave.browser", "app.rvx.android.youtube"};

    private static final int PORT = 10800;

    private final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor();
    private ParcelFileDescriptor tun;
    private Process dpi;
    private ConnectivityManager.NetworkCallback callback;
    private String network = "";
    static volatile boolean paused;
    private long lastPoll;

    static boolean usageAllowed(Context c) {
        return c.getSystemService(AppOpsManager.class).checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    private static boolean russian(String app) {
        return app.startsWith("ru.") || app.startsWith("com.yandex.") || app.equals("com.idamob.tinkoff.android")
                || app.equals("com.wildberries.ru") || app.equals("com.vkontakte.android")
                || app.equals("com.avito.android");
    }

    /** Switches the VPN off while a Russian app is on screen, so the app does not see it. */
    private void followForeground() {
        if (!usageAllowed(this)) return;
        long now = System.currentTimeMillis();
        UsageEvents events = getSystemService(UsageStatsManager.class)
                .queryEvents(lastPoll == 0 ? now - 10000 : lastPoll, now);
        lastPoll = now;
        UsageEvents.Event event = new UsageEvents.Event();
        String app = null;
        while (events.getNextEvent(event)) {
            if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) app = event.getPackageName();
        }
        if (app == null || app.equals(getPackageName())) return;
        if (russian(app) && !paused) {
            paused = true;
            shutdown();
        } else if (!russian(app) && paused) {
            paused = false;
            connect(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? START : intent.getAction();
        if (STOP.equals(action)) {
            Zapret.prefs(this).edit().putBoolean("on", false).apply();
            work.execute(() -> {
                shutdown();
                stopSelf();
            });
            return START_NOT_STICKY;
        }
        showNotification();
        Zapret.prefs(this).edit().putBoolean("on", true).apply();
        boolean retest = AUTO.equals(action);
        paused = false;
        Zapret.setPrivateDns(this);
        work.execute(() -> connect(retest));
        if (callback == null) watch();
        return START_STICKY;
    }

    private void connect(boolean retest) {
        shutdown();
        if (paused) return;
        network = Zapret.networkKey(this);
        String strategy = Zapret.prefs(this).getString("s:" + network, null);
        if (retest || strategy == null) strategy = Zapret.autoSelect(this);
        if (strategy == null) return; // retried on the next network change or health check
        try {
            dpi = Zapret.launch(this, strategy, PORT);
            Builder b = new Builder().setSession("Zapret").setMtu(8500)
                    .addAddress("198.18.0.1", 32).addRoute("0.0.0.0", 0)
                    .addDnsServer("1.1.1.1").addDnsServer("8.8.8.8");
            if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
            int added = 0;
            for (String app : APPS) {
                try {
                    b.addAllowedApplication(app);
                    added++;
                } catch (PackageManager.NameNotFoundException ignored) {
                    // not installed
                }
            }
            // with an empty list Android would tunnel every app, including this one
            if (added == 0) throw new IOException("нет поддерживаемых приложений");
            tun = b.establish();
            if (tun == null) throw new IOException("нет разрешения VPN");
            File config = new File(getCacheDir(), "tun.yml");
            Files.write(config.toPath(), ("tunnel:\n  mtu: 8500\n"
                    + "socks5:\n  port: " + PORT + "\n  address: 127.0.0.1\n  udp: 'udp'\n"
                    + "misc:\n  task-stack-size: 81920\n").getBytes(StandardCharsets.UTF_8));
            Tun2Socks.TProxyStartService(config.getAbsolutePath(), tun.getFd());
            running = true;
        } catch (IOException | RuntimeException e) {
            Zapret.message = "Не запустилось: " + e.getMessage();
            shutdown();
        }
    }

    private void shutdown() {
        if (running) Tun2Socks.TProxyStopService();
        running = false;
        if (tun != null) {
            try {
                tun.close();
            } catch (IOException ignored) {
            }
            tun = null;
        }
        if (dpi != null) dpi.destroy();
        dpi = null;
    }

    private void watch() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                work.execute(() -> {
                    String now = Zapret.networkKey(ZapretService.this);
                    if (!now.equals("none") && !now.equals(network)) connect(false);
                });
            }
        };
        cm.registerDefaultNetworkCallback(callback);
        work.scheduleWithFixedDelay(() -> {
            try {
                followForeground();
            } catch (RuntimeException e) {
                Zapret.message = "Пауза не сработала: " + e.getMessage();
            }
        }, 1, 1, TimeUnit.SECONDS);
        // Health check: if nothing opens or ByeDPI died, choose again
        work.scheduleWithFixedDelay(() -> {
            if (paused || Zapret.networkKey(this).equals("none")) return;
            if (!running || !dpi.isAlive() || !Zapret.works(PORT)) connect(true);
        }, 15, 15, TimeUnit.MINUTES);
    }

    private void showNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "zapret", "Zapret", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, ZapretService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "zapret")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Zapret")
                .setContentText("Обход блокировок активен")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Выключить", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(2, n);
        }
    }

    @Override
    public void onRevoke() {
        Zapret.prefs(this).edit().putBoolean("on", false).apply();
        work.execute(() -> {
            shutdown();
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        if (callback != null) getSystemService(ConnectivityManager.class).unregisterNetworkCallback(callback);
        work.execute(this::shutdown);
        work.shutdown();
        super.onDestroy();
    }
}
