package com.prometeo.music;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;

import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;

/**
 * v48 — 🎨 Portadas para Android Auto, hechas en el teléfono (nada sale a internet).
 *  /c/<tipo>/<RRGGBB>  portada del skin: aro de color + ♪ · 📻 · ★ · 🔥 · 🕘 · lista · 🔀 · ▶ · 👤 · 💿 · 📁 · 🔤
 *  /t/<pestaña>        ícono blanco simple de las pestañas (Inicio · Música · Listas · Radio)
 *  /m/<id>/<RRGGBB>    portada que trae la canción (si no trae, la del skin)
 *  /r/<id>/<RRGGBB>    logo de la emisora que puso la persona (si no tiene, la del skin)
 * No es público: solo lo puede leer quien Prometeo deje (Android Auto), ver AutoService.grant.
 */
public class AutoArt extends ContentProvider {
    static String authority(Context ctx) { return ctx.getPackageName() + ".prometeoart"; }
    static Uri base(Context ctx) { return Uri.parse("content://" + authority(ctx) + "/"); }
    static String hex(int c) { return String.format("%06x", c & 0xffffff); }

    static Uri cover(Context ctx, String kind, int acc) { return Uri.parse("content://" + authority(ctx) + "/c/" + kind + "/" + hex(acc)); }
    static Uri tab(Context ctx, String kind) { return Uri.parse("content://" + authority(ctx) + "/t/" + kind); }
    static Uri song(Context ctx, long mid, int acc) { return Uri.parse("content://" + authority(ctx) + "/m/" + mid + "/" + hex(acc)); }
    static Uri radio(Context ctx, String id, int acc) { return Uri.parse("content://" + authority(ctx) + "/r/" + Uri.encode(id) + "/" + hex(acc)); }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "image/png"; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }

    static File dir(Context ctx) { File d = new File(ctx.getCacheDir(), "autoart"); if (!d.isDirectory()) d.mkdirs(); return d; }
    /** Al cambiar de skin se borran las portadas viejas (se vuelven a hacer al verlas) */
    static void clear(Context ctx) { File[] fs = dir(ctx).listFiles(); if (fs != null) for (File f : fs) f.delete(); }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("solo lectura");
        Context ctx = getContext();
        java.util.List<String> p = uri.getPathSegments();
        if (ctx == null || p.size() < 2) throw new FileNotFoundException();
        String key = (p.get(0) + "_" + p.get(1) + (p.size() > 2 ? "_" + p.get(2) : "")).replaceAll("[^A-Za-z0-9_.-]", "_");
        File f = new File(dir(ctx), key + ".png");
        if (!f.isFile() || f.length() == 0) {
            Bitmap b = make(ctx, p);
            if (b == null) throw new FileNotFoundException();
            try { FileOutputStream o = new FileOutputStream(f); try { b.compress(Bitmap.CompressFormat.PNG, 100, o); } finally { o.close(); } }
            catch (Exception e) { throw new FileNotFoundException(); }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private static int acc(String h) { try { return 0xff000000 | Integer.parseInt(h, 16); } catch (Exception e) { return 0xff00e5ff; } }

    private static Bitmap make(Context ctx, java.util.List<String> p) {
        String t = p.get(0);
        if ("c".equals(t) && p.size() > 2) return skinCover(p.get(1), acc(p.get(2)), 192);
        if ("t".equals(t)) return tabIcon(p.get(1), 96);
        if ("m".equals(t) && p.size() > 2) {
            Bitmap b = null;
            try { b = songArt(ctx, Long.parseLong(p.get(1)), 256); } catch (Exception ignored) { }
            return b != null ? b : skinCover("note", acc(p.get(2)), 192);
        }
        if ("r".equals(t) && p.size() > 2) {
            Bitmap b = radioLogo(ctx, p.get(1));
            return b != null ? b : skinCover("radio", acc(p.get(2)), 192);
        }
        return null;
    }

    /** La portada que trae el archivo (sin internet) */
    static Bitmap songArt(Context ctx, long mid, int size) {
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mid);
        return songArt(ctx, u, size);
    }
    static Bitmap songArt(Context ctx, Uri u, int size) {
        if (Build.VERSION.SDK_INT >= 29) {
            try { return ctx.getContentResolver().loadThumbnail(u, new Size(size, size), null); } catch (Exception ignored) { }
        }
        /* v51c-3: si Android no la tiene (memoria SD/USB que no revisó), se lee del archivo mismo, solo leyendo */
        byte[] pic = embedded(ctx, u, 0);
        if (pic == null) pic = embedded(ctx, u, 1);
        if (pic == null) pic = embedded(ctx, u, 2);
        if (pic == null) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
            int smp = 1; while (o.outWidth / (smp * 2) >= size && o.outHeight / (smp * 2) >= size) smp *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options(); o2.inSampleSize = smp;
            Bitmap bm = BitmapFactory.decodeByteArray(pic, 0, pic.length, o2);
            return bm == null ? null : scale(bm, size);
        } catch (Throwable e) { return null; }
    }
    /** portada que trae el archivo: 0 = por la dirección · 1 = abriendo el archivo (SD con permiso) · 2 = por su ruta (MediaStore) */
    private static byte[] embedded(Context ctx, Uri u, int how) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        android.os.ParcelFileDescriptor pfd = null;
        try {
            if (how == 0) r.setDataSource(ctx, u);
            else if (how == 1) { pfd = ctx.getContentResolver().openFileDescriptor(u, "r"); if (pfd == null) return null; r.setDataSource(pfd.getFileDescriptor()); }
            else {
                if (!"media".equals(u.getAuthority())) return null;
                String path = null;
                try (android.database.Cursor c = ctx.getContentResolver().query(u, new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
                    if (c != null && c.moveToFirst()) path = c.getString(0);
                }
                if (path == null || !new java.io.File(path).canRead()) return null;
                r.setDataSource(path);
            }
            return r.getEmbeddedPicture();
        } catch (Throwable e) { return null; }
        finally { try { r.release(); } catch (Exception ignored) { } try { if (pfd != null) pfd.close(); } catch (Exception ignored) { } }
    }

    static Bitmap radioLogo(Context ctx, String id) {
        try {
            JSONObject st = AutoService.station(ctx, id);
            String lg = st == null ? "" : st.optString("lg", "");
            if (lg.isEmpty()) return null;
            int k = lg.indexOf(',');
            byte[] b = Base64.decode(k >= 0 ? lg.substring(k + 1) : lg, Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(b, 0, b.length);
            return bmp == null ? null : scale(bmp, 256);
        } catch (Exception e) { return null; }
    }

    static Bitmap scale(Bitmap b, int max) {
        int m = Math.max(b.getWidth(), b.getHeight());
        if (m <= max) return b;
        float k = (float) max / m;
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
    }

    /** Claro (azul oscuro) o B/N: se ve sobre el fondo negro de Android Auto */
    static int onDark(int acc) {
        float[] hsv = new float[3]; Color.colorToHSV(acc, hsv);
        if (hsv[2] < 0.75f) hsv[2] = 0.85f;
        if (hsv[1] > 0.05f && hsv[1] < 0.6f) hsv[1] = 0.6f;
        return Color.HSVToColor(hsv);
    }

    /** Cuadro oscuro con un brillo del color del skin, aro de color y el símbolo en el centro */
    static Bitmap skinCover(String kind, int acc, int S) {
        acc = onDark(acc);
        Bitmap b = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        int dark = blend(0xff121212, acc, 0.22f), darker = blend(0xff0a0a0a, acc, 0.08f);
        bg.setShader(new LinearGradient(0, 0, S, S, dark, darker, Shader.TileMode.CLAMP));
        float r = S * 0.14f;
        c.drawRoundRect(new RectF(0, 0, S, S), r, r, bg);
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(S * 0.055f); ring.setColor(acc);
        float cx = S / 2f, cy = S / 2f, rr = S * 0.31f;
        c.drawCircle(cx, cy, rr, ring);
        String g; boolean emoji = false;
        switch (kind) {
            case "radio": g = "📻"; emoji = true; break;
            case "star": g = "★"; break;
            case "fire": g = "🔥"; emoji = true; break;
            case "clock": g = "🕘"; emoji = true; break;
            case "mix": g = "🔀"; emoji = true; break;
            case "play": g = "▶"; break;
            case "artist": g = "👤"; emoji = true; break;
            case "album": g = "💿"; emoji = true; break;
            case "folder": g = "📁"; emoji = true; break;
            case "az": g = "🔤"; emoji = true; break;
            case "list": g = "≡"; break;
            default: g = "♪";
        }
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setColor(emoji ? Color.WHITE : acc);
        tp.setTypeface(Typeface.DEFAULT_BOLD);
        tp.setTextSize(S * (emoji ? 0.26f : ("list".equals(kind) ? 0.36f : 0.30f)));
        Paint.FontMetrics fm = tp.getFontMetrics();
        c.drawText(g, cx, cy - (fm.ascent + fm.descent) / 2f, tp);
        return b;
    }

    private static int blend(int a, int b, float k) {
        int r = Math.round(Color.red(a) * (1 - k) + Color.red(b) * k);
        int g = Math.round(Color.green(a) * (1 - k) + Color.green(b) * k);
        int bl = Math.round(Color.blue(a) * (1 - k) + Color.blue(b) * k);
        return Color.rgb(r, g, bl);
    }

    /** Íconos BLANCOS simples para las 4 pestañas (no emojis) */
    static Bitmap tabIcon(String kind, int S) {
        Bitmap b = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        float u = S / 24f;
        Path path = new Path();
        switch (kind) {
            case "home":   /* casita */
                path.moveTo(12 * u, 3 * u); path.lineTo(2.5f * u, 11.5f * u); path.lineTo(5 * u, 11.5f * u); path.lineTo(5 * u, 21 * u);
                path.lineTo(10 * u, 21 * u); path.lineTo(10 * u, 15 * u); path.lineTo(14 * u, 15 * u); path.lineTo(14 * u, 21 * u);
                path.lineTo(19 * u, 21 * u); path.lineTo(19 * u, 11.5f * u); path.lineTo(21.5f * u, 11.5f * u); path.close();
                c.drawPath(path, p); break;
            case "music":  /* corchea */
                c.drawCircle(8 * u, 17.5f * u, 3.5f * u, p);
                c.drawRect(10 * u, 3 * u, 12 * u, 17.5f * u, p);
                path.moveTo(12 * u, 3 * u); path.lineTo(19 * u, 5.5f * u); path.lineTo(19 * u, 9 * u); path.lineTo(12 * u, 6.5f * u); path.close();
                c.drawPath(path, p); break;
            case "lists":  /* tres renglones con punto */
                for (int i = 0; i < 3; i++) {
                    float y = (6 + i * 6) * u;
                    c.drawCircle(4.5f * u, y, 1.6f * u, p);
                    c.drawRoundRect(new RectF(8 * u, y - 1.1f * u, 21 * u, y + 1.1f * u), u, u, p);
                }
                break;
            default:       /* radio: caja con bocina y antena */
                c.drawRoundRect(new RectF(2.5f * u, 8 * u, 21.5f * u, 20.5f * u), 2 * u, 2 * u, p);
                Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG); cut.setColor(Color.TRANSPARENT);
                cut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
                c.drawCircle(8 * u, 14.25f * u, 3.4f * u, cut);
                c.drawRect(13.5f * u, 11.5f * u, 19 * u, 12.8f * u, cut);
                c.drawRect(13.5f * u, 15.5f * u, 19 * u, 16.8f * u, cut);
                Paint ant = new Paint(Paint.ANTI_ALIAS_FLAG); ant.setColor(Color.WHITE); ant.setStrokeWidth(1.6f * u); ant.setStrokeCap(Paint.Cap.ROUND);
                c.drawLine(6 * u, 8 * u, 17 * u, 3 * u, ant);
        }
        return b;
    }
}
