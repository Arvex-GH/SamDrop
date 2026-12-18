package com.arvex.samdrop.service;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import com.arvex.samdrop.App;
import com.arvex.samdrop.MainActivity;
import com.arvex.samdrop.Prefs;
import com.arvex.samdrop.R;
import com.arvex.samdrop.airdrop.AirDropEndpoint;
import com.arvex.samdrop.airdrop.AirDropServer;
import com.arvex.samdrop.airdrop.Identity;
import com.arvex.samdrop.airdrop.MdnsAdvertiser;
import com.arvex.samdrop.airdrop.Prompts;
import com.arvex.samdrop.store.TransferStore;
import com.arvex.samdrop.util.Logs;
import com.arvex.samdrop.web.WebReceiver;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Process-wide receiver state. The foreground service owns the lifetime, the activity observes it.
 */
public final class Engine implements Prompts.Listener {

    public interface Listener {
        void onStateChanged();

        void onTransfersReceived(List<TransferStore.Transfer> transfers);

        default void onPromptChanged(Prompts.Pending pending) {
        }
    }

    public static final int NOTIF_SERVICE = 1;
    public static final int NOTIF_PROMPT = 2;
    public static final int NOTIF_TRANSFER = 3;

    private static volatile Engine instance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "samdrop-engine");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile boolean running;
    private volatile String error;
    private volatile Identity identity;
    private volatile TransferStore store;
    private volatile AirDropServer server;
    private volatile MdnsAdvertiser advertiser;
    private volatile WebReceiver web;
    private volatile int port;
    private volatile int webPort;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;

    private Engine(Context context) {
        this.appContext = context.getApplicationContext();
        this.store = new TransferStore(this.appContext);
    }

    public static void init(Context context) {
        if (instance == null) {
            synchronized (Engine.class) {
                if (instance == null) {
                    instance = new Engine(context);
                }
            }
        }
    }

    public static Engine get() {
        Engine e = instance;
        if (e == null) {
            throw new IllegalStateException("Engine.init() was not called");
        }
        return e;
    }

    // ------------------------------------------------------------------ state

    public boolean isRunning() {
        return running;
    }

    public boolean isWebRunning() {
        WebReceiver w = web;
        return w != null && w.isRunning();
    }

    public int port() {
        return port;
    }

    public int webPort() {
        return webPort;
    }

    public String error() {
        return error;
    }

    public Identity identity() {
        Identity id = identity;
        if (id == null) {
            id = new Identity(Prefs.displayName(appContext), Prefs.modelName(appContext));
            identity = id;
        }
        return id;
    }

    public TransferStore store() {
        return store;
    }

    public List<TransferStore.Transfer> transfers() {
        return store.all();
    }

    public String webUrl() {
        int p = webPort;
        if (p <= 0) return null;
        String ip = localIpv4();
        if (ip == null) return "http://<phone-ip>:" + p;
        return "http://" + ip + ":" + p;
    }

    public static String localIpv4() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName();
                if (name.startsWith("rmnet") || name.startsWith("dummy") || name.startsWith("tun")) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyState() {
        main.post(() -> {
            for (Listener l : listeners) l.onStateChanged();
        });
    }

    // -------------------------------------------------------------- lifecycle

    public void start(final Context context) {
        if (running) {
            notifyState();
            return;
        }
        running = true;
        error = null;
        worker.execute(() -> {
            try {
                acquireLocks();
                final Identity id = new Identity(Prefs.displayName(appContext), Prefs.modelName(appContext));
                identity = id;

                AirDropEndpoint.Environment environment = new AirDropEndpoint.Environment() {
                    @Override
                    public File newIncomingFile(String suggestedName) {
                        return store.newIncomingFile(suggestedName);
                    }

                    @Override
                    public File incomingDir() {
                        return store.incomingDir();
                    }

                    @Override
                    public void onFileStored(File file, String remote) {
                        store.register(file, remote);
                    }

                    @Override
                    public boolean requestConsent(String senderName, String senderModel, List<String> fileNames) {
                        Prompts.Pending pending = Prompts.create(senderName, senderModel, fileNames);
                        try {
                            return pending.await(AirDropEndpoint.promptTimeoutMs())
                                    && Boolean.TRUE.equals(pending.answer());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        } finally {
                            Prompts.clear(pending);
                        }
                    }
                };

                AirDropEndpoint endpoint = new AirDropEndpoint(id, environment, new AirDropEndpoint.Events() {
                    @Override
                    public void onTransferReceived(List<File> files, String remote) {
                        List<TransferStore.Transfer> all = store.all();
                        int count = Math.min(files.size(), all.size());
                        notifyTransfers(new ArrayList<>(all.subList(0, count)), remote);
                    }

                    @Override
                    public void onLog(String message) {
                        Logs.i("proto", message);
                        notifyState();
                    }
                });

                AirDropServer s = new AirDropServer(id, endpoint);
                int boundPort = s.start(8770);
                server = s;
                port = boundPort;

                Prompts.addListener(this);
                main.post(() -> {
                    advertiser = new MdnsAdvertiser(appContext, id);
                    advertiser.start(boundPort);
                    notifyState();
                });

                if (Prefs.webFallback(appContext)) {
                    startWeb();
                }
                running = true;
                Logs.i("engine", "receiver ready on port " + boundPort);
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
                Logs.i("engine", "start failed: " + e);
                stop();
            }
            notifyState();
        });
    }

    private void startWeb() {
        try {
            WebReceiver w = new WebReceiver(store, (transfers, remote) -> notifyTransfers(transfers, remote));
            webPort = w.start(8080);
            web = w;
        } catch (Exception e) {
            Logs.i("web", "could not start fallback page: " + e.getMessage());
            webPort = 0;
        }
    }

    public void stop() {
        running = false;
        Prompts.removeListener(this);
        MdnsAdvertiser a = advertiser;
        if (a != null) {
            main.post(a::stop);
            advertiser = null;
        }
        AirDropServer s = server;
        if (s != null) {
            s.stop();
            server = null;
        }
        WebReceiver w = web;
        if (w != null) {
            w.stop();
            web = null;
        }
        releaseLocks();
        port = 0;
        webPort = 0;
        NotificationManager nm = appContext.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_PROMPT);
        Logs.i("engine", "receiver stopped");
        notifyState();
    }

    /** Applies a new spoofed name/model: advertises again with the new identity. */
    public void updateIdentity(String name, String model) {
        Prefs.get(appContext).edit().putString(Prefs.KEY_NAME, name)
                .putString(Prefs.KEY_MODEL, model).apply();
        if (running) {
            worker.execute(() -> {
                stop();
                start(appContext);
            });
        }
    }

    private void acquireLocks() {
        try {
            WifiManager wifi = (WifiManager) appContext.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("samdrop-mdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (RuntimeException e) {
            Logs.i("engine", "multicast lock unavailable: " + e.getMessage());
        }
        try {
            PowerManager pm = appContext.getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "samdrop:receive");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(60L * 60 * 1000);
            }
        } catch (RuntimeException e) {
            Logs.i("engine", "wake lock unavailable: " + e.getMessage());
        }
    }

    private void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        multicastLock = null;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    // ------------------------------------------------------------ notifications

    public Notification serviceNotification() {
        Identity id = identity();
        Intent open = new Intent(appContext, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(appContext, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(appContext, ActionReceiver.class).setAction(ActionReceiver.ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getBroadcast(appContext, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text = running
                ? "Discoverable as " + id.displayName + " · port " + (port > 0 ? port : 8770)
                : "Starting receiver…";
        return new Notification.Builder(appContext, App.CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("SamDrop")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(content)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(appContext, R.drawable.ic_notification), "Stop", stopPi).build())
                .build();
    }

    private void notifyTransfers(List<TransferStore.Transfer> transfers, String sender) {
        for (Listener l : listeners) l.onTransfersReceived(transfers);
        notifyState();
        if (transfers.isEmpty()) return;
        String first = transfers.get(0).name;
        String text = transfers.size() == 1
                ? first + " · " + TransferStore.humanSize(transfers.get(0).size)
                : transfers.size() + " files · " + first + " +" + (transfers.size() - 1);
        NotificationManager nm = appContext.getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent open = new Intent(appContext, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(appContext, 2, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(appContext, App.CH_TRANSFERS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Received " + (transfers.size() == 1 ? "a file" : transfers.size() + " files"))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(content)
                .build();
        nm.notify(NOTIF_TRANSFER, n);
    }

    @Override
    public void onPromptRequested(Prompts.Pending pending) {
        List<String> names = pending.fileNames;
        String summary = names.isEmpty() ? "a file"
                : (names.size() == 1 ? names.get(0) : names.size() + " files");
        Intent open = new Intent(appContext, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("prompt_id", pending.id);
        PendingIntent content = PendingIntent.getActivity(appContext, 3, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent accept = new Intent(appContext, ActionReceiver.class)
                .setAction(ActionReceiver.ACTION_ACCEPT).putExtra("id", pending.id);
        Intent decline = new Intent(appContext, ActionReceiver.class)
                .setAction(ActionReceiver.ACTION_DECLINE).putExtra("id", pending.id);
        PendingIntent acceptPi = PendingIntent.getBroadcast(appContext, 4, accept,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent declinePi = PendingIntent.getBroadcast(appContext, 5, decline,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        NotificationManager nm = appContext.getSystemService(NotificationManager.class);
        if (nm != null) {
            Notification n = new Notification.Builder(appContext, App.CH_TRANSFERS)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("AirDrop from " + pending.senderName)
                    .setContentText("Wants to send " + summary)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setAutoCancel(true)
                    .setContentIntent(content)
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(appContext, R.drawable.ic_notification), "Decline", declinePi).build())
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(appContext, R.drawable.ic_notification), "Accept", acceptPi).build())
                    .build();
            nm.notify(NOTIF_PROMPT, n);
        }
        notifyState();
        main.post(() -> {
            for (Listener l : listeners) l.onPromptChanged(pending);
        });
    }

    @Override
    public void onPromptResolved(Prompts.Pending pending) {
        NotificationManager nm = appContext.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_PROMPT);
        notifyState();
        main.post(() -> {
            for (Listener l : listeners) l.onPromptChanged(null);
        });
    }

    public void answerPrompt(long id, boolean accept) {
        Prompts.answer(id, accept);
    }

    public void setWebEnabled(boolean enabled) {
        Prefs.get(appContext).edit().putBoolean(Prefs.KEY_WEB, enabled).apply();
        if (!running) {
            notifyState();
            return;
        }
        if (enabled && !isWebRunning()) {
            worker.execute(this::startWeb);
        } else if (!enabled && isWebRunning()) {
            WebReceiver w = web;
            if (w != null) w.stop();
            web = null;
            webPort = 0;
        }
        notifyState();
    }

    public void clearTransfers() {
        for (TransferStore.Transfer t : store.all()) {
            if (t.localPath != null) {
                //noinspection ResultOfMethodCallIgnored
                new File(t.localPath).delete();
            }
        }
        store.clear();
        notifyState();
    }

    public List<String> describeState() {
        List<String> lines = new ArrayList<>();
        if (!running) {
            lines.add("Receiver is off");
            return lines;
        }
        lines.add("TLS listener · port " + port);
        lines.add("mDNS · _airdrop._tcp " + (advertiser != null && advertiser.isRegistered() ? "advertised" : "pending"));
        if (isWebRunning()) lines.add("Browser fallback · " + webUrl());
        return lines;
    }
}
