package io.github.yatogamiraito.s20feupdates;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/** Checks that personal data is removed from a report and that look-alike technical data is not. */
public class CleanerTest {
    static int fail;
    static void eq(String name, Object got, Object want) {
        boolean ok = want.equals(got);
        if (!ok) fail++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + (ok ? "" : ": got <" + got + "> want <" + want + ">"));
    }

    public static void main(String[] a) throws Exception {
        Cleaner c = new Cleaner();
        c.learn(Arrays.asList("serial\tR58N1234ABC", "serial\t0", "name\tAda's S20 FE", "ssid\tHome 5G", "operator\t28601", "garbage"));
        if (a.length == 3) {     // clean a real file: secrets, input, output
            c = new Cleaner();
            c.learn(Files.readAllLines(Paths.get(a[0]), StandardCharsets.UTF_8));
            long t = System.nanoTime(); int n = 0;
            try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(Files.newInputStream(Paths.get(a[1])), StandardCharsets.UTF_8));
                 java.io.Writer w = Files.newBufferedWriter(Paths.get(a[2]), StandardCharsets.UTF_8)) {
                for (String l; (l = in.readLine()) != null; n++) { w.write(c.clean(l)); w.write('\n'); }
            }
            System.out.println(n + " lines in " + (System.nanoTime() - t) / 1000000 + " ms");
            return;
        }
        String[][] gone = {
            {"serial", "sn=R58N1234ABC x", "sn=<serial> x"},
            {"phone name", "hostname Ada's S20 FE up", "hostname <phone-name> up"},
            {"known Wi-Fi name in quotes", "connect to \"Home 5G\" ok", "connect to \"<wifi-name>\" ok"},
            {"bare Wi-Fi name in a Wi-Fi line", "<6>[1.0] wlan: vdev-0: Connecting to Home 5G now", "<6>[1.0] wlan: vdev-0: Connecting to <wifi-name> now"},
            {"any quoted SSID", "SSID: \"cafe free\", BSSID: aa:bb:cc:11:22:33, x", "SSID: <wifi-name>, BSSID: aa:bb:cc:xx:xx:xx, x"},
            {"bare SSID", "wlan SSID=cafe rssi=-60", "wlan SSID=<wifi-name> rssi=-60"},
            {"e-mail", "Account {name=some.one+x@gmail.com, type=com.google}", "Account {name=<email>, type=com.google}"},
            {"IMEI", "imei 490154203237518.", "imei 490154203237518."},
            {"IMEI alone", "imei 490154203237518 ok", "imei <imei> ok"},
            {"IMEI with software version", "id 3534560912345678", "id <imei>"},
            {"IMSI by operator", "sub 286011234567890,", "sub <imsi>,"},
            {"SIM number", "icc 8990011234567890123", "icc <sim-number>"},
            {"phone number", "call to +905321234567 now", "call to <phone-number> now"},
            {"coordinates", "last location=Location[gps 41.012345,28.976543 hAcc=5]", "last location=Location[gps <place> hAcc=5]"},
            {"latitude", "latitude=41.01234, longitude=28.97654", "latitude=<place>, longitude=<place>"},
            {"IPv6", "addr 2a02:e0:1234:5678:9abc:def0:1234:5678/64", "addr 2a02:e0:<ip6>/64"},
            {"caller", "mCallIncomingNumber=05321234567 x", "mCallIncomingNumber=<number> x"},
        };
        gone[7][1] = "imei=490154203237518)"; gone[7][2] = "imei=<imei>)";
        for (String[] g : gone) eq("removed: " + g[0], c.clean(g[1]), g[2]);
        String[] kept = {
            "package: com.example.Home 5G.app",
            "#01 pc 0001 /vendor/lib64/android.hardware.camera.provider@2.4.so (abc)",
            "vendor.samsung.hardware.nfc@2.0.so", "ActivityRecord{1234@com.android.vending}",
            "self=0xb400007643ce4000 sp 0000007ff091d500 x7 b400007889622000",
            "vsync 124356789012345678 at 1304765683123456", "t 286017.123456789012345",
            "12-23 00:02:45.123  1000  2000 I tag: time 10:20:30:40",
            "BSSID: 02:00:00:00:00:00, MAC: 00:00:00:00:00:00", "SSID: <unknown ssid>, SSID: null",
            "fingerprint AA:BB:CC:11:22:33:11:22:33", "inet 192.168.1.20/24 fe80::1", "scale=1.234, y=0.500",
            "rate +1234567 delta", "imsi=null", "avg10=7.74 total=225656860"};
        for (String k : kept) eq("kept: " + k, c.clean(k), k);

        eq("warning W", Cleaner.logWarning("12-23 00:02:45.123  1000  2000 W ActivityManager: slow"), true);
        eq("warning E", Cleaner.logWarning("12-23 00:02:45.123 10123 20001 E chromium: [x]"), true);
        eq("info is no warning", Cleaner.logWarning("12-23 00:02:45.123  1000  2000 I ActivityManager: E x"), false);
        eq("divider is no warning", Cleaner.logWarning("--------- beginning of crash"), false);
        eq("tag", Cleaner.tag("12-23 00:02:45.123  1000  2000 W Activity Manager: slow: 3"), "Activity Manager");
        eq("kernel <4>", Cleaner.kernelWarning("<4>[   51.7] x"), true);
        eq("kernel padded facility 254 (level 6)", Cleaner.kernelWarning(" 254     <14>[   51.7] init: x"), false);
        eq("kernel <11> (level 3)", Cleaner.kernelWarning("<11>[   51.7] init: x"), true);
        eq("kernel <6>", Cleaner.kernelWarning("<6>[   51.7] x"), false);
        if (fail > 0) { System.out.println(fail + " failed"); System.exit(1); }
    }
}
