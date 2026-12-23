package io.github.tgwsproxy.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;

final class Prefs {
    private static final String DEFAULT_DC = "2:149.154.167.220 4:149.154.167.220";

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences("proxy", Context.MODE_PRIVATE);
    }

    static String newSecret() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    static synchronized JSONObject settings(Context c) {
        SharedPreferences p = get(c);
        if (!p.contains("secret")) p.edit().putString("secret", newSecret()).apply();
        try {
            return new JSONObject()
                    .put("port", p.getInt("port", 1443))
                    .put("secret", p.getString("secret", ""))
                    .put("dc_ip", p.getString("dc_ip", DEFAULT_DC))
                    .put("pool_size", p.getInt("pool_size", 4))
                    .put("cfproxy", p.getBoolean("cfproxy", true))
                    .put("cf_domain", p.getString("cf_domain", ""))
                    .put("worker_domain", p.getString("worker_domain", ""))
                    .put("auto_update", p.getBoolean("auto_update", true));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns an empty string on success, otherwise a message for the user. */
    static String save(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            int port = o.getInt("port");
            String secret = o.getString("secret").toLowerCase();
            int pool = o.getInt("pool_size");
            String dc = o.getString("dc_ip").trim();
            if (port < 1024 || port > 65535) return "Порт: от 1024 до 65535";
            if (!secret.matches("[0-9a-f]{32}")) return "Secret: 32 символа 0-9, a-f";
            if (pool < 0 || pool > 16) return "Пул: от 0 до 16";
            if (!dc.isEmpty()) {
                for (String item : dc.split("\\s+")) {
                    if (!item.matches("\\d{1,3}:(\\d{1,3}\\.){3}\\d{1,3}")) return "Неверный DC:IP: " + item;
                }
            }
            get(c).edit()
                    .putInt("port", port)
                    .putString("secret", secret)
                    .putString("dc_ip", dc)
                    .putInt("pool_size", pool)
                    .putBoolean("cfproxy", o.getBoolean("cfproxy"))
                    .putString("cf_domain", o.getString("cf_domain"))
                    .putString("worker_domain", o.getString("worker_domain"))
                    .putBoolean("auto_update", o.getBoolean("auto_update"))
                    .apply();
            return "";
        } catch (JSONException e) {
            return "Проверьте значения";
        }
    }

    static String link(Context c) {
        JSONObject s = settings(c);
        return "tg://proxy?server=127.0.0.1&port=" + s.optInt("port")
                + "&secret=dd" + s.optString("secret");
    }
}
