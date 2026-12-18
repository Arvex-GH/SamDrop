package com.arvex.samdrop.proto;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * Sniffs and decodes an AirDrop {@code /Upload} body.
 *
 * <p>Three encodings show up in the wild:
 * <ul>
 *   <li>plain {@code application/x-cpio} – the archive straight off the wire (OpenDrop era),</li>
 *   <li>gzip – when the receiver does not advertise DVZip support,</li>
 *   <li>DVZip – Apple's chunked container: a 4-byte big-endian chunk length followed by that many
 *       bytes of zlib/deflate data, repeated until end of stream.</li>
 * </ul>
 * Detection is done on the first bytes so that all three are handled without buffering the body.
 */
public final class UploadStream extends FilterInputStream {

    private UploadStream(InputStream in) {
        super(in);
    }

    public static InputStream open(PushbackInputStream raw) throws IOException {
        byte[] head = new byte[6];
        int read = 0;
        while (read < head.length) {
            int n = raw.read(head, read, head.length - read);
            if (n < 0) break;
            read += n;
        }
        if (read > 0) raw.unread(head, 0, read);

        if (read >= 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B) {
            return new GZIPInputStream(raw, 64 * 1024);
        }
        if (read >= 6 && head[0] == '0' && head[1] == '7' && head[2] == '0' && head[3] == '7'
                && head[4] == '0' && head[5] == '1') {
            return raw; // plain newc cpio
        }
        return new DvZipInputStream(raw);
    }

    /** Apple DVZip: [uint32be chunkLen][deflate chunk]... */
    static final class DvZipInputStream extends InputStream {
        private static final int MAX_CHUNK = 16 * 1024 * 1024;

        private final InputStream in;
        private final Inflater inflater = new Inflater();
        private byte[] chunk = new byte[0];
        private int chunkPos;
        private boolean eof;
        private boolean rawDeflate;
        private boolean started;

        DvZipInputStream(InputStream in) {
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
            if (len == 0) return 0;
            while (true) {
                if (inflater.finished() || !inflater.needsInput()) {
                    if (!inflater.finished()) {
                        int n;
                        try {
                            n = inflater.inflate(b, off, len);
                        } catch (java.util.zip.DataFormatException e) {
                            if (!rawDeflate) {
                                // Retry the current chunk assuming raw deflate.
                                rawDeflate = true;
                                inflater.reset();
                                inflater.setInput(chunk, 0, chunkPos);
                                continue;
                            }
                            throw new IOException("corrupt DVZip chunk: " + e.getMessage(), e);
                        }
                        if (n > 0) return n;
                        if (inflater.finished()) {
                            loadNextChunk();
                            continue;
                        }
                        if (inflater.needsDictionary()) {
                            throw new IOException("DVZip chunk needs a dictionary");
                        }
                    }
                }
                if (inflater.needsInput()) {
                    if (eof) return -1;
                    if (!loadNextChunk()) return -1;
                    continue;
                }
                if (inflater.finished()) {
                    if (!loadNextChunk()) return -1;
                    continue;
                }
                return -1;
            }
        }

        /** Loads one chunk into the inflater; returns false at end of stream. */
        private boolean loadNextChunk() throws IOException {
            if (eof) return false;
            byte[] lenBuf = new byte[4];
            int read = 0;
            while (read < 4) {
                int n = in.read(lenBuf, read, 4 - read);
                if (n < 0) {
                    if (read == 0) {
                        eof = true;
                        return false;
                    }
                    throw new EOFException("truncated DVZip chunk header");
                }
                read += n;
            }
            long len = ((lenBuf[0] & 0xFFL) << 24) | ((lenBuf[1] & 0xFFL) << 16)
                    | ((lenBuf[2] & 0xFFL) << 8) | (lenBuf[3] & 0xFFL);
            if (len == 0) {
                eof = true;
                return false;
            }
            if (len > MAX_CHUNK) {
                throw new IOException("DVZip chunk too large: " + len);
            }
            if (chunk.length < len) {
                chunk = new byte[(int) len];
            }
            int got = 0;
            while (got < len) {
                int n = in.read(chunk, got, (int) len - got);
                if (n < 0) throw new EOFException("truncated DVZip chunk");
                got += n;
            }
            chunkPos = (int) len;
            inflater.reset();
            if (!started) {
                started = true;
            }
            inflater.setInput(chunk, 0, (int) len);
            return true;
        }

        @Override
        public void close() throws IOException {
            inflater.end();
            in.close();
        }
    }
}
