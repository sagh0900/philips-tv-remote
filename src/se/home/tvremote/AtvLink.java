package se.home.tvremote;

import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Date;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

/**
 * Android TV Remote protocol v2: port 6466 = commands, 6467 = pairing.
 * All public methods block; call them from a background thread.
 */
final class AtvLink {
    static final int REMOTE_PORT = 6466, PAIR_PORT = 6467;
    private static final String ALIAS = "tvremote-client";
    private static final long FEATURES = 1 | 2 | 4 | 32 | 64; // ping, key, ime, power, volume

    interface Events {
        void onConnection(boolean connected, boolean tvOn);
        void onTextField(boolean open, String value);
        void onPairCode();     // TV shows the 6-character code
    }

    private final SharedPreferences prefs;
    private final Events ev;
    private SSLContext ctx;
    private volatile SSLSocket sock;
    private volatile OutputStream out;
    private volatile boolean connected, gotStart;
    volatile boolean tvOn;
    private long activeFeatures = FEATURES;

    // text field state
    private final Object tf = new Object();
    private long imeCounter, fieldCounter;
    private String tvText = "";
    private boolean fieldOpen;

    private final BlockingQueue<String> codes = new LinkedBlockingQueue<>();

    AtvLink(SharedPreferences prefs, Events ev) { this.prefs = prefs; this.ev = ev; }

    boolean paired() { return prefs.getBoolean("atv_paired", false); }
    boolean isConnected() { return connected; }
    private String host() { return prefs.getString("ip", MainActivity.DEFAULT_IP); }

