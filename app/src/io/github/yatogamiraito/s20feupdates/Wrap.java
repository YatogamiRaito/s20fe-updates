/*
 * Install zips the app makes itself: a program the recovery runs and, for the ROM's small updates, the updates. Pure
 * Java, so that it can be tested on a PC.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class Wrap {
    /** Where Skyward's updater looks for the updates: one after the other, not compressed, as it reads them in place. */
    static final String UPDATES = "update.delta";

    private Wrap() {}

    static void zip(InputStream program, List<File> updates, File out) throws IOException {
        try (FileOutputStream f = new FileOutputStream(out); ZipOutputStream z = new ZipOutputStream(f)) {
            z.putNextEntry(new ZipEntry("META-INF/com/google/android/update-binary"));
            copy(program, z, null);
            z.closeEntry();
            z.putNextEntry(new ZipEntry("META-INF/com/google/android/updater-script"));
            z.write("#dummy\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            if (!updates.isEmpty()) {
                // What is stored has its size and checksum before it.
                CRC32 sum = new CRC32();
                long size = 0;
                for (File u : updates) size += from(u, null, sum);
                ZipEntry e = new ZipEntry(UPDATES);
                e.setMethod(ZipEntry.STORED);
                e.setSize(size);
                e.setCrc(sum.getValue());
                z.putNextEntry(e);
                for (File u : updates) from(u, z, null);
                z.closeEntry();
            }
            z.finish();
            f.getFD().sync();
        }
    }

    private static long from(File file, OutputStream to, CRC32 sum) throws IOException {
        try (InputStream in = new FileInputStream(file)) { return copy(in, to, sum); }
    }

    private static long copy(InputStream in, OutputStream to, CRC32 sum) throws IOException {
        byte[] b = new byte[1 << 16];
        long all = 0;
        for (int n; (n = in.read(b)) > 0; all += n) {
            if (to != null) to.write(b, 0, n);
            if (sum != null) sum.update(b, 0, n);
        }
        return all;
    }
}
