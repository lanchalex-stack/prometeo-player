package com.prometeo.music;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * V52 — 🎞️ Hacer GIF de un tramo de video (boceto bocetos_gif/boceto_hacer_gif.png, aprobado 23 dic 2026).
 * Hasta 5 s, una sola calidad (≈360 px de ancho, 10 cuadros por segundo). Los cuadros los saca Android del video
 * (MediaMetadataRetriever) y el GIF lo arma Prometeo aquí mismo: paleta de 256 colores para todo el GIF (corte por la
 * mediana) y compresión LZW estándar. El video original NO se toca: el GIF es un archivo nuevo en Pictures/Prometeo.
 */
final class GifMaker {
    private GifMaker() { }

    interface Ev { void ev(JSONObject o); }
    private static volatile boolean cancel = false, busy = false;
    static void cancel() { cancel = true; }
    static boolean busy() { return busy; }

    private static JSONObject o(String type) { JSONObject j = new JSONObject(); try { j.put("type", type); } catch (Exception ignored) { } return j; }

    static void make(final Context ctx, final Uri src, final long aMs, final long bMs, final String name, final Ev ev) {
        if (busy) { JSONObject j = o("error"); try { j.put("msg", "busy"); } catch (Exception ignored) { } ev.ev(j); return; }
        busy = true; cancel = false;
        new Thread(new Runnable() { public void run() {
            MediaMetadataRetriever mr = new MediaMetadataRetriever();
            try {
                if ("http".equals(src.getScheme()) || "https".equals(src.getScheme())) mr.setDataSource(src.toString(), new java.util.HashMap<String, String>());   /* 🎬 video de Jellyfin */
                else mr.setDataSource(ctx, src);
                int vw = 0, vh = 0, rot = 0;
                try { vw = Integer.parseInt(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)); vh = Integer.parseInt(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)); } catch (Exception ignored) { }
                try { rot = Integer.parseInt(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)); } catch (Exception ignored) { }
                if (rot == 90 || rot == 270) { int t = vw; vw = vh; vh = t; }
                if (vw <= 0 || vh <= 0) { vw = 640; vh = 360; }
                int W = Math.min(360, vw), H = Math.max(2, Math.round(W * (float) vh / vw));
                if (H > 480) { H = 480; W = Math.max(2, Math.round(H * (float) vw / vh)); }
                long dur = Math.max(200, Math.min(5000, bMs - aMs));
                int fps = 10, n = Math.max(2, (int) (dur * fps / 1000));
                int[][] frames = new int[n][];
                for (int i = 0; i < n; i++) {
                    if (cancel) throw new InterruptedException();
                    long us = (aMs + (long) i * 1000 / fps) * 1000L;
                    Bitmap bm = Build.VERSION.SDK_INT >= 27
                            ? mr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, W, H)
                            : mr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST);
                    if (bm == null && i > 0) { frames[i] = frames[i - 1]; continue; }
                    if (bm == null) throw new Exception("frame");
                    if (bm.getWidth() != W || bm.getHeight() != H) { Bitmap s2 = Bitmap.createScaledBitmap(bm, W, H, true); if (s2 != bm) bm.recycle(); bm = s2; }
                    int[] px = new int[W * H]; bm.getPixels(px, 0, W, 0, 0, W, H); bm.recycle();
                    frames[i] = px;
                    JSONObject p = o("progress"); p.put("p", (int) (i * 70.0 / n)); ev.ev(p);
                }
                int[] pal = palette(frames);
                byte[] lut = new byte[1 << 15]; boolean[] has = new boolean[1 << 15];
                ByteArrayOutputStream gif = new ByteArrayOutputStream(1 << 20);
                header(gif, W, H, pal);
                for (int i = 0; i < n; i++) {
                    if (cancel) throw new InterruptedException();
                    int[] px = frames[i]; byte[] idx = new byte[px.length];
                    for (int k = 0; k < px.length; k++) {
                        int c = px[k], key = ((c >> 9) & 0x7c00) | ((c >> 6) & 0x3e0) | ((c >> 3) & 0x1f);
                        if (!has[key]) { lut[key] = (byte) nearest(pal, c); has[key] = true; }
                        idx[k] = lut[key];
                    }
                    frame(gif, W, H, idx, 100 / fps);
                    JSONObject p = o("progress"); p.put("p", 70 + (int) (i * 29.0 / n)); ev.ev(p);
                }
                gif.write(0x3b);
                String[] r = save(ctx, gif.toByteArray(), name);
                JSONObject d = o("done"); d.put("uri", r[0]); d.put("name", r[1]); d.put("bytes", gif.size()); d.put("w", W); d.put("h", H); ev.ev(d);
            } catch (InterruptedException ie) {
                ev.ev(o("cancel"));
            } catch (Throwable e) {
                JSONObject j = o("error"); try { j.put("msg", String.valueOf(e.getMessage())); } catch (Exception ignored) { } ev.ev(j);
            } finally {
                try { mr.release(); } catch (Exception ignored) { }
                busy = false;
            }
        } }, "pm-gif").start();
    }

    /* ---------- paleta de 256 colores para todo el GIF (corte por la mediana sobre un histograma de 15 bits) ---------- */
    private static int[] palette(int[][] frames) {
        int[] hist = new int[1 << 15];
        for (int[] f : frames) if (f != null) for (int k = 0; k < f.length; k += 3) { int c = f[k]; hist[((c >> 9) & 0x7c00) | ((c >> 6) & 0x3e0) | ((c >> 3) & 0x1f)]++; }
        java.util.ArrayList<int[]> cols = new java.util.ArrayList<>();
        for (int i = 0; i < hist.length; i++) if (hist[i] > 0) cols.add(new int[]{ (i >> 10) & 31, (i >> 5) & 31, i & 31, hist[i] });
        java.util.ArrayList<java.util.List<int[]>> boxes = new java.util.ArrayList<>();
        boxes.add(cols);
        while (boxes.size() < 256) {
            int bi = -1, best = 0, bestCh = 0;
            for (int i = 0; i < boxes.size(); i++) {
                java.util.List<int[]> b = boxes.get(i); if (b.size() < 2) continue;
                for (int ch = 0; ch < 3; ch++) { int mn = 99, mx = -1; for (int[] c : b) { mn = Math.min(mn, c[ch]); mx = Math.max(mx, c[ch]); }
                    int score = (mx - mn) * (int) Math.min(1L << 20, sum(b)); if (score > best) { best = score; bi = i; bestCh = ch; } }
            }
            if (bi < 0) break;
            final int ch = bestCh; java.util.List<int[]> b = boxes.remove(bi);
            java.util.Collections.sort(b, (x, y) -> x[ch] - y[ch]);
            long half = sum(b) / 2, acc = 0; int cut = 1;
            for (int i = 0; i < b.size() - 1; i++) { acc += b.get(i)[3]; if (acc >= half) { cut = i + 1; break; } }
            boxes.add(new java.util.ArrayList<>(b.subList(0, cut))); boxes.add(new java.util.ArrayList<>(b.subList(cut, b.size())));
        }
        int[] pal = new int[256];
        for (int i = 0; i < boxes.size() && i < 256; i++) {
            long r = 0, g = 0, bl = 0, w = 0; for (int[] c : boxes.get(i)) { r += (long) c[0] * c[3]; g += (long) c[1] * c[3]; bl += (long) c[2] * c[3]; w += c[3]; }
            if (w == 0) w = 1;
            pal[i] = ((int) (r * 255 / (31 * w)) << 16) | ((int) (g * 255 / (31 * w)) << 8) | (int) (bl * 255 / (31 * w));
        }
        return pal;
    }
    private static long sum(java.util.List<int[]> b) { long s = 0; for (int[] c : b) s += c[3]; return s; }
    private static int nearest(int[] pal, int c) {
        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255, bi = 0, bd = Integer.MAX_VALUE;
        for (int i = 0; i < pal.length; i++) { int p = pal[i], dr = r - ((p >> 16) & 255), dg = g - ((p >> 8) & 255), db = b - (p & 255);
            int d = 3 * dr * dr + 4 * dg * dg + 2 * db * db; if (d < bd) { bd = d; bi = i; } }
        return bi;
    }

    /* ---------- formato GIF89a ---------- */
    private static void w16(ByteArrayOutputStream o, int v) { o.write(v & 255); o.write((v >> 8) & 255); }
    private static void header(ByteArrayOutputStream o, int W, int H, int[] pal) throws Exception {
        o.write("GIF89a".getBytes("US-ASCII")); w16(o, W); w16(o, H);
        o.write(0xF7); o.write(0); o.write(0);                         /* tabla global de 256 colores */
        for (int p : pal) { o.write((p >> 16) & 255); o.write((p >> 8) & 255); o.write(p & 255); }
        o.write(new byte[]{ 0x21, (byte) 0xFF, 0x0B }); o.write("NETSCAPE2.0".getBytes("US-ASCII")); o.write(new byte[]{ 3, 1, 0, 0, 0 });   /* se repite siempre */
    }
    private static void frame(ByteArrayOutputStream o, int W, int H, byte[] idx, int delayCs) {
        o.write(0x21); o.write(0xF9); o.write(4); o.write(0x04); w16(o, delayCs); o.write(0); o.write(0);
        o.write(0x2C); w16(o, 0); w16(o, 0); w16(o, W); w16(o, H); o.write(0);
        o.write(8); lzw(o, idx);
    }
    /** LZW de GIF (8 bits por color) en sub-bloques de 255 bytes */
    private static void lzw(ByteArrayOutputStream o, byte[] data) {
        final int clear = 256, eoi = 257;
        java.util.HashMap<Integer, Integer> dict = new java.util.HashMap<>(1 << 13);
        int codeSize = 9, next = 258;
        final byte[] blk = new byte[255]; final int[] bl = {0};
        final int[] bitBuf = {0}, bitCnt = {0};
        class W { int size = 9; void put(int code) { bitBuf[0] |= code << bitCnt[0]; bitCnt[0] += size;
            while (bitCnt[0] >= 8) { blk[bl[0]++] = (byte) (bitBuf[0] & 255); bitBuf[0] >>>= 8; bitCnt[0] -= 8; if (bl[0] == 255) { o.write(255); o.write(blk, 0, 255); bl[0] = 0; } } } }
        W w = new W();
        w.put(clear);
        if (data.length == 0) { w.put(eoi); }
        else {
            int prefix = data[0] & 255;
            for (int i = 1; i < data.length; i++) {
                int c = data[i] & 255, key = (prefix << 8) | c;
                Integer v = dict.get(key);
                if (v != null) { prefix = v; continue; }
                w.put(prefix);
                if (next < 4096) { dict.put(key, next++); if (next > (1 << w.size) && w.size < 12) w.size++; }
                else { w.put(clear); dict.clear(); next = 258; w.size = 9; }
                prefix = c;
            }
            w.put(prefix); w.put(eoi);
        }
        if (bitCnt[0] > 0) { blk[bl[0]++] = (byte) (bitBuf[0] & 255); if (bl[0] == 255) { o.write(255); o.write(blk, 0, 255); bl[0] = 0; } }
        if (bl[0] > 0) { o.write(bl[0]); o.write(blk, 0, bl[0]); }
        o.write(0);
    }

    /* ---------- guardar en Pictures/Prometeo (sale en la galería) ---------- */
    private static String[] save(Context ctx, byte[] gif, String name) throws Exception {
        String base = Edit.clean(name == null || name.isEmpty() ? "Prometeo" : name), display = base + ".gif";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, display);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/gif");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Prometeo");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = ctx.getContentResolver().insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (u == null) throw new Exception("insert");
            OutputStream os = ctx.getContentResolver().openOutputStream(u); if (os == null) throw new Exception("open");
            try { os.write(gif); } finally { os.close(); }
            ContentValues v2 = new ContentValues(); v2.put(MediaStore.MediaColumns.IS_PENDING, 0); ctx.getContentResolver().update(u, v2, null, null);
            Library.allowOwn(ctx, u.toString());   /* V52-2: para mostrar el GIF moviéndose en «¡Listo!» */
            return new String[]{ u.toString(), display };
        }
        File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "Prometeo");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("dir");
        File out = new File(dir, display);
        FileOutputStream fo = new FileOutputStream(out); try { fo.write(gif); } finally { fo.close(); }
        MediaScannerConnection.scanFile(ctx, new String[]{ out.getPath() }, new String[]{ "image/gif" }, null);
        return new String[]{ Uri.fromFile(out).toString(), display };
    }
}
