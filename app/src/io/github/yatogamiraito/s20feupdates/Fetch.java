package io.github.yatogamiraito.s20feupdates;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Gets the files of a plan, each from whichever of its places has it, and puts them together for the recovery. */
final class Fetch {
    private Fetch() {}

    /**
     * The file `f` of the list, whole and held against its SHA-256, in `dir`. It is named by that, so one that is there
     * is not downloaded again, and one that was cut off is gone on with, from another place too.
     */
    static File get(Map<String, Object> f, File dir, Net.Progress p, Net.Log log) throws Exception {
        String sha256 = (String) f.get("sha256");
        long size = (Long) f.get("size");
        File whole = new File(dir, sha256), part = new File(dir, sha256 + ".part");
        if (holds(whole, size, sha256)) return whole;
        remove(whole);
        IOException last = null;
        for (Object o : (List<?>) f.get("places")) {
            List<?> urls = (List<?>) o;
            // A whole ROM in pieces is for a computer.
            if (urls.size() != 1) continue;
            String url = (String) urls.get(0);
            log.say("Downloading " + url);
            try {
                boolean begun = part.length() > 0;
                Net.download(url, part, size, p, log);
                if (!holds(part, size, sha256)) {
                    remove(part);
                    // The beginning may have been another place's, and what was wrong with it.
                    if (begun) Net.download(url, part, size, p, log);
                }
                if (holds(part, size, sha256)) {
                    if (!part.renameTo(whole)) throw new IOException("cannot rename the download");
                    return whole;
                }
                remove(part);
                last = new IOException("the download is damaged: " + url);
            } catch (IOException e) {
                last = e;
            }
            log.say("  not from there: " + last.getMessage());
        }
        throw last != null ? last : new IOException("the file is nowhere to be had from: " + f.get("name"));
    }

    static boolean holds(File f, long size, String sha256) throws Exception {
        return f.isFile() && f.length() == size && Net.sha256(f).equals(sha256);
    }

    /** Put `files` one after the other in `to`, which the recovery takes as one, and give the SHA-256 of all of it. */
    static String join(List<File> files, File to) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        remove(to);
        try (FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            for (File f : files) {
                try (InputStream in = new FileInputStream(f)) {
                    for (int n; (n = in.read(buf)) > 0; ) {
                        out.write(buf, 0, n);
                        md.update(buf, 0, n);
                    }
                }
            }
            out.getFD().sync();
        }
        String sha256 = Util.hex(md.digest());
        if (!Net.sha256(to).equals(sha256)) throw new IOException("the package does not read back as it was written");
        return sha256;
    }

    private static void remove(File f) throws IOException {
        if (f.exists() && !f.delete()) throw new IOException("cannot remove the old " + f.getName());
    }
}
