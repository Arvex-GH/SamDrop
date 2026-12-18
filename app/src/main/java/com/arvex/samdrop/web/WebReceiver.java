package com.arvex.samdrop.web;

import com.arvex.samdrop.net.Http;
import com.arvex.samdrop.store.TransferStore;
import com.arvex.samdrop.util.Logs;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The pragmatic fallback: a tiny web receiver on the local network.
 *
 * <p>The AirDrop path needs the sender to discover us over Bonjour — which iOS only browses on its
 * own AWDL interface. When that fails, the same phone can open this page in Safari (or any browser)
 * and push photos over plain HTTP onto the Android device. One upload per request, raw body, so no
 * multipart parsing and no memory spikes.
 */
public final class WebReceiver {

    public interface Listener {
        void onFilesReceived(List<TransferStore.Transfer> transfers, String remote);
    }

    private final TransferStore store;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ServerSocket serverSocket;
    private volatile int port;

    public WebReceiver(TransferStore store, Listener listener) {
        this.store = store;
        this.listener = listener;
    }

    public int getPort() {
        return port;
    }

    public boolean isRunning() {
        return running.get();
    }

    public int start(int preferredPort) throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        int bound = preferredPort;
        for (int i = 0; i < 5; i++, bound = preferredPort + i) {
            try {
                socket.bind(new InetSocketAddress(bound), 8);
                break;
            } catch (IOException e) {
                if (i == 4) throw e;
            }
        }
        port = socket.getLocalPort();
        serverSocket = socket;
        running.set(true);
        Thread t = new Thread(this::loop, "samdrop-web");
        t.setDaemon(true);
        t.start();
        Logs.i("web", "fallback page on port " + port);
        return port;
    }

    public void stop() {
        running.set(false);
        ServerSocket s = serverSocket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void loop() {
        while (running.get()) {
            try {
                Socket client = serverSocket.accept();
                Thread t = new Thread(() -> handle(client), "samdrop-web-conn");
                t.setDaemon(true);
                t.start();
            } catch (SocketException e) {
                if (running.get()) Logs.i("web", "socket error: " + e.getMessage());
            } catch (IOException e) {
                Logs.i("web", "accept failed: " + e.getMessage());
            }
        }
    }

    private void handle(Socket client) {
        String remote = client.getInetAddress() == null ? "?" : client.getInetAddress().getHostAddress();
        try {
            client.setSoTimeout(30_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            Http.Request request = Http.readRequest(in);
            if (request == null) return;
            if ("GET".equals(request.method) && ("/".equals(request.path) || "/index.html".equals(request.path))) {
                byte[] page = page().getBytes(StandardCharsets.UTF_8);
                Http.writeResponse(out, 200, "text/html; charset=utf-8", page, true, null);
            } else if ("POST".equals(request.method) && request.path.startsWith("/upload")) {
                handleUpload(request, out);
            } else if ("GET".equals(request.method) && "/health".equals(request.path)) {
                Http.writeResponse(out, 200, "text/plain", "ok".getBytes(StandardCharsets.US_ASCII), true, null);
            } else {
                Http.writeResponse(out, 400, "text/plain", new byte[0], true, null);
            }
        } catch (IOException e) {
            Logs.i("web", "connection " + remote + ": " + e.getMessage());
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleUpload(Http.Request request, OutputStream out) throws IOException {
        String encoded = request.header("x-samdrop-filename");
        String name = encoded == null ? "upload-" + System.currentTimeMillis() + ".bin"
                : URLDecoder.decode(encoded, "UTF-8");
        File target = store.newIncomingFile(TransferStore.sanitizeName(name));
        long written = 0;
        try (InputStream body = request.body();
             OutputStream fileOut = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = body.read(buf)) > 0) {
                fileOut.write(buf, 0, n);
                written += n;
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            Logs.i("web", "upload failed: " + e.getMessage());
            Http.writeResponse(out, 400, "text/plain", new byte[0], true, null);
            return;
        }
        TransferStore.Transfer t = store.register(target, "browser");
        List<TransferStore.Transfer> one = new ArrayList<>();
        one.add(t);
        Logs.i("web", "received " + t.name + " (" + written + " bytes)");
        Http.writeResponse(out, 200, "application/json",
                ("{\"ok\":true,\"name\":\"" + t.name.replace("\"", "") + "\",\"size\":" + written + "}")
                        .getBytes(StandardCharsets.UTF_8), true, null);
        listener.onFilesReceived(one, "browser");
    }

    private String page() {
        return "<!doctype html><html><head><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1,viewport-fit=cover'>"
                + "<title>SamDrop</title><style>"
                + ":root{color-scheme:dark}"
                + "body{margin:0;min-height:100vh;background:radial-gradient(120% 80% at 50% 0%,#10203a,#05070b 70%);"
                + "font-family:-apple-system,BlinkMacSystemFont,'SF Pro Text',system-ui,sans-serif;color:#f2f4f8;"
                + "display:flex;align-items:center;justify-content:center;padding:24px}"
                + ".wrap{width:100%;max-width:520px}"
                + "h1{font-size:30px;letter-spacing:-.5px;margin:0 0 6px}"
                + "p.sub{color:#9aa4b2;margin:0 0 22px;font-size:15px}"
                + ".card{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.10);border-radius:22px;"
                + "padding:22px;backdrop-filter:blur(18px)}"
                + "#drop{border:2px dashed rgba(255,255,255,.22);border-radius:18px;padding:34px 18px;text-align:center;"
                + "transition:.2s;cursor:pointer}"
                + "#drop.hot{border-color:#0a84ff;background:rgba(10,132,255,.12)}"
                + "button{appearance:none;border:0;border-radius:14px;background:#0a84ff;color:#fff;font-size:17px;"
                + "font-weight:600;padding:14px 20px;width:100%;margin-top:16px}"
                + "ul{list-style:none;padding:0;margin:16px 0 0;font-size:14px}"
                + "li{display:flex;justify-content:space-between;padding:10px 12px;border-radius:12px;"
                + "background:rgba(255,255,255,.05);margin-bottom:8px}"
                + ".ok{color:#30d158}.err{color:#ff453a}"
                + "</style></head><body><div class=wrap>"
                + "<h1>SamDrop</h1><p class=sub>Send photos or files straight to this Android phone.</p>"
                + "<div class=card><div id=drop><div style='font-size:38px'>&#128228;</div>"
                + "<div style='margin-top:10px;font-weight:600'>Tap to choose files</div>"
                + "<div style='color:#9aa4b2;font-size:13px;margin-top:6px'>or drag them here</div></div>"
                + "<input id=picker type=file multiple hidden>"
                + "<ul id=list></ul></div></div><script>"
                + "const picker=document.getElementById('picker'),drop=document.getElementById('drop'),"
                + "list=document.getElementById('list');"
                + "drop.onclick=()=>picker.click();"
                + "picker.onchange=()=>send([...picker.files]);"
                + "drop.ondragover=e=>{e.preventDefault();drop.classList.add('hot')};"
                + "drop.ondragleave=()=>drop.classList.remove('hot');"
                + "drop.ondrop=e=>{e.preventDefault();drop.classList.remove('hot');send([...e.dataTransfer.files])};"
                + "async function send(files){for(const f of files){"
                + "const li=document.createElement('li');li.innerHTML='<span>'+f.name+'</span><span>sending…</span>';"
                + "list.prepend(li);try{const r=await fetch('/upload',{method:'POST',"
                + "headers:{'X-SamDrop-Filename':encodeURIComponent(f.name),'Content-Type':'application/octet-stream'},"
                + "body:f});li.lastChild.textContent=r.ok?'saved':'failed';"
                + "li.lastChild.className=r.ok?'ok':'err';}catch(err){li.lastChild.textContent='failed';"
                + "li.lastChild.className='err';}}}"
                + "</script></body></html>";
    }
}
