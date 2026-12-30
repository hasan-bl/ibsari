package com.hasanbelal.ibsari;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends short log lines to the same reports endpoint Ibsar uses, marked as coming from ibsari.
 * Never blocks the description loop and never throws: every failure stays local.
 */
final class Trace {

    private static final String TAG = "IBSARI";
    private static final String BASE = "https://nawal-proxy.hasanbelal2000.workers.dev";
    private static final String APP = "ibsari";
    private static final String MODEL = "LFM2.5-VL-450M-Q4_0";
    private static final int MAX_QUEUE = 80;

    private static final Queue<String> PENDING = new ConcurrentLinkedQueue<>();
    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor();

    private static volatile Context appCtx;
    private static volatile File logFile;
    private static volatile String token;
    private static volatile String version = APP;
    private static volatile long lastPostAt = 0L;
    private static volatile boolean scheduled = false;
    private static volatile boolean attempted = false;
    private static volatile int lastCode = -1;
    private static volatile long lastOkAt = 0L;

    private Trace() {
    }

    static void init(Context c) {
        try {
            appCtx = c.getApplicationContext();
            File dir = c.getExternalFilesDir(null);
            if (dir == null) dir = c.getFilesDir();
            logFile = new File(dir, "ibsari.log");
            android.content.pm.PackageInfo info =
                    c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            version = APP + " " + info.versionName + " (" + code + ")";
        } catch (Throwable t) {
            Log.e(TAG, "trace init failed", t);
        }
    }

    /** Bring the report channel up first, before any heavy work. */
    static void start() {
        try {
            EXEC.execute(Trace::flush);
        } catch (Throwable ignored) {
        }
    }

    /** Local only: a step worth keeping on the phone. */
    static void mark(String line) {
        appendLocal(line);
    }

    /** Local plus a queued report line. */
    static void event(String line) {
        appendLocal(line);
        try {
            if (PENDING.size() >= MAX_QUEUE) PENDING.poll();
            PENDING.add(line.length() > 350 ? line.substring(0, 350) : line);
            schedule(0);
        } catch (Throwable ignored) {
        }
    }

    /** Send what is queued now, ignoring the throttle. Used when a session ends. */
    static void flushNow() {
        try {
            EXEC.execute(Trace::flush);
        } catch (Throwable ignored) {
        }
    }

    /** Short, spoken-friendly answer to: did the log reach the server? */
    static String statusText() {
        if (!attempted) return "السجل ما انرسل بعد";
        long ok = lastOkAt;
        if (ok > 0 && System.currentTimeMillis() - ok < 900_000L) return "السجل وصل";
        if (ok > 0) return "السجل وصل قبل شوي";
        return "السجل ما وصل";
    }

    static String describe(Throwable t) {
        if (t == null) return "error null";
        StringBuilder sb = new StringBuilder();
        sb.append("error ").append(t.getClass().getName()).append(": ").append(String.valueOf(t.getMessage()));
        StackTraceElement[] st = t.getStackTrace();
        int n = Math.min(5, st == null ? 0 : st.length);
        for (int i = 0; i < n; i++) sb.append(" | at ").append(st[i].toString());
        return sb.toString();
    }

    private static void appendLocal(String line) {
        try {
            File f = logFile;
            if (f == null) return;
            if (f.length() > 2_000_000L) {
                File old = new File(f.getAbsolutePath() + ".old");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileWriter w = new FileWriter(f, true);
            w.write(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + line + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    private static void schedule(long delayMs) {
        if (scheduled) return;
        scheduled = true;
        try {
            EXEC.schedule(Trace::flush, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            scheduled = false;
        }
    }

    private static void flush() {
        scheduled = false;
        try {
            long wait = 20_000L - (System.currentTimeMillis() - lastPostAt);
            if (wait > 0) {
                schedule(wait);
                return;
            }
            List<String> lines = new ArrayList<>();
            int size = 0;
            while (lines.size() < 10) {
                String next = PENDING.poll();
                if (next == null) break;
                if (size + next.length() > 3_400) {
                    PENDING.add(next);
                    break;
                }
                lines.add(next);
                size += next.length() + 3;
            }
            if (lines.isEmpty()) return;
            lastPostAt = System.currentTimeMillis();
            post(join(lines));
        } catch (Throwable t) {
            Log.e(TAG, "flush failed", t);
        }
    }

    private static String join(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(l);
        }
        return sb.toString();
    }

    private static void post(String message) {
        try {
            String bearer = token();
            if (bearer == null) return;
            JSONObject body = new JSONObject();
            body.put("appVersion", version);
            body.put("app", APP);
            body.put("model", MODEL);
            body.put("path", "trace");
            body.put("kind", "step");
            body.put("message", message.length() > 4_000 ? message.substring(0, 4_000) : message);
            body.put("rawExcerpt", "");

            HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/nawal/report").openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Authorization", "Bearer " + bearer);
            c.setRequestProperty("x-device-id", deviceId());
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.close();
            int code = c.getResponseCode();
            attempted = true;
            lastCode = code;
            if (code >= 200 && code < 300) lastOkAt = System.currentTimeMillis();
            String remaining = c.getHeaderField("x-report-remaining");
            Log.i(TAG, "trace post rc=" + code + " remaining=" + remaining);
            c.disconnect();
        } catch (Throwable t) {
            attempted = true;
            lastCode = -1;
            Log.e(TAG, "trace post failed", t);
        }
    }

    private static String token() {
        String cached = token;
        if (cached != null) return cached;
        try {
            Context c = appCtx;
            if (c == null) return null;
            SharedPreferences prefs = c.getSharedPreferences("ibsari_worker", Context.MODE_PRIVATE);
            String stored = prefs.getString("token", null);
            if (stored != null && stored.length() > 0) {
                token = stored;
                return stored;
            }
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(BASE + "/nawal/register").openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("x-device-id", deviceId());
            OutputStream os = conn.getOutputStream();
            os.write("{\"app\":\"ibsari\"}".getBytes(StandardCharsets.UTF_8));
            os.close();
            int code = conn.getResponseCode();
            String text = read(conn.getInputStream());
            conn.disconnect();
            Log.i(TAG, "trace register rc=" + code);
            JSONObject json = new JSONObject(text);
            String fresh = json.optString("token", "");
            if (fresh.length() > 0) {
                prefs.edit().putString("token", fresh).apply();
                token = fresh;
                return fresh;
            }
        } catch (Throwable t) {
            attempted = true;
            lastCode = -2;
            Log.e(TAG, "trace register failed", t);
        }
        return null;
    }

    private static String deviceId() {
        try {
            Context c = appCtx;
            if (c == null) return "ibsari-unknown";
            SharedPreferences prefs = c.getSharedPreferences("ibsari_device", Context.MODE_PRIVATE);
            String id = prefs.getString("id", null);
            if (id != null) return id;
            id = UUID.randomUUID().toString().replace("-", "");
            prefs.edit().putString("id", id).apply();
            return id;
        } catch (Throwable t) {
            return "ibsari-unknown";
        }
    }

    private static String read(InputStream in) {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
