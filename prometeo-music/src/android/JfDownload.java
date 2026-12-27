package com.prometeo.music;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** V52-2 📥 Descargar un video de TU servidor Jellyfin al teléfono (Películas › Prometeo), solo si el servidor lo permite.
    Se guarda como «pendiente» mientras baja: si se cancela o falla, se quita lo a medio bajar (es un archivo que Prometeo
    misma estaba creando; nunca se toca nada que ya estuviera en el teléfono). */
final class JfDownload {
    interface Progress { void on(long done, long total); }
    static volatile boolean cancel = false;

    static long freeBytes() {
        try { StatFs s = new StatFs(Environment.getExternalStorageDirectory().getPath()); return s.getAvailableBytes(); } catch (Exception e) { return -1; }
    }

    /** Devuelve [uri, nombre] */
    static String[] run(Context ctx, String url, String name, String ext, Progress pr) throws Exception {
        cancel = false;
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", " ").trim(); if (safe.isEmpty()) safe = "video";
        if (safe.length() > 80) safe = safe.substring(0, 80).trim();
        ext = ext == null || !ext.matches("[a-z0-9]{2,5}") ? "mp4" : ext;
        String mime = "mp4".equals(ext) || "m4v".equals(ext) ? "video/mp4" : "webm".equals(ext) ? "video/webm" : "mkv".equals(ext) ? "video/x-matroska" : "video/*";
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000); h.setReadTimeout(30000); h.setInstanceFollowRedirects(true);
        h.setRequestProperty("User-Agent", "PrometeoPlayer");
        int code = h.getResponseCode();
        if (code == 401 || code == 403) throw new Exception("denied");
        if (code >= 400) throw new Exception("http" + code);
        long total = h.getContentLengthLong();
        long free = freeBytes();
        if (total > 0 && free > 0 && total + 50L * 1024 * 1024 > free) { h.disconnect(); throw new Exception("space"); }
        String display = safe + "." + ext;
        InputStream in = h.getInputStream();
        Uri u = null; File out = null; OutputStream os = null; boolean ok = false;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, display);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Prometeo");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                u = ctx.getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (u == null) throw new Exception("insert");
                os = ctx.getContentResolver().openOutputStream(u);
            } else {
                File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Prometeo");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("dir");
                out = new File(dir, display);
                for (int k = 2; out.exists() && k < 999; k++) out = new File(dir, safe + " (" + k + ")." + ext);
                os = new FileOutputStream(out);
            }
            if (os == null) throw new Exception("open");
            byte[] b = new byte[128 * 1024]; int n; long done = 0, last = 0;
            while ((n = in.read(b)) > 0) {
                if (cancel) throw new Exception("cancel");
                os.write(b, 0, n); done += n;
                long now = System.currentTimeMillis();
                if (now - last > 400) { last = now; pr.on(done, total); }
            }
            os.close(); os = null;
            pr.on(done, total);
            if (u != null) { ContentValues v2 = new ContentValues(); v2.put(MediaStore.MediaColumns.IS_PENDING, 0); ctx.getContentResolver().update(u, v2, null, null);
                Library.allowOwn(ctx, u.toString()); ok = true; return new String[]{ u.toString(), display }; }
            MediaScannerConnection.scanFile(ctx, new String[]{ out.getPath() }, new String[]{ mime }, null);
            Library.allowOwn(ctx, Uri.fromFile(out).toString());
            ok = true; return new String[]{ Uri.fromFile(out).toString(), out.getName() };
        } finally {
            try { in.close(); } catch (Exception ignored) { }
            if (os != null) try { os.close(); } catch (Exception ignored) { }
            try { h.disconnect(); } catch (Exception ignored) { }
            /* lo que Prometeo estaba creando y quedó a medias se quita */
            if (!ok) { if (u != null) try { ctx.getContentResolver().delete(u, null, null); } catch (Exception ignored) { }
                       if (out != null) try { out.delete(); } catch (Exception ignored) { } }
        }
    }
}
