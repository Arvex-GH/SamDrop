package com.arvex.samdrop.airdrop;

import com.arvex.samdrop.net.Http;
import com.arvex.samdrop.plist.BinaryPlist;
import com.arvex.samdrop.proto.Cpio;
import com.arvex.samdrop.proto.UploadStream;
import com.arvex.samdrop.util.Logs;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AirDrop protocol semantics for a receive-only peer.
 *
 * <pre>
 *   /Discover  -> 200 + {ReceiverComputerName, ReceiverModelName, ReceiverMediaCapabilities}
 *   /Ask       -> consent (blocks the request), then 200 or 403
 *   /Upload    -> decode cpio/gzip/DVZip, extract files, 200
 * </pre>
 *
 * <p>Side effects are delegated to an {@link Environment} so the protocol can run unchanged in
 * tests (temp directory, auto-consent) and on the device (MediaStore, notification prompt).
 */
public final class AirDropEndpoint implements AirDropServer.Handler {

    /** Everything the endpoint needs from the outside world. */
    public interface Environment {
        File newIncomingFile(String suggestedName) throws IOException;

        File incomingDir();

        /** Called once per extracted file, after its bytes are fully on disk. */
        void onFileStored(File file, String remote);

        /** Blocks until the user answers (or the prompt times out). */
        boolean requestConsent(String senderName, String senderModel, List<String> fileNames);
    }

    public interface Events {
        void onTransferReceived(List<File> files, String remote);

        void onLog(String message);
    }

    private static final int MAX_PLIST = 4 * 1024 * 1024;
    private static final long PROMPT_TIMEOUT_MS = 90_000;

    private final Identity identity;
    private final Environment environment;
    private final Events events;
    private final String receiverMediaCapabilities;

    public AirDropEndpoint(Identity identity, Environment environment, Events events) {
        this.identity = identity;
        this.environment = environment;
        this.events = events;
        // Deliberately advertise no codecs/containers: senders then fall back to the most
        // universally readable format (JPEG instead of HEIF, H.264 instead of HEVC).
        this.receiverMediaCapabilities = "{\"Version\":1}";
    }

    @Override
    public void onRequest(String path, Http.Request request, OutputStream out, AirDropServer.Connection connection)
            throws IOException {
        String route = path == null ? "" : path;
        int q = route.indexOf('?');
        if (q >= 0) route = route.substring(0, q);
        try {
            switch (route) {
                case "/Discover":
                    handleDiscover(request, out);
                    break;
                case "/Ask":
                    handleAsk(request, out, connection);
                    break;
                case "/Upload":
                    handleUpload(request, out, connection);
                    break;
                case "/Hello":
                case "/Exchange":
                case "/SharedIdentity":
                    answerAck(out);
                    break;
                default:
                    Logs.i("proto", "unsupported path " + route);
                    Http.writeResponse(out, 400, "text/plain", new byte[0], false, null);
                    break;
            }
        } catch (RuntimeException e) {
            Logs.i("proto", "handler error on " + route + ": " + e);
            Http.writeResponse(out, 500, "text/plain", new byte[0], true, null);
        }
    }

    // ------------------------------------------------------------- /Discover

