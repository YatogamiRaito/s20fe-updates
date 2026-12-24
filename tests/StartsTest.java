package io.github.yatogamiraito.s20feupdates;

import java.text.SimpleDateFormat;
import java.util.Locale;

/** Checks how the health check counts the starts in the ROM's boot-time report. */
public class StartsTest {
    static int fail;

    /** want: "reasons of the dated starts | unfinished | unknown" */
    static void check(String name, String want, String bootId, String... starts) throws Exception {
        StringBuilder b = new StringBuilder("raito-repair 2\nphase: late\nboots (boot id, reset reason, date or - if it never finished starting; newest last):\n");
        for (String s : starts) b.append("  ").append(s).append('\n');
        b.append("acdb_delta_dir: ok\nacdb_delta:\n  total 0 -\nend\n");
        Starts r = Starts.read(b.toString(), bootId, new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse("2026-12-16 12:00:00").getTime());
        String got = String.join(" ", r.reasons) + " | " + r.unfinished + " | " + r.unknown;
        boolean ok = got.equals(want);
        if (!ok) fail++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + (ok ? "" : ": got <" + got + "> want <" + want + ">"));
    }

    public static void main(String[] a) throws Exception {
        String now = "aaaaaaaa-1111-2222-3333-444444444444", me = "aaaaaaaa NPON 2026-12-23 10:00:00";
        check("every start has a date", "RPON NPON | 0 | 0", now, "00000001 RPON 2026-12-22 08:00:00", me);
        check("a crash ended the start without a date", "RPON KPON NPON | 1 | 0", now,
                "00000001 RPON 2026-12-23 07:45:02", "00000002 WPON -", "00000003 KPON 2026-12-23 07:55:22", me);
        check("an ordinary restart followed: unknown", "RPON NPON | 0 | 1", now, "00000001 NPON -", "00000002 RPON 2026-12-22 08:00:00", me);
        check("a row of them: each is judged by the start after it", "KPON NPON | 2 | 1", now,
                "00000001 NPON -", "00000002 RPON -", "00000003 DPON -", "00000004 KPON 2026-12-22 08:00:00", me);
        check("as many without a date as with one", "NPON DPON NPON | 1 | 2", now, "00000001 NPON -", "00000002 NPON 2026-12-20 08:00:00",
                "00000003 NPON -", "00000004 DPON 2026-12-21 08:00:00", "00000005 NPON -", me);
        check("older than the period", "NPON | 0 | 0", now, "00000001 NPON -", "00000002 KPON 2026-12-10 08:00:00", me);
        check("the current start has no date: the others are unknown", " | 0 | 2", now, "00000001 NPON -", "00000002 KPON -", "aaaaaaaa DPON -");
        check("the report is from an earlier start", "KPON | 0 | 2", now, "00000001 NPON -", "00000002 KPON 2026-12-22 08:00:00", "00000003 NPON -");
        check("a start without a date after the current one", "NPON | 0 | 1", now, me, "00000009 NPON -");
        check("lines of the first report format", " | 0 | 0", now, "2026-12-22 08:00:00 reboot", "garbage", "");
        check("no starts", " | 0 | 0", now);
        if (fail > 0) { System.out.println(fail + " failed"); System.exit(1); }
    }
}
