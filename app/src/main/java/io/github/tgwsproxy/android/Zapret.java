package io.github.tgwsproxy.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.provider.Settings;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Strategies, domain lists, auto-selection and updates for the bypass tab. */
final class Zapret {
    static final String REPO = "kirill1123K/TGProxy-Android";
    private static final String OWN = "https://raw.githubusercontent.com/" + REPO + "/main/app/src/main/assets/zapret/";
    private static final String FLOWSEAL = "https://raw.githubusercontent.com/Flowseal/zapret-discord-youtube/main/lists/";
    private static final String[] TEST_HOSTS = {
            "www.youtube.com", "redirector.googlevideo.com", "discord.com", "gateway.discord.gg", "www.instagram.com"};
    // YouTube and Discord matter most when one strategy has to serve everything
    private static final int[] WEIGHT = {4, 3, 3, 2, 1};

    static volatile String message = "";
    static volatile String newVersionUrl = "";
    static volatile boolean testing;
    private static volatile String lastError = "";

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("zapret", Context.MODE_PRIVATE);
    }

    /** Separate memory for Wi-Fi and for each mobile operator. */
    static String networkKey(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (n == null) return "none";
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return "cell-" + c.getSystemService(TelephonyManager.class).getNetworkOperator();
        }
        return "wifi";
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = s.read(b)) > 0; ) {
                out.write(b, 0, n);
                if (out.size() > 1024 * 1024) throw new IOException("too large");
            }
            return out.toString("UTF-8");
        }
    }

    private static String text(Context c, String name) throws IOException {
        File f = new File(c.getFilesDir(), "zapret-" + name);
        return read(f.isFile() ? new FileInputStream(f) : c.getAssets().open("zapret/" + name));
    }

    private static File hostsFile(Context c) {
        return new File(c.getFilesDir(), "zapret-domains.txt");
    }

    static List<String> strategies(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(text(c, "strategies.json"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (IOException | JSONException e) {
            message = "Ошибка списка стратегий: " + e.getMessage();
        }
        return out;
    }

    /** Starts ByeDPI. Only listed domains are modified, everything else passes untouched. */
    static Process launch(Context c, String strategy, int port) throws IOException {
        File hosts = hostsFile(c);
        if (!hosts.isFile()) {
            Files.write(hosts.toPath(), text(c, "domains.txt").getBytes(StandardCharsets.UTF_8));
        }
        List<String> cmd = new ArrayList<>(Arrays.asList(
                c.getApplicationInfo().nativeLibraryDir + "/libciadpi.so",
                "-i", "127.0.0.1", "-p", String.valueOf(port), "-H", hosts.getAbsolutePath()));
        Collections.addAll(cmd, strategy.split(" "));
        // next group: fake packets for UDP (QUIC, Discord voice); last group: no changes
        Collections.addAll(cmd, "-An", "-Ku", "-a3", "-An");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(new File(c.getCacheDir(), "ciadpi-" + port + ".log")).start();
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            p.destroy();
            throw new IOException("interrupted");
        }
        if (!p.isAlive()) {
            String log = read(new FileInputStream(new File(c.getCacheDir(), "ciadpi-" + port + ".log"))).trim();
            throw new IOException("ByeDPI завершился (код " + p.exitValue() + "): "
                    + log.substring(Math.max(0, log.length() - 300)));
        }
        return p;
    }

    /** Bytes received from the site through the SOCKS port, or -1. */
    private static int probe(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{5, 1, 0});
            skip(in, 2);
            byte[] h = host.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(new byte[]{5, 1, 0, 3, (byte) h.length});
            req.write(h);
            req.write(new byte[]{1, (byte) 187}); // port 443
            out.write(req.toByteArray());
            byte[] reply = skip(in, 4);
            if (reply[1] != 0) {
                lastError = host + ": SOCKS " + reply[1];
                return -1;
            }
            skip(in, reply[3] == 4 ? 18 : 6);
            try (SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(s, host, 443, true)) {
                tls.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, tls.getSession())) return -1;
                tls.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + host
                        + "\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                InputStream body = tls.getInputStream();
                byte[] b = new byte[8192];
                int total = 0;
                long end = System.currentTimeMillis() + 4000;
                try {
                    for (int n; total < 96 * 1024 && System.currentTimeMillis() < end && (n = body.read(b)) > 0; ) {
                        total += n;
                    }
                } catch (IOException e) {
                    lastError = host + ": обрыв после " + total + " байт";
                }
                // throttled YouTube stalls after the first ~16 KB
                return total > (host.equals("www.youtube.com") ? 64 * 1024 : 0) ? total : -1;
            }
        } catch (IOException e) {
            lastError = host + ": " + e.getClass().getSimpleName() + " " + e.getMessage();
            return -1;
        }
    }

    private static byte[] skip(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        for (int i = 0; i < n; ) {
            int r = in.read(b, i, n - i);
            if (r < 0) throw new IOException("closed");
            i += r;
        }
        return b;
    }

    static boolean works(int port) {
        return probe("www.youtube.com", port) > 0 || probe("discord.com", port) > 0;
    }

    /** All strategies are tested at the same time, the whole choice takes about 5 seconds. */
    static synchronized String autoSelect(Context c) {
        testing = true;
        message = "Подбираю режим, около 5 секунд…";
        List<Process> running = new ArrayList<>();
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            List<String> all = strategies(c);
            List<String> started = new ArrayList<>();
            List<Callable<int[]>> jobs = new ArrayList<>();
            String failure = "";
            for (int i = 0; i < all.size(); i++) {
                int port = 10900 + i;
                try {
                    running.add(launch(c, all.get(i), port));
                } catch (IOException e) {
                    failure = e.getMessage();
                    continue;
                }
                for (int h = 0; h < TEST_HOSTS.length; h++) {
                    int strategy = started.size(), host = h;
                    jobs.add(() -> new int[]{strategy, host, probe(TEST_HOSTS[host], port) > 0 ? 1 : 0});
                }
                started.add(all.get(i));
            }
            if (started.isEmpty()) {
                message = "Движок не запустился. " + failure;
                return null;
            }
            int[] score = new int[started.size()], sites = new int[started.size()];
            long[] time = new long[started.size()];
            long begin = System.currentTimeMillis();
            CompletionService<int[]> done = new ExecutorCompletionService<>(pool);
            for (Callable<int[]> job : jobs) done.submit(job);
            for (int i = 0; i < jobs.size(); i++) {
                Future<int[]> f = done.poll(begin + 4500 - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
                if (f == null) break;
                int[] r = f.get();
                if (r[2] == 0) continue;
                score[r[0]] += WEIGHT[r[1]];
                sites[r[0]]++;
                time[r[0]] += System.currentTimeMillis() - begin;
            }
            int best = 0;
            for (int i = 1; i < score.length; i++) {
                boolean faster = score[i] == score[best] && time[i] < time[best];
                if (score[i] > score[best] || faster) best = i;
            }
            if (score[best] == 0) {
                message = "Тестовые сайты не открылись, включён режим по умолчанию.\n" + lastError;
                return started.get(0);
            }
            prefs(c).edit().putString("s:" + networkKey(c), started.get(best)).apply();
            message = "Открылось " + sites[best] + " из " + TEST_HOSTS.length + ", режим " + started.get(best)
                    + (sites[best] < TEST_HOSTS.length ? "\n" + lastError : "");
            return started.get(best);
        } catch (InterruptedException | ExecutionException e) {
            message = "Проверка прервана";
            return null;
        } finally {
            pool.shutdownNow();
            for (Process p : running) p.destroy();
            testing = false;
        }
    }

    /** Same request without ByeDPI, to tell a DNS problem from an IP or DPI block. */
    private static String direct(String host) {
        String ip;
        try {
            ip = InetAddress.getByName(host).getHostAddress();
        } catch (IOException e) {
            return "DNS не находит адрес";
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, 443), 4000);
            s.setSoTimeout(4000);
            try (SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(s, host, 443, true)) {
                tls.startHandshake();
                return ip + " TLS ок";
            } catch (IOException e) {
                return ip + " TCP ок, TLS: " + e.getClass().getSimpleName();
            }
        } catch (IOException e) {
            return ip + " TCP: " + e.getClass().getSimpleName();
        }
    }

    /** One request at a time, so results do not disturb each other. Takes a few minutes. */
    static synchronized String diagnose(Context c) {
        testing = true;
        String[] hosts = {"ya.ru", "www.instagram.com", "www.youtube.com",
                "redirector.googlevideo.com", "discord.com"};
        StringBuilder out = new StringBuilder("Диагностика, сеть " + networkKey(c) + "\n");
        try {
            for (String host : hosts) out.append("напрямую ").append(host).append(": ").append(direct(host)).append('\n');
            List<String> all = strategies(c);
            for (int i = 0; i < all.size(); i++) {
                message = "Диагностика " + (i + 1) + "/" + all.size();
                out.append("\n[").append(all.get(i)).append("]\n");
                Process p = null;
                try {
                    p = launch(c, all.get(i), 10990);
                    for (String host : hosts) {
                        lastError = "";
                        int bytes = probe(host, 10990);
                        out.append(host).append(": ").append(bytes > 0 ? bytes + " Б" : "нет, " + lastError).append('\n');
                    }
                } catch (IOException e) {
                    out.append(e.getMessage()).append('\n');
                } finally {
                    if (p != null) p.destroy();
                }
            }
            message = "Отчёт скопирован, вставьте его в чат";
            return out.toString();
        } finally {
            testing = false;
        }
    }

    /** Needs WRITE_SECURE_SETTINGS, which Android grants only through adb. */
    static boolean setPrivateDns(Context c) {
        try {
            Settings.Global.putString(c.getContentResolver(), "private_dns_specifier", "dns.google");
            Settings.Global.putString(c.getContentResolver(), "private_dns_mode", "hostname");
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    private static String get(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        h.setRequestProperty("User-Agent", "tgws-android");
        try {
            if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
            return read(h.getInputStream());
        } finally {
            h.disconnect();
        }
    }

    private static void domains(Set<String> into, String text) {
        for (String line : text.split("\\s+")) {
            String d = line.replace("^", "").toLowerCase();
            if (d.matches("[a-z0-9.-]+\\.[a-z0-9-]{2,}")) into.add(d);
        }
    }

    private static void replace(Context c, String name, String data) throws IOException {
        File tmp = new File(c.getFilesDir(), name + ".tmp");
        Files.write(tmp.toPath(), data.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), new File(c.getFilesDir(), name).toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Domains: bundled + own repo + Flowseal. Strategies: own repo. App: GitHub releases. */
    static synchronized void update(Context c) {
        StringBuilder errors = new StringBuilder();
        Set<String> all = new LinkedHashSet<>();
        try {
            domains(all, read(c.getAssets().open("zapret/domains.txt")));
        } catch (IOException e) {
            errors.append("assets ");
        }
        for (String url : new String[]{OWN + "domains.txt", FLOWSEAL + "list-general.txt", FLOWSEAL + "list-google.txt"}) {
            try {
                domains(all, get(url));
            } catch (IOException e) {
                errors.append("список ");
            }
        }
        try {
            replace(c, "zapret-domains.txt", String.join("\n", all) + "\n");
            JSONArray a = new JSONArray(get(OWN + "strategies.json"));
            for (int i = 0; i < a.length(); i++) {
                // no slashes: a downloaded strategy cannot point at files
                if (!a.getString(i).matches("-[A-Za-z0-9+:=,. -]{1,150}")) throw new IOException("bad strategy");
            }
            if (a.length() > 0) replace(c, "zapret-strategies.json", a.toString());
        } catch (IOException | JSONException e) {
            errors.append("стратегии ");
        }
        try {
            JSONObject r = new JSONObject(get("https://api.github.com/repos/" + REPO + "/releases/latest"));
            String tag = r.optString("tag_name");
            String mine = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            newVersionUrl = tag.matches("v\\d+(\\.\\d+)*") && newer(tag.substring(1), mine)
                    ? r.optString("html_url") : "";
        } catch (Exception e) {
            errors.append("релиз ");
        }
        message = errors.length() == 0 ? "Списки обновлены: " + all.size() + " доменов"
                : "Не всё обновилось: " + errors;
    }

    private static boolean newer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i]) : 0;
            int q = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p > q;
        }
        return false;
    }
}