    private void handleDiscover(Http.Request request, OutputStream out) throws IOException {
        String sender = "unknown sender";
        try {
            byte[] body = request.readBody(MAX_PLIST);
            if (body.length > 0) {
                Map<String, Object> plist = BinaryPlist.readMap(body);
                sender = describeSender(plist);
                Logs.i("discover", "sender: " + sender);
            }
        } catch (IOException e) {
            Logs.i("discover", "unreadable Discover body: " + e.getMessage());
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ReceiverComputerName", identity.displayName);
        response.put("ReceiverModelName", identity.modelName);
        response.put("ReceiverMediaCapabilities", receiverMediaCapabilities.getBytes(StandardCharsets.UTF_8));
        Http.writeResponse(out, 200, "application/octet-stream", BinaryPlist.writeMap(response), false, null);
        events.onLog("Discovered by " + sender);
    }

    // ------------------------------------------------------------------ /Ask

    private void handleAsk(Http.Request request, OutputStream out, AirDropServer.Connection connection)
            throws IOException {
        Map<String, Object> plist = new LinkedHashMap<>();
        byte[] body = request.readBody(MAX_PLIST);
        try {
            if (body.length > 0) plist = BinaryPlist.readMap(body);
        } catch (IOException e) {
            Logs.i("ask", "unreadable Ask body: " + e.getMessage());
        }
        String senderName = firstString(plist, "SenderComputerName", "SenderName", "ComputerName");
        if (senderName == null) senderName = "iPhone";
        String senderModel = firstString(plist, "SenderModelName", "ModelName");
        List<String> files = fileNames(plist);
        Logs.i("ask", "consent requested by " + senderName + " for " + files.size() + " file(s) " + files);

        boolean accepted = environment.requestConsent(senderName, senderModel, files);
        if (!accepted) {
            Logs.i("ask", "declined / timed out");
            Http.writeResponse(out, 403, "application/octet-stream", new byte[0], false, null);
            events.onLog("Declined transfer from " + senderName);
            return;
        }
        connection.accepted = true;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ReceiverComputerName", identity.displayName);
        response.put("ReceiverModelName", identity.modelName);
        Http.writeResponse(out, 200, "application/octet-stream", BinaryPlist.writeMap(response), false, null);
        events.onLog("Accepted transfer from " + senderName);
    }

    // --------------------------------------------------------------- /Upload

    private void handleUpload(Http.Request request, OutputStream out, AirDropServer.Connection connection)
            throws IOException {
        String contentType = request.header("content-type");
        Logs.i("upload", "incoming body: type=" + contentType + " chunked=" + request.isChunked()
                + " length=" + request.contentLength() + (connection.accepted ? " (after Ask)" : " (unsolicited)"));
        if (!connection.accepted) {
            events.onLog("Upload without Ask — accepting anyway");
        }

        List<File> received = new ArrayList<>();
        InputStream decoded = UploadStream.open(new PushbackInputStream(request.body(), 16));

        Cpio.Sink sink = new Cpio.Sink() {
            @Override
            public OutputStream openFile(String name, long declaredSize) throws IOException {
                File target = environment.newIncomingFile(name);
                File parent = target.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                    throw new IOException("cannot create incoming directory");
                }
                received.add(target);
                Logs.i("upload", "receiving " + target.getName() + " (" + declaredSize + " bytes)");
                return new BufferedOutputStream(new FileOutputStream(target), 64 * 1024);
            }

            @Override
            public void makeDirectory(String name) {
                File dir = new File(environment.incomingDir(), name);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
        };

        try {
            Cpio.read(decoded, sink);
        } catch (IOException e) {
            Logs.i("upload", "decode failed: " + e.getMessage());
            events.onLog("Upload failed: " + e.getMessage());
            for (File f : received) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            Http.writeResponse(out, 400, "text/plain", new byte[0], true, null);
            return;
        }

        List<File> stored = new ArrayList<>();
        for (File f : received) {
            if (f.length() > 0) {
                environment.onFileStored(f, connection.remote);
                stored.add(f);
            } else {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        Logs.i("upload", "stored " + stored.size() + " file(s)");
        Http.writeResponse(out, 200, "text/plain", new byte[0], true, null);
        events.onTransferReceived(stored, connection.remote);
    }

    private void answerAck(OutputStream out) throws IOException {
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("ReceiverComputerName", identity.displayName);
        ack.put("ReceiverModelName", identity.modelName);
        Http.writeResponse(out, 200, "application/octet-stream", BinaryPlist.writeMap(ack), false, null);
    }

    // --------------------------------------------------------------- helpers

    private static String describeSender(Map<String, Object> plist) {
        String name = firstString(plist, "SenderComputerName", "SenderName", "ComputerName");
        String model = firstString(plist, "SenderModelName", "ModelName");
        if (name == null && model == null) return "unknown sender";
        return (name == null ? "unnamed" : name) + (model == null ? "" : " (" + model + ")");
    }

    private static String firstString(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object v = map.get(key);
            if (v instanceof String && !((String) v).isEmpty()) return (String) v;
        }
        return null;
    }

    private static List<String> fileNames(Map<String, Object> plist) {
        List<String> names = new ArrayList<>();
        Object files = plist.get("Files");
        if (files instanceof List) {
            for (Object item : (List<?>) files) {
                if (item instanceof Map) {
                    Object n = ((Map<?, ?>) item).get("FileName");
                    if (n instanceof String && !((String) n).isEmpty()) names.add((String) n);
                } else if (item instanceof String) {
                    names.add((String) item);
                }
            }
        }
        Object items = plist.get("Items");
        if (names.isEmpty() && items instanceof List) {
            for (Object item : (List<?>) items) {
                if (item instanceof Map) {
                    Object n = ((Map<?, ?>) item).get("FileName");
                    if (n instanceof String) names.add((String) n);
                }
            }
        }
        return names;
    }

    public static long promptTimeoutMs() {
        return PROMPT_TIMEOUT_MS;
    }

    /** TXT flags value, for display/debugging. */
    public static String flags() {
        return Integer.toHexString(0x3FB & ~0x02).toUpperCase(Locale.US);
    }
}
