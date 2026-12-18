package com.prometeo.music;

import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * V51 · 📻 La canción que suena, también en el TV.
 * Mientras el Chromecast toca una radio, el teléfono abre APARTE la misma emisora pidiendo «Icy-MetaData: 1»,
 * no reproduce nada (el sonido se descarta) y solo lee el «StreamTitle» que mandan muchas emisoras.
 * - Si la emisora no manda títulos (sin icy-metaint), se corta enseguida.
 * - Si en 1 minuto no llega ningún título, se corta y no lo intenta otra vez hasta que se vuelva a poner esa radio.
 * - Se corta al parar la radio, cambiar de emisora o apagar el TV.
 * Nada sale de la casa salvo la conexión con la emisora que la persona eligió.
 */
@OptIn(markerClass = UnstableApi.class)
final class IcyReader {
    interface Out { void title(String t, String name); void done(String why); }

    private volatile boolean on = true;
    private DefaultHttpDataSource ds;
    private final Thread th;

    IcyReader(final String url, final Out out) {
        th = new Thread(new Runnable() { public void run() {
            String why = "fin";
            try { why = read(url, out); }
            catch (Exception e) { why = on ? "error: " + Net.why(e) : "parada"; }
            finally { close(); }
            if (on) out.done(why);
        } }, "prometeo-icy");
        th.setDaemon(true);
        th.start();
    }

    void stop() { on = false; close(); }

    private synchronized void close() { if (ds != null) { try { ds.close(); } catch (Exception ignored) { } ds = null; } }

    private String read(String url, Out out) throws Exception {
        Map<String, String> req = new HashMap<>();
        req.put("Icy-MetaData", "1");
        DefaultHttpDataSource d = new DefaultHttpDataSource.Factory()
                .setUserAgent(CastServer.UA)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(25000)
                .setDefaultRequestProperties(req)
                .createDataSource();
        synchronized (this) { ds = d; }
        if (!on) return "parada";
        d.open(new DataSpec.Builder().setUri(Uri.parse(url)).build());
        int metaint = 0;
        try { metaint = Integer.parseInt(header(d, "icy-metaint").trim()); } catch (Exception ignored) { }
        String name = header(d, "icy-name").trim();
        if (metaint <= 0 || metaint > 1 << 20) return "sinTitulos";
        long start = System.currentTimeMillis();
        boolean got = false;
        String last = null;
        byte[] skip = new byte[16 * 1024];
        while (on) {
            int left = metaint;
            while (left > 0 && on) {
                int n = d.read(skip, 0, Math.min(skip.length, left));
                if (n < 0) return "fin";
                left -= n;
            }
            int len = readByte(d) * 16;
            if (len < 0) return "fin";
            if (len > 0) {
                byte[] m = new byte[len];
                int got2 = 0;
                while (got2 < len && on) {
                    int n = d.read(m, got2, len - got2);
                    if (n < 0) return "fin";
                    got2 += n;
                }
                String t = streamTitle(m);
                if (t != null) {
                    t = t.trim();
                    if (!t.isEmpty()) got = true;
                    if (!t.equals(last)) { last = t; if (on) out.title(t, name); }
                }
            }
            if (!got && System.currentTimeMillis() - start > 60000) return "sinTitulos";
        }
        return "parada";
    }

    private static int readByte(DefaultHttpDataSource d) throws Exception {
        byte[] b = new byte[1];
        while (true) {
            int n = d.read(b, 0, 1);
            if (n < 0) return -1;
            if (n == 1) return b[0] & 0xFF;
        }
    }

    private static String header(DefaultHttpDataSource d, String name) {
        Map<String, List<String>> h = d.getResponseHeaders();
        if (h == null) return "";
        for (Map.Entry<String, List<String>> e : h.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && e.getValue() != null && !e.getValue().isEmpty()) return e.getValue().get(0);
        return "";
    }

    /** StreamTitle='Artista - Canción'; → «Artista - Canción». Primero UTF-8; si no es válido, Latin-1 (emisoras viejas). */
    static String streamTitle(byte[] m) {
        int n = m.length;
        while (n > 0 && m[n - 1] == 0) n--;
        String s;
        try {
            s = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(m, 0, n)).toString();
        } catch (CharacterCodingException e) {
            s = new String(m, 0, n, StandardCharsets.ISO_8859_1);
        }
        int k = s.indexOf("StreamTitle='");
        if (k < 0) return null;
        k += 13;
        int e = s.indexOf("';", k);
        if (e < 0) e = s.lastIndexOf('\'');
        if (e < k) return null;
        return s.substring(k, e);
    }
}
