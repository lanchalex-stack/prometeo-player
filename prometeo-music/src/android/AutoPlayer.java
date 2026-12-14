package com.prometeo.music;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import org.json.JSONObject;

import java.util.List;

/**
 * v48 — 🚗 Android Auto con Prometeo CERRADO.
 * Toca canciones (de Música, ⭐, listas, artistas, álbumes, carpetas) y radio desde el catálogo guardado,
 * con su propio ExoPlayer. Nada suena solo: solo cuando la persona toca algo en el carro (o lo pide por voz).
 * Al abrir Prometeo, la app sigue desde el mismo segundo (PrometeoMusic → "autoHandoff") y esto se apaga.
 * Todo pasa en el hilo principal.
 */
final class AutoPlayer {
    private AutoPlayer() { }

    private static final Handler h = new Handler(Looper.getMainLooper());
    private static Context app;
    private static ExoPlayer p;
    private static int fx = 0;
    private static List<JSONObject> q;
    private static int at = -1;
    private static String cx = "lib";
    private static String radioId;          /* != null: suena una emisora */
    private static boolean radioWanted = false;
    private static int errors = 0, retries = 0;
    private static long liveShownFor = -1;
    private static boolean adopted = false;   /* v48b: el reproductor vino de la app (sin el ajuste para radio) */

    static boolean active() { return p != null && ((q != null && at >= 0) || radioId != null); }
    static boolean playing() { return p != null && p.getPlayWhenReady(); }

    /* ---------------- órdenes del carro ---------------- */
    static MediaSession.Callback callback(final Context ctx) {
        app = ctx.getApplicationContext();
        return new MediaSession.Callback() {
            @Override public void onPlayFromMediaId(String id, Bundle extras) { play(id, true); }
            @Override public void onPlayFromSearch(String query, Bundle extras) {
                String id = AutoService.voice(app, query);
                if (id == null) { AutoService.err(lab("notFound", "No encontré eso en tu Prometeo")); return; }
                play(id, true);
            }
            @Override public void onPlay() {
                /* Nada suena solo: el "play" que mandan el Bluetooth o el carro al conectarse no cuenta;
                   solo el ▶ que toca la persona con Android Auto ya abierto */
                if (!AutoService.carJustTouchable() || AutoService.carJustConnected()) return;
                if (active()) { cmd("play"); return; }
                if (AutoService.resolve(app, "resume") != null) play("resume", true);
                else AutoService.err(lab("pickFirst", "Elige una canción o una emisora"));
            }
            @Override public void onPause() { cmd("pause"); }
            @Override public void onStop() { cmd("pause"); }
            @Override public void onSkipToNext() { cmd("next"); }
            @Override public void onSkipToPrevious() { cmd("prev"); }
            @Override public void onSeekTo(long pos) { seek(pos); }
        };
    }

    static String lab(String k, String def) { return AutoService.lab(AutoService.catalog(app), k, def); }

    /** El carro eligió algo */
    static void play(String id, boolean fromCar) {
        if (id == null || app == null) return;
        if (id.startsWith("info:")) {
            if (id.equals("info:radio")) AutoService.err(lab("noRadioSub", "Agrégalas en el teléfono, con el carro estacionado"));
            else if (id.equals("info:open")) AutoService.err(lab("openApp", "Abre Prometeo una vez en el teléfono"));
            else AutoService.err(lab("addOnPhone", "Agrégalas en el teléfono, con el carro estacionado"));
            return;
        }
        if (id.startsWith("r:")) { playRadio(id.substring(2)); return; }
        if ("resume".equals(id)) {   /* v48b: lo último que oíste: si fue una emisora, en vivo */
            JSONObject r = AutoService.resumeInfo(app);
            if (r != null && r.has("r")) { playRadio(r.optString("r")); return; }
        }
        AutoService.Pick pk = AutoService.resolve(app, id);
        if (pk == null) { AutoService.err(lab("notFound", "No encontré eso en tu Prometeo")); return; }
        startQueue(pk.q, pk.at, pk.cx, pk.pos, true);
    }

