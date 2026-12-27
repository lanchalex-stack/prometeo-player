package com.prometeo.music;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V52 — 🎬 FFmpeg propio (LGPL v3, armado en GitHub Actions del repo prometeo-dev) para el Chromecast.
 * Canales cuyo VIDEO el Chromecast entiende pero su SONIDO no (AAC-LATM de 123TV, MP2, AC3…): el teléfono convierte
 * SOLO el sonido a AAC y el video pasa tal cual (liviano). Sale en pedacitos HLS que el teléfono le sirve al TV por la Wi-Fi.
 * Automático, sin aviso (boceto bocetos_v52/boceto_ffmpeg_tv.png, opción B): solo queda en 🩺 Diagnóstico.
 * Si la app no trae FFmpeg (instalador sin las librerías), todo sigue como antes.
 */
final class FfTv {
    private FfTv() { }

    static final String BIN = "libffmpegexec.so";
    private static final Map<String, String> codecCache = new HashMap<>();

    static File bin(Context c) {
        try { File f = new File(c.getApplicationInfo().nativeLibraryDir, BIN); return f.isFile() ? f : null; } catch (Exception e) { return null; }
    }
    static boolean available(Context c) { return bin(c) != null; }

    private static ProcessBuilder pb(Context c, List<String> args) {
        File b = bin(c);
        List<String> cmd = new ArrayList<>(); cmd.add(b.getAbsolutePath()); cmd.addAll(args);
        ProcessBuilder p = new ProcessBuilder(cmd);
        p.environment().put("LD_LIBRARY_PATH", c.getApplicationInfo().nativeLibraryDir);
        p.redirectErrorStream(true);
        return p;
    }

