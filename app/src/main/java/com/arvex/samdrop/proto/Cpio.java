package com.arvex.samdrop.proto;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Streaming reader for the {@code newc} ("070701") cpio archive that AirDrop carries inside an
 * {@code /Upload} request body.
 *
 * <p>AirDrop wraps files in a cpio archive (optionally gzip- or DVZip-compressed). Entries are
 * written straight to the file system through a {@link Sink} so that a 2 GB video never has to be
 * held in memory. Paths are sanitised: absolute paths, {@code ..} traversal and symlinks are
 * dropped, because an archive is attacker-controlled input.
 */
public final class Cpio {

    public interface Sink {
        /** Called once per regular file entry, with a already-sanitised relative name. */
        OutputStream openFile(String name, long declaredSize) throws IOException;

        void makeDirectory(String name) throws IOException;
    }

    public static final class Entry {
        public final String name;
        public final long size;
        public final int mode;

        Entry(String name, long size, int mode) {
            this.name = name;
            this.size = size;
            this.mode = mode;
        }
    }

    private static final int HEADER_LEN = 110;
    private static final long MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024;
    private static final int MAX_NAME = 1024;

    private Cpio() {
    }

    public static List<Entry> read(InputStream in, Sink sink) throws IOException {
        List<Entry> entries = new ArrayList<>();
        long total = 0;
        byte[] header = new byte[HEADER_LEN];
        while (true) {
            if (!readFully(in, header, 0, 6)) {
                break; // clean EOF at a record boundary
            }
            if (!(header[0] == '0' && header[1] == '7' && header[2] == '0' && header[3] == '7'
                    && (header[4] == '0' && header[5] == '1'))) {
                throw new IOException("not a newc cpio archive");
            }
            if (!readFully(in, header, 6, HEADER_LEN - 6)) {
                throw new EOFException("truncated cpio header");
            }
            int mode = (int) hex(header, 14, 8);
            long fileSize = hex(header, 54, 8);
            long nameSize = hex(header, 94, 8);
            if (nameSize <= 0 || nameSize > MAX_NAME) {
                throw new IOException("bad cpio name size");
            }
            byte[] nameBytes = new byte[(int) nameSize - 1];
            if (!readFully(in, nameBytes, 0, nameBytes.length)) {
                throw new EOFException("truncated cpio name");
            }
            // newc: the NUL-terminated pathname is padded so that (110 + namesize) is 4-byte aligned.
            skipFully(in, 1 + namePad(nameSize));
            String rawName = new String(nameBytes, StandardCharsets.UTF_8);
            if ("TRAILER!!!".equals(rawName)) {
                skipFully(in, pad4(fileSize));
                break;
            }
            total += fileSize;
            if (total > MAX_TOTAL_BYTES) {
                throw new IOException("archive too large");
            }
            String name = sanitize(rawName);
            boolean isDir = (mode & 0xF000) == 0x4000;
            boolean isRegular = (mode & 0xF000) == 0x8000;

            if (name == null) {
                skipFully(in, fileSize + pad4(fileSize));
                continue;
            }
            if (isDir) {
                if (sink != null) sink.makeDirectory(name);
                skipFully(in, fileSize + pad4(fileSize));
                continue;
            }
            if (!isRegular) { // symlinks, devices, fifos: never materialise them
                skipFully(in, fileSize + pad4(fileSize));
                continue;
            }
            entries.add(new Entry(name, fileSize, mode));
            OutputStream out = sink == null ? null : sink.openFile(name, fileSize);
            copyExactly(in, out, fileSize);
            if (out != null) {
                out.flush();
                out.close();
            }
            skipFully(in, pad4(fileSize));
        }
        return entries;
    }

    /** Normalises an archive path; returns null when the entry must be ignored. */
    public static String sanitize(String raw) {
        if (raw == null) return null;
        String name = raw.replace('\\', '/');
        while (name.startsWith("./")) name = name.substring(2);
        while (name.startsWith("/")) name = name.substring(1);
        if (name.isEmpty() || name.equals(".")) return null;
        List<String> parts = new ArrayList<>();
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) return null;
            if (part.contains("\u0000")) return null;
            parts.add(part);
        }
        if (parts.isEmpty()) return null;
        return String.join("/", parts);
    }

    private static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long remaining = size;
        while (remaining > 0) {
            int want = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, want);
            if (n < 0) throw new EOFException("truncated cpio file data");
            if (out != null) out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private static long hex(byte[] b, int off, int len) throws IOException {
        long v = 0;
        for (int i = 0; i < len; i++) {
            int c = b[off + i] & 0xFF;
            int d;
            if (c >= '0' && c <= '9') d = c - '0';
            else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
            else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
            else throw new IOException("bad cpio hex field");
            v = (v << 4) | d;
        }
        return v;
    }

    /** Padding that follows the 110-byte header + pathname field. */
    static int namePad(long nameSize) {
        long rem = (HEADER_LEN + nameSize) % 4;
        return rem == 0 ? 0 : (int) (4 - rem);
    }

    /** Padding that follows the file data field. */
    private static int pad4(long size) {
        long rem = size % 4;
        return rem == 0 ? 0 : (int) (4 - rem);
    }

    private static boolean readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) {
                if (read == 0) return false;
                throw new EOFException("truncated stream");
            }
            read += n;
        }
        return true;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long remaining = n;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) throw new EOFException("truncated stream");
                skipped = 1;
            }
            remaining -= skipped;
        }
    }
}