    // ---------- key material ----------
    private static KeyStore ks() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            long now = System.currentTimeMillis();
            g.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_MD5, KeyProperties.DIGEST_SHA1,
                            KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                    .setCertificateSubject(new X500Principal("CN=atvremote/" + Build.MODEL))
                    .setCertificateSerialNumber(BigInteger.valueOf(now))
                    .setCertificateNotBefore(new Date(now - 86400000L))
                    .setCertificateNotAfter(new Date(now + 30L * 365 * 86400000L))
                    .build());
            g.generateKeyPair();
        }
        return ks;
    }

    private synchronized SSLContext ssl() throws Exception {
        if (ctx != null) return ctx;
        final KeyStore ks = ks();
        final X509Certificate cert = (X509Certificate) ks.getCertificate(ALIAS);
        final PrivateKey key = (PrivateKey) ks.getKey(ALIAS, null);
        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            public String[] getClientAliases(String t, Principal[] i) { return new String[]{ALIAS}; }
            public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return ALIAS; }
            public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return ALIAS; }
            public String[] getServerAliases(String t, Principal[] i) { return null; }
            public String chooseServerAlias(String t, Principal[] i, Socket s) { return null; }
            public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{cert}; }
            public PrivateKey getPrivateKey(String a) { return key; }
        };
        TrustManager tm = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) { }
            public void checkServerTrusted(X509Certificate[] c, String a) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(new KeyManager[]{km}, new TrustManager[]{tm}, null);
        ctx = c;
        return c;
    }

    private SSLSocket open(int port, int timeoutMs) throws Exception {
        SSLSocket s = (SSLSocket) ssl().getSocketFactory().createSocket();
        s.connect(new InetSocketAddress(host(), port), timeoutMs);
        s.setSoTimeout(8000);
        s.startHandshake();
        return s;
    }

    private static String fingerprint(SSLSocket s) throws Exception {
        Certificate c = s.getSession().getPeerCertificates()[0];
        return Philips.hex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
    }

    // ---------- pairing ----------
    void submitCode(String code) { codes.offer(code == null ? "" : code.trim().toUpperCase()); }

    /** Returns null on success, or an error message. Calls ev.onPairCode() when the TV shows the code. */
    String pair() {
        close();
        codes.clear();
        SSLSocket s = null;
        try {
            s = open(PAIR_PORT, 4000);
            s.setSoTimeout(180000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream o = s.getOutputStream();
            o.write(outer().msg(10, new Pb().str(1, "atvremote").str(2, "TV Remote (" + Build.MODEL + ")")).frame());
            o.flush();
            while (true) {
                Pb.Msg m = Pb.parse(Pb.readFrame(in));
                long st = m.num(2, 200);
                if (st != 200) return st == 402 ? "Wrong code" : "TV answered " + st;
                if (m.has(11)) {
                    o.write(outer().msg(20, new Pb().msg(1, enc()).num(3, 1)).frame());
                } else if (m.has(20)) {
                    o.write(outer().msg(30, new Pb().msg(1, enc()).num(2, 1)).frame());
                } else if (m.has(31)) {
                    ev.onPairCode();
                    byte[] secret = null;
                    while (secret == null) {
                        String code = codes.poll(3, TimeUnit.MINUTES);
                        if (code == null || code.isEmpty()) return "Cancelled";
                        secret = secret(s, code);
                        if (secret == null) ev.onPairCode(); // typo: ask again
                    }
                    o.write(outer().msg(40, new Pb().bytes(1, secret)).frame());
                } else if (m.has(41)) {
                    prefs.edit().putBoolean("atv_paired", true).putString("atv_pin", fingerprint(s)).apply();
                    return null;
                }
                o.flush();
            }
        } catch (Exception e) {
            android.util.Log.e("TVRemote", "pair failed", e);
            return "Pairing failed: " + e;
        } finally {
            try { if (s != null) s.close(); } catch (Exception ignored) { }
        }
    }

    private static Pb outer() { return new Pb().num(1, 2).num(2, 200); }
    private static Pb enc() { return new Pb().num(1, 3).num(2, 6); }

    private byte[] secret(SSLSocket s, String code) throws Exception {
        if (!code.matches("[0-9A-F]{6}")) return null;
        RSAPublicKey c = (RSAPublicKey) ks().getCertificate(ALIAS).getPublicKey();
        RSAPublicKey sv = (RSAPublicKey) s.getSession().getPeerCertificates()[0].getPublicKey();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(strip(c.getModulus()));
        md.update(strip(c.getPublicExponent()));
        md.update(strip(sv.getModulus()));
        md.update(strip(sv.getPublicExponent()));
        md.update(new BigInteger("01" + code.substring(2), 16).toByteArray(), 1, 2);
        byte[] h = md.digest();
        if ((h[0] & 0xFF) != Integer.parseInt(code.substring(0, 2), 16)) return null;
        return h;
    }

    private static byte[] strip(BigInteger b) {
        byte[] a = b.toByteArray();
        return (a.length > 1 && a[0] == 0) ? Arrays.copyOfRange(a, 1, a.length) : a;
    }

    // ---------- remote session ----------
    synchronized boolean ensure(int timeoutMs) {
        if (connected && sock != null && !sock.isClosed()) return true;
        if (!paired()) return false;
        close();
        try {
            SSLSocket s = open(REMOTE_PORT, timeoutMs);
            String pin = prefs.getString("atv_pin", null);
            if (pin != null && !pin.equals(fingerprint(s))) { s.close(); return false; }
            s.setSoTimeout(0);
            sock = s;
            out = new BufferedOutputStream(s.getOutputStream());
            gotStart = false;
            connected = true;
            Thread t = new Thread(() -> readLoop(s), "atv-reader");
            t.setDaemon(true);
            t.start();
            long end = System.currentTimeMillis() + 3000;
            while (!gotStart && connected && System.currentTimeMillis() < end) Thread.sleep(30);
            // The TV creates its virtual remote device on connect; keys sent in the
            // first ~0.4 s are dropped, so give it a moment.
            if (connected) Thread.sleep(600);
            return connected;
        } catch (Exception e) {
            android.util.Log.e("TVRemote", "connect failed", e);
            connected = false;
            return false;
        }
    }

    synchronized void close() {
        SSLSocket s = sock;
        sock = null;
        out = null;
        connected = false;
        if (s != null) try { s.close(); } catch (Exception ignored) { }
    }

    private void readLoop(SSLSocket s) {
        try {
            InputStream in = new BufferedInputStream(s.getInputStream());
            while (true) handle(Pb.parse(Pb.readFrame(in)));
        } catch (Exception ignored) {
        } finally {
            if (sock == s) {
                connected = false;
                tvOn = false;
                try { s.close(); } catch (Exception ignored) { }
                ev.onConnection(false, false);
            }
        }
    }

    private void handle(Pb.Msg m) throws IOException {
        if (m.has(1)) {
            long sup = m.sub(1).num(1, FEATURES);
            activeFeatures = FEATURES & sup;
            if (activeFeatures == 0) activeFeatures = FEATURES;
            send(new Pb().msg(1, new Pb().num(1, activeFeatures).msg(2, new Pb()
                    .str(1, Build.MODEL).str(2, Build.MANUFACTURER).num(3, 1).str(4, "1")
                    .str(5, "atvremote").str(6, "1.0.0"))));
        } else if (m.has(2)) {
            send(new Pb().msg(2, new Pb().num(1, activeFeatures)));
        } else if (m.has(8)) {
            send(new Pb().msg(9, new Pb().num(1, m.sub(8).num(1, 0))));
        } else if (m.has(20)) {
            Pb.Msg k = m.sub(20);
            long c = k.sub(1).num(1, 0);
            boolean open = k.has(2);
            String v = open ? k.sub(2).str(2) : null;
            synchronized (tf) {
                if (c != 0) imeCounter = c;
                if (open) { fieldCounter = k.sub(2).num(1, fieldCounter); tvText = v == null ? "" : v; }
                fieldOpen = open;
                tf.notifyAll();
            }
            ev.onTextField(open, open ? tvTextNow() : "");
        } else if (m.has(22)) {
            Pb.Msg st = m.sub(22).sub(2);
            synchronized (tf) {
                fieldCounter = st.num(1, fieldCounter);
                String v = st.str(2);
                tvText = v == null ? "" : v;
                tf.notifyAll();
            }
        } else if (m.has(21)) {
            Pb.Msg b = m.sub(21);
            synchronized (tf) {
                long c = b.num(1, 0), f = b.num(2, 0);
                if (c != 0) imeCounter = c;
                if (f != 0) fieldCounter = f;
                tf.notifyAll();
            }
        } else if (m.has(40)) {
            tvOn = m.sub(40).num(1, 0) != 0;
            gotStart = true;
            ev.onConnection(true, tvOn);
        }
    }

    private String tvTextNow() { synchronized (tf) { return tvText; } }

    private final Object writeLock = new Object();

    private void send(Pb p) throws IOException {
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) throw new IOException("not connected");
            o.write(p.frame());
            o.flush();
        }
    }

    /** Send a key. Returns false if not connected (caller may fall back). */
    boolean key(int code) { return key(code, 3); }

    /** direction: 1 = press and hold (START_LONG), 2 = release (END_LONG), 3 = short press. */
    boolean key(int code, int direction) {
        for (int i = 0; i < 2; i++) {
            if (!ensure(2000)) return false;
            try { send(new Pb().msg(10, new Pb().num(1, code).num(2, direction))); return true; }
            catch (IOException e) { close(); }
        }
        return false;
    }

    boolean link(String uri) {
        if (!ensure(2000)) return false;
        try { send(new Pb().msg(90, new Pb().str(1, uri))); return true; }
        catch (IOException e) { close(); return false; }
    }

    /**
     * Bring the TV text field from `oldText` to `newText`: delete the changed tail
     * with DEL keys, then insert the new tail at the end. Waits for the TV's
     * field counter between steps (the TV rejects edits with a stale counter).
     */
    boolean syncText(String oldText, String newText) {
        if (!ensure(2000)) return false;
        int p = 0;
        int max = Math.min(oldText.length(), newText.length());
        while (p < max && oldText.charAt(p) == newText.charAt(p)) p++;
        int dels = oldText.length() - p;
        String add = newText.substring(p);
        try {
            for (int i = 0; i < dels; i++) {
                long before = counter();
                send(new Pb().msg(10, new Pb().num(1, 67).num(2, 3)));
                waitCounter(before, 600);
            }
            if (!add.isEmpty()) {
                long before = counter();
                long ime, field; int len;
                synchronized (tf) { ime = imeCounter; field = fieldCounter; len = tvText.length(); }
                long pos = Math.max(len - 1, 0);
                Pb edit = new Pb().num(1, 1).msg(2, new Pb().num(1, pos).num(2, pos).str(3, add));
                send(new Pb().msg(21, new Pb().num(1, ime).num(2, field).msg(3, edit)));
                waitCounter(before, 800);
            }
            return true;
        } catch (IOException e) {
            close();
            return false;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private long counter() { synchronized (tf) { return fieldCounter; } }

    private void waitCounter(long before, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        synchronized (tf) {
            while (fieldCounter == before) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                tf.wait(left);
            }
        }
    }
}
