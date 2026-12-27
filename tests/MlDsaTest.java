package io.github.yatogamiraito.s20feupdates;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Random;

/** Runs on a PC: java MlDsaTest DIR, with keys and signatures openssl made; see run-all.sh. */
public final class MlDsaTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    /** The key itself, which ends its X.509 form. */
    static byte[] key(Path der) throws Exception {
        byte[] d = Files.readAllBytes(der);
        return Arrays.copyOfRange(d, d.length - MlDsa.PUBLIC_KEY, d.length);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args[0]);
        check("SHAKE128 of nothing", Util.hex(new MlDsa.Shake(168).squeeze(16)).equals("7f9c2ba4e88f827d616045507605853e"));
        check("SHAKE256 of nothing", Util.hex(new MlDsa.Shake(136).squeeze(16)).equals("46b9dd2b0ba88d13233b3feb743eeb24"));
        int n = 0;
        boolean good = true, other = true, changed = true;
        Random rnd = new Random(1);
        for (; Files.exists(dir.resolve(n + ".sig")); n++) {
            byte[] key = key(dir.resolve(n % 2 + ".der")), wrong = key(dir.resolve((n + 1) % 2 + ".der"));
            byte[] msg = Files.readAllBytes(dir.resolve(n + ".msg")), sig = Files.readAllBytes(dir.resolve(n + ".sig"));
            good &= MlDsa.verify(key, msg, sig);
            other &= !MlDsa.verify(wrong, msg, sig) && !MlDsa.verify(key, Arrays.copyOf(msg, msg.length + 1), sig)
                    && !MlDsa.verify(key, msg, Arrays.copyOf(sig, sig.length - 1)) && !MlDsa.verify(key, msg, Arrays.copyOf(sig, sig.length + 1));
            for (int i = 0; i < 40; i++) {
                byte[][] all = {key.clone(), msg.clone(), sig.clone()};
                byte[] one = all[i % 3];
                if (one.length == 0) continue;
                // the hints, at the end of a signature, have rules of their own
                int at = i % 6 == 2 ? one.length - 1 - rnd.nextInt(83) : rnd.nextInt(one.length);
                one[at] ^= (byte) (1 << rnd.nextInt(8));
                if (MlDsa.verify(all[0], all[1], all[2])) { changed = false; System.out.println("signature " + n + ", part " + i % 3 + ", byte " + at); }
            }
        }
        check(n + " signatures of openssl's hold", good && n >= 20);
        check("none holds for another key, message or length", other);
        check("none holds with a bit changed", changed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
