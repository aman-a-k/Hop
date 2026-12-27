package app.hop;

import android.content.SharedPreferences;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

/**
 * This phone's identity, for other phones: a key and a certificate that it made itself. Other phones remember the
 * certificate when both people have agreed, and from then on accept no other one.
 */
final class Cert {
    final byte[] der;
    final String fp;
    private final PrivateKey key;

    private Cert(byte[] der, PrivateKey key) {
        this.der = der;
        this.key = key;
        fp = Net.hex(Net.sha256(der));
    }

    static Cert of(SharedPreferences prefs) {
        try {
            String c = prefs.getString("cert", ""), k = prefs.getString("key", "");
            if (!c.isEmpty()) return new Cert(Base64.decode(c, 0), KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(k, 0))));
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            KeyPair p = g.generateKeyPair();
            Cert made = new Cert(make(p), p.getPrivate());
            prefs.edit().putString("cert", Base64.encodeToString(made.der, Base64.NO_WRAP))
                    .putString("key", Base64.encodeToString(p.getPrivate().getEncoded(), Base64.NO_WRAP)).apply();
            return made;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What turns an accepted connection into an encrypted one that shows this certificate. */
    SSLSocketFactory factory() throws GeneralSecurityException, IOException {
        Certificate c = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
        KeyStore s = KeyStore.getInstance(KeyStore.getDefaultType());
        s.load(null, null);
        s.setKeyEntry("hop", key, new char[0], new Certificate[]{c});
        KeyManagerFactory m = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        m.init(s, new char[0]);
        SSLContext x = SSLContext.getInstance("TLS");
        x.init(m.getKeyManagers(), null, new SecureRandom());
        return x.getSocketFactory();
    }

    // ---------- the certificate itself, which Android has no public way to make ----------

    private static final int SEQUENCE = 0x30, SET = 0x31, INTEGER = 2, BITS = 3, OID = 6, TEXT = 0x0C, TIME = 0x18, TIME_BEFORE_2050 = 0x17, VERSION = 0xA0;
    private static final byte[] ECDSA_SHA256 = Net.unhex("2a8648ce3d040302"), COMMON_NAME = Net.unhex("550403");

    private static byte[] make(KeyPair p) throws GeneralSecurityException {
        byte[] serial = new byte[12];
        new SecureRandom().nextBytes(serial);
        serial[0] = (byte) (serial[0] & 0x7F | 0x40); // above zero, and not longer than it has to be
        byte[] how = item(SEQUENCE, item(OID, ECDSA_SHA256)), who = item(SEQUENCE, item(SET, item(SEQUENCE, item(OID, COMMON_NAME), item(TEXT, "Hop".getBytes()))));
        byte[] when = item(SEQUENCE, item(TIME_BEFORE_2050, "200101000000Z".getBytes()), item(TIME, "20700101000000Z".getBytes()));
        byte[] body = item(SEQUENCE, item(VERSION, item(INTEGER, new byte[]{2})), item(INTEGER, serial), how, who, when, who, p.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(p.getPrivate());
        s.update(body);
        return item(SEQUENCE, body, how, item(BITS, new byte[1], s.sign()));
    }

    /** One value in the form certificates use: its kind, its length, and what is in it. */
    private static byte[] item(int kind, byte[]... parts) {
        int n = 0;
        for (byte[] b : parts) n += b.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(kind);
        if (n < 128) o.write(n);
        else if (n < 256) {
            o.write(0x81);
            o.write(n);
        } else {
            o.write(0x82);
            o.write(n >> 8);
            o.write(n);
        }
        for (byte[] b : parts) o.write(b, 0, b.length);
        return o.toByteArray();
    }
}
