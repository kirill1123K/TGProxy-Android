package io.github.tgwsproxy.android;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private WebView web;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        web = new WebView(this);
        web.setBackgroundColor(getColor(R.color.bg));
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        // Only the bundled page is ever shown, so only it can reach the bridge
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (Prefs.settings(this).optBoolean("auto_update")) {
            checkInBackground();
            new Thread(() -> Zapret.update(getApplicationContext())).start();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        // The system may have killed the service; bring it back if it should run
        if (Prefs.get(this).getBoolean("on", false) && !ProxyService.busy) {
            ProxyService.send(this, ProxyService.START);
        }
    }

    private void startZapret(String action) {
        startForegroundService(new Intent(this, ZapretService.class).setAction(action));
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == 2 && result == RESULT_OK) startZapret(ZapretService.START);
    }

    @Override
    protected void onPause() {
        web.onPause();
        super.onPause();
    }

    private void checkInBackground() {
        new Thread(() -> App.core().callAttr("check_update", true)).start();
    }

    private void copy(String text) {
        getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText("TG WS Proxy", text));
    }

    /** Methods called from index.html. They run on a WebView worker thread. */
    private class Bridge {
        @JavascriptInterface
        public String zapretState() {
            try {
                return new JSONObject()
                        .put("running", ZapretService.running)
                        .put("on", Zapret.prefs(MainActivity.this).getBoolean("on", false))
                        .put("testing", Zapret.testing)
                        .put("paused", ZapretService.paused)
                        .put("usage", ZapretService.usageAllowed(MainActivity.this))
                        .put("message", Zapret.message)
                        .put("update", !Zapret.newVersionUrl.isEmpty())
                        .toString();
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        @JavascriptInterface
        public void zapretToggle() {
            runOnUiThread(() -> {
                if (Zapret.prefs(MainActivity.this).getBoolean("on", false)) {
                    startService(new Intent(MainActivity.this, ZapretService.class)
                            .setAction(ZapretService.STOP));
                    return;
                }
                Intent ask = VpnService.prepare(MainActivity.this);
                if (ask != null) startActivityForResult(ask, 2);
                else startZapret(ZapretService.START);
            });
        }

        @JavascriptInterface
        public void zapretAuto() {
            if (Zapret.testing) return;
            runOnUiThread(() -> {
                if (ZapretService.running) startZapret(ZapretService.AUTO);
                else new Thread(() -> Zapret.autoSelect(getApplicationContext())).start();
            });
        }

        @JavascriptInterface
        public void diagnose() {
            if (Zapret.testing) return;
            new Thread(() -> {
                String report = Zapret.diagnose(getApplicationContext());
                runOnUiThread(() -> copy(report));
            }).start();
        }

        @JavascriptInterface
        public void usageSettings() {
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
        }

        @JavascriptInterface
        public void privateDns() {
            runOnUiThread(() -> {
                boolean done = Zapret.setPrivateDns(MainActivity.this);
                if (!done) copy("dns.google");
                Toast.makeText(MainActivity.this, done ? "DNS включён"
                        : "Скопировано dns.google: вставьте в «Частный DNS»", Toast.LENGTH_LONG).show();
                if (!done) startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            });
        }

        @JavascriptInterface
        public void zapretUpdate() {
            new Thread(() -> Zapret.update(getApplicationContext())).start();
        }

        @JavascriptInterface
        public void openRelease() {
            String url = Zapret.newVersionUrl;
            if (url.startsWith("https://github.com/")) {
                runOnUiThread(() -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))));
            }
        }

        @JavascriptInterface
        public String getState() {
            try {
                JSONObject s = new JSONObject(App.core().callAttr("state").toString());
                PowerManager pm = getSystemService(PowerManager.class);
                return s.put("busy", ProxyService.busy)
                        .put("batteryOk", pm.isIgnoringBatteryOptimizations(getPackageName()))
                        .put("settings", Prefs.settings(MainActivity.this))
                        .toString();
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        @JavascriptInterface
        public void toggle() {
            boolean on = Prefs.get(MainActivity.this).getBoolean("on", false);
            runOnUiThread(() -> ProxyService.send(MainActivity.this,
                    on ? ProxyService.STOP : ProxyService.START));
        }

        @JavascriptInterface
        public void restart() {
            runOnUiThread(() -> ProxyService.send(MainActivity.this, ProxyService.RESTART));
        }

        @JavascriptInterface
        public void openTelegram() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.link(MainActivity.this))));
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(MainActivity.this, "Telegram не найден", Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void copyLink() {
            copy(Prefs.link(MainActivity.this));
        }

        @JavascriptInterface
        public String getLogs() {
            return App.core().callAttr("logs").toString();
        }

        @JavascriptInterface
        public void copyLogs() {
            copy(getLogs());
        }

        @JavascriptInterface
        public String newSecret() {
            return Prefs.newSecret();
        }

        @JavascriptInterface
        public String saveSettings(String json) {
            String error = Prefs.save(MainActivity.this, json);
            if (error.isEmpty() && Prefs.get(MainActivity.this).getBoolean("on", false)) restart();
            return error;
        }

        @JavascriptInterface
        public void checkUpdate() {
            checkInBackground();
        }

        @JavascriptInterface
        public void batterySettings() {
            runOnUiThread(() -> startActivity(
                    new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)));
        }
    }
}