    /** ¿Qué sonido trae? (aac, aac_latm, mp2, ac3…). Lee solo el encabezado; máx. ~8 s. "" si no se supo. */
    static String probeAudio(Context c, String url) {
        synchronized (codecCache) { String k = codecCache.get(url); if (k != null) return k; }
        if (!available(c)) return "";
        List<String> a = new ArrayList<>();
        a.add("-nostdin"); a.add("-hide_banner"); a.add("-rw_timeout"); a.add("8000000");
        a.add("-i"); a.add(url); a.add("-t"); a.add("0"); a.add("-f"); a.add("null"); a.add("-");
        String codec = "";
        Process pr = null;
        try {
            pr = pb(c, a).start();
            final Process fp = pr;
            Thread killer = new Thread(new Runnable() { public void run() { try { Thread.sleep(9000); fp.destroy(); } catch (Exception ignored) { } } });
            killer.setDaemon(true); killer.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream()));
            Pattern p = Pattern.compile("Stream #\\S+.*?Audio: ([a-z0-9_]+)");
            String ln;
            while ((ln = r.readLine()) != null) {
                Matcher m = p.matcher(ln);
                if (m.find()) { codec = m.group(1); break; }
            }
        } catch (Exception e) { Log.w("PrometeoFF", "probe: " + e); }
        finally { if (pr != null) pr.destroy(); }
        if (!codec.isEmpty()) synchronized (codecCache) { codecCache.put(url, codec); }
        return codec;
    }

    /** El Chromecast no decodifica estos sonidos dentro de un canal (sí AAC LC, MP3, Opus, Vorbis) */
    static boolean needsAudio(String codec) {
        return codec != null && codec.matches("aac_latm|mp2|mp2float|ac3|eac3|dts|pcm_.*");
    }

    /* ---------------- la conversión en marcha (una a la vez) ---------------- */
    static final class Job {
        final String id; final File dir; final String codec; private Process pr; private volatile boolean dead = false;
        String upstream = "";
        /* V52-2 🩺: las últimas líneas que dijo FFmpeg (errores), para el Diagnóstico */
        final java.util.ArrayDeque<String> log = new java.util.ArrayDeque<>();
        volatile long started = System.currentTimeMillis();
        Job(String id, File dir, String codec) { this.id = id; this.dir = dir; this.codec = codec; }
        boolean alive() { return !dead; }
        synchronized void note(String ln) { if (ln == null || ln.trim().isEmpty()) return; log.addLast(ln.length() > 140 ? ln.substring(0, 140) : ln); while (log.size() > 6) log.removeFirst(); }
        synchronized String lastLog() { StringBuilder b = new StringBuilder(); for (String x : log) { if (b.length() > 0) b.append(" | "); b.append(x); } return b.toString(); }
        /** cuántos pedacitos hay y hace cuánto se escribió el último (para el 🩺) */
        String state() {
            File[] fs = dir.listFiles(); int n = 0; long last = 0;
            if (fs != null) for (File f : fs) if (f.getName().endsWith(".ts")) { n++; last = Math.max(last, f.lastModified()); }
            return n + " pedacitos" + (last > 0 ? ", el último hace " + ((System.currentTimeMillis() - last) / 1000) + " s" : "");
        }
        void stop() {
            dead = true;
            Process p = pr; pr = null; if (p != null) p.destroy();
            File[] fs = dir.listFiles(); if (fs != null) for (File f : fs) f.delete();
        }
        /** Hay lista con al menos 2 pedacitos (así el TV arranca sin cortes) */
        boolean ready() {
            File pl = new File(dir, "index.m3u8"); if (!pl.isFile()) return false;
            try { String s = new String(java.nio.file.Files.readAllBytes(pl.toPath()), "UTF-8"); int n = 0, i = 0; while ((i = s.indexOf(".ts", i)) >= 0) { n++; i += 3; } return n >= 2; }
            catch (Exception e) { return false; }
        }
    }

    static Job start(Context c, String url, String codec) {
        if (!available(c)) return null;
        byte[] r = new byte[6]; new java.security.SecureRandom().nextBytes(r);
        StringBuilder sb = new StringBuilder(); for (byte b : r) sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        File dir = new File(c.getCacheDir(), "fftv");
        if (!dir.isDirectory()) dir.mkdirs();
        File[] old = dir.listFiles(); if (old != null) for (File f : old) f.delete();
        final Job j = new Job(sb.toString(), dir, codec);
        j.upstream = url;
        List<String> a = new ArrayList<>();
        a.add("-nostdin"); a.add("-hide_banner"); a.add("-loglevel"); a.add("error");
        /* V52-2: si el canal se corta, FFmpeg vuelve a conectarse solo (no muere a los pocos segundos) */
        a.add("-reconnect"); a.add("1"); a.add("-reconnect_streamed"); a.add("1"); a.add("-reconnect_on_network_error"); a.add("1"); a.add("-reconnect_delay_max"); a.add("5");
        a.add("-rw_timeout"); a.add("15000000"); a.add("-fflags"); a.add("+genpts+discardcorrupt");
        a.add("-i"); a.add(url);
        a.add("-map"); a.add("0:v:0?"); a.add("-map"); a.add("0:a:0?");
        a.add("-c:v"); a.add("copy");                       /* el video pasa tal cual */
        a.add("-c:a"); a.add("aac"); a.add("-b:a"); a.add("160k"); a.add("-ac"); a.add("2"); a.add("-ar"); a.add("48000");
        a.add("-af"); a.add("aresample=async=1000");        /* V52-2: el sonido sigue al video aunque el canal tenga saltos */
        a.add("-muxdelay"); a.add("0");
        /* V52-2: pedacitos de 4 s, lista más larga y cada pedacito se escribe completo ANTES de aparecer en la lista (temp_file):
           el TV nunca pide uno a medio escribir ni uno ya borrado */
        a.add("-f"); a.add("hls"); a.add("-hls_time"); a.add("4"); a.add("-hls_list_size"); a.add("10"); a.add("-hls_delete_threshold"); a.add("6");
        a.add("-hls_flags"); a.add("delete_segments+omit_endlist+independent_segments+temp_file");
        a.add("-hls_segment_filename"); a.add(new File(dir, "s%06d.ts").getAbsolutePath());
        a.add(new File(dir, "index.m3u8").getAbsolutePath());
        try {
            j.pr = pb(c, a).start();
            final Process p = j.pr;
            Thread t = new Thread(new Runnable() { public void run() {
                try { BufferedReader rd = new BufferedReader(new InputStreamReader(p.getInputStream())); String ln; while ((ln = rd.readLine()) != null) { Log.d("PrometeoFF", ln); j.note(ln); } } catch (Exception ignored) { }
                try { p.waitFor(); } catch (Exception ignored) { }
                j.dead = true;
            } }, "pm-fftv");
            t.setDaemon(true); t.start();
        } catch (Exception e) { Log.w("PrometeoFF", "start: " + e); return null; }
        return j;
    }
}
