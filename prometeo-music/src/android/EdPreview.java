package com.prometeo.music;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

/**
 * v46: el video suena DENTRO del editor de "Cortar video" / "Elegir el tramo" (encima de la página,
 * en el recuadro que la página le indica). Los botones del editor son de la página; aquí solo está el video,
 * el ▶ del centro (tocar = pausa / sigue) y el ⛶ de la esquina (pantalla completa, lo abre la página).
 * Cada ~150 ms avisa a la página en qué segundo va, para mover la raya y la bolita.
 */
@OptIn(markerClass = UnstableApi.class)
final class EdPreview {
    interface Events { void send(JSONObject o); }

    private final Activity act;
    private final View web;
    private final Events events;
    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout box;
    private PlayerView view;
    private ExoPlayer player;
    private TextView playIco;
    private long segEnd = -1;   /* "▶ Tramo": se detiene solo aquí */

    private final Runnable tick = new Runnable() {
        public void run() {
            if (player == null) return;
            long pos = player.getCurrentPosition();
            if (segEnd >= 0 && player.isPlaying() && pos >= segEnd) {
                player.pause(); player.seekTo(segEnd); pos = segEnd; segEnd = -1;
            }
            if (player.isPlaying()) emit("pos", pos);
            h.postDelayed(this, 150);
        }
    };

    EdPreview(Activity act, View web, Events events) { this.act = act; this.web = web; this.events = events; }

    private void emit(String state, long ms) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "edprev"); o.put("state", state); o.put("ms", ms);
            o.put("playing", player != null && player.isPlaying());
        } catch (Exception ignored) { }
        try { events.send(o); } catch (Exception ignored) { }
    }

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.getResources().getDisplayMetrics())); }

    private void ensure() {
        if (box != null) return;
        box = new FrameLayout(act);
        box.setBackgroundColor(Color.BLACK);
        final float r = 14 * act.getResources().getDisplayMetrics().density;
        box.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
        box.setClipToOutline(true);
        view = new PlayerView(act);
        view.setUseController(false);
        view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        view.setShutterBackgroundColor(Color.BLACK);
        view.setKeepContentOnPlayerReset(true);
        box.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        /* tocar el video = pausa / sigue */
        View tap = new View(act);
        tap.setOnClickListener(v -> toggle());
        box.addView(tap, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        playIco = new TextView(act);
        playIco.setText("▶"); playIco.setTextColor(Color.WHITE); playIco.setGravity(Gravity.CENTER);
        playIco.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        GradientDrawable pb = new GradientDrawable(); pb.setShape(GradientDrawable.OVAL); pb.setColor(0x99000000); pb.setStroke(dp(2), 0xCCFFFFFF);
        playIco.setBackground(pb);
        playIco.setClickable(false); playIco.setFocusable(false);
        box.addView(playIco, new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER));

        TextView full = new TextView(act);
        full.setText("⛶"); full.setTextColor(Color.WHITE); full.setGravity(Gravity.CENTER);
        full.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        GradientDrawable fb = new GradientDrawable(); fb.setCornerRadius(dp(8)); fb.setColor(0xA6000000);
        full.setBackground(fb);
        full.setContentDescription("⛶");
        full.setOnClickListener(v -> { if (player != null) player.pause(); emit("full", player == null ? 0 : player.getCurrentPosition()); });
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(dp(34), dp(30), Gravity.BOTTOM | Gravity.END);
        fl.setMargins(0, 0, dp(8), dp(8));
        box.addView(full, fl);

        box.setVisibility(View.GONE);
        ViewGroup content = act.findViewById(android.R.id.content);
        content.addView(box, new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.START));

        player = new ExoPlayer.Builder(act)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                .build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
        player.addListener(new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean playing) {
                playIco.setVisibility(playing ? View.GONE : View.VISIBLE);
                emit(playing ? "playing" : "paused", player == null ? 0 : player.getCurrentPosition());
            }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_ENDED) { segEnd = -1; emit("paused", player == null ? 0 : player.getCurrentPosition()); }
            }
            @Override public void onPlayerError(PlaybackException e) { emit("error", 0); }
        });
        view.setPlayer(player);
    }

    /** Ubica el recuadro: r = {x, y, w, h, vw, show} en píxeles de la página (vw = ancho de la página) */
    void place(JSONObject r) {
        if (box == null) return;
        if (r == null || !r.optBoolean("show", true) || r.optDouble("w", 0) <= 0) { box.setVisibility(View.GONE); return; }
        float scale = web.getWidth() > 0 && r.optDouble("vw", 0) > 0 ? (float) (web.getWidth() / r.optDouble("vw")) : act.getResources().getDisplayMetrics().density;
        int[] wl = new int[2], pl = new int[2];
        web.getLocationInWindow(wl);
        ((View) box.getParent()).getLocationInWindow(pl);
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) box.getLayoutParams();
        p.width = Math.round((float) r.optDouble("w") * scale);
        p.height = Math.round((float) r.optDouble("h") * scale);
        p.leftMargin = wl[0] - pl[0] + Math.round((float) r.optDouble("x") * scale);
        p.topMargin = wl[1] - pl[1] + Math.round((float) r.optDouble("y") * scale);
        p.gravity = Gravity.TOP | Gravity.START;
        box.setLayoutParams(p);
        box.setVisibility(View.VISIBLE);
        box.bringToFront();
    }

    /** Abre el video quieto en el segundo "at" (se ve el cuadro, sin sonar) */
    void open(Uri u, long at, JSONObject rect) {
        ensure();
        segEnd = -1;
        player.stop();
        player.setMediaItem(MediaItem.fromUri(u));
        player.prepare();
        player.seekTo(Math.max(0, at));
        player.setPlayWhenReady(false);
        playIco.setVisibility(View.VISIBLE);
        place(rect);
        h.removeCallbacks(tick); h.post(tick);
    }

    private void toggle() {
        if (player == null) return;
        if (player.isPlaying()) { player.pause(); return; }
        if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
        player.play();
    }

    /** c = seek (a) · seg (de a hasta b) · play · pause · toggle */
    void command(String c, long a, long b) {
        if (player == null) return;
        switch (c == null ? "" : c) {
            case "seek": if (a >= 0) player.seekTo(a); break;
            case "seg":
                if (a >= 0) player.seekTo(a);
                segEnd = b > a ? b : -1;
                player.play();
                break;
            case "play": player.play(); break;
            case "pause": segEnd = -1; player.pause(); break;
            case "toggle": toggle(); break;
            case "vol": player.setVolume(Math.max(0, Math.min(100, a)) / 100f); break;   /* V52-2: la vista previa del GIF sin sonido */
            default: break;
        }
    }

    /** La app pasó a segundo plano o se abrió la pantalla completa */
    void pause() { if (player != null) player.pause(); }

    /** Se cerró el editor: se suelta el video del todo (memoria) */
    void release() {
        h.removeCallbacks(tick);
        if (view != null) view.setPlayer(null);
        if (player != null) { player.release(); player = null; }
        if (box != null && box.getParent() != null) ((ViewGroup) box.getParent()).removeView(box);
        box = null; view = null; playIco = null;
    }
}
