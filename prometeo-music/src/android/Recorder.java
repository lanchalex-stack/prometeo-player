package com.prometeo.music;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * V52 — 🎙 Grabar la radio (boceto bocetos_grabar_radio, aprobado 7 y 19 dic 2026).
 * Abre su PROPIA conexión a la emisora (aparte de la que suena, así también graba si suena en el Chromecast) y guarda
 * el audio TAL CUAL llega (MP3/AAC/OGG, sin convertir). Se pide sin metadatos ICY, así el archivo queda limpio.
 * Si la señal se corta, reintenta y sigue en el MISMO archivo. Se guarda en Recordings/Prometeo (Android 12+),
 * o Música/Prometeo/Grabaciones en los más viejos. Nada sale del teléfono. Emisoras HLS (.m3u8): todavía no.
 */
final class Recorder {
    private Recorder() { }

    interface Ev { void ev(JSONObject o); }

    private static volatile boolean on = false, stopAsked = false;
    private static Thread th;
    private static long startedAt = 0, bytes = 0;
    private static String curName = "";

    static boolean on() { return on; }

    static JSONObject state() {
        JSONObject j = new JSONObject();
        try { j.put("on", on); j.put("ms", on ? System.currentTimeMillis() - startedAt : 0); j.put("bytes", bytes); j.put("name", curName); } catch (Exception ignored) { }
        return j;
    }

    private static JSONObject o(String st) { JSONObject j = new JSONObject(); try { j.put("state", st); } catch (Exception ignored) { } return j; }

    static void stop() { stopAsked = true; Thread t = th; if (t != null) t.interrupt(); }

    static synchronized boolean start(final Context ctx, final String url, final String station, final Ev ev) {
        if (on) return false;
        on = true; stopAsked = false; bytes = 0; startedAt = System.currentTimeMillis();
        final String stamp = new SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(new Date());
        curName = Edit.clean(station == null || station.isEmpty() ? "Radio" : station) + " · " + stamp;
        th = new Thread(new Runnable() { public void run() { loop(ctx, url, ev); } }, "pm-rec");
        th.start();
        return true;
    }

    /* ---- el archivo de salida ---- */
    private static Uri outUri; private static File outFile; private static OutputStream out; private static String outMime = "audio/mpeg", outExt = "mp3";

