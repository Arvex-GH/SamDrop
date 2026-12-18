package com.arvex.samdrop.airdrop;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The consent gate for {@code /Ask}: AirDrop requires the receiver to accept before the sender
 * uploads. The connection thread blocks here while the UI (or a notification) collects the answer.
 */
public final class Prompts {

    public interface Listener {
        void onPromptRequested(Pending pending);

        void onPromptResolved(Pending pending);
    }

    public static final class Pending {
        public final long id;
        public final String senderName;
        public final String senderModel;
        public final List<String> fileNames;
        public final long createdAt = System.currentTimeMillis();
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile Boolean accepted;

        Pending(long id, String senderName, String senderModel, List<String> fileNames) {
            this.id = id;
            this.senderName = senderName;
            this.senderModel = senderModel;
            this.fileNames = fileNames;
        }

        public Boolean answer() {
            return accepted;
        }

        public boolean await(long timeoutMs) throws InterruptedException {
            return latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        void resolve(boolean accept) {
            if (accepted == null) {
                accepted = accept;
                latch.countDown();
            }
        }
    }

    private static final AtomicLong IDS = new AtomicLong(1000);
    private static final List<Listener> LISTENERS = new ArrayList<>();
    private static volatile Pending current;

    private Prompts() {
    }

    public static void addListener(Listener l) {
        synchronized (LISTENERS) {
            if (!LISTENERS.contains(l)) LISTENERS.add(l);
        }
        Pending p = current;
        if (p != null) l.onPromptRequested(p);
    }

    public static void removeListener(Listener l) {
        synchronized (LISTENERS) {
            LISTENERS.remove(l);
        }
    }

    public static Pending current() {
        return current;
    }

    public static Pending create(String senderName, String senderModel, List<String> fileNames) {
        Pending p = new Pending(IDS.incrementAndGet(), senderName, senderModel,
                fileNames == null ? new ArrayList<>() : fileNames);
        current = p;
        List<Listener> copy;
        synchronized (LISTENERS) {
            copy = new ArrayList<>(LISTENERS);
        }
        for (Listener l : copy) l.onPromptRequested(p);
        return p;
    }

    public static void answer(long id, boolean accept) {
        Pending p = current;
        if (p == null || p.id != id) return;
        p.resolve(accept);
        current = null;
        List<Listener> copy;
        synchronized (LISTENERS) {
            copy = new ArrayList<>(LISTENERS);
        }
        for (Listener l : copy) l.onPromptResolved(p);
    }

    public static void clear(Pending p) {
        if (current == p) {
            current = null;
            List<Listener> copy;
            synchronized (LISTENERS) {
                copy = new ArrayList<>(LISTENERS);
            }
            for (Listener l : copy) l.onPromptResolved(p);
        }
    }
}
