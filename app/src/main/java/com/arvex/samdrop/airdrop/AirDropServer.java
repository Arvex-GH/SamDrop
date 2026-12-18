package com.arvex.samdrop.airdrop;

import com.arvex.samdrop.net.Http;
import com.arvex.samdrop.proto.SelfSignedCert;
import com.arvex.samdrop.util.Logs;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * The TLS listener on port 8770 that an AirDrop sender dials into.
 *
 * <p>Each accepted socket speaks HTTP/1.1 with keep-alive, exactly like {@code sharingd}: a
 * connection can carry {@code /Discover}, then {@code /Ask}, then {@code /Upload}. Requests are
 * handed to a {@link Handler} which owns the protocol semantics.
 */
public final class AirDropServer {

    public interface Handler {
        void onRequest(String path, Http.Request request, OutputStream out, Connection connection) throws IOException;
    }

    public static final class Connection {
        public final String remote;
        public volatile boolean accepted;
        public volatile boolean uploaded;

        Connection(String remote) {
            this.remote = remote;
        }
    }

    private static final int MAX_CONNECTIONS = 8;

    private final Handler handler;
    private final Identity identity;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "samdrop-conn");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile SSLServerSocket serverSocket;
    private volatile int port;

    public AirDropServer(Identity identity, Handler handler) {
        this.identity = identity;
        this.handler = handler;
    }

    public int getPort() {
        return port;
    }

    public boolean isRunning() {
        return running.get();
    }

    /** Binds the first free port starting at {@code preferredPort}. */
    public int start(int preferredPort) throws Exception {
        SSLContext context = buildContext();
        SSLServerSocket socket = null;
        int bound = preferredPort;
        for (int attempt = 0; attempt < 5 && socket == null; attempt++, bound = preferredPort + attempt) {
            try {
                SSLServerSocket candidate = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
                candidate.setReuseAddress(true);
                try {
                    candidate.bind(new InetSocketAddress(InetAddress.getByName("::"), bound), 16);
                } catch (IOException ipv6Failure) {
                    candidate.close();
                    candidate = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
                    candidate.setReuseAddress(true);
                    candidate.bind(new InetSocketAddress(bound), 16);
                }
                candidate.setNeedClientAuth(false);
                candidate.setWantClientAuth(false);
                try {
                    List<String> protocols = new ArrayList<>();
                    for (String p : candidate.getSupportedProtocols()) {
                        if ("TLSv1.2".equals(p) || "TLSv1.3".equals(p)) protocols.add(p);
                    }
                    if (!protocols.isEmpty()) candidate.setEnabledProtocols(protocols.toArray(new String[0]));
                } catch (RuntimeException ignored) {
                    // keep platform defaults
                }
                socket = candidate;
            } catch (IOException e) {
                Logs.i("server", "port " + bound + " unavailable: " + e.getMessage());
            }
        }
        if (socket == null) {
            throw new IOException("could not bind a port for the AirDrop listener");
        }
        this.serverSocket = socket;
        this.port = socket.getLocalPort();
        running.set(true);
        Thread acceptor = new Thread(this::acceptLoop, "samdrop-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Logs.i("server", "TLS listener up on port " + port);
        return port;
    }

    public void stop() {
        running.set(false);
        SSLServerSocket s = serverSocket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        pool.shutdownNow();
        try {
            pool.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Logs.i("server", "listener stopped");
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                SSLSocket socket = (SSLSocket) serverSocket.accept();
                if (pool.isShutdown()) {
                    socket.close();
                    break;
                }
                pool.execute(() -> serve(socket));
            } catch (IOException e) {
                if (running.get()) Logs.i("server", "accept failed: " + e.getMessage());
            } catch (RuntimeException e) {
                Logs.i("server", "accept error: " + e);
            }
        }
    }

    private void serve(SSLSocket socket) {
        String remote = socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress();
        Connection connection = new Connection(remote);
        try {
            socket.setSoTimeout(120_000);
            socket.startHandshake();
            Logs.i("tls", "handshake from " + remote + " (" + socket.getSession().getProtocol() + ")");
            InputStream in = new BufferedInputStream(socket.getInputStream(), 32 * 1024);
            OutputStream out = socket.getOutputStream();
            for (int i = 0; i < 4 && running.get(); i++) {
                Http.Request request = Http.readRequest(in);
                if (request == null) break;
                Logs.i("http", request.method + " " + request.path + " from " + remote
                        + " (" + request.contentLength() + " bytes)");
                String expect = request.header("expect");
                if (expect != null && expect.toLowerCase().contains("100-continue")) {
                    Http.writeContinue(out);
                }
                handler.onRequest(request.path, request, out, connection);
                String conn = request.header("connection");
                if (conn != null && conn.toLowerCase().contains("close")) break;
            }
        } catch (javax.net.ssl.SSLException e) {
            // Peers probe, browsers connect, iOS retries. Not an error worth alarming the user.
            Logs.i("tls", "handshake from " + remote + " failed: " + e.getMessage());
        } catch (IOException e) {
            Logs.i("tls", "connection " + remote + " ended: " + e.getMessage());
        } catch (RuntimeException e) {
            Logs.i("tls", "connection " + remote + " crashed: " + e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private SSLContext buildContext() throws Exception {
        SelfSignedCert.Identity id = SelfSignedCert.generate(identity.displayName, "AirDrop");
        X509Certificate cert = id.certificate;
        // A fixed, non-empty in-memory password: some Android PKCS12 providers reject empty ones.
        char[] password = "samdrop-airdrop-key".toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, password);
        keyStore.setKeyEntry("airdrop", id.privateKey, password, new java.security.cert.Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        Logs.i("server", "certificate CN=" + cert.getSubjectDN().getName().replaceAll(".*CN=([^,]+).*", "$1")
                + " (SHA-256 " + cert.getSerialNumber().toString(16).substring(0, 8) + ")");
        return context;
    }
}
