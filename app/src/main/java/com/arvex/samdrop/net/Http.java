package com.arvex.samdrop.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Just enough HTTP/1.1 to speak AirDrop: request parsing, chunked bodies, response writing. */
public final class Http {

    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADERS = 100;

    private Http() {
    }

    public static final class Request {
        public final String method;
        public final String path;
        public final String version;
        public final Map<String, String> headers;
        private final InputStream in;

        Request(String method, String path, String version, Map<String, String> headers, InputStream in) {
            this.method = method;
            this.path = path;
            this.version = version;
            this.headers = headers;
            this.in = in;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }

        public long contentLength() {
            String v = header("content-length");
            if (v == null) return -1;
            try {
                return Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        public boolean isChunked() {
            String te = header("transfer-encoding");
            return te != null && te.toLowerCase(Locale.US).contains("chunked");
        }

        /** Body stream: chunked or fixed-length, whichever the peer announced. */
        public InputStream body() throws IOException {
            if (isChunked()) {
                return new ChunkedInputStream(in);
            }
            long len = contentLength();
            if (len < 0) return new FixedLengthInputStream(in, 0);
            return new FixedLengthInputStream(in, len);
        }

        public byte[] readBody(int maxBytes) throws IOException {
            InputStream body = body();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) > 0) {
                if (out.size() + n > maxBytes) throw new IOException("request body too large");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Returns null on a clean end of stream (no request pending). */
    public static Request readRequest(InputStream in) throws IOException {
        String line = readLine(in, true);
        if (line == null) return null;
        while (line.isEmpty()) { // tolerate stray CRLF between requests
            line = readLine(in, false);
            if (line == null) return null;
        }
        String[] parts = line.split(" ");
        if (parts.length < 3) throw new IOException("bad request line: " + line);
        Map<String, String> headers = new LinkedHashMap<>();
        int count = 0;
        while (true) {
            String h = readLine(in, false);
            if (h == null) throw new EOFException("truncated headers");
            if (h.isEmpty()) break;
            int colon = h.indexOf(':');
            if (colon <= 0) continue;
            headers.put(h.substring(0, colon).trim().toLowerCase(Locale.US), h.substring(colon + 1).trim());
            if (++count > MAX_HEADERS) throw new IOException("too many headers");
        }
        return new Request(parts[0], parts[1], parts[2], headers, in);
    }

    private static String readLine(InputStream in, boolean allowEof) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        while (true) {
            int c = in.read();
            if (c < 0) {
                if (allowEof && buf.size() == 0) return null;
                throw new EOFException("truncated line");
            }
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
            if (buf.size() > MAX_LINE) throw new IOException("line too long");
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    public static void writeResponse(OutputStream out, int status, String contentType, byte[] body,
                                     boolean close, Map<String, String> extraHeaders) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        sb.append("Connection: ").append(close ? "close" : "keep-alive").append("\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null && body.length > 0) out.write(body);
        out.flush();
    }

    public static void writeContinue(OutputStream out) throws IOException {
        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 100: return "Continue";
            case 200: return "OK";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 406: return "Not Acceptable";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    private static final class FixedLengthInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        FixedLengthInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int c = in.read();
            if (c < 0) throw new EOFException("truncated body");
            remaining--;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n < 0) throw new EOFException("truncated body");
            remaining -= n;
            return n;
        }

        @Override
        public int available() {
            return (int) Math.min(Integer.MAX_VALUE, remaining);
        }
    }

    /** Tolerant chunked decoder (peers occasionally omit the trailing CRLF). */
    public static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long chunkRemaining;
        private boolean finished;

        public ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (finished) return -1;
            if (chunkRemaining == 0) {
                if (!nextChunk()) return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, chunkRemaining));
            if (n < 0) throw new EOFException("truncated chunk");
            chunkRemaining -= n;
            if (chunkRemaining == 0) {
                // consume CRLF (best effort)
                int c = in.read();
                if (c == '\r') in.read();
            }
            return n;
        }

        private boolean nextChunk() throws IOException {
            String line = readLine(in, false);
            while (line != null && line.isEmpty()) line = readLine(in, false);
            if (line == null) {
                finished = true;
                return false;
            }
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            long size;
            try {
                size = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size: " + line);
            }
            if (size <= 0) {
                // trailers
                String t;
                do {
                    t = readLine(in, true);
                } while (t != null && !t.isEmpty());
                finished = true;
                return false;
            }
            chunkRemaining = size;
            return true;
        }
    }
}
