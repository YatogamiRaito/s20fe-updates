package io.github.yatogamiraito.s20feupdates;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

/** Runs on a PC: java RecoveryTest [recovery.img ...]. Images made here, then says what each real one given is. */
public final class RecoveryTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    /** A boot image of header version 2 whose ramdisk holds these: a name, what is in it, and so on. */
    static byte[] image(String... files) throws IOException {
        ByteArrayOutputStream ramdisk = new ByteArrayOutputStream(), image = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(ramdisk)) {
            for (int i = 0; i <= files.length; i += 2) {
                byte[] name = ((i < files.length ? files[i] : "TRAILER!!!") + "\0").getBytes(StandardCharsets.UTF_8);
                byte[] data = (i < files.length ? files[i + 1] : "").getBytes(StandardCharsets.ISO_8859_1);
                z.write(String.format("070701%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X", i, 0x81ed, 0, 0, 1, 0, data.length, 0, 0, 0, 0, name.length, 0).getBytes(StandardCharsets.US_ASCII));
                z.write(name);
                z.write(new byte[-(110 + name.length) & 3]);
                z.write(data);
                z.write(new byte[-data.length & 3]);
            }
        }
        byte[] head = new byte[4096];
        System.arraycopy("ANDROID!".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        int[][] words = {{8, 5000}, {16, ramdisk.size()}, {36, 4096}, {40, 2}};
        for (int[] w : words) for (int i = 0; i < 4; i++) head[w[0] + i] = (byte) (w[1] >> 8 * i);
        image.write(head);
        image.write(new byte[8192]);
        ramdisk.writeTo(image);
        image.write(new byte[6000]);
        return image.toByteArray();
    }

    static String is(String... files) throws IOException {
        Recovery r = Recovery.read(new ByteArrayInputStream(image(files)));
        return r.kind + "|" + r.version + "|" + r + "|" + r.release();
    }

    static boolean refused(byte[] image) {
        try { Recovery.read(new ByteArrayInputStream(image)); return false; } catch (IOException e) { return true; }
    }

    static String told(String release) { Recovery r = Recovery.told(release); return r.kind + "|" + r + "|" + r.release(); }

    public static void main(String[] args) throws Exception {
        String twrp = "ELF\0Starting TWRP %s-%s on %s (pid %d)\0\0003.7.1_12-0\0x", fox = "ELF\0Starting OrangeFox Recovery %s\0R12.0\0003.7.1_12\0";
        check("Skyward says which release it is", is("skyward", "", "skyward/bin/x", "ELF", "skyward/release", "1.0.1\n").equals("SKYWARD|1.0.1|Skyward 1.0.1|1.0.1"));
        check("one from before it did is still Skyward", is("init", "ELF", "skyward/config.toml", "x").equals("SKYWARD||Skyward|null"));
        check("OrangeFox, which has all that TWRP has", is("prop.default", "\nro.build.fox_id=x\n", "system/bin/recovery", fox, "system/bin/twrp", "x", "twres/ui.xml", "x").equals("ORANGEFOX|R12.0|OrangeFox R12.0|null"));
        check("TWRP", is("system/bin/recovery", twrp, "twres", "").equals("TWRP|3.7.1_12-0|TWRP 3.7.1_12-0|null"));
        check("an older TWRP keeps its programs in /sbin", is("default.prop", "ro.x=1\n", "sbin/recovery", "\0003.3.1-0\0", "twres/ui.xml", "x").equals("TWRP||TWRP|null"));
        check("PitchBlack", is("system/bin/recovery", "\0Starting PitchBlackRecovery %s (pid %s)\0", "twres/ui.xml", "x").equals("PITCHBLACK||PitchBlack|null"));
        check("Samsung's", is("prop.default", "a=1\nro.build.fingerprint=samsung/r8qxxx/r8q:13/TP1A/G780G:user/release-keys\nb=2\n", "system/bin/recovery", "ELF").equals("STOCK||Samsung|null"));
        check("another one is not taken for any of these", is("prop.default", "\nro.build.fingerprint=samsung/lineage_r8q/r8q:16/x:userdebug/test-keys\n", "system/bin/recovery", "ELF").equals("UNKNOWN|||null"));
        byte[] whole = image("skyward/release", "1.0.1"), cut = java.util.Arrays.copyOf(whole, 4096 + 8192 + 60), other = whole.clone();
        other[0] = 'X';
        check("an image cut short, or none, is refused", refused(cut) && refused(other) && refused(new byte[8192]) && refused(new byte[10]));
        check("what was left in /cache", told(null).equals("UNKNOWN||null") && told("1.0.1").equals("SKYWARD|Skyward 1.0.1|1.0.1")
                && told("OrangeFox R12.0_3").equals("ORANGEFOX|OrangeFox R12.0_3|null") && told("x").equals("UNKNOWN||null"));
        for (String path : args) {
            long t = System.nanoTime();
            try (InputStream in = new FileInputStream(path)) {
                Recovery r = Recovery.read(in);
                System.out.println("      " + path + ": " + r.kind + ", " + r + " (" + (System.nanoTime() - t) / 1000000 + " ms)");
            }
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
