/*
 * Downloads. A package is written to a .part file; when the connection breaks it goes on from where it stopped, also after
 * the app was closed. What counts is the SHA-256 of the finished file, read back from the disk.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** Plain Java (no Android classes), so that it can be tested on a PC. */
final class Net {
    private Net() {}

    interface Progress { void at(long got, long size); }
    interface Log { void say(String s); }

    /** The server answered, but not with the file. */
    static final class HttpError extends IOException {
        final int code;
        HttpError(int code, String url) { super("HTTP " + code + " for " + url); this.code = code; }
    }

    // waits between attempts; a test sets it to 0
    static long pause = 2000;
    static final int ATTEMPTS = 6;

    static HttpURLConnection open(String url, long from) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "S20FE-Updates/2");
        c.setRequestProperty("Cache-Control", "no-cache");
        // the bytes of the file itself, not a compressed form of them
        c.setRequestProperty("Accept-Encoding", "identity");
        if (from > 0) c.setRequestProperty("Range", "bytes=" + from + "-");
        int code = c.getResponseCode();
        if (code != 200 && !(from > 0 && code == 206)) { c.disconnect(); throw new HttpError(code, url); }
        return c;
    }

    static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url, 0);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > max) throw new IOException("response too large: " + url);
            }
            return b.toByteArray();
        } finally { c.disconnect(); }
    }

    /**
     * Downloads url to part, which may already hold the beginning. Returns once part has size bytes; the caller checks
     * its SHA-256. When it gives up, part keeps what arrived.
     */
    static void download(String url, File part, long size, Progress p, Log log) throws IOException {
        int failed = 0;
        while (true) {
            long have = part.length();
            if (have > size) { if (!part.delete()) throw new IOException("cannot remove the old download"); have = 0; }
            if (have == size) return;
            if (have > 0) log.say("  going on from " + (have >> 20) + " MB");
            try {
                more(url, part, have, size, p);
                if (part.length() < size) throw new IOException("the connection ended early");
            } catch (HttpError e) {
                // the server does not have the rest of this file: start again; anything else it says will not change
                if (e.code == 416 && have > 0 && part.delete() && ++failed < ATTEMPTS) continue;
                if (e.code < 500 || ++failed >= ATTEMPTS) throw e;
                rest(failed, e, log);
            } catch (IOException e) {
                if (part.length() > have) failed = 0;             // it moves on, however often it breaks
                if (++failed >= ATTEMPTS) throw e;
                rest(failed, e, log);
            }
        }
    }

    private static void rest(int failed, IOException e, Log log) throws IOException {
        log.say("  interrupted (" + e.getMessage() + "); trying again");
        try { Thread.sleep(pause * failed); } catch (InterruptedException i) { throw e; }
    }

    private static void more(String url, File part, long have, long size, Progress p) throws IOException {
        HttpURLConnection c = open(url, have);
        try {
            boolean resumed = c.getResponseCode() == 206;
            if (resumed && Util.rangeStart(c.getHeaderField("Content-Range"), size) != have) {
                // another range or a file of another size: do not mix it with what is there
                if (!part.delete()) throw new IOException("cannot remove the old download");
                throw new IOException("the server sent another part of the file");
            }
            long got = resumed ? have : 0;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part, resumed)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (got + n > size) { out.close(); part.delete(); throw new IOException("download is larger than announced"); }
                    out.write(buf, 0, n);
                    got += n;
                    p.at(got, size);
                }
                out.getFD().sync();
            }
        } finally { c.disconnect(); }
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return Util.hex(md.digest());
    }
}
