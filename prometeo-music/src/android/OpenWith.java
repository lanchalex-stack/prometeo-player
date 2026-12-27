package com.prometeo.music;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * V52 — 📥 «Abrir con Prometeo» (boceto bocetos_letras/boceto_abrir_con.png, aprobado 23 dic 2026).
 * Canciones, videos y letras (.lrc / .txt) que la persona abre desde otra app (WhatsApp, Archivos, el navegador).
 * - Lo abierto suena/se ve AL INSTANTE y NO se agrega solo: la persona decide con «＋ Agregar».
 * - Primero se mira si ESE archivo ya está en el teléfono (mismo tamaño y duración; WhatsApp le cambia el nombre):
 *   si está, se usa ese y no se copia nada.
 * - Si no está: una canción se puede copiar (preguntando) a Música/Prometeo; un video NUNCA se copia.
 * - Prometeo nunca mueve ni borra el archivo original.
 */
final class OpenWith {
    private OpenWith() { }

    static boolean is(Intent i) {
        return i != null && Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null
                && ("content".equals(i.getData().getScheme()) || "file".equals(i.getData().getScheme()))
                && i.getStringExtra("pwC") == null;
    }

    /** Qué llegó: {kind: audio|video|lyric, uri, name, size, mime, from, mid?, text?} */
    static JSONObject describe(Context c, Intent i) {
        JSONObject o = new JSONObject();
        try {
            Uri u = i.getData(); ContentResolver cr = c.getContentResolver();
            String mime = i.getType(); if (mime == null) try { mime = cr.getType(u); } catch (Exception ignored) { }
            String name = ""; long size = -1;
            try (Cursor q = cr.query(u, new String[]{ OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE }, null, null, null)) {
                if (q != null && q.moveToFirst()) { name = q.getString(0); if (!q.isNull(1)) size = q.getLong(1); }
            } catch (Exception ignored) { }
            if (name == null || name.isEmpty()) name = u.getLastPathSegment() == null ? "archivo" : u.getLastPathSegment();
            String low = name.toLowerCase(java.util.Locale.ROOT); mime = mime == null ? "" : mime.toLowerCase(java.util.Locale.ROOT);
            String kind = mime.startsWith("audio/") ? "audio" : mime.startsWith("video/") ? "video"
                    : (low.endsWith(".lrc") || low.endsWith(".txt") || mime.startsWith("text/") || mime.contains("lrc")) ? "lyric" : "";
            if (kind.isEmpty()) { if (low.matches(".*\\.(mp3|m4a|aac|flac|ogg|opus|wav)$")) kind = "audio"; else if (low.matches(".*\\.(mp4|mkv|webm|3gp|mov)$")) kind = "video"; }
            Library.allowOpened(u);
            o.put("kind", kind); o.put("uri", u.toString()); o.put("name", name); o.put("size", size); o.put("mime", mime);
            String from = ""; try { Uri ref = i.getParcelableExtra(Intent.EXTRA_REFERRER); if (ref != null) from = ref.getHost(); } catch (Exception ignored) { }
            if (from.isEmpty() && u.getAuthority() != null) from = u.getAuthority();
            o.put("from", from);
            if ("lyric".equals(kind)) o.put("text", readText(c, u));
            else if (!kind.isEmpty() && size > 0) { long mid = findSame(c, u, size, "video".equals(kind)); if (mid >= 0) o.put("mid", mid); }
        } catch (Exception e) { try { o.put("kind", ""); } catch (Exception ignored) { } }
        return o;
    }

    static String readText(Context c, Uri u) {
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            if (in == null) return "";
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0 && bo.size() < 256 * 1024) bo.write(b, 0, n);
            byte[] d = bo.toByteArray(); int off = (d.length >= 3 && (d[0] & 255) == 0xEF && (d[1] & 255) == 0xBB && (d[2] & 255) == 0xBF) ? 3 : 0;
            String s = new String(d, off, d.length - off, StandardCharsets.UTF_8);
            if (s.indexOf('\uFFFD') >= 0) s = new String(d, off, d.length - off, StandardCharsets.ISO_8859_1);   /* letras viejas en Latin-1 */
            return s;
        } catch (Exception e) { return ""; }
    }

    /** ¿Ya está ese mismo archivo en el teléfono? (mismo tamaño exacto; y misma duración si se puede leer) → su número o -1 */
    static long findSame(Context c, Uri u, long size, boolean video) {
        try {
            Uri col = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            if ("media".equals(u.getAuthority())) { try { return ContentUris.parseId(u); } catch (Exception ignored) { } }
            try (Cursor q = c.getContentResolver().query(col, new String[]{ MediaStore.MediaColumns._ID }, MediaStore.MediaColumns.SIZE + " = ?", new String[]{ String.valueOf(size) }, null)) {
                if (q != null && q.getCount() == 1 && q.moveToFirst()) return q.getLong(0);
                if (q != null && q.getCount() > 1 && q.getCount() < 20 && q.moveToFirst()) {
                    long d0 = durOf(c, u);
                    do { long id = q.getLong(0); long d1 = durOf(c, ContentUris.withAppendedId(col, id)); if (d0 > 0 && Math.abs(d0 - d1) < 1500) return id; } while (q.moveToNext());
                }
            }
        } catch (Exception ignored) { }
        return -1;
    }
    private static long durOf(Context c, Uri u) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try { r.setDataSource(c, u); String d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION); return d == null ? 0 : Long.parseLong(d); }
        catch (Exception e) { return 0; } finally { try { r.release(); } catch (Exception ignored) { } }
    }

    /** Una CANCIÓN que no está en el teléfono: copia (preguntando antes en la app) a Música/Prometeo. Los videos nunca. */
    static JSONObject copySong(Context c, Uri src, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new Exception("old");
        String display = Edit.clean(name == null || name.isEmpty() ? "Cancion" : name.replaceAll("\\.[A-Za-z0-9]{2,4}$", ""));
        String ext = name != null && name.matches(".*\\.[A-Za-z0-9]{2,4}$") ? name.substring(name.lastIndexOf('.')) : ".mp3";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, display + ext);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || !mime.startsWith("audio/") ? "audio/mpeg" : mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Prometeo");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1); v.put(MediaStore.Audio.Media.IS_MUSIC, 1);
        Uri u = c.getContentResolver().insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (u == null) throw new Exception("insert");
        try (InputStream in = c.getContentResolver().openInputStream(src); OutputStream os = c.getContentResolver().openOutputStream(u)) {
            if (in == null || os == null) throw new Exception("open");
            byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) os.write(b, 0, n);
        }
        ContentValues v2 = new ContentValues(); v2.put(MediaStore.MediaColumns.IS_PENDING, 0); c.getContentResolver().update(u, v2, null, null);
        JSONObject o = new JSONObject(); o.put("mid", ContentUris.parseId(u)); o.put("uri", u.toString()); return o;
    }
}
