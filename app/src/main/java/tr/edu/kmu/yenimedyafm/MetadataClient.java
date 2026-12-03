package tr.edu.kmu.yenimedyafm;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Zeno.fm şarkı bilgisi akışını (Server-Sent Events) dinler. Uygulama ekranı ya da çalma servisi açıkken çalışır. */
final class MetadataClient {

    private static final String META_URL = "https://api.zeno.fm/mounts/metadata/subscribe/fehl0wb907xuv";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static int refs;
    private static int generation;
    private static HttpURLConnection connection;

    private MetadataClient() {}

    static synchronized void acquire() {
        refs++;
        if (refs == 1) {
            final int gen = ++generation;
            Thread t = new Thread(() -> loop(gen), "ymfm-metadata");
            t.setDaemon(true);
            t.start();
        }
    }

    static synchronized void release() {
        if (refs == 0) return;
        refs--;
        if (refs == 0) {
            generation++;
            HttpURLConnection c = connection;
            connection = null;
            if (c != null) {
                new Thread(c::disconnect).start();
            }
        }
    }

    private static synchronized boolean alive(int gen) {
        return gen == generation && refs > 0;
    }

    private static void loop(int gen) {
        long backoff = 2000;
        while (alive(gen)) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(META_URL).openConnection();
                c.setRequestProperty("Accept", "text/event-stream");
                c.setConnectTimeout(15000);
                c.setReadTimeout(120000);
                synchronized (MetadataClient.class) {
                    if (!alive(gen)) break;
                    connection = c;
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (alive(gen) && (line = reader.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        handle(line.substring(5).trim());
                        backoff = 2000;
                    }
                }
            } catch (Exception ignored) {
                // bağlantı koptu, aşağıda yeniden denenir
            } finally {
                if (c != null) c.disconnect();
            }
            if (!alive(gen)) break;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                break;
            }
            backoff = Math.min(backoff * 2, 30000);
        }
    }

    private static void handle(String data) {
        try {
            JSONObject o = new JSONObject(data);
            String t = o.optString("streamTitle", "");
            if (t.trim().isEmpty()) t = o.optString("StreamTitle", "");
            final String title = t.trim();
            if (!title.isEmpty()) MAIN.post(() -> RadioState.setTrack(title));
        } catch (Exception ignored) {
            // beklenmeyen biçim
        }
    }
}