    private static void openOut(Context ctx, String mime) throws Exception {
        outMime = mime; outExt = mime.contains("aac") || mime.contains("mp4") ? "aac" : mime.contains("ogg") ? "ogg" : "mp3";
        String display = curName + "." + outExt;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, display);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            String dir = Build.VERSION.SDK_INT >= 31 ? Environment.DIRECTORY_RECORDINGS + "/Prometeo" : Environment.DIRECTORY_MUSIC + "/Prometeo/Grabaciones";
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            v.put(MediaStore.Audio.Media.IS_MUSIC, 0);
            if (Build.VERSION.SDK_INT >= 31) v.put(MediaStore.Audio.Media.IS_RECORDING, 1);
            Uri col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            outUri = ctx.getContentResolver().insert(col, v);
            if (outUri == null) throw new Exception("insert");
            out = ctx.getContentResolver().openOutputStream(outUri);
            if (out == null) throw new Exception("open");
        } else {
            File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Prometeo/Grabaciones");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("dir");
            outFile = new File(dir, display);
            out = new FileOutputStream(outFile);
        }
    }

    private static String closeOut(Context ctx) {
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        out = null;
        String uri = "";
        try {
            if (outUri != null) {
                if (bytes < 4096) { ctx.getContentResolver().delete(outUri, null, null); }
                else { ContentValues v2 = new ContentValues(); v2.put(MediaStore.MediaColumns.IS_PENDING, 0); ctx.getContentResolver().update(outUri, v2, null, null); uri = outUri.toString(); Library.allowOwn(ctx, uri); }
            } else if (outFile != null) {
                if (bytes < 4096) { outFile.delete(); }
                else { MediaScannerConnection.scanFile(ctx, new String[]{ outFile.getPath() }, new String[]{ outMime }, null); uri = Uri.fromFile(outFile).toString(); Library.allowOwn(ctx, uri); }
            }
        } catch (Exception ignored) { }
        outUri = null; outFile = null;
        return uri;
    }

    /* .pls / .m3u de texto → el primer link de audio. HLS (#EXT-X) → null */
    private static String resolveList(String body) {
        if (body.contains("#EXT-X-")) return null;
        for (String line : body.split("[\r\n]+")) {
            String l = line.trim();
            int i = l.indexOf("http");
            if (l.toLowerCase(Locale.US).startsWith("file") && i > 0) return l.substring(i).trim();
            if (l.startsWith("http")) return l;
        }
        return null;
    }

    private static HttpURLConnection open(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(12000); c.setReadTimeout(20000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "PrometeoPlayer");
        c.setRequestProperty("Icy-MetaData", "0");
        return c;
    }

    private static void loop(Context ctx, String url0, Ev ev) {
        String url = url0; String err = "";
        int fails = 0;
        byte[] buf = new byte[16384];
        long lastTick = 0;
        try {
            while (!stopAsked) {
                HttpURLConnection c = null; InputStream in = null;
                try {
                    c = open(url);
                    int code = c.getResponseCode();
                    if (code >= 400) throw new Exception("http " + code);
                    String ct = String.valueOf(c.getContentType()).toLowerCase(Locale.US);
                    if (ct.contains("mpegurl") || ct.contains("scpls") || ct.contains("x-mpegurl") || ct.startsWith("text/") || url.toLowerCase(Locale.US).matches(".*\\.(m3u8?|pls)(\\?.*)?$")) {
                        StringBuilder sb = new StringBuilder();
                        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                        String ln; int n = 0; while ((ln = r.readLine()) != null && n++ < 200) sb.append(ln).append('\n');
                        r.close();
                        String nx = resolveList(sb.toString());
                        if (nx == null) { err = "hls"; break; }
                        url = nx; continue;
                    }
                    if (out == null) openOut(ctx, ct.contains("aac") || ct.contains("aacp") ? "audio/aac" : ct.contains("ogg") ? "audio/ogg" : "audio/mpeg");
                    in = c.getInputStream();
                    fails = 0;
                    int n;
                    while (!stopAsked && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n); bytes += n;
                        long now = System.currentTimeMillis();
                        if (now - lastTick > 1000) { lastTick = now; JSONObject j = o("on"); j.put("ms", now - startedAt); j.put("bytes", bytes); ev.ev(j); }
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    if (stopAsked) break;
                    err = e.getMessage() == null ? "net" : e.getMessage();
                    if (out == null && ++fails >= 3) break;        /* nunca llegó a grabar nada */
                    if (++fails > 40) break;                       /* ~2 min sin señal */
                    JSONObject j = o("retry"); try { j.put("ms", System.currentTimeMillis() - startedAt); j.put("bytes", bytes); } catch (Exception ignored) { } ev.ev(j);
                    try { Thread.sleep(fails < 5 ? 2000 : 5000); } catch (InterruptedException ie) { break; }
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { }
                    if (c != null) c.disconnect();
                }
                if (stopAsked) break;
            }
        } finally {
            long ms = System.currentTimeMillis() - startedAt; long b = bytes;
            String uri = closeOut(ctx);
            on = false; th = null;
            JSONObject j;
            if (!uri.isEmpty()) { j = o("saved"); try { j.put("uri", uri); j.put("name", curName + "." + outExt); j.put("ms", ms); j.put("bytes", b); j.put("mime", outMime); j.put("cut", !stopAsked); } catch (Exception ignored) { } }
            else { j = o("error"); try { j.put("msg", err.isEmpty() ? "empty" : err); } catch (Exception ignored) { } }
            ev.ev(j);
        }
    }
}
