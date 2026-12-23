package io.github.tgwsproxy.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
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
            "www.youtube.com", "i.ytimg.com", "discord.com", "gateway.discord.gg",
            "www.instagram.com", "static.cdninstagram.com", "web.whatsapp.com", "x.com", "signal.org"};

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
            Thread.sleep(300);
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
            s.setSoTimeout(5000);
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
                for (int n; total < 256 * 1024 && System.currentTimeMillis() < end && (n = body.read(b)) > 0; ) {
                    total += n;
                }
                return total > 0 ? total : -1;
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

    /** {sites opened, speed in bytes per second}. */
    static long[] measure(int port) {
        ExecutorService pool = Executors.newFixedThreadPool(TEST_HOSTS.length);
        List<Callable<long[]>> jobs = new ArrayList<>();
        for (String host : TEST_HOSTS) {
            jobs.add(() -> {
                long start = System.currentTimeMillis();
                int bytes = probe(host, port);
                long ms = Math.max(1, System.currentTimeMillis() - start);
                return bytes < 0 ? new long[]{0, 0} : new long[]{1, bytes * 1000L / ms};
            });
        }
        long[] sum = {0, 0};
        try {
            for (Future<long[]> f : pool.invokeAll(jobs)) {
                sum[0] += f.get()[0];
                sum[1] += f.get()[1];
            }
        } catch (Exception e) {
            message = "Проверка прервана";
        } finally {
            pool.shutdownNow();
        }
        return sum;
    }

    /**
     * Tries every strategy: most sites opened wins, speed breaks ties. If ByeDPI runs but no test
     * site opens, returns the first strategy (not remembered) so the tunnel still comes up.
     */
    static synchronized String autoSelect(Context c) {
        testing = true;
        String best = null, fallback = null, failure = "";
        long bestSites = 0, bestSpeed = 0;
        boolean control = false;
        try {
            List<String> all = strategies(c);
            for (int i = 0; i < all.size(); i++) {
                message = "Подбор режима " + (i + 1) + "/" + all.size();
                Process p = null;
                try {
                    p = launch(c, all.get(i), 10900);
                    if (fallback == null) {
                        fallback = all.get(i);
                        control = probe("ya.ru", 10900) > 0; // not blocked: checks the engine itself
                    }
                    long[] r = measure(10900);
                    if (r[0] > bestSites || (r[0] == bestSites && r[1] > bestSpeed)) {
                        best = all.get(i);
                        bestSites = r[0];
                        bestSpeed = r[1];
                    }
                } catch (IOException e) {
                    failure = e.getMessage();
                } finally {
                    if (p != null) {
                        p.destroy();
                        try {
                            p.waitFor();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            if (fallback == null) {
                message = "Движок не запустился. " + failure;
                return null;
            }
            if (bestSites == 0) {
                message = "Тестовые сайты не открылись, включён режим по умолчанию.\nКонтроль ya.ru: "
                        + (control ? "открывается" : "не открывается") + "\n" + lastError;
                return fallback;
            }
            prefs(c).edit().putString("s:" + networkKey(c), best).apply();
            message = "Открылось " + bestSites + " из " + TEST_HOSTS.length + ", режим " + best;
            return best;
        } finally {
            testing = false;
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
