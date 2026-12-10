package com.prometeo.music;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * v48e · ☁️ «Mi servidor»: escuchar la música de TU servidor (Navidrome y otros compatibles con Subsonic/OpenSubsonic).
 * - Prometeo solo habla con el servidor que la persona escribió; nada va a nadie más.
 * - La clave se guarda CIFRADA en este teléfono (Android Keystore) y nunca vuelve a la página: aquí se arma cada pedido
 *   con un token de un solo uso (md5(clave + sal)), como pide la API de Subsonic.
 * - La página pide "https://localhost/__prometeo_srv__/<id>/<b64 de 'endpoint?params'>" y aquí se reenvía al servidor.
 *   Así funciona igual con http:// (en casa o por VPN) y https://, sin copiar las canciones al teléfono.
 */
public class MyServer {
    static final String PREFIX = "__prometeo_srv__/";
    private static final String PREFS = "prometeo_srv";
    private static final String KEY_ALIAS = "prometeo_srv_key";

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /* ---------- clave cifrada (AES-GCM con llave del Android Keystore, que no sale del teléfono) ---------- */
    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return g.generateKey();
    }
    private static String enc(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = c.getIV(), ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }
    private static String dec(String s) {
        try {
            if (s == null || s.indexOf(':') < 0) return "";
            String[] p = s.split(":", 2);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)));
            return new String(c.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    /** Guarda (o cambia) un servidor. Si la clave viene vacía se deja la que ya estaba. */
    static void save(Context c, JSONObject o) throws Exception {
        String id = o.optString("id", "").replaceAll("[^A-Za-z0-9_-]", "");
        if (id.isEmpty()) throw new Exception("id");
        String url = o.optString("url", "").trim().replaceAll("/+$", "");
        if (!url.matches("(?i)^https?://[^\\s/?#]+.*")) throw new Exception("url");
        SharedPreferences.Editor ed = prefs(c).edit();
        ed.putString(id + ".url", url);
        ed.putString(id + ".user", o.optString("user", ""));
        String pass = o.optString("pass", "");
        if (!pass.isEmpty()) ed.putString(id + ".pass", enc(pass));
        ed.apply();
    }
    static void delete(Context c, String id) {
        prefs(c).edit().remove(id + ".url").remove(id + ".user").remove(id + ".pass").apply();
    }
    static boolean has(Context c, String id) { return prefs(c).contains(id + ".url"); }

    private static String md5(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder(); for (byte x : d) b.append(String.format("%02x", x)); return b.toString();
    }
    /** endpoint con sus parámetros, p. ej. "getAlbumList2?type=newest&size=40" → dirección completa con el token */
    static String fullUrl(Context c, String id, String endpoint) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString(id + ".url", null); if (base == null) throw new Exception("noServer");
        String user = p.getString(id + ".user", ""), pass = dec(p.getString(id + ".pass", ""));
        byte[] sb = new byte[8]; new SecureRandom().nextBytes(sb);
        StringBuilder salt = new StringBuilder(); for (byte x : sb) salt.append(String.format("%02x", x));
        String ep = endpoint.replaceAll("^/+", "");
        if (!ep.matches("^[A-Za-z0-9]+(\\?.*)?$")) throw new Exception("endpoint");
        String q = "u=" + java.net.URLEncoder.encode(user, "UTF-8") + "&t=" + md5(pass + salt) + "&s=" + salt
                + "&v=1.16.1&c=PrometeoPlayer&f=json";
        return base + "/rest/" + ep + (ep.contains("?") ? "&" : "?") + q;
    }

    /** Reenvía el pedido de la página a SU servidor (y a nadie más). */
    static WebResourceResponse serve(Context c, String path) {
        try {
            String rest = path.substring(PREFIX.length());
            int sl = rest.indexOf('/'); if (sl <= 0) return null;
            String id = rest.substring(0, sl).replaceAll("[^A-Za-z0-9_-]", "");
            String b = rest.substring(sl + 1); int q = b.indexOf('?'); if (q >= 0) b = b.substring(0, q);
            int sl2 = b.indexOf('/'); if (sl2 >= 0) b = b.substring(0, sl2);
            String ep = new String(Base64.decode(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8);
            HttpURLConnection h = (HttpURLConnection) new URL(fullUrl(c, id, ep)).openConnection();
            h.setConnectTimeout(8000); h.setReadTimeout(25000); h.setInstanceFollowRedirects(true);
            h.setRequestProperty("User-Agent", "PrometeoPlayer");
            int code = h.getResponseCode();
            InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
            String ct = h.getContentType(); String mime = "application/octet-stream", cs = null;
            if (ct != null) { String[] parts = ct.split(";"); mime = parts[0].trim();
                for (String x : parts) if (x.trim().toLowerCase().startsWith("charset=")) cs = x.trim().substring(8); }
            Map<String, String> hd = new HashMap<>(); hd.put("Cache-Control", "no-store");
            String reason = code >= 400 ? "Error" : "OK";
            return new WebResourceResponse(mime, cs, code, reason, hd, in == null ? new java.io.ByteArrayInputStream(new byte[0]) : in);
        } catch (Exception e) {
            Map<String, String> hd = new HashMap<>();
            return new WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", hd,
                    new java.io.ByteArrayInputStream(("offline:" + e.getClass().getSimpleName()).getBytes(StandardCharsets.UTF_8)));
        }
    }
}
