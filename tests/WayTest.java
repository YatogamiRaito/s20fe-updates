package io.github.yatogamiraito.s20feupdates;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Runs on a PC: java WayTest plan-cases.json. What Way makes of a Plan, for every phone there and for some by hand. */
public final class WayTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        if (!ok || !what.startsWith(" ")) System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) { return (Map<String, Object>) o; }

    static Plan.Phone phone(String rom, String kernel, String app, String recovery, long room) {
        Plan.Phone p = new Plan.Phone();
        p.model = "G780G";
        p.channel = "stable";
        p.rom = rom;
        p.kernel = kernel;
        p.app = app;
        p.recovery = recovery;
        p.room = room;
        return p;
    }

    static String release(String version, String id, String more) {
        return "{\"version\":\"" + version + "\",\"id\":\"" + id + "\",\"channel\":\"stable\",\"models\":[\"G780G\"],\"needs\":{}" + more + "}";
    }

    static String file(String name) { return "{\"name\":\"" + name + "\",\"size\":100,\"sha256\":\"" + name + "\"}"; }

    static Map<String, Object> list(String app) throws Exception {
        String on = ",\"kernel\":\"1.0.0\",\"app\":\"2.5.0\",\"from\":";
        return map(Json.read("{\"rom\":[" + release("1.4.0", "r0", on + "{}") + ","
                + release("1.4.1", "r1", on + "{\"1.4.0\":" + file("d1") + "},\"notes\":{\"en\":\"one\",\"tr\":\"bir\"}") + ","
                + release("1.4.2", "r2", on + "{\"1.4.1\":" + file("d2") + "},\"notes\":{\"en\":\"two\"}").replace("\"needs\":{}", "\"needs\":{\"app\":\"2.5.0\",\"recovery\":\"1.1.0\"}")
                + "],\"kernel\":[" + release("1.0.0", "k0", ",\"roms\":[\"1.4.0\",\"1.4.1\",\"1.4.2\"],\"file\":" + file("k0")) + ","
                + release("1.0.1", "k1", ",\"withdrawn\":\"no sound\",\"roms\":[\"1.4.2\"],\"file\":" + file("k1")) + "],\"app\":["
                + release("2.5.0", "23", ",\"file\":" + file("a0")) + app + "],\"recovery\":[" + release("1.1.0", "1.1.0", ",\"file\":" + file("s0")) + "]}"));
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        int phones = 0, ways = 0, wholes = 0;
        for (Object c : (List<Object>) Json.read(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8))) {
            for (Object o : (List<Object>) map(c).get("phones")) {
                Map<String, Object> f = map(map(o).get("phone")), list = map(map(c).get("list")), plan = map(map(o).get("plan"));
                Plan.Phone p = phone((String) f.get("rom"), (String) f.get("kernel"), (String) f.get("app"), (String) f.get("recovery"), (Long) f.get("room"));
                p.model = (String) f.get("model");
                p.channel = (String) f.get("channel");
                p.stock = Boolean.TRUE.equals(f.get("stock"));
                Way w = Way.of(list, p, "en");
                List<Object> want = new ArrayList<>(), got = new ArrayList<>();
                List<String> roms = new ArrayList<>();
                boolean kernelOrRom = false;
                List<Object> rounds = (List<Object>) plan.get("rounds");
                for (int i = rounds.size(); i-- > 0; ) {
                    List<Object> r = (List<Object>) rounds.get(i);
                    String what = (String) map(r.get(0)).get("what");
                    kernelOrRom |= what.equals("rom") || what.equals("kernel");
                    if (what.equals("app") || what.equals("recovery") && !kernelOrRom) continue;
                    List<Object> files = new ArrayList<>();
                    for (Object s : r) files.add(map(s).get("sha256"));
                    want.add(0, files);
                }
                for (Object r : rounds) for (Object s : (List<Object>) r) if (map(s).get("what").equals("rom")) roms.add((String) map(s).get("version"));
                for (Package k : w.restarts) {
                    List<Object> files = new ArrayList<>();
                    for (Map<String, Object> s : k.files) files.add(s.get("sha256"));
                    got.add(files);
                }
                String at = " phone " + phones + ": ";
                check(at + got + " but the plan is " + want, got.equals(want));
                check(at + "goes through " + w.through + ", not " + roms, w.through.equals(roms));
                check(at + "the app", (w.app != null) == (!rounds.isEmpty() && map(((List<Object>) rounds.get(0)).get(0)).get("what").equals("app")));
                check(at + "a recovery named but not put in", (w.recovery != null) == w.restarts.stream().anyMatch(k -> k.what.equals("recovery")));
                check(at + "the whole ROM without a reason", w.whole == null || w.problem != null && plan.get("problem") != null && w.app == null);
                phones++;
                if (w.hasRom()) ways++;
                if (w.whole != null) wholes++;
            }
        }
        check(phones + " phones, " + ways + " of them with a way to another ROM, " + wholes + " with the whole one", failed == 0 && phones > 500 && ways > 100 && wholes > 50);

        long room = 1000;
        Way w = Way.of(list(""), phone("r0", "k0", "23", "1.1.0", room), "tr");
        check("two releases go in at one restart", w.restarts.size() == 1 && w.restarts.get(0).files.size() == 2 && w.restarts.get(0).size() == 200 && w.through.toString().equals("[1.4.1, 1.4.2]"));
        check("the recovery is told the last one", w.restarts.get(0).release.equals("r2") && w.restarts.get(0).name.equals("1.4.2") && w.installed.equals("1.4.0"));
        check("notes of each, in the phone's language or else in English", w.restarts.get(0).notes.equals("1.4.1\nbir\n\n1.4.2\ntwo"));
        w = Way.of(list(""), phone("r0", "k0", "23", "1.1.0", 150), "en");
        check("with less room in /cache it takes two", w.restarts.size() == 2 && w.through.size() == 2 && Package.size(w.restarts) == 200);
        w = Way.of(list(""), phone("r0", "k0", "23", null, room), "en");
        check("another recovery stays, and gets the ROM in a zip that installs it", w.restarts.size() == 1 && w.restarts.get(0).what.equals("rom") && w.restarts.get(0).wrapped && w.recovery == null);
        check("ours gets it as it is", !Way.of(list(""), phone("r0", "k0", "23", "1.1.0", room), "en").restarts.get(0).wrapped);
        check("one the list does not have is no reason to pass on its word", Way.of(list(""), phone("r0", "k0", "23", "OrangeFox R12.0_3", room), "en").restarts.get(0).wrapped);
        Plan.Phone stock = phone("r0", "k0", "23", null, room);
        stock.stock = true;
        w = Way.of(list("," + release("2.6.0", "24", ",\"file\":" + file("a1"))), stock, "en");
        check("the stock recovery installs nothing, and the app still comes", w.app != null && w.restarts.isEmpty());
        stock.app = "24";
        w = Way.of(list("," + release("2.6.0", "24", ",\"file\":" + file("a1"))), stock, "en");
        check("then it says so, and offers no whole ROM either", w.app == null && w.restarts.isEmpty() && w.problem.startsWith("recovery") && w.whole == null && "1.4.2".equals(w.blocked));
        w = Way.of(list(""), phone("r2", "k0", "23", null, room), "en");
        check("and is left alone when there is no ROM to install", w.restarts.isEmpty() && w.recovery == null && w.whole == null);
        w = Way.of(list("," + release("2.6.0", "24", ",\"file\":" + file("a1"))), phone("r0", "k0", "23", "1.1.0", room), "en");
        check("the app's own update", w.app != null && w.app.release.equals("24") && w.app.name.equals("2.6.0"));
        w = Way.of(list(""), phone("r2", "k1", "23", "1.1.0", room), "en");
        check("a withdrawn kernel goes, and it says why", w.restarts.size() == 1 && w.restarts.get(0).release.equals("k0") && "no sound".equals(w.withdrawn));
        w = Way.of(list(""), phone("another", "k0", "23", "1.1.0", room), "en");
        check("a ROM the list does not know needs the whole one", w.installed == null && w.restarts.isEmpty() && "1.4.2".equals(w.whole));
        Map<String, Object> bad = list("");
        map(((List<Object>) bad.get("rom")).get(2)).put("withdrawn", "the camera fails");
        check("and never a withdrawn one", "1.4.1".equals(Way.of(bad, phone("another", "k0", "23", "1.1.0", room), "en").whole));
        w = Way.of(list(""), phone("r0", "k0", "23", null, 50), "en");
        check("no room: the whole one, and the recovery stays", w.restarts.isEmpty() && w.recovery == null && "1.4.2".equals(w.whole));
        check("which recovery the phone has", "a".equals(Way.recovery("a\n", "b\n")) && "b".equals(Way.recovery("", "b\n")) && Way.recovery(null, null) == null && Way.recovery(" ", "\n") == null);
        System.exit(failed == 0 ? 0 : 1);
    }
}
