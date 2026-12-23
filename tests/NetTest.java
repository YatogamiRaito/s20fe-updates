package io.github.yatogamiraito.s20feupdates;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Runs on a PC: downloads from a small server on this machine that breaks the connection, ignores ranges or lies. */
public class NetTest {
    static int fail = 0;
    static final byte[] FILE = new byte[300_000];
    static final List<String> asked = new ArrayList<>();
    static int breakAfter, breaks;          // cut the connection after so many bytes, so many times
    static boolean ranges = true;
    static int status;                      // answer only with this status when not 0
    static long shift;                      // answer with a range that starts elsewhere

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) fail++;
    }

    static void serve(Socket s) throws IOException {
        try (s; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
            StringBuilder h = new StringBuilder();
            int c;
            while (h.indexOf("\r\n\r\n") < 0 && (c = in.read()) >= 0) h.append((char) c);
            long from = 0;
            String range = "-";
            for (String l : h.toString().split("\r\n")) if (l.toLowerCase().startsWith("range: bytes=")) { range = l.substring(13); from = Long.parseLong(range.replace("-", "")); }
            asked.add(range);
            if (status != 0) { out.write(("HTTP/1.1 " + status + " no\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes()); return; }
            boolean part = ranges && from > 0;
            if (!part) from = 0;
            long start = part ? from + shift : 0;
            out.write(("HTTP/1.1 " + (part ? "206 Partial Content\r\nContent-Range: bytes " + start + "-" + (FILE.length - 1) + "/" + FILE.length : "200 OK")
                    + "\r\nContent-Length: " + (FILE.length - from) + "\r\nConnection: close\r\n\r\n").getBytes());
            int n = (int) (FILE.length - from);
            if (breaks > 0) { breaks--; n = Math.min(n, breakAfter); }
            out.write(FILE, (int) from, n);
            out.flush();
        }
    }

    static String run(String url, File part, long size) {
        asked.clear();
        try { Net.download(url, part, size, (a, b) -> {}, s -> {}); return "ok"; }
        catch (IOException e) { return String.valueOf(e.getMessage()); }
    }

    public static void main(String[] a) throws Exception {
        new Random(1).nextBytes(FILE);
        Net.pause = 0;
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> { while (true) try { serve(ss.accept()); } catch (IOException e) { if (ss.isClosed()) return; } });
        t.setDaemon(true);
        t.start();
        String url = "http://127.0.0.1:" + ss.getLocalPort() + "/f";
        File part = File.createTempFile("net", ".part");
        long size = FILE.length;

        part.delete();
        check("a plain download", run(url, part, size).equals("ok") && Arrays.equals(Files.readAllBytes(part.toPath()), FILE) && asked.equals(List.of("-")));
        check("a finished file is not downloaded again", run(url, part, size).equals("ok") && asked.isEmpty());

        part.delete(); breakAfter = 20_000; breaks = 9;
        check("nine broken connections, each continued", run(url, part, size).equals("ok") && Arrays.equals(Files.readAllBytes(part.toPath()), FILE) && asked.get(9).equals("180000-"));

        try (FileOutputStream o = new FileOutputStream(part)) { o.write(FILE, 0, 123_456); }
        check("goes on after the app was closed", run(url, part, size).equals("ok") && Arrays.equals(Files.readAllBytes(part.toPath()), FILE) && asked.equals(List.of("123456-")));

        try (FileOutputStream o = new FileOutputStream(part)) { o.write(FILE, 0, 50_000); }
        ranges = false;
        check("a server without ranges: from the start", run(url, part, size).equals("ok") && Arrays.equals(Files.readAllBytes(part.toPath()), FILE));
        ranges = true;

        try (FileOutputStream o = new FileOutputStream(part)) { o.write(FILE, 0, 50_000); }
        shift = 7;
        check("a wrong range is not mixed in", run(url, part, size).equals("ok") && Arrays.equals(Files.readAllBytes(part.toPath()), FILE));
        shift = 0;

        part.delete(); breakAfter = 0; breaks = 1000;
        check("gives up when nothing arrives", !run(url, part, size).equals("ok") && asked.size() == Net.ATTEMPTS);
        breaks = 0;

        try (FileOutputStream o = new FileOutputStream(part)) { o.write(FILE, 0, 50_000); }
        status = 404;
        check("a missing file is not asked for again, the beginning stays", run(url, part, size).startsWith("HTTP 404") && asked.size() == 1 && part.length() == 50_000);
        status = 0;

        part.delete();
        check("a longer file than announced is refused", !run(url, part, 1000).equals("ok") && part.length() <= 1000);
        check("the checksum is read from the disk", run(url, part, size).equals("ok") && Net.sha256(part).equals(Util.hex(java.security.MessageDigest.getInstance("SHA-256").digest(FILE))));
        part.delete();
        ss.close();
        System.out.println(fail == 0 ? "== all passed" : "== " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
