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
import java.util.List;
import java.util.concurrent.ExecutionException;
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
    private static final String[] TEST_HOSTS = {
            "www.youtube.com", "redirector.googlevideo.com", "discord.com", "gateway.discord.gg"};
    private static final int[] WEIGHT = {4, 3, 3, 2};
    private static final int BATCH = 8;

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
                if (out.size() > 4 * 1024 * 1024) throw new IOException("too large");
            }
            return out.toString("UTF-8");
        }
    }

    static final class Strategy {
        final String name;
        final List<String> args = new ArrayList<>();

        Strategy(JSONObject o) throws JSONException, IOException {
            name = o.getString("name");
            JSONArray a = o.getJSONArray("args");
            for (int i = 0; i < a.length(); i++) {
                String arg = a.getString(i);
                // a downloaded strategy may not open files or change where ByeDPI listens
                if (!arg.startsWith("-") || arg.matches("(?s)-[wDEyip].*") || arg.matches("(?s)-[Hlj][^:].*")
                        || (arg.startsWith("--") && !arg.equals("--block-quic"))) {
                    throw new IOException("bad strategy");
                }
                args.add(arg);
            }
        }
    }

    private static List<Strategy> parse(String json) throws JSONException, IOException {
        List<Strategy> out = new ArrayList<>();
        JSONArray a = new JSONArray(json);
        for (int i = 0; i < a.length(); i++) out.add(new Strategy(a.getJSONObject(i)));
        return out;
    }

    static List<Strategy> strategies(Context c) {
        File f = new File(c.getFilesDir(), "zapret-v3.json");
        try {
            if (f.isFile()) return parse(read(new FileInputStream(f)));
        } catch (IOException | JSONException e) {
            f.delete();
        }
        try {
            return parse(read(c.getAssets().open("zapret/strategies.json")));
        } catch (IOException | JSONException e) {
            message = "Ошибка списка стратегий: " + e.getMessage();
            return new ArrayList<>();
        }
    }

    static Strategy saved(Context c) {
        String name = prefs(c).getString("v3:" + networkKey(c), null);
        for (Strategy s : strategies(c)) if (s.name.equals(name)) return s;
        return null;
    }

    static Process launch(Context c, Strategy strategy, int port) throws IOException {
        List<String> cmd = new ArrayList<>(Arrays.asList(
                c.getApplicationInfo().nativeLibraryDir + "/libciadpi.so",
                "-i", "127.0.0.1", "-p", String.valueOf(port)));
        cmd.addAll(strategy.args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(new File(c.getCacheDir(), "ciadpi-" + port + ".log")).start();
        try {
            for (int i = 0; i < 40 && p.isAlive(); i++) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", port), 100);
                    break;
                } catch (IOException notYet) {
                    Thread.sleep(50);
                }
            }
        } catch (InterruptedException e) {
            p.destroy();
            throw new IOException("interrupted");
        }
        if (!p.isAlive()) {
            String log = read(new FileInputStream(new File(c.getCacheDir(), "ciadpi-" + port + ".log"))).trim();
            throw new IOException("Движок завершился (код " + p.exitValue() + "): "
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

    /**
     * Tests strategies in groups of eight, in parallel. Stops at the first group where one of them
     * opens everything, so a good network takes about 5 seconds.
     */
    static synchronized Strategy autoSelect(Context c) {
        testing = true;
        ExecutorService pool = Executors.newFixedThreadPool(BATCH * TEST_HOSTS.length);
        List<Process> running = new ArrayList<>();
        try {
            List<Strategy> all = strategies(c);
            Strategy best = null, fallback = null;
            int bestScore = 0;
            String failure = "";
            for (int from = 0; from < all.size() && bestScore < 12; from += BATCH) {
                message = "Подбираю режим: " + from + " из " + all.size();
                List<Strategy> batch = all.subList(from, Math.min(from + BATCH, all.size()));
                List<List<Future<Integer>>> results = new ArrayList<>();
                for (int i = 0; i < batch.size(); i++) {
                    int port = 10900 + i;
                    List<Future<Integer>> row = new ArrayList<>();
                    results.add(row);
                    try {
                        running.add(launch(c, batch.get(i), port));
                    } catch (IOException e) {
                        failure = e.getMessage();
                        continue;
                    }
                    if (fallback == null) fallback = batch.get(i);
                    for (String host : TEST_HOSTS) row.add(pool.submit(() -> probe(host, port)));
                }
                for (int i = 0; i < batch.size(); i++) {
                    int score = 0;
                    for (int h = 0; h < results.get(i).size(); h++) {
                        if (results.get(i).get(h).get() > 0) score += WEIGHT[h];
                    }
                    if (score > bestScore) {
                        best = batch.get(i);
                        bestScore = score;
                    }
                }
                for (Process p : running) p.destroy();
                for (Process p : running) p.waitFor();
                running.clear();
            }
            if (best != null) {
                prefs(c).edit().putString("v3:" + networkKey(c), best.name).apply();
                message = "Режим " + best.name + (bestScore == 12 ? "" : ": открывается не всё\n" + lastError);
                return best;
            }
            message = fallback == null ? "Движок не запустился. " + failure
                    : "Ни один режим не открыл YouTube и Discord в этой сети\n" + lastError;
            return fallback;
        } catch (InterruptedException | ExecutionException e) {
            message = "Проверка прервана";
            return null;
        } finally {
            pool.shutdownNow();
            for (Process p : running) p.destroy();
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

    /** Strategies from the own repository and new app versions from GitHub releases. */
    static synchronized void update(Context c) {
        try {
            String json = get(OWN + "strategies.json");
            if (!parse(json).isEmpty()) {
                File tmp = new File(c.getFilesDir(), "zapret-v3.tmp");
                Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
                Files.move(tmp.toPath(), new File(c.getFilesDir(), "zapret-v3.json").toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | JSONException ignored) {
            // the bundled strategies stay
        }
        try {
            JSONObject r = new JSONObject(get("https://api.github.com/repos/" + REPO + "/releases/latest"));
            String tag = r.optString("tag_name");
            String mine = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            newVersionUrl = tag.matches("v\\d+(\\.\\d+)*") && newer(tag.substring(1), mine)
                    ? r.optString("html_url") : "";
        } catch (Exception ignored) {
            // no network or no release yet
        }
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
