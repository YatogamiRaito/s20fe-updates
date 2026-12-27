package io.github.yatogamiraito.s20feupdates;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The signed list of releases (releases.json) as Plan reads it. Nothing of it is looked at before both of its
 * signatures hold, and nothing in it is used that is not of the form tools/releases.py writes. Pure Java.
 */
final class Releases {
    /** Why a list is not gone by. The first word says which kind: signature, old, format or malformed. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1;

        Refused(String why) { super(why); }
    }

    static final long MAX_LIST = 8 << 20, PIECE = 1900L << 20;
    private static final String VERSION = "(0|[1-9][0-9]{0,3})(\\.(0|[1-9][0-9]{0,3})){2}";
    /** What an ML-DSA-87 key's X.509 form starts with; the key is the rest. */
    private static final String ML_DSA_87 = "30820a32300b060960864801650304031303820a2100";

    private Releases() {}

    /** The list, whose serial is not below `seen`. The keys are X.509, in base64. */
    static Map<String, Object> open(byte[] list, byte[] p256, byte[] mlDsa, String p256Key, String mlDsaKey, long seen) throws Refused {
        if (!Util.verifyQuiet(p256Key, list, p256)) throw new Refused("signature: the P-256 one does not hold");
        byte[] key = Base64.getDecoder().decode(mlDsaKey);
        int start = key.length - MlDsa.PUBLIC_KEY;
        if (start < 0 || !Util.hex(Arrays.copyOf(key, start)).equals(ML_DSA_87)) throw new Refused("signature: the key is not of ML-DSA-87");
        if (!MlDsa.verify(Arrays.copyOfRange(key, start, key.length), list, mlDsa)) throw new Refused("signature: the ML-DSA one does not hold");
        Map<String, Object> m;
        try {
            m = map(Json.read(new String(list, StandardCharsets.UTF_8)), "the list");
        } catch (Json.Malformed e) {
            throw new Refused("malformed: " + e.getMessage());
        }
        if (!Long.valueOf(1).equals(m.get("format")) || !"raito-releases".equals(m.get("kind"))) throw new Refused("format: this app does not know it");
        long serial = number(m, "serial", "the list");
        if (serial < seen) throw new Refused("old: list " + serial + ", and " + seen + " was seen already");
        for (String kind : new String[] {"rom", "kernel", "app", "recovery"}) {
            String last = null;
            Set<Object> ids = new HashSet<>();
            for (Object o : list(m, kind, "the list")) {
                Map<String, Object> r = map(o, kind);
                String what = kind + " " + version(r.get("version"), kind);
                need(last == null || Plan.compare(last, (String) r.get("version")) < 0, what + ": its place");
                last = (String) r.get("version");
                need(!text(r, "id", what).isEmpty() && ids.add(r.get("id")), what + ": id");
                text(r, "channel", what);
                need(!r.containsKey("withdrawn") || r.get("withdrawn") instanceof String, what + ": withdrawn");
                for (Object model : list(r, "models", what)) need(model instanceof String, what + ": models");
                for (Object v : map(r.get("needs"), what + ": needs").values()) version(v, what);
                for (Object v : map(r.get("notes"), what + ": notes").values()) need(v instanceof String, what + ": notes");
                if (kind.equals("rom")) {
                    version(r.get("kernel"), what);
                    version(r.get("app"), what);
                    file(r.get("full"), what);
                    for (Map.Entry<String, Object> from : map(r.get("from"), what + ": from").entrySet()) {
                        version(from.getKey(), what);
                        file(from.getValue(), what);
                    }
                } else file(r.get("file"), what);
                if (kind.equals("kernel")) for (Object v : list(r, "roms", what)) version(v, what);
            }
        }
        return m;
    }

    private static void file(Object o, String what) throws Refused {
        Map<String, Object> f = map(o, what + ": file");
        need(text(f, "name", what).matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}"), what + ": file name");
        long size = number(f, "size", what), pieces = (size + PIECE - 1) / PIECE;
        need(size > 0, what + ": size");
        need(text(f, "sha256", what).matches("[0-9a-f]{64}"), what + ": sha256");
        List<Object> places = list(f, "places", what);
        need(!places.isEmpty(), what + ": places");
        for (Object p : places) {
            need(p instanceof List && (((List<?>) p).size() == 1 || ((List<?>) p).size() == pieces), what + ": a place");
            for (Object url : (List<?>) p) need(url instanceof String && ((String) url).startsWith("https://"), what + ": a place");
        }
    }

    private static void need(boolean held, String what) throws Refused {
        if (!held) throw new Refused("malformed: " + what);
    }

    private static String version(Object v, String what) throws Refused {
        need(v instanceof String && ((String) v).matches(VERSION), what + ": version");
        return (String) v;
    }

    private static String text(Map<String, Object> m, String field, String what) throws Refused {
        need(m.get(field) instanceof String, what + ": " + field);
        return (String) m.get(field);
    }

    private static long number(Map<String, Object> m, String field, String what) throws Refused {
        need(m.get(field) instanceof Long && (Long) m.get(field) >= 0, what + ": " + field);
        return (Long) m.get(field);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Map<String, Object> m, String field, String what) throws Refused {
        need(m.get(field) instanceof List, what + ": " + field);
        return (List<Object>) m.get(field);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o, String what) throws Refused {
        need(o instanceof Map, what);
        return (Map<String, Object>) o;
    }
}
