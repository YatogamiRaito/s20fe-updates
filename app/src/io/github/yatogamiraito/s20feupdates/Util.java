package io.github.yatogamiraito.s20feupdates;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Pure Java helpers (no Android classes), so that they can be tested on a PC. */
final class Util {
    private Util() {}

    /** True if sig is a valid ECDSA/SHA-256 signature (DER, as openssl writes it) of data under the base64 X.509 key. */
    static boolean verify(String pubKeyBase64, byte[] data, byte[] sig) throws Exception {
        PublicKey pk = KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(pubKeyBase64)));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initVerify(pk);
        s.update(data);
        return s.verify(sig);
    }

    /** Like verify, but a malformed signature is just "false". */
    static boolean verifyQuiet(String pubKeyBase64, byte[] data, byte[] sig) {
        try { return verify(pubKeyBase64, data, sig); } catch (Exception e) { return false; }
    }

    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static boolean isSha256Hex(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    /**
     * Checks a block map as the AOSP recovery format wants it
     * (device \n size blocksize \n count \n start end \n ..., end exclusive) against the file it must describe.
     * Returns null when the map is consistent with a file of zipSize bytes, otherwise what is wrong.
     */
    static String checkMap(String text, long zipSize, String device) {
        String[] l = text.split("\n", -1);
        // a trailing newline gives one empty last element
        int n = l.length;
        if (n > 0 && l[n - 1].isEmpty()) n--;
        if (n < 4) return "too few lines";
        if (!l[0].equals(device)) return "unexpected device " + l[0];
        String[] sb = l[1].split(" ");
        if (sb.length != 2) return "bad size line";
        long size, bs;
        int count;
        try {
            size = Long.parseLong(sb[0]);
            bs = Long.parseLong(sb[1]);
            count = Integer.parseInt(l[2]);
        } catch (NumberFormatException e) { return "bad number"; }
        if (size != zipSize) return "the map is for a file of " + size + " bytes, the package has " + zipSize;
        if (bs != 4096) return "unexpected block size " + bs;
        if (count < 1 || n != 3 + count) return "range count " + count + " does not match " + (n - 3) + " lines";
        long blocks = 0;
        for (int i = 0; i < count; i++) {
            String[] r = l[3 + i].split(" ");
            if (r.length != 2) return "bad range line " + (i + 1);
            long a, b;
            try { a = Long.parseLong(r[0]); b = Long.parseLong(r[1]); } catch (NumberFormatException e) { return "bad range number"; }
            if (a < 0 || b <= a) return "empty or backwards range " + (i + 1);
            blocks += b - a;
        }
        long need = (zipSize + bs - 1) / bs;
        if (blocks != need) return "the ranges cover " + blocks + " blocks, the package needs " + need;
        return null;
    }

    /** The release date in a ROM version such as 3.2.1-2026.12.18, as 20261218; 0 when there is none. */
    static int romDate(String version) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|-)(20\\d\\d)\\.(\\d\\d)\\.(\\d\\d)$").matcher(version == null ? "" : version.trim());
        return m.find() ? Integer.parseInt(m.group(1) + m.group(2) + m.group(3)) : 0;
    }

    /** Where a "Content-Range: bytes 100-199/200" answer starts; -1 when it is not about a file of size bytes. */
    static long rangeStart(String header, long size) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes (\\d{1,18})-(\\d{1,18})/(\\d{1,18})").matcher(header == null ? "" : header.trim());
        return m.matches() && Long.parseLong(m.group(3)) == size ? Long.parseLong(m.group(1)) : -1;
    }
}
