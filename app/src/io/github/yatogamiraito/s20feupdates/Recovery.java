/*
 * Which recovery the phone has, and what that means for updates. With root it is read from the recovery partition: the
 * boot image's ramdisk is unpacked as it goes by, and nothing is written. Without root there is only what a recovery left
 * in /cache. Pure Java, so that it can be tested on a PC with real images.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

final class Recovery {
    enum Kind {
        /** Ours: it takes the ROM's packages as they are, from 1.0.1 on. */
        SKYWARD("Skyward"),
        /** TWRP and what is made of it run install zips, one the app asks for by themselves. */
        ORANGEFOX("OrangeFox"), PITCHBLACK("PitchBlack"), TWRP("TWRP"),
        /** Samsung's own runs only what Samsung signed. */
        STOCK("Samsung"),
        /** Another one, or none that could be seen. */
        UNKNOWN("");

        final String name;
        Kind(String name) { this.name = name; }
    }

    final Kind kind;
    /** What it calls itself: 1.0.1, R12.0, 3.7.1_12-0; empty when it does not say. */
    final String version;
    /** Read from the partition, and not from what was left in /cache. */
    final boolean seen;

    Recovery(Kind kind, String version, boolean seen) {
        this.kind = kind;
        this.version = version == null ? "" : version.trim();
        this.seen = seen;
    }

    @Override public String toString() { return (kind.name + " " + version).trim(); }

    /** The release as the list of releases calls it, for Plan; null for any that is not ours. */
    String release() { return kind == Kind.SKYWARD && !version.isEmpty() ? version : null; }

    /** What is known where the partition cannot be read: `release`, by Way.recovery, may be ours or another one's. */
    static Recovery told(String release) {
        if (release == null) return new Recovery(Kind.UNKNOWN, "", false);
        for (Kind k : Kind.values())
            if (!k.name.isEmpty() && release.startsWith(k.name + " ")) return new Recovery(k, release.substring(k.name.length()), false);
        return release.matches("[0-9].*") ? new Recovery(Kind.SKYWARD, release, false) : new Recovery(Kind.UNKNOWN, "", false);
    }

    private static final int PROPS = 1 << 20, PROGRAM = 64 << 20;
    private static final Pattern FOX = Pattern.compile("(?<![\\x20-\\x7e])(R1[0-9]\\.[0-9](?:_[0-9]+)?)(?![\\x20-\\x7e])");
    private static final Pattern TWRP = Pattern.compile("(?<![\\x20-\\x7e])([3-9]\\.[0-9]\\.[0-9]_[0-9]+(?:\\.[0-9])?-[0-9]+)(?![\\x20-\\x7e])");

    /** The recovery whose boot image `image` gives, from its first byte. */
    static Recovery read(InputStream image) throws IOException {
        DataInputStream in = new DataInputStream(image);
        byte[] head = new byte[4096];
        in.readFully(head);
        if (!"ANDROID!".equals(new String(head, 0, 8, StandardCharsets.US_ASCII))) throw new IOException("the recovery partition holds no boot image");
        long kernel = word(head, 8), page = word(head, 36), ramdisk = word(head, 16);
        if (word(head, 40) >= 3) { page = 4096; ramdisk = word(head, 12); }
        if (page < 2048 || page > 65536 || ramdisk == 0) throw new IOException("the boot image has no ramdisk to read");
        skip(in, page + (kernel + page - 1) / page * page - head.length);
        try (GZIPInputStream unpacked = new GZIPInputStream(new Limited(in, ramdisk), 1 << 16)) {
            return ramdisk(new DataInputStream(unpacked));
        }
    }

    private static Recovery ramdisk(DataInputStream in) throws IOException {
        boolean twrp = false, fox = false, ours = false;
        String props = "", program = "", release = "";
        byte[] head = new byte[110];
        while (true) {
            in.readFully(head);
            String h = new String(head, StandardCharsets.US_ASCII);
            if (!h.startsWith("07070")) throw new IOException("the ramdisk is no archive that can be read");
            int size = field(h, 6), named = field(h, 11);
            if (size < 0 || named < 1 || named > 4096) throw new IOException("the ramdisk is damaged");
            byte[] n = new byte[named];
            in.readFully(n);
            skip(in, -(110 + named) & 3);
            String name = new String(n, 0, named - 1, StandardCharsets.UTF_8);
            if (name.startsWith("/")) name = name.substring(1);
            if (name.equals("TRAILER!!!")) break;
            if (name.equals("skyward") || name.startsWith("skyward/")) ours = true;
            if (name.equals("twres") || name.startsWith("twres/") || name.equals("system/bin/twrp") || name.equals("sbin/twrp")) twrp = true;
            if (name.equals("sbin/foxstart.sh") || name.equals("FFiles")) fox = true;
            boolean prop = (name.equals("prop.default") || name.equals("default.prop")) && size < PROPS;
            boolean main = (name.equals("system/bin/recovery") || name.equals("sbin/recovery")) && size < PROGRAM;
            if (name.equals("skyward/release") && size < 100) release = text(in, size);
            else if (prop) props += text(in, size);
            else if (main && size > 0) program = text(in, size);
            else skip(in, size);
            skip(in, -size & 3);
        }
        // One from before its ramdisk said which release it is says nothing.
        if (ours) return new Recovery(Kind.SKYWARD, release, true);
        if (fox || props.contains("\nro.build.fox_id=")) return new Recovery(Kind.ORANGEFOX, found(FOX, program), true);
        if (twrp && program.contains("PitchBlack")) return new Recovery(Kind.PITCHBLACK, found(TWRP, program), true);
        if (twrp) return new Recovery(Kind.TWRP, found(TWRP, program), true);
        if (props.matches("(?s).*\nro\\.(system\\.|bootimage\\.)?build\\.fingerprint=samsung/[^\n]*/release-keys(\n.*|$)")) return new Recovery(Kind.STOCK, "", true);
        return new Recovery(Kind.UNKNOWN, "", true);
    }

    private static String found(Pattern p, String in) {
        Matcher m = p.matcher(in);
        return m.find() ? m.group(1) : "";
    }

    private static long word(byte[] b, int at) { return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8 | (b[at + 2] & 0xff) << 16 | (long) (b[at + 3] & 0xff) << 24; }

    /** The `i`th number of an entry's head, eight digits after the six of the magic. */
    private static int field(String head, int i) throws IOException {
        try { return Integer.parseUnsignedInt(head.substring(6 + 8 * i, 14 + 8 * i), 16); }
        catch (NumberFormatException e) { throw new IOException("the ramdisk is damaged"); }
    }

    /** Bytes as characters, one for one. */
    private static String text(DataInputStream in, int size) throws IOException {
        byte[] b = new byte[size];
        in.readFully(b);
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    private static void skip(InputStream in, long bytes) throws IOException {
        byte[] b = new byte[1 << 16];
        while (bytes > 0) {
            int n = in.read(b, 0, (int) Math.min(b.length, bytes));
            if (n < 0) throw new EOFException("the recovery image is cut short");
            bytes -= n;
        }
    }

    /** The ramdisk's part of the image. */
    private static final class Limited extends InputStream {
        private final InputStream in;
        private long left;

        Limited(InputStream in, long bytes) { this.in = in; left = bytes; }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left == 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }
}
