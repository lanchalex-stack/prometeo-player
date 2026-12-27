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
        String apiKey = o.optString("apiKey", "").trim();
        /* V52 🔑: con llave, la clave de Navidrome NO se guarda (se borra si había una) */
        if (!apiKey.isEmpty()) { ed.putString(id + ".key", enc(apiKey)); ed.remove(id + ".pass"); }
        else if (!pass.isEmpty()) { ed.putString(id + ".pass", enc(pass)); ed.remove(id + ".key"); }
        ed.apply();
    }
    static void delete(Context c, String id) {
        prefs(c).edit().remove(id + ".url").remove(id + ".user").remove(id + ".pass").remove(id + ".key").remove(id + ".type").remove(id + ".tok").remove(id + ".uid").remove(id + ".dev").apply();
    }
    static boolean has(Context c, String id) { return prefs(c).contains(id + ".url"); }
    /** V52 🔑: "key" si entra con llave, "pass" si con usuario y clave */
    static String mode(Context c, String id) { return prefs(c).contains(id + ".key") ? "key" : "pass"; }
    /** V52 🔑: ¿el servidor acepta llaves? (getOpenSubsonicExtensions no pide clave). Devuelve el JSON tal cual o null */
    static String probe(String url) {
        try {
            url = url.trim().replaceAll("/+$", "");
            if (!url.matches("(?i)^https?://[^\\s/?#]+.*")) return null;
            HttpURLConnection h = (HttpURLConnection) new URL(url + "/rest/getOpenSubsonicExtensions?v=1.16.1&c=PrometeoPlayer&f=json").openConnection();
            h.setConnectTimeout(6000); h.setReadTimeout(8000); h.setRequestProperty("User-Agent", "PrometeoPlayer");
            if (h.getResponseCode() >= 400) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); InputStream in = h.getInputStream();
            byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0 && bo.size() < 200000) bo.write(b, 0, n); in.close();
            return bo.toString("UTF-8");
        } catch (Exception e) { return null; }
    }

    private static String md5(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder(); for (byte x : d) b.append(String.format("%02x", x)); return b.toString();
    }
    /** endpoint con sus parámetros, p. ej. "getAlbumList2?type=newest&size=40" → dirección completa con el token */
    static String fullUrl(Context c, String id, String endpoint) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString(id + ".url", null); if (base == null) throw new Exception("noServer");
        String user = p.getString(id + ".user", ""), pass = dec(p.getString(id + ".pass", ""));
        String apiKey = dec(p.getString(id + ".key", ""));
        byte[] sb = new byte[8]; new SecureRandom().nextBytes(sb);
        StringBuilder salt = new StringBuilder(); for (byte x : sb) salt.append(String.format("%02x", x));
        String ep = endpoint.replaceAll("^/+", "");
        if (!ep.matches("^[A-Za-z0-9]+(\\?.*)?$")) throw new Exception("endpoint");
        String q = !apiKey.isEmpty()
                ? "apiKey=" + java.net.URLEncoder.encode(apiKey, "UTF-8") + "&v=1.16.1&c=PrometeoPlayer&f=json"   /* V52 🔑 OpenSubsonic apiKeyAuthentication */
                : "u=" + java.net.URLEncoder.encode(user, "UTF-8") + "&t=" + md5(pass + salt) + "&s=" + salt + "&v=1.16.1&c=PrometeoPlayer&f=json";
        return base + "/rest/" + ep + (ep.contains("?") ? "&" : "?") + q;
    }


    /* =================== V52 · 🎬 JELLYFIN (videos) — bocetos_jellyfin v2, aprobados 23 dic 2026 ===================
       Entrar con código (Conexión rápida) o con usuario y clave. La CLAVE NUNCA se guarda: solo el permiso (token) que da
       Jellyfin, cifrado con el Android Keystore. Si lo revocan en Jellyfin, el servidor contesta 401 → «⛔ permiso revocado». */
    static boolean isJf(Context c, String id) { return "jf".equals(prefs(c).getString(id + ".type", "")); }
    private static String jfDev(Context c, String id) {
        SharedPreferences p = prefs(c); String d = p.getString(id + ".dev", null);
        if (d == null) { byte[] r = new byte[8]; new SecureRandom().nextBytes(r); StringBuilder sb = new StringBuilder("prometeo-"); for (byte x : r) sb.append(String.format("%02x", x)); d = sb.toString(); p.edit().putString(id + ".dev", d).apply(); }
        return d;
    }
    private static String jfAuthHeader(Context c, String id, String token) {
        return "MediaBrowser Client=\"Prometeo Player\", Device=\"" + android.os.Build.MODEL.replace("\"", "") + "\", DeviceId=\"" + jfDev(c, id) + "\", Version=\"1.52.4\"" + (token == null || token.isEmpty() ? "" : ", Token=\"" + token + "\"");
    }
    private static String cleanBase(String url) throws Exception {
        url = url.trim().replaceAll("/+$", "");
        if (!url.matches("(?i)^https?://[^\\s/?#]+.*")) throw new Exception("url");
        return url;
    }
    /** Pedido directo a Jellyfin (para entrar). Devuelve [código, cuerpo] */
    private static String[] jfCall(Context c, String id, String base, String method, String path, String body, String token) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(base + path).openConnection();
        h.setConnectTimeout(8000); h.setReadTimeout(15000); h.setRequestMethod(method);
        h.setRequestProperty("User-Agent", "PrometeoPlayer");
        if (c != null) { h.setRequestProperty("Authorization", jfAuthHeader(c, id, token)); h.setRequestProperty("X-Emby-Authorization", jfAuthHeader(c, id, token)); }
        if (body != null) { h.setDoOutput(true); h.setRequestProperty("Content-Type", "application/json"); java.io.OutputStream os = h.getOutputStream(); os.write(body.getBytes(StandardCharsets.UTF_8)); os.close(); }
        int code = h.getResponseCode();
        InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        if (in != null) { byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0 && bo.size() < 2000000) bo.write(b, 0, n); in.close(); }
        return new String[]{ String.valueOf(code), bo.toString("UTF-8") };
    }
    /** ¿Es un Jellyfin? (no pide clave) → JSON de /System/Info/Public o null */
    static String jfProbe(String url) {
        try { String[] r = jfCall(null, "", cleanBase(url), "GET", "/System/Info/Public", null, null); return "200".equals(r[0]) ? r[1] : null; } catch (Exception e) { return null; }
    }
    /** Conexión rápida: "init" (pide código) o "poll" (¿ya lo aprobaron?) */
    static String jfQuick(Context c, String id, String url, String op, String secret) throws Exception {
        String base = cleanBase(url);
        String[] r = "init".equals(op) ? jfCall(c, id, base, "POST", "/QuickConnect/Initiate", null, null)
                : jfCall(c, id, base, "GET", "/QuickConnect/Connect?Secret=" + java.net.URLEncoder.encode(secret, "UTF-8"), null, null);
        if (!r[0].startsWith("2")) throw new Exception("http" + r[0]);
        return r[1];
    }
    /** Entra (código aprobado o usuario y clave) y guarda SOLO el permiso. La clave no se guarda. */
    static JSONObject jfLogin(Context c, JSONObject o) throws Exception {
        String id = o.optString("id", "").replaceAll("[^A-Za-z0-9_-]", ""); if (id.isEmpty()) throw new Exception("id");
        String base = cleanBase(o.optString("url", ""));
        String[] r;
        if (o.has("secret")) { JSONObject b = new JSONObject(); b.put("Secret", o.optString("secret")); r = jfCall(c, id, base, "POST", "/Users/AuthenticateWithQuickConnect", b.toString(), null); }
        else { JSONObject b = new JSONObject(); b.put("Username", o.optString("user", "")); b.put("Pw", o.optString("pass", "")); r = jfCall(c, id, base, "POST", "/Users/AuthenticateByName", b.toString(), null); }
        if ("401".equals(r[0]) || "403".equals(r[0])) throw new Exception("clave");
        if (!r[0].startsWith("2")) throw new Exception("http" + r[0]);
        JSONObject j = new JSONObject(r[1]);
        String tok = j.optString("AccessToken", ""); JSONObject u = j.optJSONObject("User");
        if (tok.isEmpty() || u == null) throw new Exception("formato");
        prefs(c).edit().putString(id + ".type", "jf").putString(id + ".url", base).putString(id + ".tok", enc(tok)).putString(id + ".uid", u.optString("Id", ""))
                .putString(id + ".user", u.optString("Name", "")).remove(id + ".pass").remove(id + ".key").apply();
        JSONObject out = new JSONObject(); out.put("user", u.optString("Name", "")); out.put("uid", u.optString("Id", "")); return out;
    }
    /** Dirección para ver un video (el reproductor del teléfono, o el puente del Chromecast). Lleva el permiso, nunca la clave. */
    static String jfUrl(Context c, String id, String path) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString(id + ".url", null); if (base == null || !isJf(c, id)) throw new Exception("noServer");
        if (!path.matches("^/[A-Za-z0-9/_.-]+(\\?.*)?$")) throw new Exception("path");
        String tok = dec(p.getString(id + ".tok", ""));
        return base + path + (path.contains("?") ? "&" : "?") + "api_key=" + java.net.URLEncoder.encode(tok, "UTF-8") + "&DeviceId=" + jfDev(c, id);
    }
    static String jfUid(Context c, String id) { return prefs(c).getString(id + ".uid", ""); }

    /** V52-2 🎬 Pedir el video como lo hacen las apps de Jellyfin (PlaybackInfo): Prometeo dice qué sabe reproducir el teléfono
        (o el Chromecast) y hasta qué calidad, y Jellyfin contesta la dirección correcta: directa si sirve tal cual, o convertida
        (TranscodingUrl, con su PlaySessionId). maxH = 0 → original. live = canal de TV en vivo. Devuelve {url, mode, mime}. */
    static JSONObject jfPlayInfo(Context c, String id, String itemId, int maxH, boolean live, boolean cast) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString(id + ".url", null); if (base == null || !isJf(c, id)) throw new Exception("noServer");
        if (!itemId.matches("^[A-Za-z0-9-]+$")) throw new Exception("id");
        String tok = dec(p.getString(id + ".tok", "")), uid = jfUid(c, id);
        long br = maxH <= 0 ? 120000000L : (maxH >= 720 ? 3000000L : 1500000L);
        JSONObject prof = new JSONObject();
        prof.put("Name", "Prometeo Player"); prof.put("MaxStreamingBitrate", br); prof.put("MaxStaticBitrate", br);
        JSONArray dp = new JSONArray();
        /* el Chromecast entiende menos cosas que el teléfono: solo mp4/webm con h264/vp8/vp9 */
        if (cast) dp.put(new JSONObject().put("Type", "Video").put("Container", "mp4,m4v,webm").put("VideoCodec", "h264,vp8,vp9").put("AudioCodec", "aac,mp3,opus,vorbis"));
        else dp.put(new JSONObject().put("Type", "Video").put("Container", "mp4,m4v,mkv,webm,mov").put("VideoCodec", "h264,hevc,vp8,vp9,av1").put("AudioCodec", "aac,mp3,opus,vorbis,flac,ac3,eac3"));
        prof.put("DirectPlayProfiles", dp);
        JSONArray tp = new JSONArray();
        tp.put(new JSONObject().put("Type", "Video").put("Container", "ts").put("Protocol", "hls").put("Context", "Streaming")
                .put("VideoCodec", "h264").put("AudioCodec", "aac,mp3").put("MaxAudioChannels", "2").put("MinSegments", "1").put("BreakOnNonKeyFrames", true));
        prof.put("TranscodingProfiles", tp);
        JSONArray cp = new JSONArray();
        if (maxH > 0) cp.put(new JSONObject().put("Type", "Video").put("Codec", "h264,hevc,vp9,av1").put("Conditions",
                new JSONArray().put(new JSONObject().put("Condition", "LessThanEqual").put("Property", "Height").put("Value", String.valueOf(maxH)).put("IsRequired", false))));
        prof.put("CodecProfiles", cp);
        prof.put("ContainerProfiles", new JSONArray()); prof.put("SubtitleProfiles", new JSONArray()); prof.put("ResponseProfiles", new JSONArray());
        JSONObject body = new JSONObject(); body.put("DeviceProfile", prof);
        String q = "/Items/" + itemId + "/PlaybackInfo?UserId=" + uid + "&MaxStreamingBitrate=" + br + "&StartTimeTicks=0&IsPlayback=true&AutoOpenLiveStream=" + (live ? "true" : "false")
                + "&EnableDirectPlay=" + (maxH <= 0 ? "true" : "false") + "&EnableDirectStream=" + (maxH <= 0 ? "true" : "false") + "&EnableTranscoding=true&AllowVideoStreamCopy=true&AllowAudioStreamCopy=true";
        String[] r = jfCall(c, id, base, "POST", q, body.toString(), tok);
        if ("401".equals(r[0])) throw new Exception("off");
        if (!r[0].startsWith("2")) throw new Exception("http" + r[0]);
        JSONObject j = new JSONObject(r[1]);
        JSONArray ms = j.optJSONArray("MediaSources"); if (ms == null || ms.length() == 0) throw new Exception("nosource");
        JSONObject m = ms.getJSONObject(0);
        String psid = j.optString("PlaySessionId", "");
        JSONObject out = new JSONObject();
        String tu = m.optString("TranscodingUrl", "");
        String auth = "api_key=" + java.net.URLEncoder.encode(tok, "UTF-8") + "&DeviceId=" + jfDev(c, id);
        if (!tu.isEmpty() && (maxH > 0 || live || !(m.optBoolean("SupportsDirectPlay", false) || m.optBoolean("SupportsDirectStream", false)))) {
            String u = base + (tu.startsWith("/") ? tu : "/" + tu);
            if (!u.contains("api_key=") && !u.toLowerCase(java.util.Locale.ROOT).contains("apikey=")) u += (u.contains("?") ? "&" : "?") + auth;
            out.put("url", u); out.put("mode", "transcode"); out.put("mime", "application/x-mpegURL");
        } else {
            String msid = m.optString("Id", itemId);
            String cont = m.optString("Container", "mp4"); if (cont.contains(",")) cont = cont.substring(0, cont.indexOf(','));
            out.put("url", base + "/Videos/" + itemId + "/stream." + cont + "?static=true&MediaSourceId=" + java.net.URLEncoder.encode(msid, "UTF-8")
                    + (psid.isEmpty() ? "" : "&PlaySessionId=" + psid) + "&" + auth);
            out.put("mode", "direct"); out.put("mime", "mp4".equals(cont) || "m4v".equals(cont) || "mov".equals(cont) ? "video/mp4" : ("webm".equals(cont) ? "video/webm" : "video/x-matroska"));
            out.put("ext", cont);
        }
        out.put("psid", psid);
        return out;
    }

    /** V52-2 📥 ¿Tu Jellyfin deja descargar este video a este usuario? + nombre, peso y tipo de archivo */
    static JSONObject jfDlInfo(Context c, String id, String itemId) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString(id + ".url", null); if (base == null || !isJf(c, id)) throw new Exception("noServer");
        if (!itemId.matches("^[A-Za-z0-9-]+$")) throw new Exception("id");
        String tok = dec(p.getString(id + ".tok", ""));
        String[] r = jfCall(c, id, base, "GET", "/Users/" + jfUid(c, id) + "/Items/" + itemId + "?Fields=CanDownload,MediaSources,Path", null, tok);
        if (!r[0].startsWith("2")) throw new Exception("http" + r[0]);
        JSONObject j = new JSONObject(r[1]); JSONObject out = new JSONObject();
        out.put("can", j.optBoolean("CanDownload", false));
        JSONArray ms = j.optJSONArray("MediaSources"); JSONObject m = ms != null && ms.length() > 0 ? ms.getJSONObject(0) : new JSONObject();
        out.put("size", m.optLong("Size", 0));
        String cont = m.optString("Container", "mp4"); if (cont.contains(",")) cont = cont.substring(0, cont.indexOf(','));
        out.put("ext", cont); out.put("name", j.optString("Name", "video"));
        return out;
    }
    /** La dirección de descarga del archivo original (con el permiso; nunca la clave) */
    static String jfDlUrl(Context c, String id, String itemId) throws Exception {
        if (!itemId.matches("^[A-Za-z0-9-]+$")) throw new Exception("id");
        return jfUrl(c, id, "/Items/" + itemId + "/Download");
    }

    /** Reenvía el pedido de la página a SU servidor (y a nadie más). */
    static WebResourceResponse serve(Context c, String path) {
        try {
            String rest = path.substring(PREFIX.length());
            int sl = rest.indexOf('/'); if (sl <= 0) return null;
            String id = rest.substring(0, sl).replaceAll("[^A-Za-z0-9_-]", "");
            String b = rest.substring(sl + 1); int q = b.indexOf('?'); if (q >= 0) b = b.substring(0, q);
            long rangeFrom = -1;   /* V52 ☁️ por partes: «/r<byte>» al final pide desde ese byte */
            int sl2 = b.indexOf('/'); if (sl2 >= 0) { String tail = b.substring(sl2 + 1); b = b.substring(0, sl2);
                if (tail.startsWith("r")) try { rangeFrom = Long.parseLong(tail.substring(1).replaceAll("[^0-9]", "")); } catch (Exception ignored) { } }
            String ep = new String(Base64.decode(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8);
            boolean jf = isJf(c, id);
            if (jf) { ep = ep.replace("{uid}", jfUid(c, id)); if (!ep.matches("^/[A-Za-z0-9/_.-]+(\\?.*)?$")) throw new Exception("path"); }
            HttpURLConnection h = (HttpURLConnection) new URL(jf ? prefs(c).getString(id + ".url", "") + ep : fullUrl(c, id, ep)).openConnection();
            if (jf) { String tok = dec(prefs(c).getString(id + ".tok", "")); h.setRequestProperty("Authorization", jfAuthHeader(c, id, tok)); h.setRequestProperty("X-Emby-Authorization", jfAuthHeader(c, id, tok)); }
            h.setConnectTimeout(8000); h.setReadTimeout(25000); h.setInstanceFollowRedirects(true);
            h.setRequestProperty("User-Agent", "PrometeoPlayer");
            if (rangeFrom > 0) h.setRequestProperty("Range", "bytes=" + rangeFrom + "-");
            int code = h.getResponseCode();
            if (code == 206) code = 200;   /* la página recibe el pedazo como una respuesta normal */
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
