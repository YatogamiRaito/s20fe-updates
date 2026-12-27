package io.github.yatogamiraito.s20feupdates;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads JSON into Map, List, String, Long, Boolean and null, and refuses what the list of releases never has: a field
 * told twice, a fraction, anything after the end. org.json lets all of these through, and is not there on a PC.
 */
final class Json {
    static final class Malformed extends Exception {
        private static final long serialVersionUID = 1;

        Malformed(String why) { super(why); }
    }

    private static final int DEEPEST = 32;
    private final String s;
    private int at;

    private Json(String s) { this.s = s; }

    static Object read(String text) throws Malformed {
        Json j = new Json(text);
        Object v = j.value(0);
        j.space();
        if (j.at != text.length()) throw j.wrong("something after the end");
        return v;
    }

    private Malformed wrong(String why) { return new Malformed(why + " at " + at); }

    private void space() {
        while (at < s.length() && " \t\r\n".indexOf(s.charAt(at)) >= 0) at++;
    }

    private boolean next(char c) {
        space();
        if (at < s.length() && s.charAt(at) == c) { at++; return true; }
        return false;
    }

    private void need(char c) throws Malformed {
        if (!next(c)) throw wrong("no " + c);
    }

    private Object value(int deep) throws Malformed {
        if (deep > DEEPEST) throw wrong("too deep");
        space();
        if (at == s.length()) throw wrong("the text ends");
        char c = s.charAt(at);
        if (c == '"') return string();
        if (c == '{') {
            at++;
            Map<String, Object> m = new LinkedHashMap<>();
            if (next('}')) return m;
            do {
                space();
                String k = string();
                need(':');
                Object v = value(deep + 1);
                if (m.containsKey(k)) throw wrong(k + " told twice");
                m.put(k, v);
            } while (next(','));
            need('}');
            return m;
        }
        if (c == '[') {
            at++;
            List<Object> l = new ArrayList<>();
            if (next(']')) return l;
            do l.add(value(deep + 1)); while (next(','));
            need(']');
            return l;
        }
        if (word("true")) return Boolean.TRUE;
        if (word("false")) return Boolean.FALSE;
        if (word("null")) return null;
        int from = at;
        if (c == '-') at++;
        while (at < s.length() && s.charAt(at) >= '0' && s.charAt(at) <= '9') at++;
        String n = s.substring(from, at);
        if (!n.matches("0|-?[1-9][0-9]{0,17}")) throw wrong("no whole number");
        if (at < s.length() && ".eE".indexOf(s.charAt(at)) >= 0) throw wrong("no whole number");
        return Long.valueOf(n);
    }

    private boolean word(String w) {
        if (!s.startsWith(w, at)) return false;
        at += w.length();
        return true;
    }

    private String string() throws Malformed {
        if (at == s.length() || s.charAt(at) != '"') throw wrong("no string");
        at++;
        StringBuilder b = new StringBuilder();
        while (at < s.length()) {
            char c = s.charAt(at++);
            if (c == '"') return b.toString();
            if (c < ' ') throw wrong("a control character");
            if (c != '\\') { b.append(c); continue; }
            if (at == s.length()) break;
            c = s.charAt(at++);
            int i = "\"\\/bfnrt".indexOf(c);
            if (i >= 0) { b.append("\"\\/\b\f\n\r\t".charAt(i)); continue; }
            if (c != 'u' || at + 4 > s.length() || !s.substring(at, at + 4).matches("[0-9a-fA-F]{4}")) throw wrong("an escape");
            b.append((char) Integer.parseInt(s.substring(at, at + 4), 16));
            at += 4;
        }
        throw wrong("the text ends in a string");
    }
}
