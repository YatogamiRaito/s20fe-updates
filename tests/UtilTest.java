package io.github.yatogamiraito.s20feupdates;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;

/** Runs on a PC: java UtilTest PUBKEY_DER_BASE64 LIST_FILE SIG_FILE (a list signed with openssl). */
public class UtilTest {
    static int fail = 0;
    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) fail++;
    }

    public static void main(String[] a) throws Exception {
        String pub = a[0];
        byte[] data = Files.readAllBytes(Paths.get(a[1]));
        byte[] sig = Files.readAllBytes(Paths.get(a[2]));
        check("a list signed by openssl verifies", Util.verify(pub, data, sig));
        byte[] t = data.clone(); t[10] ^= 1;
        check("a changed list does not verify", !Util.verify(pub, t, sig));
        byte[] s2 = sig.clone(); s2[s2.length - 3] ^= 1;
        boolean bad;
        try { bad = !Util.verify(pub, data, s2); } catch (Exception e) { bad = true; }
        check("a changed signature does not verify", bad);
        check("an empty signature does not verify", Util.verifyQuiet(pub, data, new byte[0]) == false);

        check("sha256 hex accepted", Util.isSha256Hex("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        check("sha256 hex rejects short", !Util.isSha256Hex("abc"));
        check("sha256 hex rejects non-hex", !Util.isSha256Hex("g123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        check("sha256 hex rejects null", !Util.isSha256Hex(null));

        String dev = "/dev/block/bootdevice/by-name/cache";
        long size = 45171836L; // 11029 blocks
        String ok = dev + "\n" + size + " 4096\n1\n100000 111029\n";
        check("a consistent one-range map passes", Util.checkMap(ok, size, dev) == null);
        String two = dev + "\n" + size + " 4096\n2\n500 600\n100000 110929\n";
        check("a two-range map passes (ranges need not ascend)", Util.checkMap(two, size, dev) == null);
        check("a map for an older (smaller) package is refused", Util.checkMap(dev + "\n45065255 4096\n1\n100000 111002\n", size, dev) != null);
        check("a map with too few blocks is refused", Util.checkMap(dev + "\n" + size + " 4096\n1\n100000 111000\n", size, dev) != null);
        check("a map with a wrong count is refused", Util.checkMap(dev + "\n" + size + " 4096\n2\n100000 111029\n", size, dev) != null);
        check("a map for another device is refused", Util.checkMap("/dev/block/x\n" + size + " 4096\n1\n100000 111029\n", size, dev) != null);
        check("a backwards range is refused", Util.checkMap(dev + "\n" + size + " 4096\n1\n111029 100000\n", size, dev) != null);
        check("a map with a bad block size is refused", Util.checkMap(dev + "\n" + size + " 512\n1\n100000 111029\n", size, dev) != null);
        check("garbage is refused", Util.checkMap("hello", size, dev) != null);

        check("the date of a ROM version", Util.romDate("3.2.1-2026.12.18") == 20261218 && Util.romDate("2026.12.24") == 20261224);
        check("no date in other versions", Util.romDate("3.2.1") == 0 && Util.romDate("3.2.1-2026.12.18-probe") == 0 && Util.romDate(null) == 0);
        check("a range answer starts where asked", Util.rangeStart("bytes 100-199/200", 200) == 100);
        check("a range of another file is refused", Util.rangeStart("bytes 100-199/300", 200) == -1 && Util.rangeStart(null, 200) == -1 && Util.rangeStart("bytes */200", 200) == -1);
        System.out.println(fail == 0 ? "== all passed" : "== " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
