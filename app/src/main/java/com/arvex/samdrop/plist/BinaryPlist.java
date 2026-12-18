package com.arvex.samdrop.plist;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal reader/writer for Apple's binary property list format ("bplist00").
 *
 * <p>AirDrop serialises the bodies of {@code /Discover}, {@code /Ask} and their responses as binary
 * plists, so the receiver has to speak this format. Only the subset that appears on the wire is
 * implemented (null, bool, int, real, date, data, ASCII/UTF-16 strings, arrays, dicts, UIDs) and
 * the parser is hardened: bounded nesting depth, bounds-checked reads, no unbounded allocation.
 *
 * <p>Pure Java on purpose: it is exercised by the JVM protocol tests in {@code tools/java-tests}.
 */
public final class BinaryPlist {

    private static final byte[] MAGIC = "bplist00".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_DEPTH = 64;
    private static final long EPOCH_2001 = 978307200000L; // seconds between 1970 and 2001

    private BinaryPlist() {
    }

    // ---------------------------------------------------------------- reading

    public static Object read(byte[] data) throws IOException {
        if (data == null || data.length < 8 + 32) {
            throw new IOException("plist too short");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                throw new IOException("not a binary plist");
            }
        }
        int trailer = data.length - 32;
        int offsetSize = data[trailer + 6] & 0xFF;
        int refSize = data[trailer + 7] & 0xFF;
        long numObjects = readUnsigned(data, trailer + 8, 8);
        long topObject = readUnsigned(data, trailer + 16, 8);
        long offsetTable = readUnsigned(data, trailer + 24, 8);

        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8) {
            throw new IOException("bad plist trailer");
        }
        if (numObjects <= 0 || numObjects > 10_000_000L) {
            throw new IOException("bad object count");
        }
        if (offsetTable < 8 || offsetTable + numObjects * offsetSize > trailer) {
            throw new IOException("bad offset table");
        }
        if (topObject < 0 || topObject >= numObjects) {
            throw new IOException("bad top object");
        }

        long[] offsets = new long[(int) numObjects];
        for (int i = 0; i < numObjects; i++) {
            offsets[i] = readUnsigned(data, (int) (offsetTable + (long) i * offsetSize), offsetSize);
            if (offsets[i] < 8 || offsets[i] >= offsetTable) {
                throw new IOException("bad object offset");
            }
        }
        return parseObject(data, offsets, (int) topObject, refSize, 0);
    }

    public static Map<String, Object> readMap(byte[] data) throws IOException {
        Object o = read(data);
        if (!(o instanceof Map)) {
            throw new IOException("expected plist dictionary, got " + (o == null ? "null" : o.getClass().getSimpleName()));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) o;
        return m;
    }

    private static Object parseObject(byte[] d, long[] offsets, int index, int refSize, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("plist nesting too deep");
        }
        if (index < 0 || index >= offsets.length) {
            throw new IOException("object index out of range");
        }
        int p = (int) offsets[index];
        int marker = d[p] & 0xFF;
        int type = marker >> 4;
        int info = marker & 0x0F;

        switch (type) {
            case 0x0:
                if (info == 0x0) return null;
                if (info == 0x8) return Boolean.FALSE;
                if (info == 0x9) return Boolean.TRUE;
                throw new IOException("unsupported singleton marker " + marker);
            case 0x1: { // integer, 2^info bytes
                int len = 1 << info;
                if (p + 1 + len > d.length) throw new IOException("int out of bounds");
                long v;
                if (len == 8) {
                    v = readUnsigned(d, p + 1, 8); // may be negative two's complement, kept as bits
                } else {
                    v = readUnsigned(d, p + 1, len);
                }
                return v;
            }
            case 0x2: {
                int len = 1 << info;
                if (len == 4) {
                    int bits = (int) readUnsigned(d, p + 1, 4);
                    return (double) Float.intBitsToFloat(bits);
                }
                if (len == 8) {
                    return Double.longBitsToDouble(readUnsigned(d, p + 1, 8));
                }
                throw new IOException("unsupported real size");
            }
            case 0x3: { // date: float64 seconds since 2001-01-01
                double secs = Double.longBitsToDouble(readUnsigned(d, p + 1, 8));
                return new Date(EPOCH_2001 + (long) (secs * 1000.0));
            }
            case 0x4: { // data
                int[] len = readLength(d, p, info);
                if (len[1] + len[0] > d.length) throw new IOException("data out of bounds");
                byte[] out = new byte[len[0]];
                System.arraycopy(d, len[1], out, 0, len[0]);
                return out;
            }
            case 0x5: { // ASCII string
                int[] len = readLength(d, p, info);
                if (len[1] + len[0] > d.length) throw new IOException("string out of bounds");
                return new String(d, len[1], len[0], StandardCharsets.US_ASCII);
            }
            case 0x6: { // UTF-16BE string
                int[] len = readLength(d, p, info); // number of UTF-16 code units
                int bytes = len[0] * 2;
                if (len[1] + bytes > d.length) throw new IOException("utf16 string out of bounds");
                return new String(d, len[1], bytes, StandardCharsets.UTF_16BE);
            }
            case 0x8: { // UID
                int len = info + 1;
                if (p + 1 + len > d.length) throw new IOException("uid out of bounds");
                return readUnsigned(d, p + 1, len);
            }
            case 0xA: { // array
                int[] len = readLength(d, p, info);
                int count = len[0];
                if (len[1] + (long) count * refSize > d.length) throw new IOException("array out of bounds");
                List<Object> list = new ArrayList<>(Math.min(count, 4096));
                for (int i = 0; i < count; i++) {
                    int ref = (int) readUnsigned(d, len[1] + i * refSize, refSize);
                    list.add(parseObject(d, offsets, ref, refSize, depth + 1));
                }
                return list;
            }
            case 0xD: { // dict
                int[] len = readLength(d, p, info);
                int count = len[0];
                if (len[1] + (long) count * 2 * refSize > d.length) throw new IOException("dict out of bounds");
                Map<String, Object> map = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    int kref = (int) readUnsigned(d, len[1] + i * refSize, refSize);
                    int vref = (int) readUnsigned(d, len[1] + (count + i) * refSize, refSize);
                    Object key = parseObject(d, offsets, kref, refSize, depth + 1);
                    Object val = parseObject(d, offsets, vref, refSize, depth + 1);
                    map.put(key == null ? "" : String.valueOf(key), val);
                }
                return map;
            }
            default:
                throw new IOException("unsupported plist marker 0x" + Integer.toHexString(marker));
        }
    }

    /** Returns {length, dataStart} for an object whose length may be inline or trailing. */
    private static int[] readLength(byte[] d, int p, int info) throws IOException {
        if (info != 0x0F) {
            return new int[]{info, p + 1};
        }
        int intMarker = d[p + 1] & 0xFF;
        if ((intMarker & 0xF0) != 0x10) throw new IOException("bad length marker");
        int lenBytes = 1 << (intMarker & 0x0F);
        long len = readUnsigned(d, p + 2, lenBytes);
        if (len < 0 || len > Integer.MAX_VALUE) throw new IOException("length too large");
        return new int[]{(int) len, p + 2 + lenBytes};
    }

    private static long readUnsigned(byte[] d, int off, int len) throws IOException {
        if (off < 0 || len < 0 || off + len > d.length) throw new IOException("read out of bounds");
        long v = 0;
        for (int i = 0; i < len; i++) {
            v = (v << 8) | (d[off + i] & 0xFFL);
        }
        return v;
    }

    // ---------------------------------------------------------------- writing

    public static byte[] write(Object value) {
        return new Writer().finish(value);
    }

    public static byte[] writeMap(Map<String, Object> map) {
        return write(map);
    }

    private static final class Writer {
        private final List<Object> objects = new ArrayList<>();
        private final IdentityHashMap<Object, Integer> seen = new IdentityHashMap<>();
        private final HashMap<String, Integer> stringIndex = new HashMap<>();

        /** Registers an object and, depth-first, everything it references. */
        private int collect(Object o) {
            if (o instanceof String) {
                Integer existing = stringIndex.get(o);
                if (existing != null) return existing;
                int idx = objects.size();
                objects.add(o);
                stringIndex.put((String) o, idx);
                return idx;
            }
            Integer already = seen.get(o);
            if (already != null) return already;
            int idx = objects.size();
            objects.add(o);
            seen.put(o, idx);
            if (o instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                    collect(String.valueOf(e.getKey()));
                    collect(e.getValue());
                }
            } else if (o instanceof List) {
                for (Object item : (List<?>) o) collect(item);
            } else if (o instanceof Object[]) {
                for (Object item : (Object[]) o) collect(item);
            }
            return idx;
        }

        byte[] finish(Object root) {
            int top = collect(root);
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            out.write(MAGIC, 0, MAGIC.length);

            int num = objects.size();
            int refSize = sizeFor(num);
            int[] offsets = new int[num];
            for (int i = 0; i < num; i++) {
                offsets[i] = out.size();
                writeObject(out, objects.get(i), refSize);
            }
            int offsetTable = out.size();
            int offsetSize = sizeFor(Math.max(offsetTable, 1));
            for (int i = 0; i < num; i++) {
                writeSized(out, offsets[i], offsetSize);
            }
            for (int i = 0; i < 6; i++) out.write(0);
            out.write(offsetSize);
            out.write(refSize);
            writeSized(out, num, 8);
            writeSized(out, top, 8);
            writeSized(out, offsetTable, 8);
            return out.toByteArray();
        }

        private void writeObject(ByteArrayOutputStream out, Object o, int refSize) {
            if (o == null) {
                out.write(0x00);
                return;
            }
            if (o instanceof Boolean) {
                out.write(((Boolean) o) ? 0x09 : 0x08);
                return;
            }
            if (o instanceof Integer) {
                writeInt(out, ((Integer) o).longValue());
                return;
            }
            if (o instanceof Long) {
                writeInt(out, (Long) o);
                return;
            }
            if (o instanceof Double || o instanceof Float) {
                out.write(0x23);
                writeSized(out, Double.doubleToLongBits(((Number) o).doubleValue()), 8);
                return;
            }
            if (o instanceof Date) {
                out.write(0x33);
                double secs = (((Date) o).getTime() - EPOCH_2001) / 1000.0;
                writeSized(out, Double.doubleToLongBits(secs), 8);
                return;
            }
            if (o instanceof byte[]) {
                byte[] b = (byte[]) o;
                writeMarker(out, 0x40, b.length);
                out.write(b, 0, b.length);
                return;
            }
            if (o instanceof String) {
                String s = (String) o;
                if (isAscii(s)) {
                    writeMarker(out, 0x50, s.length());
                    byte[] b = s.getBytes(StandardCharsets.US_ASCII);
                    out.write(b, 0, b.length);
                } else {
                    writeMarker(out, 0x60, s.length());
                    byte[] b = s.getBytes(StandardCharsets.UTF_16BE);
                    out.write(b, 0, b.length);
                }
                return;
            }
            if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o;
                writeMarker(out, 0xD0, m.size());
                List<Integer> keys = new ArrayList<>();
                List<Integer> vals = new ArrayList<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    keys.add(collect(String.valueOf(e.getKey())));
                    vals.add(collect(e.getValue()));
                }
                for (Integer k : keys) writeSized(out, k, refSize);
                for (Integer v : vals) writeSized(out, v, refSize);
                return;
            }
            if (o instanceof List) {
                List<?> l = (List<?>) o;
                writeMarker(out, 0xA0, l.size());
                for (Object item : l) {
                    writeSized(out, collect(item), refSize);
                }
                return;
            }
            if (o instanceof Object[]) {
                writeObject(out, java.util.Arrays.asList((Object[]) o), refSize);
                return;
            }
            throw new IllegalArgumentException("cannot encode " + o.getClass() + " in a plist");
        }

        private static boolean isAscii(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) > 0x7F) return false;
            }
            return true;
        }

        private static void writeInt(ByteArrayOutputStream out, long v) {
            if (v >= -128 && v <= 127) {
                out.write(0x10);
                out.write((int) v);
            } else if (v >= -32768 && v <= 32767) {
                out.write(0x11);
                writeSized(out, v, 2);
            } else if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                out.write(0x12);
                writeSized(out, v, 4);
            } else {
                out.write(0x13);
                writeSized(out, v, 8);
            }
        }

        private static void writeMarker(ByteArrayOutputStream out, int base, int len) {
            if (len < 15) {
                out.write(base | len);
            } else {
                out.write(base | 0x0F);
                writeInt(out, len);
            }
        }

        private static void writeSized(ByteArrayOutputStream out, long value, int size) {
            for (int i = size - 1; i >= 0; i--) {
                out.write((int) ((value >>> (8 * i)) & 0xFF));
            }
        }

        private static int sizeFor(int n) {
            if (n <= 0xFF) return 1;
            if (n <= 0xFFFF) return 2;
            if (n <= 0xFFFFFF) return 3;
            return 4;
        }
    }
}
