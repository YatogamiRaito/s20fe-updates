package io.github.yatogamiraito.s20feupdates;

import java.util.Arrays;

/**
 * Verifies ML-DSA-87 signatures (FIPS 204), of a message as it is and with no context, as `openssl pkeyutl -sign
 * -rawin` makes them. Only verifying, which works with nothing secret, so nothing here has to take the same time for
 * every input. In plain Java, as not every Android the app runs on has the algorithm, nor does the JDK it is tested on.
 */
final class MlDsa {
    static final int PUBLIC_KEY = 2592, SIGNATURE = 4627;

    private static final int Q = 8380417, N = 256, D = 13, K = 8, L = 7, TAU = 60, OMEGA = 75;
    private static final int GAMMA1 = 1 << 19, GAMMA2 = (Q - 1) / 32, BETA = 120, CHALLENGE = 64, Z_BYTES = 640, T1_BYTES = 320;
    /** 1753 to the power of each number below 256 with its bits turned round. */
    private static final int[] ZETAS = new int[N];

    static {
        for (int i = 0; i < N; i++) {
            long z = 1;
            for (int e = Integer.reverse(i) >>> 24; e > 0; e--) z = z * 1753 % Q;
            ZETAS[i] = (int) z;
        }
    }

    private MlDsa() {}

    static boolean verify(byte[] key, byte[] message, byte[] sig) {
        if (key.length != PUBLIC_KEY || sig.length != SIGNATURE) return false;
        byte[] challenge = Arrays.copyOf(sig, CHALLENGE);
        int[][] z = new int[L][N];
        for (int i = 0; i < L; i++) {
            for (int j = 0; j < N; j++) {
                int v = GAMMA1 - bits(sig, CHALLENGE + i * Z_BYTES, j * 20, 20);
                if (Math.abs(v) >= GAMMA1 - BETA) return false;
                z[i][j] = Math.floorMod(v, Q);
            }
            ntt(z[i]);
        }
        boolean[][] hint = hints(sig, CHALLENGE + L * Z_BYTES);
        if (hint == null) return false;

        int[] c = challenge(challenge);
        ntt(c);
        Shake w1 = new Shake(136);
        w1.absorb(new Shake(136).absorb(new Shake(136).absorb(key).squeeze(64)).absorb(new byte[2]).absorb(message).squeeze(64));
        byte[] rho = Arrays.copyOf(key, 32);
        for (int r = 0; r < K; r++) {
            int[] w = new int[N];
            for (int s = 0; s < L; s++) {
                int[] a = uniform(rho, r, s);
                for (int j = 0; j < N; j++) w[j] = (int) ((w[j] + (long) a[j] * z[s][j]) % Q);
            }
            int[] t = new int[N];
            for (int j = 0; j < N; j++) t[j] = bits(key, 32 + r * T1_BYTES, j * 10, 10) << D;
            ntt(t);
            for (int j = 0; j < N; j++) w[j] = (int) Math.floorMod(w[j] - (long) c[j] * t[j], (long) Q);
            back(w);
            byte[] packed = new byte[N / 2];
            for (int j = 0; j < N; j++) packed[j / 2] |= (byte) (high(w[j], hint[r][j]) << 4 * (j % 2));
            w1.absorb(packed);
        }
        return Arrays.equals(challenge, w1.squeeze(CHALLENGE));
    }

    /** `count` bits from bit `at` on after byte `from`, the lowest first. */
    private static int bits(byte[] b, int from, int at, int count) {
        int v = 0;
        for (int i = 0; i < count; i++) v |= (b[from + (at + i) / 8] >> (at + i) % 8 & 1) << i;
        return v;
    }

    /** Where the high bits are one off; null where the signature does not say it in the one way there is to. */
    private static boolean[][] hints(byte[] sig, int from) {
        boolean[][] hint = new boolean[K][N];
        int at = 0;
        for (int i = 0; i < K; i++) {
            int end = sig[from + OMEGA + i] & 0xff;
            if (end < at || end > OMEGA) return null;
            for (int first = at; at < end; at++) {
                int place = sig[from + at] & 0xff;
                if (at > first && place <= (sig[from + at - 1] & 0xff)) return null;
                hint[i][place] = true;
            }
        }
        for (; at < OMEGA; at++) if (sig[from + at] != 0) return null;
        return hint;
    }

    /** The high bits of w, as its hint sets them right. */
    private static int high(int w, boolean hint) {
        int low = w % (2 * GAMMA2);
        if (low > GAMMA2) low -= 2 * GAMMA2;
        int high;
        if (w - low == Q - 1) { high = 0; low--; } else high = (w - low) / (2 * GAMMA2);
        return hint ? high + (low > 0 ? 1 : -1) & 15 : high;
    }

