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
            {"IMEI", "imei=490154203237518)", "imei=<imei>)"},
            {"IMEI at the end of a sentence", "imei 490154203237518.", "imei <imei>."},
            {"IMEI after an underscore", "imei_490154203237518 x", "imei_<imei> x"},
            {"IMEI alone", "imei 490154203237518 ok", "imei <imei> ok"},
            {"IMEI with software version", "id 3534560912345678", "id <imei>"},
            {"IMSI by operator", "sub 286011234567890,", "sub <imsi>,"},
            {"SIM number", "icc 8990011234567890123", "icc <sim-number>"},
            {"phone number", "call to +905321234567 now", "call to <phone-number> now"},
            {"coordinates", "last location=Location[gps 41.012345,28.976543 hAcc=5]", "last location=Location[gps <place> hAcc=5]"},
            {"latitude", "latitude=41.01234, longitude=28.97654", "latitude=<place>, longitude=<place>"},
            {"IPv6", "addr 2a02:e0:1234:5678:9abc:def0:1234:5678/64", "addr 2a02:e0:<ip6>/64"},
            {"address with a Wi-Fi name after it", "PasspointManager: ANQP entry not found for: aa:bb:cc:11:22:33:<Some Net>", "PasspointManager: ANQP entry not found for: aa:bb:cc:xx:xx:xx:<wifi-name>"},
            {"address with a bare name after it", "ANQP aa:bb:cc:11:22:33:Cafe_5G", "ANQP aa:bb:cc:xx:xx:xx:Cafe_5G"},
            {"address with an index after it", "icon : aa:bb:cc:11:22:33:0_1", "icon : aa:bb:cc:xx:xx:xx:0_1"},
            {"labelled addresses", "EAPOL-2 RX: SA:aa:bb:cc:11:22:33 DA:dd:ee:ff:44:55:66 id", "EAPOL-2 RX: SA:aa:bb:cc:xx:xx:xx DA:dd:ee:ff:xx:xx:xx id"},
            {"address after a word that ends in hex letters", "iface:aa:bb:cc:11:22:33", "iface:aa:bb:cc:xx:xx:xx"},
            {"home phone number", "sms from 05321234567, 3", "sms from <phone-number>, 3"},
            {"phone number with gaps", "call +90 532 123 45 67 now", "call <phone-number> now"},
            {"home phone number with gaps", "call 0532 123 45 67 now", "call <phone-number> now"},
            {"US phone number", "call (555) 123-4567 now", "call <phone-number> now"},
            {"phone link", "data=tel:05321234567 act", "data=tel:<phone-number> act"},
            {"half hidden phone link", "handle=tel:532*****567, x", "handle=tel:<phone-number>, x"},
            {"encoded phone link", "tel:%2B905321234567", "tel:<phone-number>"},
            {"phone number in JSON", "{\"name\":\"x\",\"number\":\"5321234567\",\"a\":1}", "{\"name\":\"x\",\"number\":\"<phone-number>\",\"a\":1}"},
            {"phone number after =", "smsc=+905321234567", "smsc=<phone-number>"},
            {"file in the user's storage", "audit(1766500000.123:45): avc:  denied  { read } for  pid=812 comm=\"cat\" name=\"divorce.pdf\" dev=\"dm-55\" ino=9 scontext=u:r:shell:s0 tcontext=u:object_r:media_rw_data_file:s0 tclass=file permissive=0",
                "audit(1766500000.123:45): avc:  denied  { read } for  pid=812 comm=\"cat\" name=\"<file-name>\" dev=\"dm-55\" ino=9 scontext=u:r:shell:s0 tcontext=u:object_r:media_rw_data_file:s0 tclass=file permissive=0"},
            {"file name in hex", "avc:  denied  { read } for  name=416461202020435620E7E7 dev=\"dm-55\" tcontext=u:object_r:fuse:s0 tclass=file", "avc:  denied  { read } for  name=\"<file-name>\" dev=\"dm-55\" tcontext=u:object_r:fuse:s0 tclass=file"},
            {"path in the user's storage", "avc:  denied  { open } for  path=\"/storage/emulated/0/Download/a/divorce.pdf\" tcontext=u:object_r:fuse:s0", "avc:  denied  { open } for  path=\"/storage/emulated/0/<file-name>\" tcontext=u:object_r:fuse:s0"},
            {"path in hex", "avc:  denied  { open } for  path=2F73746F726167652F656D756C617465642F302F4D79204356 tcontext=u:object_r:fuse:s0", "avc:  denied  { open } for  path=\"/storage/emulated/0/<file-name>\" tcontext=u:object_r:fuse:s0"},
            {"path on a memory card", "avc:  denied  { open } for  path=\"/mnt/media_rw/12AB-34CD/a.jpg\" tcontext=u:object_r:vfat:s0", "avc:  denied  { open } for  path=\"/mnt/media_rw/12AB-34CD/<file-name>\" tcontext=u:object_r:vfat:s0"},
            {"private file of an app", "avc:  denied  { open } for  path=\"/data/user/0/com.chat/files/ada_905321234567.db\" tcontext=u:object_r:privapp_data_file:s0:c512,c768", "avc:  denied  { open } for  path=\"/data/user/0/com.chat/<file-name>\" tcontext=u:object_r:privapp_data_file:s0:c512,c768"},
            {"path of a mislabelled file", "avc:  denied  { read } for  path=\"/data/media/0/x.jpg\" tcontext=u:object_r:unlabeled:s0", "avc:  denied  { read } for  path=\"/data/media/0/<file-name>\" tcontext=u:object_r:unlabeled:s0"},
            {"record cut in a name, the next on the same line", "audit(1.2:3): avc:  denied  { read } for  comm=\"cat\" name=\"divorce paudit(1.3:4): avc:  denied  { read } for  name=\"sda\" tcontext=u:object_r:block_device:s0", "audit(1.2:3): avc:  denied  { read } for  comm=\"cat\" name=\"<file-name>\"audit(1.3:4): avc:  denied  { read } for  name=\"sda\" tcontext=u:object_r:block_device:s0"},
            {"command line of a denial", "audit(1.2:3): proctitle=636174002F7364636172642F4D79204356", "audit(1.2:3): proctitle=\"cat /sdcard/<file-name>\""},
            {"address hidden in hex", "avc:  denied  { read } for  comm=5220736F6D652E6F6E6540676D61696C2E636F6D name=\"sda\" tcontext=u:object_r:block_device:s0", "avc:  denied  { read } for  comm=\"R <email>\" name=\"sda\" tcontext=u:object_r:block_device:s0"},
            {"caller", "mCallIncomingNumber=05321234567 x", "mCallIncomingNumber=<number> x"},
        };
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
            "rate +1234567 delta", "RILJ: [0123]> OEM_HOOK_RAW[0512345678] [PHONE0]", "LOAD:0_1234567,1_490154203237518", "AID={00:A4:04:00:07:D2:76:00:00:85:01}", "da:39:a3:ee:5e:6b:4b:0d",
            "[    0.123456] cpu 0123: 100 200 300 400", "size 0012345678 next", "12-23 00:02:45.123 01234 05678 I x: 10 20", "offset +12 345 67",
            "audit(1766500000.123:45): avc:  denied  { read } for  pid=812 comm=\"init\" name=\"max_freq\" dev=\"sysfs\" ino=5 scontext=u:r:init:s0 tcontext=u:object_r:sysfs:s0 tclass=file permissive=0",
            "avc:  denied  { open } for  path=\"/mnt/vendor/efs/imei/mps_code.dat\" tcontext=u:object_r:efs_file:s0", "avc:  denied  { search } for  name=\"/\" tcontext=u:object_r:media_rw_data_file:s0",
            "avc:  denied  { execute } for  path=\"/data/app/~~x==/com.a-y==/lib/arm64/liba.so\" tcontext=u:object_r:apk_data_file:s0",
            "avc:  denied  { find } for pid=9 uid=10365 name=ADB scontext=u:r:shell:s0 tcontext=u:object_r:default_android_service:s0 tclass=service_manager permissive=0",
            "avc:  denied  { find } for interface=android.hardware.nfc::INfc sid=u:r:shell:s0 pid=9 tcontext=u:object_r:hal_nfc_hwservice:s0 tclass=hwservice_manager", "open name=\"My File.pdf\"",
            "uid 10123 0 100 200 300 40 50", "imsi=null", "avg10=7.74 total=225656860"};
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
        eq("dropbox kernel record", Cleaner.lastKernelLog("2026-12-22 00:53:24 SYSTEM_LAST_KMSG_-1_20261222_005324_NP (compressed text, 16483 bytes)"), true);
        eq("another dropbox record", Cleaner.lastKernelLog("2026-12-22 00:53:24 SYSTEM_BOOT (text, 643 bytes)"), false);
        eq("a mention is no dropbox record", Cleaner.lastKernelLog("Drop box contents: SYSTEM_LAST_KMSG"), false);
        if (fail > 0) { System.out.println(fail + " failed"); System.exit(1); }
    }
}
