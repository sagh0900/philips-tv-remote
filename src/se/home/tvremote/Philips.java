package se.home.tvremote;

import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Philips JointSpace API v6 (HTTPS 1926, digest auth). Stays reachable while the TV is in standby. */
final class Philips {
    private static final String SECRET =
            "ZmVay1EQVFOaZhwQ4Kv81ypLAZNczV9sG4KkseXWn1NEk6cXmPKO/MCa9sryslvLCFMnNe4Z4CPXzToowvhHvA==";
    private final SharedPreferences prefs;
    private static SSLSocketFactory sslFactory;
    private String realm, nonce;
    private int nc;
    private String pendingUser, pendingKey;
    private long pendingTs;

    static final class Resp { int code; String body = ""; }

    Philips(SharedPreferences prefs) { this.prefs = prefs; }

    boolean paired() { return prefs.getString("js_user", null) != null; }
    private String host() { return prefs.getString("ip", MainActivity.DEFAULT_IP); }

    private JSONObject device(String id) throws Exception {
        return new JSONObject().put("device_name", Build.MODEL).put("device_os", "Android")
                .put("app_name", "TV Remote").put("app_id", "se.home.tvremote")
                .put("id", id).put("type", "native");
    }

    /** Step 1: TV shows a 4-digit PIN. Returns null on success, else an error message. */
    String pairRequest() throws Exception {
        byte[] r = new byte[12];
        new SecureRandom().nextBytes(r);
        pendingUser = Base64.encodeToString(r, Base64.NO_WRAP | Base64.URL_SAFE).replaceAll("[^A-Za-z0-9]", "x");
        JSONObject body = new JSONObject()
                .put("scope", new org.json.JSONArray().put("read").put("write").put("control"))
                .put("device", device(pendingUser));
        Resp res = request("POST", "pair/request", body.toString(), null, null);
        JSONObject j = new JSONObject(res.body);
        if (!j.has("auth_key")) return j.optString("error_text", "TV refused pairing (" + res.code + ")");
        pendingKey = j.getString("auth_key");
        pendingTs = j.getLong("timestamp");
        return null;
    }

    /** Step 2: send the PIN. */
    boolean pairGrant(String pin) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(Base64.decode(SECRET, Base64.DEFAULT), "HmacSHA1"));
        byte[] h = mac.doFinal((pendingTs + pin).getBytes(StandardCharsets.UTF_8));
        String sig = Base64.encodeToString(hex(h).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        JSONObject auth = new JSONObject().put("auth_AppId", "1").put("pin", pin)
                .put("auth_timestamp", pendingTs).put("auth_signature", sig);
        JSONObject body = new JSONObject().put("auth", auth).put("device", device(pendingUser));
        realm = null; nonce = null;
        Resp res = request("POST", "pair/grant", body.toString(), pendingUser, pendingKey);
        if (res.code == 200) {
            prefs.edit().putString("js_user", pendingUser).putString("js_pass", pendingKey).apply();
            return true;
        }
        return false;
    }

    boolean key(String name) {
        try {
            return call("POST", "input/key", "{\"key\":\"" + name + "\"}").code == 200;
        } catch (Exception e) { return false; }
    }

    boolean launch(String pkg, String cls) {
        try {
            String b = "{\"intent\":{\"component\":{\"packageName\":\"" + pkg + "\",\"className\":\"" + cls
                    + "\"},\"action\":\"android.intent.action.MAIN\"}}";
            return call("POST", "activities/launch", b).code == 200;
        } catch (Exception e) { return false; }
    }

    /** "On", "Standby", or null when the TV can't be reached. */
    String powerState() {
        try {
            Resp r = call("GET", "powerstate", null);
            if (r.code != 200) return null;
            return new JSONObject(r.body).optString("powerstate", null);
        } catch (Exception e) { return null; }
    }

    private Resp call(String method, String path, String body) throws Exception {
        return request(method, path, body, prefs.getString("js_user", null), prefs.getString("js_pass", null));
    }

    private synchronized Resp request(String method, String path, String body, String user, String pass) throws Exception {
        String uri = "/6/" + path;
        Resp r = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpsURLConnection c = (HttpsURLConnection) new URL("https://" + host() + ":1926" + uri).openConnection();
            c.setSSLSocketFactory(ssl());
            c.setHostnameVerifier((h, s) -> true);
            c.setConnectTimeout(2500);
            c.setReadTimeout(5000);
            c.setRequestMethod(method);
            if (user != null && nonce != null) c.setRequestProperty("Authorization", digest(method, uri, user, pass));
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            }
            r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                in.close();
                r.body = b.toString("UTF-8");
            }
            if (r.code == 401 && user != null) {
                String h = c.getHeaderField("WWW-Authenticate");
                if (h == null) break;
                realm = param(h, "realm");
                nonce = param(h, "nonce");
                nc = 0;
                continue;
            }
            break;
        }
        return r;
    }

    private String digest(String method, String uri, String user, String pass) throws Exception {
        nc++;
        String ncs = String.format("%08x", nc);
        byte[] cb = new byte[8];
        new SecureRandom().nextBytes(cb);
        String cnonce = hex(cb);
        String ha1 = md5(user + ":" + realm + ":" + pass);
        String ha2 = md5(method + ":" + uri);
        String resp = md5(ha1 + ":" + nonce + ":" + ncs + ":" + cnonce + ":auth:" + ha2);
        return "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce + "\", uri=\"" + uri
                + "\", algorithm=MD5, response=\"" + resp + "\", qop=auth, nc=" + ncs + ", cnonce=\"" + cnonce + "\"";
    }

    private static String param(String h, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(name + "=\"([^\"]*)\"").matcher(h);
        return m.find() ? m.group(1) : null;
    }

    private static String md5(String s) throws Exception {
        return hex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static synchronized SSLSocketFactory ssl() throws Exception {
        if (sslFactory == null) {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) { }
                public void checkServerTrusted(X509Certificate[] c, String a) { }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            sslFactory = ctx.getSocketFactory();
        }
        return sslFactory;
    }
}
