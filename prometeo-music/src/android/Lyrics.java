package com.prometeo.music;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * v48 — 📝 Letra de una canción: un archivo con el MISMO nombre en la MISMA carpeta
 * ("Mi canción.mp3" → "Mi canción.lrc" con tiempos, o ".txt" fija). Nunca busca en internet.
 * Ojo: desde Android 11 Android solo deja leer archivos de música, no .lrc/.txt sueltos; por eso a veces
 * no se encuentra aunque esté ahí. Funciona siempre en memorias USB/SD con permiso, y con "📂 Elegir archivo de letra".
 */
final class Lyrics {
    private Lyrics() { }
    private static final String[] EXT = { ".lrc", ".LRC", ".Lrc", ".txt", ".TXT" };
    private static final int MAX = 256 * 1024;

    static JSONObject find(Context ctx, JSONObject j) throws Exception {
        if (j == null) return null;
        String u = j.optString("uri", "");
        if (!u.isEmpty()) return fromDocument(ctx, Uri.parse(u));
        long mid = j.optLong("mid", -1);
        return mid >= 0 ? fromMediaStore(ctx, mid) : null;
    }

    /* ---- canción del teléfono (MediaStore) ---- */
    @SuppressWarnings("deprecation")
    private static JSONObject fromMediaStore(Context ctx, long mid) {
        String path = null, display = null, rel = null, vol = null;
        Cursor c = null;
        try {
            /* v48b: también el "volumen" (memoria interna o la SD/USB): cada memoria tiene su propio registro */
            String[] cols = Build.VERSION.SDK_INT >= 29
                    ? new String[]{ MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME }
                    : new String[]{ MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME };
            c = ctx.getContentResolver().query(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mid), cols, null, null, null);
            if (c != null && c.moveToFirst()) {
                path = c.isNull(0) ? null : c.getString(0);
                display = c.isNull(1) ? null : c.getString(1);
                if (cols.length > 2 && !c.isNull(2)) rel = c.getString(2);
                if (cols.length > 3 && !c.isNull(3)) vol = c.getString(3);
            }
        } catch (Exception ignored) {
        } finally { if (c != null) c.close(); }
        /* 1) al lado del archivo (Android 10 o menos, o si Android lo deja) */
        if (path != null) {
            String base = stripExt(path);
            for (String e : EXT) {
                File f = new File(base + e);
                try { if (f.isFile() && f.canRead()) { JSONObject r = read(new FileInputStream(f), e); if (r != null) return r; } } catch (Exception ignored) { }
            }
        }
        /* 2) Android 11+: si Android lo muestra en sus archivos (en la MISMA memoria que la canción) */
        if (Build.VERSION.SDK_INT >= 29 && display != null && rel != null) {
            JSONObject r = fromFiles(ctx, vol, rel, stripExt(display));
            if (r != null) return r;
            /* 3) recién copiado y Android aún no lo anotó: se le pide que lo revise una vez y se busca de nuevo */
            if (path != null && scan(ctx, stripExt(path))) { r = fromFiles(ctx, vol, rel, stripExt(display)); if (r != null) return r; }
            /* 4) v48c: desde Android 11 Android esconde los .lrc/.txt de otros (sobre todo en SD/USB). Si la persona ya
               le dio permiso a esa memoria o carpeta (💾 Tarjeta SD/USB), se lee la letra con ese permiso. */
            r = fromTrees(ctx, vol, rel, stripExt(display));
            if (r != null) return r;
        }
        return null;
    }

    private static JSONObject fromFiles(Context ctx, String vol, String rel, String base) {
        if (Build.VERSION.SDK_INT < 29) return null;
        {
            for (String e : EXT) {
                Cursor k = null;
                try {
                    Uri col = MediaStore.Files.getContentUri(vol != null && !vol.isEmpty() ? vol : MediaStore.VOLUME_EXTERNAL);
                    k = ctx.getContentResolver().query(col, new String[]{ MediaStore.MediaColumns._ID },
                            MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[]{ base + e, rel }, null);
                    if (k != null && k.moveToFirst()) {
                        Uri fu = ContentUris.withAppendedId(col, k.getLong(0));
                        JSONObject r = read(ctx.getContentResolver().openInputStream(fu), e);
                        if (r != null) return r;
                    }
                } catch (Exception ignored) {
                } finally { if (k != null) k.close(); }
            }
        }
        return null;
    }

    /** v48c: busca "nombre.lrc/.txt" en la misma carpeta usando las carpetas/memorias que la persona ya autorizó. */
    private static JSONObject fromTrees(Context ctx, String vol, String rel, String base) {
        if (Build.VERSION.SDK_INT < 29 || rel == null || base == null) return null;
        String r = rel.endsWith("/") ? rel : rel + "/";
        boolean prim = vol == null || vol.isEmpty() || MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(vol) || MediaStore.VOLUME_EXTERNAL.equals(vol);
        try {
            for (android.content.UriPermission p : ctx.getContentResolver().getPersistedUriPermissions()) {
                if (!p.isReadPermission()) continue;
                Uri t = p.getUri();
                if (!"com.android.externalstorage.documents".equals(t.getAuthority()) || !DocumentsContract.isTreeUri(t)) continue;
                String tid = DocumentsContract.getTreeDocumentId(t);
                int k = tid == null ? -1 : tid.indexOf(':');
                if (k < 0) continue;
                String tvol = tid.substring(0, k), tpath = tid.substring(k + 1);
                boolean same = prim ? "primary".equalsIgnoreCase(tvol) : tvol.equalsIgnoreCase(vol);
                if (!same) continue;
                if (!tpath.isEmpty() && !(r).startsWith(tpath.endsWith("/") ? tpath : tpath + "/")) continue;
                for (String e : EXT) {
                    try {
                        Uri d = DocumentsContract.buildDocumentUriUsingTree(t, tvol + ":" + r + base + e);
                        JSONObject o = read(ctx.getContentResolver().openInputStream(d), e);
                        if (o != null) return o;
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Pide a Android que anote los .lrc/.txt con ese nombre (si existen). Espera hasta 3 s. */
    private static boolean scan(Context ctx, String basePath) {
        java.util.List<String> ps = new java.util.ArrayList<>();
        for (String e : EXT) ps.add(basePath + e);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(ps.size());
        final boolean[] any = { false };
        try {
            android.media.MediaScannerConnection.scanFile(ctx, ps.toArray(new String[0]), null, new android.media.MediaScannerConnection.OnScanCompletedListener() {
                public void onScanCompleted(String path, Uri uri) { if (uri != null) any[0] = true; done.countDown(); }
            });
            done.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) { }
        return any[0];
    }

    /* ---- canción de una memoria USB/SD con permiso (documento) ---- */
    private static JSONObject fromDocument(Context ctx, Uri u) {
        try {
            if (!Library.uriAllowed(ctx, u) || !DocumentsContract.isDocumentUri(ctx, u)) return null;
            String id = DocumentsContract.getDocumentId(u);
            String base = stripExt(id);
            if (base.equals(id)) return null;
            boolean tree = Build.VERSION.SDK_INT >= 24 && DocumentsContract.isTreeUri(u);
            for (String e : EXT) {
                Uri sib = tree ? DocumentsContract.buildDocumentUriUsingTree(u, base + e) : DocumentsContract.buildDocumentUri(u.getAuthority(), base + e);
                try { JSONObject r = read(ctx.getContentResolver().openInputStream(sib), e); if (r != null) return r; } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String stripExt(String s) {
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf(':'));
        int dot = s.lastIndexOf('.');
        return dot > slash ? s.substring(0, dot) : s;
    }

    private static JSONObject read(InputStream in, String ext) throws Exception {
        if (in == null) return null;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try { byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) { bo.write(b, 0, n); if (bo.size() > MAX) return null; } } finally { in.close(); }
        byte[] b = bo.toByteArray();
        String text;
        try {   /* UTF-8; si no lo es, Latin-1 (letras viejas de Windows) */
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) { text = new String(b, StandardCharsets.ISO_8859_1); }
        if (text.startsWith("﻿")) text = text.substring(1);
        if (text.trim().isEmpty()) return null;
        return new JSONObject().put("text", text).put("kind", ext.toLowerCase().equals(".lrc") ? "lrc" : "txt");
    }
}
