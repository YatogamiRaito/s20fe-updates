/*
 * One thing the app installs, whichever list named it: its files, each with the places it is to be had from, and what
 * the recovery is told to expect. The packages of a way through several ROM releases are one of these, too.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Package {
    /** rom, kernel, app or recovery. */
    final String what;
    /** The version it brings, as it is shown. */
    final String name;
    /** What the thing calls itself: for a kernel and a recovery the zip's own word for it, which the recovery compares. */
    final String release;
    final String notes;
    /** One after the other, in the order they are installed in. */
    final List<Map<String, Object>> files = new ArrayList<>();
    /** They go to the recovery in a zip with the program that installs them, as it is not one that does by itself. */
    boolean wrapped;

    Package(String what, String name, String release, String notes) {
        this.what = what;
        this.name = name;
        this.release = release;
        this.notes = notes == null ? "" : notes;
    }

    /** One of a single file at a single place, as updates.json has them. */
    static Package at(String what, String name, String release, String notes, String url, long size, String sha256) {
        Package p = new Package(what, name, release, notes);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", url);
        f.put("size", size);
        f.put("sha256", sha256.toLowerCase(java.util.Locale.ROOT));
        f.put("places", Arrays.<Object>asList(Arrays.<Object>asList(url)));
        p.files.add(f);
        return p;
    }

    static long size(Map<String, Object> f) { return (Long) f.get("size"); }

    long size() {
        long n = 0;
        for (Map<String, Object> f : files) n += size(f);
        return n;
    }

    /** The bytes there are to download for all of these. */
    static long size(List<Package> all) {
        long n = 0;
        for (Package p : all) n += p.size();
        return n;
    }

    @Override public String toString() { return what + " " + name; }
}