    /** A polynomial with 60 coefficients of 1 or -1, by the challenge. */
    private static int[] challenge(byte[] seed) {
        Shake x = new Shake(136).absorb(seed);
        byte[] signs = x.squeeze(8);
        int[] c = new int[N];
        for (int i = N - TAU; i < N; i++) {
            int j;
            do j = x.squeeze(1)[0] & 0xff; while (j > i);
            c[i] = c[j];
            c[j] = bits(signs, 0, i + TAU - N, 1) == 0 ? 1 : Q - 1;
        }
        return c;
    }

    /** The entry of the key's matrix in row r and column s. */
    private static int[] uniform(byte[] rho, int r, int s) {
        Shake x = new Shake(168).absorb(rho).absorb(new byte[] {(byte) s, (byte) r});
        int[] a = new int[N];
        for (int j = 0; j < N; ) {
            byte[] b = x.squeeze(3);
            int v = (b[0] & 0xff) | (b[1] & 0xff) << 8 | (b[2] & 0x7f) << 16;
            if (v < Q) a[j++] = v;
        }
        return a;
    }

    private static void ntt(int[] w) {
        int m = 0;
        for (int len = 128; len > 0; len /= 2) {
            for (int start = 0; start < N; start += 2 * len) {
                long z = ZETAS[++m];
                for (int j = start; j < start + len; j++) {
                    int t = (int) (z * w[j + len] % Q);
                    w[j + len] = Math.floorMod(w[j] - t, Q);
                    w[j] = (w[j] + t) % Q;
                }
            }
        }
    }

    private static void back(int[] w) {
        int m = N;
        for (int len = 1; len < N; len *= 2) {
            for (int start = 0; start < N; start += 2 * len) {
                long z = Q - ZETAS[--m];
                for (int j = start; j < start + len; j++) {
                    int t = w[j];
                    w[j] = (t + w[j + len]) % Q;
                    w[j + len] = (int) (z * Math.floorMod(t - w[j + len], Q) % Q);
                }
            }
        }
        // 256 to the power of -1
        for (int j = 0; j < N; j++) w[j] = (int) (w[j] * 8347681L % Q);
    }

    /** SHAKE128 (168 bytes a turn) and SHAKE256 (136), of FIPS 202. */
    static final class Shake {
        private static final int[] TURNS = new int[25], TO = new int[25];
        private static final long[] ROUND = new long[24];

        static {
            int x = 1, y = 0;
            for (int t = 0; t < 24; t++) {
                TURNS[x + 5 * y] = (t + 1) * (t + 2) / 2 % 64;
                int next = (2 * x + 3 * y) % 5;
                x = y;
                y = next;
            }
            for (int i = 0; i < 25; i++) TO[i] = i / 5 + 5 * ((2 * (i % 5) + 3 * (i / 5)) % 5);
            int lfsr = 1;
            for (int r = 0; r < 24; r++) {
                for (int j = 0; j < 7; j++) {
                    if ((lfsr & 1) != 0) ROUND[r] |= 1L << (1 << j) - 1;
                    lfsr = (lfsr & 0x80) != 0 ? (lfsr << 1 ^ 0x171) : lfsr << 1;
                }
            }
        }

        private final long[] a = new long[25];
        private final int rate;
        private int at;
        private boolean out;

        Shake(int rate) { this.rate = rate; }

        private void put(int i, int b) { a[i / 8] ^= (long) (b & 0xff) << 8 * (i % 8); }

        Shake absorb(byte[] data) {
            for (byte b : data) {
                put(at++, b);
                if (at == rate) { turn(); at = 0; }
            }
            return this;
        }

        byte[] squeeze(int count) {
            if (!out) {
                put(at, 0x1f);
                put(rate - 1, 0x80);
                at = rate;
                out = true;
            }
            byte[] d = new byte[count];
            for (int i = 0; i < count; i++) {
                if (at == rate) { turn(); at = 0; }
                d[i] = (byte) (a[at / 8] >>> 8 * (at % 8));
                at++;
            }
            return d;
        }

        private void turn() {
            long[] c = new long[5], b = new long[25];
            for (long round : ROUND) {
                for (int x = 0; x < 5; x++) c[x] = a[x] ^ a[x + 5] ^ a[x + 10] ^ a[x + 15] ^ a[x + 20];
                for (int i = 0; i < 25; i++) a[i] ^= c[(i + 4) % 5] ^ Long.rotateLeft(c[(i + 1) % 5], 1);
                for (int i = 0; i < 25; i++) b[TO[i]] = Long.rotateLeft(a[i], TURNS[i]);
                for (int i = 0; i < 25; i++) a[i] = b[i] ^ ~b[i / 5 * 5 + (i + 1) % 5] & b[i / 5 * 5 + (i + 2) % 5];
                a[0] ^= round;
            }
        }
    }
}
