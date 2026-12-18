package com.arvex.samdrop.proto;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Builds the self-signed X.509 certificate that an AirDrop receiver presents on port 8770.
 *
 * <p>AirDrop peers do not verify each other's certificates and do not request a client certificate;
 * the handshake is encryption only. What matters is that the certificate is a well-formed, modern
 * key (2048-bit RSA, SHA-256) with an Apple-looking subject, because the sender displays the peer
 * name straight from the certificate/host name.
 *
 * <p>Implemented with hand-rolled DER because the app ships without third-party dependencies
 * (no BouncyCastle), and because generating the identity on-device keeps the private key local.
 */
public final class SelfSignedCert {

    public static final class Identity {
        public final X509Certificate certificate;
        public final PrivateKey privateKey;

        Identity(X509Certificate certificate, PrivateKey privateKey) {
            this.certificate = certificate;
            this.privateKey = privateKey;
        }
    }

    private SelfSignedCert() {
    }

    public static Identity generate(String commonName, String organizationalUnit) throws GeneralSecurityException {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, new SecureRandom());
            KeyPair keyPair = kpg.generateKeyPair();

            long now = System.currentTimeMillis();
            Date notBefore = new Date(now - 24L * 3600 * 1000);
            Date notAfter = new Date(now + 365L * 24 * 3600 * 1000);
            BigInteger serial = new BigInteger(64, new SecureRandom()).abs().add(BigInteger.ONE);

            byte[] tbs = tbsCertificate(serial, commonName, organizationalUnit, keyPair, notBefore, notAfter);
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(keyPair.getPrivate());
            signer.update(tbs);
            byte[] signature = signer.sign();

            ByteArrayOutputStream cert = new ByteArrayOutputStream();
            cert.write(derSequence(tbs, derSequence(oid("1.2.840.113549.1.1.11"), derNull()), derBitString(signature)));

            X509Certificate x509 = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(cert.toByteArray()));
            return new Identity(x509, keyPair.getPrivate());
        } catch (IOException e) {
            throw new GeneralSecurityException("could not encode certificate", e);
        }
    }

    private static byte[] tbsCertificate(BigInteger serial, String cn, String ou, KeyPair keyPair,
                                         Date notBefore, Date notAfter) throws IOException {
        byte[] version = derExplicit(0xA0, derInteger(BigInteger.valueOf(2)));
        byte[] serialDer = derInteger(serial);
        byte[] algorithm = derSequence(oid("1.2.840.113549.1.1.11"), derNull());

        // One-part RDN sequences: C=US, O=Apple Inc., OU=<ou>, CN=<cn>
        byte[] name = derSequence(
                rdn("2.5.4.6", "US"),
                rdn("2.5.4.10", "Apple Inc."),
                rdn("2.5.4.11", ou),
                rdn("2.5.4.3", cn));

        byte[] validity = derSequence(
                derUtcTime(notBefore),
                derUtcTime(notAfter));

        byte[] subjectPublicKeyInfo = keyPair.getPublic().getEncoded();

        byte[] extensions = derExplicit(0xA3, derSequence(
                extension("2.5.29.19", true, derSequence()), // basicConstraints: not a CA
                extension("2.5.29.15", true, derBitString(new byte[]{(byte) 0xA0})), // keyUsage: sig + keyEnc
                extension("2.5.29.37", false, derSequence(oid("1.3.6.1.5.5.7.3.1"))), // extKeyUsage: serverAuth
                extension("2.5.29.17", false, derSequence(derDnsName(cn.toLowerCase(Locale.US).replace(' ', '-') + ".local"))),
                // Apple's "AirDrop" marker (1.2.840.113635.100.6.1.19). Non-critical, empty body:
                // enough for a peer that looks at the extension list, harmless for one that does not.
                extension("1.2.840.113635.100.6.1.19", false, derSequence())));

        return derSequence(version, serialDer, algorithm, name, validity, name, subjectPublicKeyInfo, extensions);
    }

    // ------------------------------------------------------------- DER helpers

    private static byte[] rdn(String oid, String value) {
        return derSet(derSequence(oid(oid), derUtf8(value)));
    }

    private static byte[] extension(String oid, boolean critical, byte[] value) {
        if (critical) {
            return derSequence(oid(oid), derBoolean(true), derOctetString(value));
        }
        return derSequence(oid(oid), derOctetString(value));
    }

    static byte[] derSequence(byte[]... parts) {
        return tlv(0x30, concat(parts));
    }

    static byte[] derSet(byte[]... parts) {
        return tlv(0x31, concat(parts));
    }

    static byte[] derNull() {
        return new byte[]{0x05, 0x00};
    }

    static byte[] derBoolean(boolean v) {
        return new byte[]{0x01, 0x01, (byte) (v ? 0xFF : 0x00)};
    }

    static byte[] derInteger(BigInteger v) {
        return tlv(0x02, v.toByteArray());
    }

    static byte[] derOctetString(byte[] v) {
        return tlv(0x04, v);
    }

    static byte[] derBitString(byte[] v) {
        byte[] body = new byte[v.length + 1];
        System.arraycopy(v, 0, body, 1, v.length);
        return tlv(0x03, body);
    }

    static byte[] derUtf8(String s) {
        return tlv(0x0C, s.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] derDnsName(String s) {
        return tlv(0x82, s.getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] derExplicit(int tag, byte[] inner) {
        return tlv(tag, inner);
    }

    static byte[] derUtcTime(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(Integer.parseInt(parts[0]) * 40 + Integer.parseInt(parts[1]));
        for (int i = 2; i < parts.length; i++) {
            long value = Long.parseLong(parts[i]);
            if (value < 0x80) {
                out.write((int) value);
            } else {
                byte[] buf = new byte[10];
                int n = 0;
                while (value > 0) {
                    buf[n++] = (byte) ((value & 0x7F) | 0x80);
                    value >>= 7;
                }
                buf[0] &= 0x7F; // last emitted byte has no continuation bit
                for (int k = n - 1; k >= 0; k--) out.write(buf[k]);
            }
        }
        return tlv(0x06, out.toByteArray());
    }

    private static byte[] tlv(int tag, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 6);
        out.write(tag);
        int len = body.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len <= 0xFF) {
            out.write(0x81);
            out.write(len);
        } else if (len <= 0xFFFF) {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len & 0xFF);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xFF);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }
}
