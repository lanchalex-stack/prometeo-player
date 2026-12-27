package com.prometeo.music;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * V52 — 🎯 La onda REAL de una canción (o del sonido de un video) para elegir tramos con precisión
 * (boceto bocetos_gif/boceto_tramos_musica_video.png, aprobado 23 dic 2026). Android decodifica el audio y aquí se guarda
 * el pico de cada pedacito. Nada sale del teléfono. Tarda 1–3 s en una canción normal.
 */
final class Wave {
    private Wave() { }

    /** n picos (0–255) repartidos en toda la duración; null si no se pudo leer */
    static int[] peaks(Context ctx, Uri src, int n, long durMs) {
        MediaExtractor ex = new MediaExtractor(); MediaCodec dec = null;
        try {
            ex.setDataSource(ctx, src, null);
            int tr = -1; MediaFormat f = null;
            for (int i = 0; i < ex.getTrackCount(); i++) { MediaFormat g = ex.getTrackFormat(i); String m = g.getString(MediaFormat.KEY_MIME); if (m != null && m.startsWith("audio/")) { tr = i; f = g; break; } }
            if (tr < 0) return null;
            ex.selectTrack(tr);
            long dur = f.containsKey(MediaFormat.KEY_DURATION) ? f.getLong(MediaFormat.KEY_DURATION) : durMs * 1000L;
            if (dur <= 0) dur = Math.max(1, durMs) * 1000L;
            dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            dec.configure(f, null, null, 0); dec.start();
            int[] pk = new int[n];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inEos = false, outEos = false; long t0 = System.currentTimeMillis();
            int ch = f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int rate = f.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            while (!outEos && System.currentTimeMillis() - t0 < 25000) {
                if (!inEos) {
                    int ii = dec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                        else { dec.queueInputBuffer(ii, 0, sz, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 5000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { MediaFormat of = dec.getOutputFormat(); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT); rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); }
                else if (oi >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size);
                        ShortBuffer sb = ob.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                        int frames = sb.remaining() / Math.max(1, ch);
                        long base = info.presentationTimeUs;
                        for (int k = 0; k < frames; k += 4) {   /* uno de cada 4 basta para el pico */
                            int v = Math.abs((int) sb.get(k * ch));
                            long tUs = base + (long) k * 1000000L / rate;
                            int b = (int) Math.min(n - 1, Math.max(0, tUs * n / dur));
                            int s = v >> 7; if (s > pk[b]) pk[b] = Math.min(255, s);
                        }
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                }
            }
            return pk;
        } catch (Throwable e) { return null; }
        finally { try { if (dec != null) { dec.stop(); dec.release(); } } catch (Exception ignored) { } ex.release(); }
    }
}
