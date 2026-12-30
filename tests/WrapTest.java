package io.github.yatogamiraito.s20feupdates;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Runs on a PC: java WrapTest, or java WrapTest PROGRAM UPDATE... OUT.zip to make a zip as the app does. */
public final class WrapTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    static byte[] entry(ZipFile z, String name) throws Exception {
        try (InputStream in = z.getInputStream(z.getEntry(name))) { return in.readAllBytes(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) {
            List<File> updates = new ArrayList<>();
            for (int i = 1; i < args.length - 1; i++) updates.add(new File(args[i]));
            try (InputStream in = new FileInputStream(args[0])) { Wrap.zip(in, updates, new File(args[args.length - 1])); }
            return;
        }
        File dir = Files.createTempDirectory("wrap").toFile(), a = new File(dir, "a"), b = new File(dir, "b"), out = new File(dir, "out.zip");
        byte[] one = new byte[200000], two = new byte[70001], program = "ELF program".getBytes();
        new Random(1).nextBytes(one);
        new Random(2).nextBytes(two);
        Files.write(a.toPath(), one);
        Files.write(b.toPath(), two);
        Wrap.zip(new ByteArrayInputStream(program), Arrays.asList(a, b), out);
        byte[] both = Arrays.copyOf(one, one.length + two.length);
        System.arraycopy(two, 0, both, one.length, two.length);
        try (ZipFile z = new ZipFile(out)) {
            ZipEntry e = z.getEntry(Wrap.UPDATES);
            check("the updates lie in it one after the other, as they are", e.getMethod() == ZipEntry.STORED && Arrays.equals(entry(z, Wrap.UPDATES), both));
            check("and the program where a recovery looks for it", Arrays.equals(entry(z, "META-INF/com/google/android/update-binary"), program));
        }
        Wrap.zip(new ByteArrayInputStream(program), new ArrayList<>(), out);
        try (ZipFile z = new ZipFile(out)) { check("without updates it is the program alone", z.size() == 2 && z.getEntry(Wrap.UPDATES) == null); }
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
        System.exit(failed == 0 ? 0 : 1);
    }
}
