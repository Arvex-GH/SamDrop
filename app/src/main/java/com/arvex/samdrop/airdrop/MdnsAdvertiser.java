package com.arvex.samdrop.airdrop;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;

import com.arvex.samdrop.util.Logs;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * Advertises {@code _airdrop._tcp} over DNS-SD/mDNS so that peers can resolve this device without
 * knowing its address. Includes the AirDrop TXT record (flags, hashes, version) and, where the
 * platform allows it, a hostname that looks like a per-session {@code <uuid>.local} name — which is
 * exactly what real Apple devices use instead of a stable machine name.
 */
public final class MdnsAdvertiser {

    private final Context context;
    private final Identity identity;
    private NsdManager manager;
    private NsdManager.RegistrationListener listener;
    private boolean registered;

    public MdnsAdvertiser(Context context, Identity identity) {
        this.context = context.getApplicationContext();
        this.identity = identity;
    }

    public void start(int port) {
        stop();
        manager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (manager == null) {
            Logs.i("mdns", "no NSD service on this device");
            return;
        }
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(identity.serviceId);
        info.setServiceType("_airdrop._tcp");
        info.setPort(port);
        for (Map.Entry<String, String> e : identity.txtRecord().entrySet()) {
            try {
                info.setAttribute(e.getKey(), e.getValue());
            } catch (IllegalArgumentException iae) {
                Logs.i("mdns", "TXT " + e.getKey() + " rejected: " + iae.getMessage());
            }
        }
        setHostnameIfPossible(info);

        listener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                registered = true;
                Logs.i("mdns", "advertising " + serviceInfo.getServiceName() + "._airdrop._tcp port " + port);
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                registered = false;
                Logs.i("mdns", "registration failed (" + errorCode + ") — will retry");
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                registered = false;
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                registered = false;
            }
        };
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            Logs.i("mdns", "registerService threw: " + e);
        }
    }

    /**
     * {@code NsdServiceInfo#setHostname} is public only from API 34; use it reflectively rather than
     * forking the class layout. A spoofed hostname makes the SRV target look like a random Apple
     * device, which is what the peer displays in its share sheet.
     */
    private void setHostnameIfPossible(NsdServiceInfo info) {
        if (Build.VERSION.SDK_INT < 34) return;
        try {
            Method m = NsdServiceInfo.class.getMethod("setHostname", String.class);
            m.invoke(info, identity.hostname + ".local");
            Logs.i("mdns", "hostname " + identity.hostname + ".local");
        } catch (Throwable t) {
            Logs.i("mdns", "hostname spoof unavailable: " + t.getClass().getSimpleName());
        }
    }

    public boolean isRegistered() {
        return registered;
    }

    public void stop() {
        if (manager != null && listener != null) {
            try {
                manager.unregisterService(listener);
            } catch (RuntimeException ignored) {
            }
        }
        listener = null;
        registered = false;
    }
}
