import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

import com.arvex.samdrop.plist.BinaryPlist;
import com.arvex.samdrop.proto.Cpio;
import com.arvex.samdrop.proto.SelfSignedCert;
import com.arvex.samdrop.proto.UploadStream;

/**
 * Desktop tests for the binary formats. Run through tools/test-protocol.sh.
 */
public final class ProtocolTests {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        File dir = args.length > 0 ? new File(args[0]) : new File("/tmp");

        testPlistRoundTrip();
        testPlistReadsPythonFixtures(dir);
        testPlistForAirDropResponse(dir);
        testCpioExtraction();
        testCpioRejectsTraversal();
        testGzipUpload();
        testDvZipUpload();
        testCertificate();

        System.out.println();
        System.out.println(failures == 0
                ? "OK — " + checks + " checks passed"
                : "FAILED — " + failures + " of " + checks + " checks");
        if (failures != 0) System.exit(1);
    }

    // ------------------------------------------------------------------ plist

    private static void testPlistRoundTrip() throws Exception {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("Name", "iPhone");
        source.put("Count", 42L);
        source.put("Big", 5_000_000_000L);
        source.put("Enabled", Boolean.TRUE);
        source.put("Blob", new byte[]{0, 1, 2, (byte) 0xFF});
        source.put("List", Arrays.asList("x", "y", "z"));
        source.put("Unicode", "Grüße 日本");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("Inner", Arrays.asList(1, 2, 3));
        source.put("Nested", nested);

        byte[] encoded = BinaryPlist.write(source);
        Map<String, Object> decoded = BinaryPlist.readMap(encoded);

        check("roundtrip name", "iPhone".equals(decoded.get("Name")));
        check("roundtrip int", Long.valueOf(42L).equals(decoded.get("Count")));
        check("roundtrip long", Long.valueOf(5_000_000_000L).equals(decoded.get("Big")));
        check("roundtrip bool", Boolean.TRUE.equals(decoded.get("Enabled")));
        check("roundtrip data", Arrays.equals(new byte[]{0, 1, 2, (byte) 0xFF}, (byte[]) decoded.get("Blob")));
        check("roundtrip array", Arrays.asList("x", "y", "z").equals(decoded.get("List")));
        check("roundtrip unicode", "Grüße 日本".equals(decoded.get("Unicode")));
        check("roundtrip nested", decoded.get("Nested") instanceof Map);
        check("header", new String(encoded, 0, 8, StandardCharsets.US_ASCII).equals("bplist00"));
    }

    @SuppressWarnings("unchecked")
    private static void testPlistReadsPythonFixtures(File dir) throws Exception {
        File discoverFile = new File(dir, "discover.plist");
        if (!discoverFile.exists()) {
            System.out.println("[skip] no fixtures in " + dir);
            return;
        }
        Map<String, Object> discover = BinaryPlist.readMap(Files.readAllBytes(discoverFile.toPath()));
        check("fixture sender", "Bens iPhone".equals(discover.get("SenderComputerName")));
        check("fixture model", "iPhone16,1".equals(discover.get("SenderModelName")));
        check("fixture int", Long.valueOf(0x2F).equals(discover.get("DeviceSupportFlags")));
        check("fixture bool-ish array", ((List<Object>) ((Map<String, Object>) ((Map<String, Object>)
                discover.get("Nested")).get("Deep")).get("Deeper")).size() == 5);
        check("fixture unicode", "Ünïcode — 名前".equals(discover.get("Unicode")));
        check("fixture data", discover.get("SenderRecordData") instanceof byte[]);
        List<Object> formats = (List<Object>) discover.get("SupportedFormats");
        check("fixture nested array", "public.jpeg".equals(formats.get(0)));

        Map<String, Object> ask = BinaryPlist.readMap(
                Files.readAllBytes(new File(dir, "ask.plist").toPath()));
        List<Object> files = (List<Object>) ask.get("Files");
        check("fixture ask files", files.size() == 2);
        Map<String, Object> first = (Map<String, Object>) files.get(0);
        check("fixture ask name", "IMG_4821.HEIC".equals(first.get("FileName")));
        check("fixture ask type", "public.heic".equals(first.get("FileType")));
    }

    private static void testPlistForAirDropResponse(File dir) throws Exception {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ReceiverComputerName", "iPhone");
        response.put("ReceiverModelName", "iPhone16,1");
        response.put("ReceiverMediaCapabilities", "{\"Version\":1}".getBytes(StandardCharsets.UTF_8));
        response.put("Version", 7L);
        response.put("Ok", Boolean.TRUE);
        response.put("Ratio", 0.25);
        response.put("List", Arrays.asList("a", "b", "c"));
        response.put("Unicode", "Grüße 日本");
        response.put("Blob", new byte[]{0x00, 0x01, 0x02, (byte) 0xFF});

        byte[] encoded = BinaryPlist.writeMap(response);
        try (FileOutputStream out = new FileOutputStream(new File(dir, "java-response.plist"))) {
            out.write(encoded);
        }
        Map<String, Object> back = BinaryPlist.readMap(encoded);
        check("response roundtrip", "iPhone".equals(back.get("ReceiverComputerName")));
        check("response bytes", Arrays.equals(new byte[]{0x00, 0x01, 0x02, (byte) 0xFF},
                (byte[]) back.get("Blob")));
        check("response double", Math.abs(((Double) back.get("Ratio")) - 0.25) < 1e-9);
    }

    // ------------------------------------------------------------------- cpio

    private static void testCpioExtraction() throws Exception {
        byte[] archive = buildCpio(new String[][]{
                {"photo.jpg", "JPEGDATA-0123456789"},
                {"notes.txt", "hello world"},
                {"Sub/nested.bin", "0123456789ABCDEF"},
        });
        final Map<String, ByteArrayOutputStream> collected = new LinkedHashMap<>();
        List<Cpio.Entry> entries = Cpio.read(new java.io.ByteArrayInputStream(archive), new Cpio.Sink() {
            @Override
            public OutputStream openFile(String name, long declaredSize) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                collected.put(name, out);
                return out;
            }

            @Override
            public void makeDirectory(String name) {
            }
        });
        check("cpio entry count", entries.size() == 3);
        check("cpio names", collected.keySet().toString().equals("[photo.jpg, notes.txt, Sub/nested.bin]"));
        check("cpio content", new String(collected.get("photo.jpg").toByteArray(), StandardCharsets.UTF_8)
                .equals("JPEGDATA-0123456789"));
        check("cpio nested content", new String(collected.get("Sub/nested.bin").toByteArray(),
                StandardCharsets.UTF_8).equals("0123456789ABCDEF"));
    }

    private static void testCpioRejectsTraversal() {
        check("sanitize absolute", Cpio.sanitize("/etc/passwd").equals("etc/passwd"));
        check("sanitize traversal", Cpio.sanitize("../../data/local/tmp/x") == null);
        check("sanitize dotfiles", Cpio.sanitize("./.hidden").equals(".hidden"));
        check("sanitize empty", Cpio.sanitize(".") == null);
        check("sanitize backslash", Cpio.sanitize("..\\..\\x") == null);
    }

    // ------------------------------------------------------------ compression

    private static void testGzipUpload() throws Exception {
        byte[] cpio = buildCpio(new String[][]{{"g.txt", "gzip path"}});
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(compressed)) {
            gz.write(cpio);
        }
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        try (InputStream in = UploadStream.open(
                new PushbackInputStream(new java.io.ByteArrayInputStream(compressed.toByteArray()), 16))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) decoded.write(buf, 0, n);
        }
        check("gzip decoded equals archive", Arrays.equals(cpio, decoded.toByteArray()));
    }

    private static void testDvZipUpload() throws Exception {
        byte[] first = "chunk-one-".getBytes(StandardCharsets.UTF_8);
        byte[] second = repeat("second-chunk-data-", 400).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        for (byte[] chunk : new byte[][]{first, second}) {
            byte[] compressed = deflate(chunk);
            framed.write(new byte[]{
                    (byte) (compressed.length >>> 24), (byte) (compressed.length >>> 16),
                    (byte) (compressed.length >>> 8), (byte) compressed.length});
            framed.write(compressed);
        }
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        try (InputStream in = UploadStream.open(
                new PushbackInputStream(new java.io.ByteArrayInputStream(framed.toByteArray()), 16))) {
            byte[] buf = new byte[128];
            int n;
            while ((n = in.read(buf)) > 0) decoded.write(buf, 0, n);
        }
        byte[] expected = (new String(first, StandardCharsets.UTF_8)
                + new String(second, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        check("dvzip decoded", Arrays.equals(expected, decoded.toByteArray()));
    }

    // ------------------------------------------------------------- certificate

    private static void testCertificate() throws Exception {
        SelfSignedCert.Identity id = SelfSignedCert.generate("iPhone", "AirDrop");
        X509Certificate cert = id.certificate;
        cert.checkValidity();
        check("cert subject", cert.getSubjectX500Principal().getName().contains("CN=iPhone"));
        check("cert issuer", cert.getIssuerX500Principal().getName().contains("O=Apple Inc."));
        check("cert self-signed", cert.getSubjectX500Principal().equals(cert.getIssuerX500Principal()));
        cert.verify(cert.getPublicKey());
        check("cert signature verifies", true);
        check("cert key size", ((java.security.interfaces.RSAPublicKey) cert.getPublicKey()).getModulus().bitLength() >= 2048);
        check("cert key usable", id.privateKey.getAlgorithm().equals("RSA"));
        byte[] der = cert.getEncoded();
        check("cert parses as DER again", java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(der)) != null);
        check("cert carries Apple AirDrop OID", contains(der, new byte[]{
                0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x63, 0x64, 0x06, 0x01, 0x13}));
    }

    // ------------------------------------------------------------------ utils

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static byte[] deflate(byte[] data) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false); // zlib wrapper
        deflater.setInput(data);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            out.write(buf, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) sb.append(s);
        return sb.toString();
    }

    private static byte[] buildCpio(String[][] files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int ino = 1;
        for (String[] file : files) {
            byte[] name = file[0].getBytes(StandardCharsets.UTF_8);
            byte[] data = file[1].getBytes(StandardCharsets.UTF_8);
            writeHeader(out, ino++, name.length + 1, data.length, 0100644);
            out.write(name);
            out.write(0);
            padName(out, name.length + 1);
            out.write(data);
            padData(out, data.length);
        }
        byte[] trailer = "TRAILER!!!".getBytes(StandardCharsets.US_ASCII);
        writeHeader(out, 0, trailer.length + 1, 0, 0);
        out.write(trailer);
        out.write(0);
        padName(out, trailer.length + 1);
        return out.toByteArray();
    }

    private static void writeHeader(ByteArrayOutputStream out, int ino, int nameSize, int fileSize, int mode)
            throws IOException {
        String header = "070701"
                + String.format("%08x", ino)
                + String.format("%08x", mode)
                + "00000000" // uid
                + "00000000" // gid
                + "00000001" // nlink
                + "00000000" // mtime
                + String.format("%08x", fileSize)
                + "00000000" // devmajor
                + "00000000" // devminor
                + "00000000" // rdevmajor
                + "00000000" // rdevminor
                + String.format("%08x", nameSize)
                + "00000000"; // check
        if (header.length() != 110) throw new IOException("bad header length " + header.length());
        out.write(header.getBytes(StandardCharsets.US_ASCII));
    }

    /** newc pads the pathname so that header (110 bytes) + name is 4-byte aligned. */
    private static void padName(ByteArrayOutputStream out, int nameSize) {
        int rem = (110 + nameSize) % 4;
        for (int i = 0; i < (4 - rem) % 4; i++) out.write(0);
    }

    private static void padData(ByteArrayOutputStream out, int size) {
        int rem = size % 4;
        for (int i = 0; i < (4 - rem) % 4; i++) out.write(0);
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