    /** También lo usa la app al cerrarse con una canción del carro sonando (sigue sin cortarse) */
    static void startQueue(List<JSONObject> queue, int index, String context, long pos, boolean play) {
        ensure();
        radioId = null; radioWanted = false; h.removeCallbacks(retry);
        q = queue; at = index; cx = context == null ? "lib" : context; errors = 0;
        load(play, pos);
    }

    private static void ensure() {
        if (RadioService.controls == null) RadioService.controls = new RadioService.Controls() { public void on(String what) { cmd(what); } };
        if (p != null) return;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent("PrometeoPlayer/48").setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000).setReadTimeoutMs(20000);
        p = new ExoPlayer.Builder(app)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(app, http)))
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .build();
        p.setHandleAudioBecomingNoisy(true);
        p.setWakeMode(C.WAKE_MODE_NETWORK);
        fx = AudioFx.newSession(app);
        if (fx > 0) { p.setAudioSessionId(fx); AudioFx.attach(fx); }   /* 🎚️ el mismo ecualizador */
        attach();
    }

    /** v48b: la app se cierra con una canción del carro sonando → se queda con el MISMO reproductor (sin saltito) */
    static void adopt(Context ctx, ExoPlayer player, int fxId, List<JSONObject> queue, int index, String context) {
        if (Looper.myLooper() != Looper.getMainLooper() || player == null || queue == null || index < 0) return;
        app = ctx.getApplicationContext();
        if (p != null && p != player) release();
        if (RadioService.controls == null) RadioService.controls = new RadioService.Controls() { public void on(String what) { cmd(what); } };
        p = player; fx = fxId; adopted = true;
        radioId = null; radioWanted = false; h.removeCallbacks(retry);
        q = queue; at = index; cx = context == null ? "lib" : context; errors = 0;
        try { p.setWakeMode(C.WAKE_MODE_NETWORK); } catch (Exception ignored) { }
        attach();
        JSONObject it = q.get(at);
        baseVol = (float) Math.max(0.05, Math.min(1.0, it.optDouble("lv", 1.0))); fadeInUntil = 0; fadeNext = false;
        h.removeCallbacks(fade); h.post(fade);
        meta(it, null); state(); save();
    }
    static long position() { return p == null ? -1 : p.getCurrentPosition(); }

    private static void attach() {
        p.addListener(new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean playing) { if (p != null && !(radioId != null && p.getPlaybackState() == Player.STATE_BUFFERING)) state(); }
            @Override public void onPlayWhenReadyChanged(boolean pwr, int reason) { if (!pwr) { radioWanted = false; h.removeCallbacks(retry); save(); } state(); }
            @Override public void onPlaybackStateChanged(int s) {
                if (p == null) return;
                if (s == Player.STATE_READY) { if (radioId != null) retries = 0; else errors = 0; }
                if (s == Player.STATE_ENDED) {
                    if (radioId != null) { if (radioWanted) scheduleRetry(); }
                    else move(1, true);
                }
                state();
            }
            @Override public void onPlayerError(PlaybackException e) {
                if (p == null) return;
                if (radioId != null) {
                    if (radioWanted && retries < 5) scheduleRetry();
                    else { radioWanted = false; AutoService.err(lab("radioFail", "La emisora no responde")); }
                    return;
                }
                /* canción que ya no está o de una memoria USB sin permiso: se salta y se avisa */
                if (++errors < 5) move(1, true);
                else { p.pause(); AutoService.err(lab("songFail", "No se pudo tocar · abre Prometeo una vez en el teléfono")); }
            }
        });
        RadioService.sessionToken = AutoService.shared(app).getSessionToken();
        h.removeCallbacks(tick); h.postDelayed(tick, 10000);
    }

    /** v48: 📚 audiolibro/podcast (la app lo marca con bk:1) */
    static boolean book(JSONObject it) { return it != null && it.optInt("bk", 0) == 1; }
    /** el segundo donde quedó: lo que tocó el carro (guardado aquí) o lo que mandó la app, lo más nuevo */
    static long bookPos(Context ctx, JSONObject it) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String k = "bk_" + it.optString("id");
        long mine = sp.getLong(k, -1), mineAt = sp.getLong(k + "_at", 0);
        long app = it.optLong("bp", 0), appAt = it.optLong("ba", 0);
        return (mine >= 0 && mineAt > appAt) ? mine : app;
    }

    private static void load(boolean play, long pos) {
        JSONObject it = q.get(at);
        if (book(it) && pos <= 0) pos = bookPos(app, it);
        /* v48: 🎚️ volumen parejo (aquí solo puede bajar las fuertes) y 🌊 entrada suave tras un fundido */
        baseVol = (float) Math.max(0.05, Math.min(1.0, it.optDouble("lv", 1.0)));
        fadeInUntil = fadeNext ? SystemClock.elapsedRealtime() + fadeMs() : 0; fadeNext = false;
        try { p.setVolume(fadeInUntil > 0 ? 0f : baseVol); } catch (Exception ignored) { }
        h.removeCallbacks(fade); h.post(fade);
        try { p.setPlaybackSpeed(book(it) ? (float) it.optDouble("sp", 1.0) : 1f); } catch (Exception ignored) { }
        Uri u = it.optString("u", "").length() > 0 ? Uri.parse(it.optString("u")) : ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, it.optLong("m"));
        p.setMediaItem(MediaItem.fromUri(u));
        p.prepare();
        if (pos > 0) p.seekTo(pos);
        p.setPlayWhenReady(play);
        meta(it, null);
        state();
        save();
    }

    /* ---------------- 🌊 fundido (con un solo reproductor: baja al final y la siguiente sube) ---------------- */
    private static float baseVol = 1f;
    private static long fadeInUntil = 0;
    private static boolean fadeNext = false;
    private static long fadeMs() { JSONObject c = AutoService.catalog(app); return c == null ? 0 : Math.max(0, Math.min(12, c.optInt("xf", 0))) * 1000L; }
    private static final Runnable fade = new Runnable() { public void run() {
        if (p == null || q == null || at < 0 || radioId != null) return;
        long F = fadeMs(); float v = baseVol;
        long now = SystemClock.elapsedRealtime();
        if (fadeInUntil > now && F > 0) v = baseVol * (1f - (fadeInUntil - now) / (float) F);
        else if (F > 0 && !book(q.get(at)) && at + 1 < q.size()) {
            long d = p.getDuration(), left = d - p.getCurrentPosition();
            if (d > F * 2 + 5000 && left >= 0 && left < F) { v = baseVol * (left / (float) F); if (left < 400) fadeNext = true; }
        }
        try { p.setVolume(Math.max(0f, Math.min(1f, v))); } catch (Exception ignored) { }
        h.postDelayed(this, 150);
    } };

    private static void move(int dir, boolean auto) {
        if (q == null || p == null) return;
        if (!auto) fadeNext = false;   /* ⏭ o elegir otra = al instante */
        int j = at + dir;
        /* 📚 al terminar un capítulo: el siguiente de la misma carpeta, o se detiene */
        JSONObject cur = q.get(at);
        if (auto && book(cur)) {
            saveBook(cur, 0, true);
            j = -1;
            for (int k = at + 1; k < q.size(); k++) if (book(q.get(k)) && q.get(k).optString("f").equals(cur.optString("f"))) { j = k; break; }
            if (j < 0) { p.pause(); p.seekTo(0); state(); return; }
            at = j; load(true, 0); return;
        }
        if (j < 0) j = 0;
        if (j >= q.size()) { p.pause(); p.seekTo(0); state(); return; }   /* se acabó la lista */
        if (!auto) errors = 0;
        at = j;
        load(true, 0);
    }

    /* ---------------- 📻 radio ---------------- */
    private static final Runnable retry = new Runnable() { public void run() {
        if (p == null || radioId == null || !radioWanted) return;
        JSONObject st = AutoService.station(app, radioId);
        if (st == null) return;
        p.stop(); p.setMediaItem(MediaItem.fromUri(PrometeoMusic.freshUrl(st.optString("u")))); p.prepare(); p.play();
    } };
    private static void scheduleRetry() { retries++; h.removeCallbacks(retry); h.postDelayed(retry, Math.min(3000L * retries, 15000L)); state(); }

    static void playRadio(String id) {
        JSONObject st = AutoService.station(app, id);
        if (st == null || st.optString("u", "").isEmpty()) { AutoService.err(lab("openApp", "Abre Prometeo una vez en el teléfono")); return; }
        if (adopted && p != null) {   /* para la radio, un reproductor propio (con reconexión y redirecciones) */
            h.removeCallbacks(fade); h.removeCallbacks(tick);
            try { p.release(); } catch (Exception ignored) { }
            p = null; if (fx > 0) { AudioFx.detach(fx); fx = 0; } adopted = false;
        }
        ensure();
        q = null; at = -1; radioId = id; radioWanted = true; retries = 0; h.removeCallbacks(retry);
        h.removeCallbacks(fade); try { p.setVolume(1f); } catch (Exception ignored) { }   /* radio: sin cambios */
        p.stop();
        p.setMediaItem(MediaItem.fromUri(PrometeoMusic.freshUrl(st.optString("u"))));
        p.prepare(); p.play();
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("radio", id).putLong("radio_at", System.currentTimeMillis()).apply();
        meta(null, st);
        state();
    }

    private static void radioStep(int dir) {
        List<JSONObject> rs = AutoService.radios(app);
        if (rs.isEmpty()) return;
        int i = 0;
        for (int k = 0; k < rs.size(); k++) if (rs.get(k).optString("id").equals(radioId)) i = k;
        playRadio(rs.get(((i + dir) % rs.size() + rs.size()) % rs.size()).optString("id"));
    }

    /* ---------------- botones ---------------- */
    static void cmd(final String what) {
        if (Looper.myLooper() != Looper.getMainLooper()) { h.post(new Runnable() { public void run() { cmd(what); } }); return; }
        if (!active()) return;
        switch (what) {
            case "play":
                if (radioId != null) { playRadio(radioId); return; }   /* en vivo: siempre desde el presente */
                if (p.getPlaybackState() == Player.STATE_ENDED || p.getPlaybackState() == Player.STATE_IDLE) { load(true, p.getCurrentPosition()); return; }
                p.play(); break;
            case "pause":
                if (radioId != null) { radioWanted = false; h.removeCallbacks(retry); p.stop(); state(); return; }
                p.pause(); break;
            case "next": if (radioId != null) radioStep(1); else if (book(q.get(at))) skip(30000); else move(1, false); break;
            case "prev":
                if (radioId != null) radioStep(-1);
                else if (book(q.get(at))) skip(-15000);
                else if (p.getCurrentPosition() > 3000) { p.seekTo(0); state(); }
                else move(-1, false);
                break;
            default: break;
        }
    }
    /** 📚 ⏪ 15 s / ⏩ 30 s */
    private static void skip(long ms) {
        long d = p.getDuration();
        long to = Math.max(0, p.getCurrentPosition() + ms);
        if (d > 0) to = Math.min(d - 500, to);
        p.seekTo(to); state(); save();
    }
    private static void saveBook(JSONObject it, long pos, boolean done) {
        if (app == null || it == null) return;
        String k = "bk_" + it.optString("id");
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(k, done ? 0 : pos).putLong(k + "_at", System.currentTimeMillis()).apply();
    }

    static void seek(final long pos) {
        h.post(new Runnable() { public void run() { if (p != null && radioId == null && q != null) { p.seekTo(Math.max(0, pos)); state(); } } });
    }

    /* ---------------- lo que se ve en el carro ---------------- */
    private static void meta(JSONObject song, JSONObject st) {
        JSONObject c = AutoService.catalog(app);
        int acc = c == null ? 0xff00e5ff : AutoService.acc(c);
        MediaMetadata.Builder b = new MediaMetadata.Builder();
        Bitmap art = null; Uri artUri;
        if (song != null) {
            b.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "q:" + cx + "|" + song.optString("id"));
            b.putString(MediaMetadata.METADATA_KEY_TITLE, song.optString("t"));
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, song.optString("t"));
            b.putString(MediaMetadata.METADATA_KEY_ARTIST, song.optString("a"));
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, song.optString("a"));
            if (!song.optString("al").isEmpty()) b.putString(MediaMetadata.METADATA_KEY_ALBUM, song.optString("al"));
            if (song.optLong("d", 0) > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, song.optLong("d"));
            long m = song.optLong("m", -1);
            try { art = m >= 0 ? AutoArt.songArt(app, m, 320) : AutoArt.songArt(app, Uri.parse(song.optString("u")), 320); } catch (Exception ignored) { }
            artUri = m >= 0 ? AutoArt.song(app, m, acc) : AutoArt.cover(app, "note", acc);
            if (art == null) art = AutoArt.skinCover("note", acc, 320);
            try { PrometeoWidgets.setCover(app, art); } catch (Exception ignored) { }   /* V51: la portada también en el widget */
            RadioService.art = art;
            RadioService.startMusic(app, song.optString("t"), song.optString("a"), p.getPlayWhenReady());
            AutoService.setLive(null, false);
        } else {
            String sub = lab("radioSub", "Prometeo · Radio");
            boolean live = p.getPlayWhenReady();
            liveShownFor = live ? 1 : 0;
            b.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "r:" + st.optString("id"));
            b.putString(MediaMetadata.METADATA_KEY_TITLE, st.optString("n"));
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, st.optString("n"));
            String s = live ? sub + " · " + lab("live", "● En vivo") : sub;
            b.putString(MediaMetadata.METADATA_KEY_ARTIST, s);
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, s);
            art = AutoArt.radioLogo(app, st.optString("id"));
            if (art == null) art = AutoArt.skinCover("radio", acc, 320);
            artUri = AutoArt.radio(app, st.optString("id"), acc);
            RadioService.art = art;
            RadioService.music = false;
            if (RadioService.running) RadioService.update(app, st.optString("n")); else RadioService.start(app, st.optString("n"));
            AutoService.setLive(st.optString("id"), live);
            RadioService.rnote(app, "✍ el reproductor del carro escribió «" + st.optString("n") + "» / «" + s + "»");
        }
        b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        b.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art);
        b.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, artUri.toString());
        b.putString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, artUri.toString());
        MediaSession s = AutoService.shared(app);
        s.setMetadata(b.build());
        if (!s.isActive()) s.setActive(true);
    }

    private static void state() {
        if (p == null) return;
        widgetSoon();
        MediaSession s = AutoService.shared(app);
        boolean radio = radioId != null;
        boolean pwr = p.getPlayWhenReady();
        int st;
        if (radio) st = !radioWanted ? PlaybackState.STATE_PAUSED : (p.isPlaying() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_BUFFERING);
        else st = p.getPlaybackState() == Player.STATE_BUFFERING && pwr ? PlaybackState.STATE_BUFFERING : (pwr && p.getPlaybackState() != Player.STATE_ENDED ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID | PlaybackState.ACTION_PLAY_FROM_SEARCH | (radio ? 0 : PlaybackState.ACTION_SEEK_TO);
        /* v47b: la radio en vivo no tiene tiempo → sin barra */
        s.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(st, radio ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : p.getCurrentPosition(), st == PlaybackState.STATE_PLAYING ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());
        if (!s.isActive()) s.setActive(true);
        /* "● En vivo" solo con la radio sonando (en pausa no); al reconectar vuelve a decirlo */
        if (radio) {
            boolean live = radioWanted && p.isPlaying();
            if ((live ? 1 : 0) != liveShownFor) { JSONObject stn = AutoService.station(app, radioId); if (stn != null) { liveShownFor = live ? 1 : 0; metaRadioText(stn, live); } }
            RadioService.playing = radioWanted;
            RadioService.setReconnecting(app, radioWanted && retries > 0 && !p.isPlaying());
        } else {
            RadioService.updateMusic(app, null, null, pwr);
        }
    }

    /** Solo cambia el texto debajo del nombre de la emisora (sin volver a hacer la portada) */
    private static void metaRadioText(JSONObject st, boolean live) {
        MediaSession s = AutoService.shared(app);
        android.media.session.MediaController mc = s.getController();
        MediaMetadata old = mc == null ? null : mc.getMetadata();
        MediaMetadata.Builder b = old == null ? new MediaMetadata.Builder() : new MediaMetadata.Builder(old);
        String sub = lab("radioSub", "Prometeo · Radio");
        String t = live ? sub + " · " + lab("live", "● En vivo") : sub;
        b.putString(MediaMetadata.METADATA_KEY_ARTIST, t);
        b.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, t);
        s.setMetadata(b.build());
        AutoService.setLive(st.optString("id"), live);
        RadioService.rnote(app, "✍ el reproductor del carro cambió el texto a «" + t + "»");
    }

    /** Sin nada sonando: el carro muestra Prometeo en pausa (▶ funciona) en vez de un error */
    static void publishIdle(Context ctx) {
        app = ctx.getApplicationContext();
        MediaSession s = AutoService.shared(app);
        s.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID | PlaybackState.ACTION_PLAY_FROM_SEARCH)
                .setState(PlaybackState.STATE_PAUSED, 0, 0f).build());
    }

    /* ---------------- "Seguir donde quedaste" ---------------- */
    private static final String PREFS = "prometeo_auto";
    private static final Runnable tick = new Runnable() { public void run() {
        if (p == null) return;
        if (p.isPlaying()) save();
        h.postDelayed(this, 10000);
    } };
    private static void save() {
        if (p == null || q == null || at < 0 || app == null) return;
        if (book(q.get(at))) { long d = p.getDuration(); long c = p.getCurrentPosition(); saveBook(q.get(at), c, d > 0 && c >= d - 15000); }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("id", q.get(at).optString("id")).putString("cx", cx)
                .putLong("pos", p.getCurrentPosition()).putLong("at", System.currentTimeMillis()).apply();
    }
    static JSONObject lastPlayed(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = sp.getString("id", null);
        if (id == null) return null;
        try { return new JSONObject().put("id", id).put("cx", sp.getString("cx", "lib")).put("pos", sp.getLong("pos", 0)).put("at", sp.getLong("at", 0)); }
        catch (Exception e) { return null; }
    }
    static String lastRadio(Context ctx) { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("radio", null); }
    static JSONObject lastRadioInfo(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = sp.getString("radio", null); if (id == null) return null;
        try { return new JSONObject().put("r", id).put("at", sp.getLong("radio_at", 0)); } catch (Exception e) { return null; }
    }

    /* ---------------- al abrir Prometeo: la app sigue y esto se apaga ---------------- */
    /** Lo que la app debe seguir tocando (o null) */
    static JSONObject handoff() {
        if (!active()) return null;
        try {
            JSONObject o = new JSONObject().put("action", "autoHandoff").put("playing", radioId != null ? radioWanted : p.getPlayWhenReady());
            if (radioId != null) return o.put("radio", radioId);
            save();
            return o.put("id", q.get(at).optString("id")).put("src", AutoService.srcFor(cx)).put("pos", p.getCurrentPosition());
        } catch (Exception e) { return null; }
    }

    /** Se desconectó Android Auto con la app cerrada: si no suena nada, se suelta todo a los 30 s */
    static void releaseIfIdle(final Context ctx) {
        h.postDelayed(new Runnable() { public void run() {
            if (p == null || AutoService.appAlive || p.getPlayWhenReady()) return;
            release();
            RadioService.stop(ctx, "carro desconectado y nada sonando (30 s)");
            try { AutoService.shared(ctx).setActive(false); } catch (Exception ignored) { }
            AutoService.setLive(null, false);
        } }, 30000);
    }

    /* ================= V51 · 🪟 widgets sin abrir la app (boceto aprobado 11 dic, opciones A y A) =================
       Con Prometeo cerrado, los botones de los widgets tocan aquí mismo (el mismo reproductor del carro), con lo último
       que oíste. Al abrir Prometeo, la app sigue desde el mismo segundo (autoHandoff). Nada suena solo. */
    static boolean fromWidget = false;
    private static final String WPREFS = "prometeo_widgets";

    /** Una orden de un widget con la app cerrada. false = no se puede sin la app (recién instalada): hay que abrirla */
    static boolean widget(Context ctx, String c, String a) {
        if (Looper.myLooper() != Looper.getMainLooper()) return false;
        app = ctx.getApplicationContext();
        if (AutoService.catalog(app) == null) return false;   /* nunca se abrió Prometeo: no hay lista guardada */
        h.removeCallbacks(idleStop);
        switch (c == null ? "" : c) {
            case "pp":
                if (active()) { cmd(sounding() ? "pause" : "play"); break; }
                if (AutoService.resumeInfo(app) == null) return false;
                fromWidget = true; play("resume", false); break;
            case "next": case "prev":
                if (active()) { cmd(c); break; }
                if (AutoService.resumeInfo(app) == null) return false;
                fromWidget = true; play("resume", false); break;   /* recién «abierta»: que empiece a sonar (igual que la app) */
            case "station": {
                if (a == null || AutoService.station(app, a) == null) return false;
                if (a.equals(radioId) && radioWanted) cmd("pause");
                else { fromWidget = true; playRadio(a); }
                break;
            }
            case "radioPP": {
                if (radioId != null) { cmd(radioWanted ? "pause" : "play"); break; }
                String id = app.getSharedPreferences(WPREFS, Context.MODE_PRIVATE).getString("lastSt", null);
                if (id == null || AutoService.station(app, id) == null) id = lastRadio(app);
                if (id == null || AutoService.station(app, id) == null) { List<JSONObject> rs = AutoService.radios(app); if (rs.isEmpty()) return false; id = rs.get(0).optString("id"); }
                fromWidget = true; playRadio(id); break;
            }
            case "shuffle":
                if (radioId != null) break;
                if (AutoService.resolve(app, "mix") == null) return false;
                fromWidget = true; play("mix", false); break;
            case "fav": favToggle(); break;
            default: return false;
        }
        widgetNow();
        return true;
    }

    /** ¿suena (o quiere sonar)? En la radio, el ⏸ la detiene pero el reproductor queda «con ganas»: cuenta radioWanted */
    private static boolean sounding() { return p != null && (radioId != null ? radioWanted : p.getPlayWhenReady()); }

    /* ⭐ (opción A): se marca al instante en el widget y queda anotada; al abrir Prometeo entra a Favoritas */
    private static String favKey() {
        if (radioId != null) return "r:" + radioId;
        if (q != null && at >= 0 && at < q.size()) return q.get(at).optString("id");
        return null;
    }
    private static boolean favBase(String key) {
        JSONObject c = AutoService.catalog(app);
        if (c == null || key == null) return false;
        if (key.startsWith("r:")) { JSONObject st = AutoService.station(app, key.substring(2)); return st != null && st.optBoolean("fav"); }
        org.json.JSONArray f = c.optJSONArray("fav");
        for (int i = 0; f != null && i < f.length(); i++) if (key.equals(f.optString(i))) return true;
        return false;
    }
    static JSONObject favPending(Context ctx) {
        try { return new JSONObject(ctx.getSharedPreferences(WPREFS, Context.MODE_PRIVATE).getString("favs", "{}")); } catch (Exception e) { return new JSONObject(); }
    }
    private static boolean isFav(String key) {
        if (key == null) return false;
        JSONObject pf = favPending(app);
        return pf.has(key) ? pf.optBoolean(key) : favBase(key);
    }
    private static void favToggle() {
        String key = favKey(); if (key == null) return;
        boolean now = !isFav(key);
        try {
            JSONObject pf = favPending(app);
            if (now == favBase(key)) pf.remove(key); else pf.put(key, now);   /* volver a como estaba = nada pendiente */
            app.getSharedPreferences(WPREFS, Context.MODE_PRIVATE).edit().putString("favs", pf.toString()).apply();
        } catch (Exception ignored) { }
    }
    /** La app las aplica al abrirse y las borra */
    static JSONObject takeFavs(Context ctx) {
        JSONObject pf = favPending(ctx);
        ctx.getSharedPreferences(WPREFS, Context.MODE_PRIVATE).edit().remove("favs").apply();
        return pf;
    }

    /* lo que muestran los widgets mientras toca este reproductor (la app está cerrada) */
    private static final Runnable wSync = new Runnable() { public void run() { widgetNow(); } };
    private static void widgetSoon() { h.removeCallbacks(wSync); h.postDelayed(wSync, 250); }
    static void widgetNow() {
        if (app == null || PrometeoMusic.alive()) return;   /* con la app abierta, los widgets los pinta la app */
        try {
            JSONObject d = PrometeoWidgets.data(app);
            if (p == null || !active()) { PrometeoWidgets.stopped(app); return; }
            if (radioId != null) {
                JSONObject st = AutoService.station(app, radioId);
                JSONObject r = new JSONObject();
                r.put("id", radioId).put("name", st == null ? "Radio" : st.optString("n")).put("song", "")
                        .put("on", radioWanted).put("conn", radioWanted && !p.isPlaying()).put("fav", isFav("r:" + radioId));
                String lg = st == null ? "" : st.optString("lg", ""); r.put("logo", lg.length() < 40000 ? lg : "");
                d.put("kind", "radio").put("r", r);
                if (radioWanted) app.getSharedPreferences(WPREFS, Context.MODE_PRIVATE).edit().putString("lastSt", radioId).apply();
            } else {
                JSONObject it = q.get(at), m = new JSONObject();
                long dur = p.getDuration(); if (dur <= 0) dur = it.optLong("d", 0);
                m.put("t", it.optString("t")).put("a", it.optString("a")).put("on", p.getPlayWhenReady() && p.getPlaybackState() != Player.STATE_ENDED)
                        .put("pos", Math.max(0, p.getCurrentPosition())).put("dur", Math.max(0, dur)).put("fav", isFav(it.optString("id"))).put("shuf", false);
                d.put("kind", "music").put("m", m);
            }
            d.put("keepLogos", true);
            PrometeoWidgets.save(app, d);
        } catch (Exception ignored) { }
        /* en pausa con la app cerrada (y sin carro): a los 10 min se suelta todo, como si cerraras Prometeo */
        h.removeCallbacks(idleStop);
        if (fromWidget && p != null && !sounding() && !AutoService.carOn()) h.postDelayed(idleStop, 10 * 60 * 1000L);
    }
    private static final Runnable idleStop = new Runnable() { public void run() {
        if (p == null || sounding() || PrometeoMusic.alive() || AutoService.carOn()) return;
        release(); fromWidget = false;
        RadioService.stop(app, "widget: 10 min en pausa con Prometeo cerrado");
        try { AutoService.shared(app).setActive(false); } catch (Exception ignored) { }
        AutoService.setLive(null, false);
        PrometeoWidgets.stopped(app);
    } };

    /** La app ya toca por su cuenta (o se apagó todo) */
    static void release() {
        if (Looper.myLooper() != Looper.getMainLooper()) { h.post(new Runnable() { public void run() { release(); } }); return; }
        if (p == null) return;
        save();
        h.removeCallbacks(retry); h.removeCallbacks(tick);
        try { p.release(); } catch (Exception ignored) { }
        p = null;
        if (fx > 0) { AudioFx.detach(fx); fx = 0; }
        q = null; at = -1; radioId = null; radioWanted = false; liveShownFor = -1; adopted = false;
        h.removeCallbacks(fade); fadeNext = false; fadeInUntil = 0;
        h.removeCallbacks(wSync); h.removeCallbacks(idleStop); fromWidget = false;
    }
}
