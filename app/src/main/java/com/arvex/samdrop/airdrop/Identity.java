package com.arvex.samdrop.airdrop;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The identity SamDrop presents to the network.
 *
 * <p>This is the "pretend to be an iPhone" part that is actually honest about what it can control:
 * <ul>
 *   <li>the mDNS service name, the SRV host and the TXT record that a peer resolves,</li>
 *   <li>the peer name and model string returned in {@code /Discover},</li>
 *   <li>the subject of the TLS certificate.</li>
 * </ul>
 * What it cannot control without root is the Wi-Fi firmware, i.e. it cannot join Apple's AWDL
 * network. See {@code docs/LIMITATIONS.md}.
 */
public final class Identity {

    /** Advertised model identifiers (real Apple strings) per marketing name. */
    private static final Map<String, String> MODELS = new LinkedHashMap<>();

    static {
        MODELS.put("iPhone 15 Pro", "iPhone16,1");
        MODELS.put("iPhone 15", "iPhone15,4");
        MODELS.put("iPhone 14 Pro", "iPhone15,2");
        MODELS.put("iPhone 13", "iPhone14,5");
        MODELS.put("iPhone SE (3rd gen)", "iPhone14,6");
    }

    public final String displayName;
    public final String modelName;
    public final String serviceId;
    public final String hostname;

    public Identity(String displayName, String modelName) {
        this.displayName = displayName;
        this.modelName = modelName;
        this.serviceId = randomId();
        this.hostname = randomId().substring(0, 8) + "-" + randomId().substring(0, 4)
                + "-" + randomId().substring(0, 4) + "-" + randomId().substring(0, 4)
                + "-" + randomId().substring(0, 12);
    }

    private static String randomId() {
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    /** Apple-style fake "public key hash" used in the TXT record. */
    public String publicKeyHash() {
        return fakeHash("pk");
    }

    public String phoneHash() {
        return fakeHash("phash");
    }

    public String nameHash() {
        return fakeHash("nh");
    }

    private String fakeHash(String salt) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((salt + displayName + modelName + hostname).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.US, "%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return "000000000000";
        }
    }

    /**
     * TXT record for {@code _airdrop._tcp}.
     *
     * <p>Flag bits (as documented by the reverse-engineering projects): URL 0x01, DVZip 0x02,
     * pipelining/UPP 0x04, mixed types 0x08, iris 0x40, discover 0x80, asset bundle 0x200.
     * macOS advertises 0x3fb; we advertise the same set except DVZip, because accepting a plain
     * gzip/cpio body is far more reliable than pretending to speak Apple's chunked format. A sender
     * that sees DVZip is absent falls back to gzip.
     */
    public Map<String, String> txtRecord() {
        Map<String, String> txt = new LinkedHashMap<>();
        txt.put("flags", "0x" + Integer.toHexString(0x3FB & ~0x02));
        txt.put("v", "1");
        txt.put("pk", publicKeyHash());
        txt.put("phash", phoneHash());
        txt.put("nh", nameHash());
        txt.put("ov", "1");
        txt.put("at", publicKeyHash() + phoneHash());
        return txt;
    }
}
