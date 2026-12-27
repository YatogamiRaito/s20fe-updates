package io.github.yatogamiraito.s20feupdates;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Runs on a PC: java ReleasesTest DIR, with a list tools/releases.py signed; see test-releases-app.sh. */
public final class ReleasesTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    static byte[] list, p256, mlDsa;
    static String ec, ml;

    static String refused(byte[] l, byte[] a, byte[] b, String k, String q, long seen) {
        try { Releases.open(l, a, b, k, q, seen); return "taken"; } catch (Releases.Refused e) { return e.getMessage(); }
    }

    static Map<String, Object> file(byte[] data, String sha256, String... urls) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", "x"); f.put("size", (long) data.length); f.put("sha256", sha256);
        List<Object> places = new ArrayList<>();
        for (String u : urls) places.add(Arrays.<Object>asList(u));
        f.put("places", places);
        return f;
    }

    static String sha(byte[] d) throws Exception { return Util.hex(java.security.MessageDigest.getInstance("SHA-256").digest(d)); }

    public static void main(String[] args) throws Exception {
        Path d = Paths.get(args[0]);
        list = Files.readAllBytes(d.resolve("list/releases.json"));
        p256 = Files.readAllBytes(d.resolve("list/releases.json.p256"));
        mlDsa = Files.readAllBytes(d.resolve("list/releases.json.mldsa"));
        ec = Base64.getEncoder().encodeToString(Files.readAllBytes(d.resolve("ec.der")));
        ml = Base64.getEncoder().encodeToString(Files.readAllBytes(d.resolve("ml.der")));
        String ec2 = Base64.getEncoder().encodeToString(Files.readAllBytes(d.resolve("ec2.der")));
        String ml2 = Base64.getEncoder().encodeToString(Files.readAllBytes(d.resolve("ml2.der")));

        Map<String, Object> m = Releases.open(list, p256, mlDsa, ec, ml, 1);
        Plan.Phone p = new Plan.Phone();
        p.model = "G780G"; p.channel = "test"; p.rom = "R-1.0.0"; p.kernel = "4.19-a"; p.app = "29"; p.recovery = "r1"; p.room = 400L << 20;
        Plan plan = Plan.of(m, p);
        check("a list tools/releases.py signed opens and plans", plan.problem == null && plan.rounds.toString().contains("1.0.0 -> 1.1.0"));
        check("an older list is refused", refused(list, p256, mlDsa, ec, ml, 2).startsWith("old"));
        check("one good signature of the two is none", refused(list, p256, mlDsa, ec2, ml, 0).startsWith("signature") && refused(list, p256, mlDsa, ec, ml2, 0).startsWith("signature")
                && refused(list, new byte[0], mlDsa, ec, ml, 0).startsWith("signature") && refused(list, p256, new byte[0], ec, ml, 0).startsWith("signature"));
        byte[] changed = list.clone();
        changed[list.length / 2] ^= 1;
        check("a changed list is refused", refused(changed, p256, mlDsa, ec, ml, 0).startsWith("signature"));
        check("the key has to be one of ML-DSA-87", refused(list, p256, mlDsa, ec, ec, 0).startsWith("signature"));
        // Signed, and wrong all the same: made by run-all beside the good one.
        boolean ok = true;
        int n = 0;
        for (; Files.exists(d.resolve("bad" + n)); n++) {
            String why = refused(Files.readAllBytes(d.resolve("bad" + n)), Files.readAllBytes(d.resolve("bad" + n + ".p256")), Files.readAllBytes(d.resolve("bad" + n + ".mldsa")), ec, ml, 0);
            if (!why.startsWith(n == 0 ? "format" : "malformed")) { ok = false; System.out.println("bad" + n + ": " + why); }
        }
        check(n + " signed lists of another form are refused", ok && n >= 10);

        // downloads
        Net.pause = 0;
        byte[] one = new byte[300000], two = new byte[70001];
        new Random(3).nextBytes(one);
        new Random(4).nextBytes(two);
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String at = "http://127.0.0.1:" + s.getAddress().getPort();
        List<String> asked = new ArrayList<>();
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath(), range = x.getRequestHeaders().getFirst("Range");
            asked.add(path);
            byte[] b = path.equals("/two") ? two : one.clone();
            if (path.equals("/bad")) b[5] ^= 1;
            int from = range == null ? 0 : Integer.parseInt(range.replaceAll("\\D", ""));
            if (path.equals("/gone")) { x.sendResponseHeaders(404, -1); return; }
            if (range != null) x.getResponseHeaders().add("Content-Range", "bytes " + from + "-" + (b.length - 1) + "/" + b.length);
            x.sendResponseHeaders(range == null ? 200 : 206, b.length - from);
            x.getResponseBody().write(b, from, b.length - from);
            x.close();
        });
        s.start();
        File dir = Files.createTempDirectory("fetch").toFile();
        Net.Progress quiet = (a, b) -> {};
        Net.Log log = t -> {};
        try {
            File a = Fetch.get(file(one, sha(one), at + "/gone", at + "/bad", at + "/one"), dir, quiet, log);
            check("a file is had from the place that has it, whole", Arrays.equals(Files.readAllBytes(a.toPath()), one) && asked.equals(Arrays.asList("/gone", "/bad", "/one")));
            asked.clear();
            Fetch.get(file(one, sha(one), at + "/one"), dir, quiet, log);
            check("one that is there is not downloaded again", asked.isEmpty());
            Files.write(a.toPath(), new byte[one.length]);
            Fetch.get(file(one, sha(one), at + "/one"), dir, quiet, log);
            check("one that went bad is", asked.size() == 1 && Fetch.holds(a, one.length, sha(one)));
            Files.delete(a.toPath());
            Files.write(new File(dir, sha(one) + ".part").toPath(), new byte[1000]);
            Fetch.get(file(one, sha(one), at + "/one"), dir, quiet, log);
            check("a bad beginning is downloaded again", Fetch.holds(a, one.length, sha(one)));
            boolean threw = false;
            try { Fetch.get(file(two, sha(two), at + "/gone"), dir, quiet, log); } catch (java.io.IOException e) { threw = true; }
            check("a file no place has stops it", threw && !new File(dir, sha(two)).exists());
            File b = Fetch.get(file(two, sha(two), at + "/two"), dir, quiet, log), both = new File(dir, "both");
            byte[] want = Arrays.copyOf(one, one.length + two.length);
            System.arraycopy(two, 0, want, one.length, two.length);
            check("the packages of a way are put together in order", Fetch.join(Arrays.asList(a, b), both).equals(sha(want)) && Arrays.equals(Files.readAllBytes(both.toPath()), want));
        } finally {
            s.stop(0);
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
