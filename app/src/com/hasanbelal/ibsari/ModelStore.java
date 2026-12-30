package com.hasanbelal.ibsari;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * The two model files live outside the APK: downloaded once, verified, kept across app updates.
 * Downloads resume with a Range request and are checked against a pinned SHA-256.
 */
final class ModelStore {

    interface Listener {
        void onStatus(String spoken);
    }

    private static final String BASE = "https://github.com/hasan-bl/ibsari/releases/download/model-v1/";

    static final class Item {
        final String name;
        final long size;
        final String sha256;

        Item(String name, long size, String sha256) {
            this.name = name;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    static final Item[] ITEMS = {
            new Item("lfm.gguf", 219_311_264L,
                    "6d2757dd0f0b98aea7dc90477bb5b3a0df1089be85ef92943f8cecb05121ccbf"),
            new Item("mmproj.gguf", 102_815_168L,
                    "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561"),
    };

    private ModelStore() {
    }

    static File fileFor(Context c, Item it) {
        return new File(c.getFilesDir(), it.name);
    }

    static boolean allPresent(Context c) {
        for (Item it : ITEMS) {
            File f = fileFor(c, it);
            if (!f.exists() || f.length() != it.size) return false;
        }
        return true;
    }

    /** Makes sure both files are on disk and match their digest. */
    static boolean ensure(Context c, Listener l) {
        for (Item it : ITEMS) {
            if (!ensureOne(c, it, l)) return false;
        }
        return true;
    }

    private static boolean ensureOne(Context c, Item it, Listener l) {
        File f = fileFor(c, it);
        if (f.exists()) {
            if (f.length() == it.size && it.sha256.equalsIgnoreCase(sha256(f))) {
                Trace.event("model ok " + it.name + " bytes=" + f.length());
                return true;
            }
            Trace.event("model bad " + it.name + " bytes=" + f.length() + " expected=" + it.size);
            f.delete();
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (download(c, it, l)) {
                    String got = sha256(f);
                    if (it.sha256.equalsIgnoreCase(got)) {
                        Trace.event("model verified " + it.name + " bytes=" + f.length());
                        return true;
                    }
                    Trace.event("model digest mismatch " + it.name + " got=" + got);
                    f.delete();
                }
            } catch (Throwable t) {
                Trace.event("model download error " + it.name + " try=" + attempt + " " + Trace.describe(t));
            }
            sleep(3000L * attempt);
        }
        return false;
    }

    private static boolean download(Context c, Item it, Listener l) throws IOException {
        File f = fileFor(c, it);
        File part = new File(f.getAbsolutePath() + ".part");
        long have = part.exists() ? part.length() : 0L;
        if (have > it.size) {
            part.delete();
            have = 0L;
        }
        if (have > 0) {
            Trace.event("model resume " + it.name + " from=" + have);
        } else {
            l.onStatus("بدأ تنزيل النموذج");
            Trace.event("model download start " + it.name);
        }

        String url = BASE + it.name;
        HttpURLConnection conn = null;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection candidate = (HttpURLConnection) new URL(url).openConnection();
            candidate.setConnectTimeout(20_000);
            candidate.setReadTimeout(30_000);
            candidate.setInstanceFollowRedirects(false);
            candidate.setRequestProperty("Accept-Encoding", "identity");
            candidate.setRequestProperty("User-Agent", "ibsari");
            if (have > 0) candidate.setRequestProperty("Range", "bytes=" + have + "-");
            int code = candidate.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = candidate.getHeaderField("Location");
                candidate.disconnect();
                if (loc == null) throw new IOException("redirect without location");
                url = new URL(new URL(url), loc).toString();
                continue;
            }
            conn = candidate;
            break;
        }
        if (conn == null) throw new IOException("too many redirects");

        int code = conn.getResponseCode();
        Trace.event("model http " + code + " " + it.name + " have=" + have);
        if (code == 200 && have > 0) {
            // Server ignored the range: start over.
            part.delete();
            have = 0L;
        } else if (code == 416) {
            conn.disconnect();
            part.delete();
            throw new IOException("range not satisfiable");
        } else if (code != 200 && code != 206) {
            conn.disconnect();
            throw new IOException("http " + code);
        }

        InputStream in = conn.getInputStream();
        FileOutputStream out = new FileOutputStream(part, have > 0);
        byte[] buf = new byte[1 << 18];
        long done = have;
        int lastStep = (int) (done * 100 / it.size);
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                int step = (int) (done * 100 / it.size);
                if (step >= 25 && lastStep < 25 && step < 50) l.onStatus("ربع النموذج");
                else if (step >= 50 && lastStep < 50 && step < 75) l.onStatus("نصف النموذج");
                else if (step >= 75 && lastStep < 75 && step < 100) l.onStatus("ثلاثة أرباع النموذج");
                lastStep = step;
            }
        } finally {
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {
            }
            out.close();
            in.close();
            conn.disconnect();
        }
        if (done != it.size) {
            Trace.event("model short read " + done + "/" + it.size);
            return false;
        }
        if (!part.renameTo(f)) {
            throw new IOException("rename failed");
        }
        l.onStatus("اكتمل تنزيل النموذج");
        return true;
    }

    static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            in.close();
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
