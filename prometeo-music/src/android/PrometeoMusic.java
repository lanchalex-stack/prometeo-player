package com.prometeo.music;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Metadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.metadata.icy.IcyInfo;

import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.apache.cordova.CallbackContext;
import org.apache.cordova.CordovaPlugin;
import org.apache.cordova.CordovaPluginPathHandler;
import org.apache.cordova.PluginResult;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;

/**
 * Prometeo Music: lista la música del teléfono (MediaStore) y la sirve a la página
 * en https://localhost/__prometeo_music__/<id> SIN copiarla.
 * Solo pide un permiso: "Música y audio" (Android 13+) o "Almacenamiento" (Android 12 o menos).
 * No usa internet ni envía datos a ningún lado.
 */
@OptIn(markerClass = UnstableApi.class)
public class PrometeoMusic extends CordovaPlugin {
    private static final int REQ_PERM = 4141;
    private static final String PREFIX = "__prometeo_music__/";
    private static final String PREFIX_URI = "__prometeo_uri__/";
    private CallbackContext permCallback;
    private CordovaPluginPathHandler pathHandler;

    /* v43: permiso de "Videos" (aparte del de música) */
    private static final int REQ_VPERM = 4143;
    private CallbackContext vpermCallback, videoCallback;
    private static final String PREFIX_VTHUMB = "__prometeo_vthumb__/";
    private static final String PREFIX_VFRAME = "__prometeo_vframe__/";
    private CallbackContext editCallback;
    private void sendEdit(JSONObject o) {
        CallbackContext c = editCallback; if (c == null) return;
        PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); c.sendPluginResult(r);
    }
    private boolean pickVideoMode = false, pickLyricMode = false;
    private static final String PERM_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
    /** 1 = todos los videos, 2 = acceso limitado (solo los que el usuario eligió), 0 = sin permiso */
    private int videoAccess() {
        if (cordova.hasPermission(videoPermission())) return 1;
        if (Build.VERSION.SDK_INT >= 34 && cordova.hasPermission(PERM_USER_SELECTED)) return 2;
        return 0;
    }
    private static String videoPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }
    private void sendVideo(JSONObject o) {
        CallbackContext c = videoCallback; if (c == null) return;
        PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); c.sendPluginResult(r);
    }

    private static String readPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    /* v48e: tamaño de una carpeta (sin seguir enlaces, hasta 12 niveles) */
    private static long dirSize(java.io.File f, int depth) {
        if (f == null || depth > 12) return 0;
        try {
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) return 0;
            if (f.isFile()) return f.length();
            java.io.File[] k = f.listFiles(); long t = 0;
            if (k != null) for (java.io.File x : k) t += dirSize(x, depth + 1);
            return t;
        } catch (Exception e) { return 0; }
    }

    private static Uri collection() {
        return Build.VERSION.SDK_INT >= 29
                ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
    }

    /* Cuando se desconecta el Bluetooth o los audífonos, Android avisa: se pausa todo (música y radio)
       para que no siga sonando por el parlante del teléfono. */
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) sendControl("pause", -1);
        }
    };
    private boolean noisyRegistered = false;

    /* Al conectar el Bluetooth, muchos carros mandan "Play" solos. Lo ignoramos unos segundos
       para que Prometeo no arranque sin que tú lo pidas (el volante funciona normal después). */
    private static final long BT_IGNORE_PLAY_MS = 6000;
    private volatile long btConnectedAt = 0;
    private volatile long lastRemotePlayAt = 0;
    private volatile boolean sessionPlaying = false;
    private boolean btCallbackPrimed = false;
    private final android.media.AudioDeviceCallback btCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) {
            /* La primera llamada solo lista lo que ya estaba conectado al abrir la app */
            if (!btCallbackPrimed) { btCallbackPrimed = true; return; }
            for (android.media.AudioDeviceInfo d : added) {
                if (d.isSink() && (d.getType() == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || d.getType() == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) {
                    btConnectedAt = SystemClock.elapsedRealtime();
                    /* Si el "Play" del carro llegó justo antes de que Android avisara la conexión, se deshace */
                    if (lastRemotePlayAt > 0 && btConnectedAt - lastRemotePlayAt < 3000) { lastRemotePlayAt = 0; sendControl("pause", -1); }
                }
            }
        }
    };
    private boolean btRegistered = false;

    private void registerBluetoothWatch() {
        try {
            AudioManager am = (AudioManager) cordova.getContext().getSystemService(Context.AUDIO_SERVICE);
            if (am != null) { am.registerAudioDeviceCallback(btCallback, new Handler(Looper.getMainLooper())); btRegistered = true; }
        } catch (Exception ignored) { }
    }

    private boolean justConnectedBluetooth() {
        return btConnectedAt > 0 && SystemClock.elapsedRealtime() - btConnectedAt < BT_IGNORE_PLAY_MS;
    }

    private void registerNoisy() {
        try {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) cordova.getContext().registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            else cordova.getContext().registerReceiver(noisyReceiver, f);
            noisyRegistered = true;
        } catch (Exception ignored) { }
    }

    /** Radio: deja que la página (https://localhost) reproduzca emisoras que transmiten con http:// */
    @Override
    protected void pluginInitialize() {
        live = this;   /* v47: los widgets le hablan a esta instancia */
        try { widgetFromIntent(cordova.getActivity().getIntent()); } catch (Exception ignored) { }
        try { openFromIntent(cordova.getActivity().getIntent()); } catch (Exception ignored) { }   /* V52 📥 */
        registerNoisy();
        registerBluetoothWatch();
        registerNetworkWatch();
        registerVolumeWatch();
        registerTrimWatch();
        try { final String bg0 = cordova.getActivity().getSharedPreferences("prometeo_ui", 0).getString("bg", "#0a0a0a");
              cordova.getActivity().runOnUiThread(new Runnable() { public void run() { applyBg(bg0); } }); } catch (Exception ignored) { }
        /* Botones de la notificación de música (Android 12 o menos): igual que los del volante */
        RadioService.controls = new RadioService.Controls() {
            public void on(String what) { sendControl(what, -1); }
        };
        cordova.getActivity().runOnUiThread(new Runnable() {
            public void run() {
                try {
                    View v = webView.getView();
                    if (v instanceof WebView) {
                        ((WebView) v).getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
                    }
                } catch (Exception ignored) { }
            }
        });
    }

    @Override
    public boolean execute(String action, JSONArray args, final CallbackContext cb) throws JSONException {
        if ("hasPermission".equals(action)) {
            cb.success(cordova.hasPermission(readPermission()) ? 1 : 0);
            return true;
        }
        /* ---- v43: 🎬 videos del teléfono ---- */
        if ("hasVideoPermission".equals(action)) { cb.success(videoAccess()); return true; }
        if ("requestVideoPermission".equals(action)) {
            /* more = true: "＋ Elegir más" con acceso limitado (Android vuelve a mostrar su selector) */
            if (videoAccess() == 1) { cb.success(1); return true; }
            if (vpermCallback != null) { cb.error("busy"); return true; }
            vpermCallback = cb;
            if (Build.VERSION.SDK_INT >= 34) cordova.requestPermissions(this, REQ_VPERM, new String[]{ Manifest.permission.READ_MEDIA_VIDEO, PERM_USER_SELECTED });
            else cordova.requestPermission(this, REQ_VPERM, videoPermission());
            return true;
        }
        if ("pickVideo".equals(action)) {
            /* v43b: 🎬 elegir videos sueltos con el selector de Android */
            if (pickCallback != null) pickCallback.error("cancel");
            pickCallback = cb;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            pickVideoMode = true;
            try { cordova.startActivityForResult(this, i, REQ_PICK); }
            catch (Exception e) { pickCallback = null; cb.error("nopicker"); }
            return true;
        }
        if ("videoDurations".equals(action)) {
            final JSONArray us = args.optJSONArray(0);
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    JSONObject out = new JSONObject();
                    for (int i = 0; us != null && i < us.length() && i < 400; i++) {
                        String u = us.optString(i, "");
                        try { if (Library.uriAllowed(cordova.getContext(), Uri.parse(u))) out.put(u, Videos.durationDoc(cordova.getContext(), Uri.parse(u))); } catch (Exception ignored) { }
                    }
                    cb.success(out);
                }
            });
            return true;
        }
        if ("scanVideos".equals(action)) {
            if (videoAccess() == 0) { cb.error("permission"); return true; }
            cordova.getThreadPool().execute(new Runnable() {
                public void run() { try { cb.success(Videos.scan(cordova.getContext())); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); } }
            });
            return true;
        }
        if ("videoState".equals(action)) {
            try { cb.success(Videos.state(cordova.getContext())); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            return true;
        }
        if ("videoMovePos".equals(action)) {
            Videos.movePos(cordova.getContext(), args.optString(0, ""), args.optString(1, ""));
            cb.success();
            return true;
        }
        /* ---- v44: 🚗 catálogo para Android Auto ---- */
        if ("autoCatalog".equals(action)) {
            final String json = args.optString(0, "{}");
            cordova.getThreadPool().execute(new Runnable() { public void run() { AutoService.setCatalog(cordova.getContext(), json); cb.success(); } });
            return true;
        }
        /* ---- v44: ✂️ cortar / 🎵 extraer audio ---- */
        if ("editEvents".equals(action)) {
            editCallback = cb;
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT); r.setKeepCallback(true); cb.sendPluginResult(r);
            return true;
        }
        if ("editNextName".equals(action)) {
            final String base = args.optString(0, "Prometeo"); final boolean video = args.optBoolean(1, false);
            cordova.getThreadPool().execute(new Runnable() { public void run() { cb.success(Edit.nextName(cordova.getContext(), base, video)); } });
            return true;
        }
        if ("editStart".equals(action)) {
            JSONObject j = args.optJSONObject(0);
            if (j == null) { cb.error("args"); return true; }
            if (Edit.busy()) { cb.error("busy"); return true; }
            Uri src;
            String u = j.optString("uri", "");
            if (!u.isEmpty()) { src = Uri.parse(u); if (!Library.uriAllowed(cordova.getContext(), src)) { cb.error("perm"); return true; } }
            else if (j.has("tmpf")) src = tmpfUri(j);   /* V52-2 ☁️ canción del servidor bajada un rato */
            else if (j.has("amid")) src = ContentUris.withAppendedId(collection(), j.optLong("amid", -1));   /* v47: recortar una canción */
            else src = Videos.uriOf(j.optLong("mid", -1));
            String kind = j.optString("kind", "mp3"), name = Edit.clean(j.optString("name", "Prometeo"));
            long a = j.optLong("a", -1), b = j.optLong("b", -1);
            Edit.Ev ev = new Edit.Ev() { public void ev(JSONObject o) { sendEdit(o); } };
            if ("cut".equals(kind)) Edit.transform(cordova.getContext(), src, a, b, name, false, ev);
            else if ("m4a".equals(kind)) Edit.transform(cordova.getContext(), src, a, b, name, true, ev);
            else Edit.mp3(cordova.getContext(), src, a, b, name, j.optBoolean("karaoke", false), ev);   /* v48: 🎤 karaoke siempre en MP3 */
            cb.success();
            return true;
        }
        /* ---- v48: 📝 letra con el mismo nombre en la misma carpeta (.lrc o .txt). Nunca internet. ---- */
        if ("lyricsFind".equals(action)) {
            final JSONObject j = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try { JSONObject r = Lyrics.find(cordova.getContext(), j); if (r == null) cb.success(new JSONObject()); else cb.success(r); }
                catch (Exception e) { cb.success(new JSONObject()); }
            } });
            return true;
        }
        /* ---- v48: pantalla encendida mientras se canta ---- */
        if ("keepScreen".equals(action)) {
            final boolean on = args.optBoolean(0, false);
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
                if (on) cordova.getActivity().getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else cordova.getActivity().getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } });
            cb.success();
            return true;
        }
        if ("editCancel".equals(action)) { Edit.cancel(); cb.success(); return true; }
        if ("editDelete".equals(action)) {
            final String u = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() { public void run() { cb.success(Edit.delete(cordova.getContext(), u) ? 1 : 0); } });
            return true;
        }
        if ("videoEvents".equals(action)) {
            videoCallback = cb;
            LocalVideoActivity.events = new LocalVideoActivity.Events() { public void send(JSONObject o) { sendVideo(o); } };
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT); r.setKeepCallback(true); cb.sendPluginResult(r);
            return true;
        }
        if ("playLocal".equals(action)) {
            if (edPreview != null) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { if (edPreview != null) edPreview.pause(); } });
            if (tvInline != null) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { if (tvInline != null) tvInline.pause(); } });
            LocalVideoActivity.pending = args.optJSONObject(0);
            Intent i = new Intent(cordova.getActivity(), LocalVideoActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            cordova.getActivity().startActivity(i);
            cb.success();
            return true;
        }
        /* 📸 captura del canal en pantalla pequeña */
        if ("castShot".equals(action)) {   /* v49: 📸 captura de lo que se ve en el TV: la imagen sale del mismo video del teléfono, en el segundo que va el TV */
            final JSONObject o = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
                    JSONObject res = new JSONObject();
                    try {
                        long mid = o == null ? -1 : o.optLong("mid", -1);
                        String du = o == null ? "" : o.optString("uri", "");
                        long pos = o == null ? 0 : Math.max(0, o.optLong("pos", 0));
                        android.net.Uri u = du.isEmpty() ? Videos.uriOf(mid) : android.net.Uri.parse(du);
                        if (!du.isEmpty() && !Library.uriAllowed(cordova.getContext(), u)) throw new Exception("noperm");
                        r.setDataSource(cordova.getContext(), u);
                        android.graphics.Bitmap bmp = r.getFrameAtTime(pos * 1000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST);
                        if (bmp == null) bmp = r.getFrameAtTime(pos * 1000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        if (bmp == null) throw new Exception("noframe");
                        String where = Shots.save(cordova.getContext(), bmp, Shots.nameForVideo(o.optString("title", "Video"), pos));
                        res.put("ok", where != null); res.put("black", Shots.isBlack(bmp));
                    } catch (Exception e) { try { res.put("ok", false); res.put("why", String.valueOf(e.getMessage())); } catch (JSONException ignored) { } }
                    finally { try { r.release(); } catch (Exception ignored) { } }
                    cb.success(res);
                }
            });
            return true;
        }
        if ("tvShot".equals(action)) {
            final String name = args.optString(0, "TV");
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    if (tvInline == null) { cb.error("notv"); return; }
                    tvInline.shot(name, new Shots.Done() {
                        public void done(boolean ok, boolean black, String where) {
                            JSONObject o = new JSONObject();
                            try { o.put("ok", ok); o.put("black", black); } catch (JSONException ignored) { }
                            cb.success(o);
                        }
                    });
                }
            });
            return true;
        }
        if ("requestPermission".equals(action)) {
            if (cordova.hasPermission(readPermission())) { cb.success(1); return true; }
            if (permCallback != null) { cb.error("busy"); return true; }
            permCallback = cb;
            cordova.requestPermission(this, REQ_PERM, readPermission());
            return true;
        }
        /* ---- Sesión multimedia: lo que ve el carro por Bluetooth (y los botones del volante) ---- */
        if ("nowPlaying".equals(action)) {
            final JSONObject o = args.optJSONObject(0);
            final boolean rdo = o != null && "radio".equals(o.optString("kind", ""));
            if (rdo) RadioService.rnote(cordova.getContext(), "→ texto pedido por la app «" + o.optString("title", "") + "»" + (sessionPlaying ? " [sesión ▶]" : " [sesión ⏸]")
                    + (AutoPlayer.active() ? " · IGNORADO (toca el carro)" : "") + " · desde " + o.optString("_src", "?"));
            /* v48: con Prometeo recién abierto mientras el carro toca solo (AutoPlayer), lo que la app manda antes del relevo es viejo */
            /* v48b: mientras toca el carro solo (AutoPlayer), lo que manda la app se ignora: el relevo es con "autoTakeover" */
            if (AutoPlayer.active()) { cb.success(); return true; }
            /* v49-2 (#24): mientras se transmite, la notificación es del TV; lo del teléfono se vuelve a mandar al terminar */
            if (castNoteOn) { if (rdo) RadioService.rnote(cordova.getContext(), "   ↳ IGNORADO: transmitiendo al TV"); cb.success(); return true; }
            /* v44c: la app volvió a tocar música o radio por su cuenta → se apaga el reproductor de Android Auto */
            if (o != null && autoActive()) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { autoStop(); } });
            cordova.getThreadPool().execute(new Runnable() {
                public void run() { try { setNowPlaying(o); cb.success(); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); } }
            });
            return true;
        }
        /* v48c: la app le cuenta al carro qué suena y qué viene (por si cierras la app con el carro conectado) */
        if ("carHint".equals(action)) {
            webHint = args.optJSONObject(0);
            /* v48c: «Seguir donde quedaste» en el carro = lo último que sonó en la app (emisora o canción) */
            try {
                JSONObject h = webHint; android.content.SharedPreferences.Editor ed = cordova.getContext().getSharedPreferences("prometeo_auto", Context.MODE_PRIVATE).edit();
                long now = System.currentTimeMillis();
                if (h != null && h.optString("r", "").length() > 0) { ed.putString("radio", h.optString("r")).putLong("radio_at", now).apply(); AutoService.resumeChanged(); }
                else if (h != null && h.optJSONArray("ids") != null && h.optJSONArray("ids").length() > 0) {
                    String id = h.optJSONArray("ids").optString(0);
                    android.content.SharedPreferences sp = cordova.getContext().getSharedPreferences("prometeo_auto", Context.MODE_PRIVATE);
                    if (!id.equals(sp.getString("id", null)) || sp.getLong("at", 0) < sp.getLong("radio_at", 0)) {
                        ed.putString("id", id).putString("cx", h.optString("cx", "lib")).putLong("pos", 0).putLong("at", now).apply(); AutoService.resumeChanged();
                    }
                }
            } catch (Exception ignored) { }
            cb.success(); return true;
        }
        if ("diagLog".equals(action)) {   /* v48e: registro de la notificación para 🩺 */
            try { cb.success(new JSONArray(RadioService.notes(cordova.getContext()))); } catch (Exception e) { cb.success(new JSONArray()); }
            return true;
        }
        if ("diagRadio".equals(action)) {   /* v48e3: registro de ▶/⏸ y textos de la radio + lo que dice AHORA la notificación */
            try {
                JSONArray a = new JSONArray(RadioService.rnotes(cordova.getContext()));
                MediaSession s = session(); android.media.session.MediaController mc = s.getController();
                MediaMetadata md = mc == null ? null : mc.getMetadata(); PlaybackState ps = mc == null ? null : mc.getPlaybackState();
                a.put("AHORA: «" + (md == null ? "" : md.getString(MediaMetadata.METADATA_KEY_TITLE)) + "» / «" + (md == null ? "" : md.getString(MediaMetadata.METADATA_KEY_ARTIST)) + "» · estado "
                        + (ps == null ? "?" : (ps.getState() == PlaybackState.STATE_PLAYING ? "▶" : ps.getState() == PlaybackState.STATE_PAUSED ? "⏸" : String.valueOf(ps.getState())))
                        + " · carro " + (AutoPlayer.active() ? "sí" : "no") + " · Auto " + (autoActive() ? "sí" : "no"));
                /* v48e5: ¿la notificación está puesta de verdad? (y cuáles de Prometeo hay) */
                StringBuilder nb = new StringBuilder();
                try {
                    android.app.NotificationManager nm = (android.app.NotificationManager) cordova.getContext().getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null && Build.VERSION.SDK_INT >= 23) for (android.service.notification.StatusBarNotification sb : nm.getActiveNotifications()) {
                        CharSequence tt = sb.getNotification().extras == null ? null : sb.getNotification().extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
                        nb.append(nb.length() > 0 ? ", " : "").append("#").append(sb.getId()).append(sb.getId() == 4142 ? " (radio/música)" : "").append(tt == null ? "" : " «" + tt + "»");
                    }
                } catch (Exception e) { nb.append("?"); }
                a.put("AHORA: servicio de la notificación " + (RadioService.running ? "encendido" : "APAGADO") + (RadioService.cast ? " (TV: «" + RadioService.castTitle + "» · " + RadioService.castSub + ")" : RadioService.music ? " (música)" : "")
                        + " · salida " + (castRemote ? "TV" : "teléfono")
                        + " · notificaciones de Prometeo puestas: " + (nb.length() == 0 ? "NINGUNA" : nb.toString()));
                cb.success(a);
            } catch (Exception e) { cb.success(new JSONArray()); }
            return true;
        }
        if ("castNote".equals(action)) {   /* v49-2 (#24): 📡 la notificación dice lo que está en el TV */
            final JSONObject o = args.optJSONObject(0);
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() { try { castNote(o); } catch (Exception e) { RadioService.rnote(cordova.getContext(), "📡 error en la notificación del TV: " + e); } } });
            cb.success(); return true;
        }
        if ("toBack".equals(action)) {   /* V51b-2: Atrás en «Ahora» → Prometeo atrás (como Inicio); lo que suena sigue */
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
                try { boolean ok = cordova.getActivity().moveTaskToBack(true); if (ok) cb.success(); else cb.error("no"); } catch (Exception e) { cb.error("no"); }
            } });
            return true;
        }
        if ("setBg".equals(action)) {   /* V51a-2 🐞: color de fondo del skin (nunca blanco mientras se redibuja) */
            final String col = args.optString(0, "");
            try { cordova.getActivity().getSharedPreferences("prometeo_ui", 0).edit().putString("bg", col).apply(); } catch (Exception ignored) { }
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() { applyBg(col); } });
            cb.success(); return true;
        }
        if ("netNow".equals(action)) { cb.success(netOk() ? 1 : 0); return true; }   /* V52-2 📶 */
        if ("diagNote".equals(action)) { RadioService.note(cordova.getContext(), args.optString(0, "")); cb.success(); return true; }
        if ("playState".equals(action)) {
            final boolean playing = args.optBoolean(0, false);
            if ("radio".equals(args.optString(2, ""))) RadioService.rnote(cordova.getContext(), "→ " + (playing ? "▶" : "⏸") + " pedido por la app"
                    + (autoActive() ? " · IGNORADO (Android Auto)" : AutoPlayer.active() ? " · IGNORADO (toca el carro)" : "") + " · desde " + args.optString(3, "?"));
            if ("music".equals(args.optString(2, "")) || "radio".equals(args.optString(2, ""))) { webPlaying = playing; webPos = args.optLong(1, 0); webAt = SystemClock.elapsedRealtime(); webKind = args.optString(2, ""); }
            /* v48c: el segundo de la canción de la app (para «Seguir donde quedaste» del carro) */
            if ("music".equals(args.optString(2, "")) && !AutoPlayer.active() && !autoActive()) {
                try { android.content.SharedPreferences sp = cordova.getContext().getSharedPreferences("prometeo_auto", Context.MODE_PRIVATE);
                    if (sp.getLong("at", 0) >= sp.getLong("radio_at", 0)) sp.edit().putLong("pos", Math.max(0, args.optLong(1, 0))).putLong("at", System.currentTimeMillis()).apply(); } catch (Exception ignored) { }
            }
            /* v49-2 (#24): mientras se transmite, el ▶/⏸ de la notificación es el del TV (lo manda "castNote") */
            if (castNoteOn) { if ("radio".equals(args.optString(2, ""))) RadioService.rnote(cordova.getContext(), "   ↳ IGNORADO: transmitiendo al TV"); cb.success(); return true; }
            /* v44c: mientras toca Android (Android Auto), el estado lo lleva ese reproductor */
            if (autoActive()) { cb.success(); return true; }
            if (AutoPlayer.active()) {   /* v48b: el carro toca solo hasta que la app YA suena ("autoTakeover") */
                if (!playing) RadioService.note(cordova.getContext(), "⏸ pausa de la app no llegó a la notificación: el reproductor del carro tiene el control");
                if (playing && autoHanded) mainHandler.postDelayed(takeoverSafety, 4000);   /* por si la app no avisa: nunca dos sonando */
                cb.success(); return true;
            }
            /* v47b: la radio en vivo no tiene tiempo: sin barra en Android Auto ni en la notificación */
            try { setPlayState(playing, "radio".equals(args.optString(2, "")) ? -1 : args.optLong(1, 0)); cb.success(); }
            catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            /* Música local: el mismo servicio en primer plano que la radio, para que Android no la corte */
            if ("music".equals(args.optString(2, ""))) {
                cordova.getActivity().runOnUiThread(new Runnable() { public void run() { musicState(playing); } });
            }
            return true;
        }
        if ("controls".equals(action)) {
            controlsCallback = cb;
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
            /* v47: ya se puede hablar con la app: los widgets mandan órdenes sin abrirla, y lo que quedó pendiente se hace ahora */
            mainHandler.postDelayed(new Runnable() { public void run() { flushWidget(); PrometeoWidgets.updateAll(cordova.getContext()); } }, 400);
            /* v48: el carro estaba tocando con Prometeo cerrado → la app sigue desde el mismo segundo */
            mainHandler.postDelayed(new Runnable() { public void run() {
                JSONObject h = AutoPlayer.handoff();
                CallbackContext c = controlsCallback;
                if (h == null || c == null) return;
                autoHanded = true;
                PluginResult r = new PluginResult(PluginResult.Status.OK, h); r.setKeepCallback(true); c.sendPluginResult(r);
            } }, 600);
            return true;
        }
        /* ---- Radio con ExoPlayer ---- */
        if ("radioEvents".equals(action)) {
            radioCallback = cb;
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
            return true;
        }
        /* v48b: la app ya suena (abierta con el carro tocando): se apaga el del carro y se le dice en qué segundo iba */
        if ("autoTakeover".equals(action)) {
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
                JSONObject r = new JSONObject();
                try { if (AutoPlayer.active()) { r.put("pos", AutoPlayer.position()); AutoPlayer.release(); } } catch (Exception ignored) { }
                autoHanded = false; mainHandler.removeCallbacks(takeoverSafety);
                cb.success(r);
            } });
            return true;
        }
        if ("autoStop".equals(action)) { autoHanded = false; cordova.getActivity().runOnUiThread(new Runnable() { public void run() { autoStop(); AutoPlayer.release(); } }); cb.success(); return true; }
        /* ---- V52: 🎞️ GIF de un tramo de video y 🎯 onda real ---- */
        if ("gifMake".equals(action) || "wavePeaks".equals(action)) {
            final JSONObject o = args.optJSONObject(0);
            Uri u = null;
            String us = o == null ? "" : o.optString("uri", "");
            if (o != null && o.has("jfsid") && "gifMake".equals(action)) {   /* 🎬 video de Jellyfin (solo con el permiso, nunca la clave) */
                try { u = Uri.parse(MyServer.jfUrl(cordova.getContext(), o.optString("jfsid"), "/Videos/" + o.optString("jfid").replaceAll("[^A-Za-z0-9]", "") + "/stream?static=true")); } catch (Exception e) { u = null; }
            }
            else if (us.length() > 0) { Uri x = Uri.parse(us); if ("content".equals(x.getScheme()) && Library.uriAllowed(cordova.getContext(), x)) u = x; }
            else if (o != null && o.has("tmpf")) u = tmpfUri(o);
            else if (o != null && o.has("amid")) u = ContentUris.withAppendedId(collection(), o.optLong("amid", -1));
            else if (o != null && o.has("mid") && videoAccess() != 0) u = Videos.uriOf(o.optLong("mid", -1));
            if (u == null) { cb.error("nouri"); return true; }
            final Uri fu = u; final Context ctx = cordova.getActivity().getApplicationContext();
            if ("wavePeaks".equals(action)) {
                cordova.getThreadPool().execute(new Runnable() { public void run() {
                    int[] pk = Wave.peaks(ctx, fu, Math.max(100, Math.min(6000, o.optInt("n", 1500))), o.optLong("dur", 0));
                    if (pk == null) { cb.error("nowave"); return; }
                    JSONArray a = new JSONArray(); for (int v : pk) a.put(v); cb.success(a);
                } });
                return true;
            }
            GifMaker.make(ctx, fu, o.optLong("a", 0), o.optLong("b", 5000), o.optString("name", "Prometeo"), new GifMaker.Ev() { public void ev(JSONObject j) {
                PluginResult r = new PluginResult(PluginResult.Status.OK, j);
                String ty = j.optString("type");
                r.setKeepCallback("progress".equals(ty));
                cb.sendPluginResult(r);
            } });
            return true;
        }
        if ("gifCancel".equals(action)) { GifMaker.cancel(); cb.success(); return true; }
        /* ---- V52: 📥 Abrir con Prometeo ---- */
        if ("openEvents".equals(action)) {
            openCallback = cb;
            JSONObject p = pendingOpen; pendingOpen = null;
            PluginResult r = p != null ? new PluginResult(PluginResult.Status.OK, p) : new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true); cb.sendPluginResult(r);
            return true;
        }
        if ("openCopySong".equals(action)) {
            final JSONObject o = args.optJSONObject(0); final Context ctx = cordova.getActivity().getApplicationContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try { Uri u = Uri.parse(o.optString("uri")); if (!Library.uriAllowed(ctx, u)) { cb.error("nouri"); return; } cb.success(OpenWith.copySong(ctx, u, o.optString("name"), o.optString("mime"))); }
                catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        if ("lyricDownloads".equals(action)) {
            /* 📂 Buscar en Descargas: el buscador de Android ya parado en Descargas; solo se lee la letra elegida */
            if (pickCallback != null) pickCallback.error("cancel");
            pickCallback = cb; pickLyricMode = true;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "text/*", "application/octet-stream", "application/x-lrc", "text/x-lrc" });
            if (Build.VERSION.SDK_INT >= 26) try { i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")); } catch (Exception ignored) { }
            try { cordova.startActivityForResult(this, i, REQ_PICK); } catch (Exception e) { pickCallback = null; pickLyricMode = false; cb.error("nopicker"); }
            return true;
        }
        /* ---- V52: 🎬 Jellyfin ---- */
        if ("jfProbe".equals(action) || "jfQuick".equals(action) || "jfLogin".equals(action) || "jfUrl".equals(action)) {
            final JSONArray a = args; final Context ctx = cordova.getActivity().getApplicationContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try {
                    if ("jfProbe".equals(action)) { String r = MyServer.jfProbe(a.optString(0, "")); if (r == null) cb.error("no"); else cb.success(r); }
                    else if ("jfQuick".equals(action)) cb.success(MyServer.jfQuick(ctx, a.optString(0, ""), a.optString(1, ""), a.optString(2, ""), a.optString(3, "")));
                    else if ("jfLogin".equals(action)) cb.success(MyServer.jfLogin(ctx, a.optJSONObject(0)));
                    else cb.success(MyServer.jfUrl(ctx, a.optString(0, ""), a.optString(1, "").replace("{uid}", MyServer.jfUid(ctx, a.optString(0, "")))));
                } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        /* ---- V52-2: ✂️ recortar una canción de TU SERVIDOR: se baja un rato a la caché de Prometeo y se borra al terminar ---- */
        if ("srvTmpGet".equals(action)) {
            final JSONArray a = args; final Context ctx = cordova.getActivity().getApplicationContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                java.io.File f = null;
                try {
                    String id = a.optString(0, "").replaceAll("[^A-Za-z0-9_-]", ""), sid = a.optString(1, ""), ext = a.optString(2, "mp3").replaceAll("[^a-z0-9]", "");
                    if (!CastServer.srvEndpointOk("stream?id=" + sid)) throw new Exception("id");
                    java.io.File dir = new java.io.File(ctx.getCacheDir(), "srvtrim"); dir.mkdirs();
                    java.io.File[] old = dir.listFiles(); if (old != null) for (java.io.File x : old) x.delete();   /* solo lo de recortes anteriores */
                    f = new java.io.File(dir, "t" + System.currentTimeMillis() + "." + (ext.isEmpty() ? "mp3" : ext));
                    java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(MyServer.fullUrl(ctx, id, "stream?id=" + sid)).openConnection();
                    h.setConnectTimeout(10000); h.setReadTimeout(30000); h.setRequestProperty("User-Agent", "PrometeoPlayer");
                    if (h.getResponseCode() >= 400) throw new Exception("http" + h.getResponseCode());
                    String ct = h.getContentType() == null ? "" : h.getContentType();
                    if (ct.startsWith("text/") || ct.contains("json") || ct.contains("xml")) throw new Exception("formato");
                    InputStream in = h.getInputStream(); java.io.OutputStream os = new java.io.FileOutputStream(f);
                    try { byte[] b = new byte[65536]; int n; long tot = 0; while ((n = in.read(b)) > 0) { os.write(b, 0, n); tot += n; if (tot > 300L * 1024 * 1024) throw new Exception("grande"); } }
                    finally { in.close(); os.close(); h.disconnect(); }
                    cb.success(f.getName());
                } catch (Exception e) { if (f != null) f.delete(); cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        /* V52-2 📂 «Ver dónde quedó»: abre la carpeta Imágenes › Prometeo en la app de archivos (si no se puede, abre el GIF en la galería) */
        if ("openWhere".equals(action)) {
            final String what = args.optString(0, ""), uri = args.optString(1, "");
            cordova.getActivity().runOnUiThread(() -> {
                android.app.Activity act = cordova.getActivity();
                try {
                    Uri d = android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:" + ("video".equals(what) ? "Movies" : "music".equals(what) ? "Music" : "Pictures") + "/Prometeo");
                    Intent i = new Intent(Intent.ACTION_VIEW); i.setDataAndType(d, "vnd.android.document/directory"); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    act.startActivity(i); cb.success("folder"); return;
                } catch (Exception ignored) { }
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW); i.setDataAndType(Uri.parse(uri), "image/gif"); i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    act.startActivity(i); cb.success("file");
                } catch (Exception e) { cb.error("none"); }
            });
            return true;
        }
        /* 26 dic 🔄 Buscar actualizaciones: abre Prometeo en Google Play (si no hay Play Store, en el navegador). Prometeo no pregunta nada por su cuenta. */
        if ("openStore".equals(action)) {
            cordova.getActivity().runOnUiThread(() -> {
                android.app.Activity act = cordova.getActivity(); String pkg = act.getPackageName();
                try { Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)); i.setPackage("com.android.vending"); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); act.startActivity(i); cb.success("play"); return; } catch (Exception ignored) { }
                try { Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); act.startActivity(i); cb.success("web"); } catch (Exception e) { cb.error("none"); }
            });
            return true;
        }
        if ("srvTmpDrop".equals(action)) {
            java.io.File dir = new java.io.File(cordova.getContext().getCacheDir(), "srvtrim");
            java.io.File[] old = dir.listFiles(); if (old != null) for (java.io.File x : old) x.delete();
            cb.success(); return true;
        }
        /* ---- V52-2: 🎬 Jellyfin como sus propias apps (PlaybackInfo) + 📥 descargar si el servidor deja ---- */
        if ("jfPlay".equals(action) || "jfDlInfo".equals(action)) {
            final JSONArray a = args; final Context ctx = cordova.getActivity().getApplicationContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try {
                    if ("jfPlay".equals(action)) cb.success(MyServer.jfPlayInfo(ctx, a.optString(0, ""), a.optString(1, ""), a.optInt(2, 0), a.optBoolean(3, false), a.optBoolean(4, false)));
                    else { JSONObject r = MyServer.jfDlInfo(ctx, a.optString(0, ""), a.optString(1, "")); r.put("free", JfDownload.freeBytes()); cb.success(r); }
                } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        if ("jfDl".equals(action)) {
            final JSONArray a = args; final Context ctx = cordova.getActivity().getApplicationContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try {
                    String url = MyServer.jfDlUrl(ctx, a.optString(0, ""), a.optString(1, ""));
                    String[] r = JfDownload.run(ctx, url, a.optString(2, "video"), a.optString(3, "mp4"), (done, total) -> {
                        try { JSONObject p = new JSONObject(); p.put("p", 1); p.put("done", done); p.put("total", total);
                              PluginResult pr = new PluginResult(PluginResult.Status.OK, p); pr.setKeepCallback(true); cb.sendPluginResult(pr); } catch (Exception ignored) { }
                    });
                    JSONObject o = new JSONObject(); o.put("ok", 1); o.put("uri", r[0]); o.put("name", r[1]); cb.success(o);
                } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        if ("jfDlStop".equals(action)) { JfDownload.cancel = true; cb.success(1); return true; }
        /* ---- V52: 🔑 llaves de Navidrome ---- */
        if ("srvProbe".equals(action)) {
            final String u = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() { public void run() { String r = MyServer.probe(u); if (r == null) cb.error("no"); else cb.success(r); } });
            return true;
        }
        if ("clipRead".equals(action)) {   /* V52 📋 Pegar (la llave de Navidrome) */
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
                try { android.content.ClipboardManager cm = (android.content.ClipboardManager) cordova.getActivity().getSystemService(Context.CLIPBOARD_SERVICE);
                    android.content.ClipData d = cm == null ? null : cm.getPrimaryClip();
                    CharSequence tx = d != null && d.getItemCount() > 0 ? d.getItemAt(0).coerceToText(cordova.getActivity()) : null;
                    cb.success(tx == null ? "" : tx.toString()); } catch (Exception e) { cb.success(""); } } });
            return true;
        }
        if ("srvMode".equals(action)) { cb.success(MyServer.mode(cordova.getContext(), args.optString(0, ""))); return true; }
        /* ---- V52: 🎙 grabar la radio ---- */
        if ("recStart".equals(action)) {
            final String u = args.optString(0, ""), nm = args.optString(1, "");
            if (u.isEmpty()) { cb.error("nourl"); return true; }
            final Context ctx = cordova.getActivity().getApplicationContext();
            boolean ok = Recorder.start(ctx, u, nm, new Recorder.Ev() { public void ev(JSONObject o) { radioEvent("rec", o.toString()); } });
            if (ok) cb.success(); else cb.error("busy");
            return true;
        }
        if ("recStop".equals(action)) { Recorder.stop(); cb.success(); return true; }
        if ("recState".equals(action)) { cb.success(Recorder.state()); return true; }
        if ("radioPlay".equals(action)) {
            if (autoActive()) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { autoStop(); } });
            autoHanded = false; AutoPlayer.release();   /* v48: la app toca la radio: el carro deja de tocar solo */
            final String url = args.optString(0, "");
            final String name = args.optString(1, "");
            final boolean tv = "tv".equals(args.optString(2, ""));
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    try { radioAudioOnly = tv; radioPlay(url, name); cb.success(); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("radioPause".equals(action) || "radioStop".equals(action)) {
            final boolean stop = "radioStop".equals(action);
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    radioWanted = false; cancelRetry();
                    if (radio != null) { if (stop) { radio.stop(); radio.clearMediaItems(); } else radio.pause(); }
                    /* Al quitar la radio se apaga el servicio (salvo que pase a sonar una canción);
                       en pausa se mantiene para poder seguir desde el volante */
                    if (stop) { mainHandler.removeCallbacks(stopIfIdle); mainHandler.postDelayed(stopIfIdle, 1200); }
                    cb.success();
                }
            });
            return true;
        }
        /* ---- Video / TV en pantalla completa ---- */
        if ("tvEvents".equals(action)) {
            tvCallback = cb;
            VideoActivity.events = new VideoActivity.Events() {
                public void send(JSONObject o) { sendTv(o); }
            };
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
            return true;
        }
        /* ---- 🎚️ Ecualizador (radio y TV; la música se ecualiza en la app) ---- */
        if ("audioFx".equals(action)) {
            AudioFx.set(args.optJSONObject(0));
            cb.success();
            return true;
        }
        /* ---- Chromecast ---- */
        if ("castEvents".equals(action)) {
            castCallback = cb;
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
            return true;
        }
        if (action.startsWith("cast")) {
            final JSONArray a = args;
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        CastHelper c = cast();
                        switch (action) {
                            case "castAvailable": {
                                JSONObject o = new JSONObject();
                                o.put("ok", c.available()); o.put("on", c.available() && c.isConnected()); o.put("device", c.available() ? c.deviceName() : "");
                                cb.success(o); break;
                            }
                            case "castScan": c.scan(a.optBoolean(0, true)); cb.success(c.routes()); break;
                            case "castConnect": if (c.connect(a.optString(0, ""), a.optString(1, ""), a.optBoolean(2, false))) cb.success(); else cb.error("notFound"); break;
                            case "castMsg": c.message(a.optJSONObject(0)); cb.success(); break;   /* V51 */
                            case "castDisconnect": c.disconnect(); cb.success(); break;
                            case "castLoad": {
                                JSONObject o = a.optJSONObject(0);
                                String err = o == null ? "bad" : c.load(o);
                                if (err == null) {
                                    /* Música (o emisora/canal por el puente) en el TV: el teléfono se la pasa, así que la app se mantiene activa */
                                    if ("music".equals(o.optString("kind")) || o.optBoolean("relay", false)) {
                                        RadioService.sessionToken = session().getSessionToken();
                                        RadioService.startMusic(cordova.getContext(), o.optString("title", ""), o.optString("artist", ""), true);
                                    }
                                    cb.success();
                                } else cb.error(err);
                                break;
                            }
                            case "castCmd": c.command(a.optString(0, ""), a.optLong(1, 0)); cb.success(); break;
                            default: cb.error("unknown");
                        }
                    } catch (Throwable e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        /* ---- v46: el video suena dentro del editor de Cortar / Elegir el tramo ---- */
        if ("edPrev".equals(action)) {
            final String c = args.optString(0, "");
            final JSONObject o = args.optJSONObject(1);
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        if ("open".equals(c)) {
                            Uri u = null;
                            String us = o == null ? "" : o.optString("uri", "");
                            if (us.length() > 0) {
                                Uri x = Uri.parse(us);
                                if ("content".equals(x.getScheme()) && Library.uriAllowed(cordova.getContext(), x)) u = x;
                            } else if (o != null && o.has("tmpf")) u = tmpfUri(o);
                            else if (o != null && o.has("amid")) u = ContentUris.withAppendedId(collection(), o.optLong("amid", -1));   /* v47: canción */
                            else if (o != null && o.has("mid") && videoAccess() != 0) u = Videos.uriOf(o.optLong("mid", -1));
                            else if (o != null && o.has("jfsid")) u = Uri.parse(MyServer.jfUrl(cordova.getContext(), o.optString("jfsid"), "/Videos/" + o.optString("jfid").replaceAll("[^A-Za-z0-9]", "") + "/stream?static=true"));   /* V52-2 🎬 */
                            if (u == null) { cb.error("nouri"); return; }
                            if (tvInline != null) tvInline.pause();
                            edPrev().open(u, o.optLong("at", 0), o.optJSONObject("rect"));
                        } else if ("rect".equals(c)) { if (edPreview != null) edPreview.place(o); }
                        else if ("cmd".equals(c)) { if (edPreview != null && o != null) edPreview.command(o.optString("c", ""), o.optLong("a", -1), o.optLong("b", -1)); }
                        else if ("close".equals(c)) { if (edPreview != null) { edPreview.release(); edPreview = null; } }
                        cb.success();
                    } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        /* ---- TV en pequeño, dentro de la app ---- */
        if ("tvInline".equals(action) || "tvInlineRect".equals(action) || "tvInlineCmd".equals(action) || "tvClose".equals(action)) {
            final String url = args.optString(0, "");
            final JSONObject rect = "tvInline".equals(action) ? args.optJSONObject(1) : args.optJSONObject(0);
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        if ("tvInline".equals(action)) inline().open(url, rect);
                        else if ("tvInlineRect".equals(action)) { if (tvInline != null) tvInline.place(rect); }
                        else if ("tvInlineCmd".equals(action)) { if (tvInline != null) tvInline.command(url); }
                        else if (tvInline != null) tvInline.close();
                        cb.success();
                    } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("playVideo".equals(action)) {
            if (tvInline != null) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { if (tvInline != null) tvInline.pause(); } });
            /* La lista de canales va aparte (puede ser muy grande para un Intent) */
            VideoActivity.pending = args.optJSONObject(3);
            Intent i = new Intent(cordova.getActivity(), VideoActivity.class);
            i.putExtra("url", args.optString(0, ""));
            i.putExtra("title", args.optString(1, ""));
            i.putExtra("error", args.optString(2, ""));
            cordova.getActivity().startActivity(i);
            cb.success();
            return true;
        }
        /* ---- Descargar una lista M3U (sin las restricciones del navegador) ---- */
        if ("fetchPage".equals(action)) {
            final String url = args.optString(0, "");
            final boolean browser = args.optBoolean(1, true);
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try { cb.success(fetchPage(url, browser)); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("rbServers".equals(action)) {
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    JSONArray out = new JSONArray();
                    try {
                        /* Como pide Radio Browser: buscar sus servidores por DNS (no hay una lista fija) */
                        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<String>();
                        for (java.net.InetAddress a : java.net.InetAddress.getAllByName("all.api.radio-browser.info")) {
                            String h = a.getCanonicalHostName();
                            if (h != null && h.endsWith(".api.radio-browser.info")) names.add(h);
                        }
                        for (String h : names) out.put(h);
                    } catch (Exception ignored) { }
                    cb.success(out);
                }
            });
            return true;
        }
        /* Copia de seguridad: guarda un archivo de texto en Descargas/Prometeo (no sale del teléfono) */
        if ("saveDownload".equals(action)) {
            final String name = args.optString(0, "prometeo.json").replaceAll("[\\\\/:*?\"<>|]", "_");
            final String text = args.optString(1, "");
            final boolean overwrite = args.optBoolean(2, false);
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try { cb.success(saveDownload(name, text, overwrite)); }
                    catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        /* Copias de seguridad que Prometeo guardó en Descargas/Prometeo (las más nuevas primero) */
        if ("listDownloads".equals(action) || "readDownload".equals(action) || "deleteDownload".equals(action)) {
            final String id = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try {
                        if ("listDownloads".equals(action)) cb.success(listDownloads());
                        else if ("readDownload".equals(action)) cb.success(readDownload(id));
                        else { deleteDownload(id); cb.success(); }
                    } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("fetchText".equals(action)) {
            final String url = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try { cb.success(fetchText(url)); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("lockStatus".equals(action)) {
            cb.success(deviceSecure() ? 1 : 0);
            return true;
        }
        if ("openLockSettings".equals(action)) {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                cordova.getActivity().startActivity(i);
            } catch (Exception e) {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_SETTINGS);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    cordova.getActivity().startActivity(i);
                } catch (Exception ignored) { }
            }
            cb.success();
            return true;
        }
        if ("authenticate".equals(action)) {
            final String title = args.optString(0, "Prometeo Player");
            final String sub = args.optString(1, "");
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() { authenticate(title, sub, cb); } });
            return true;
        }
        /* ---- v42: memorias (interna, tarjeta SD, USB) y "Agregar música" ---- */
        if ("volumes".equals(action)) {
            cordova.getThreadPool().execute(new Runnable() {
                public void run() { try { cb.success(Library.volumes(cordova.getContext())); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); } }
            });
            return true;
        }
        /* v45d: qué versión de Prometeo está instalada y para qué Android está hecha */
        if ("appInfo".equals(action)) {
            try {
                Context c = cordova.getContext();
                android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
                JSONObject o = new JSONObject();
                o.put("name", pi.versionName == null ? "" : pi.versionName);
                o.put("code", android.os.Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode);
                o.put("target", c.getApplicationInfo().targetSdkVersion);
                o.put("sdk", android.os.Build.VERSION.SDK_INT);
                o.put("release", android.os.Build.VERSION.RELEASE);
                cb.success(o);
            } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            return true;
        }
        /* v48e: ☁️ Mi servidor: guardar (clave cifrada en el teléfono) y borrar */
        if ("srvSave".equals(action) || "srvDelete".equals(action) || "srvHas".equals(action)) {
            final JSONObject o = args.optJSONObject(0);
            final String sid = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try {
                    if ("srvSave".equals(action)) { MyServer.save(cordova.getContext(), o); cb.success(); }
                    else if ("srvDelete".equals(action)) { MyServer.delete(cordova.getContext(), sid); cb.success(); }
                    else cb.success(MyServer.has(cordova.getContext(), sid) ? 1 : 0);
                } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            }});
            return true;
        }
        /* v48e: 🩺 Diagnóstico › Espacio: cuánto ocupa cada carpeta de Prometeo por dentro (solo lectura) */
        if ("spaceInfo".equals(action)) {
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try {
                    Context c = cordova.getContext();
                    java.io.File root = c.getDataDir();
                    JSONObject o = new JSONObject();
                    java.io.File[] kids = root == null ? null : root.listFiles();
                    if (kids != null) for (java.io.File k : kids) o.put(k.getName(), dirSize(k, 0));
                    java.io.File ext = c.getExternalFilesDir(null);
                    if (ext != null && ext.getParentFile() != null) o.put("(externo)", dirSize(ext.getParentFile(), 0));
                    java.io.File ec = c.getExternalCacheDir();
                    if (ec != null) o.put("(caché externa)", dirSize(ec, 0));
                    cb.success(o);
                } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            }});
            return true;
        }
        /* v45c: ¿el archivo de esta canción sigue al alcance? (si la memoria USB se expulsó, ya no) */
        if ("findRenamed".equals(action)) {   /* v51-12: canción suelta de la SD renombrada → buscarla en su carpeta */
            final JSONObject q = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try { cb.success(Library.findRenamed(cordova.getContext(), q == null ? "" : q.optString("uri", ""), q == null ? -1 : q.optLong("size", -1))); }
                catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        if ("fileOk".equals(action)) {
            final JSONObject q = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                boolean ok = false;
                try {
                    String us = q == null ? "" : q.optString("uri", "");
                    Uri u = us.length() > 0 ? Uri.parse(us) : ContentUris.withAppendedId(collection(), q.optLong("mid", -1));
                    android.os.ParcelFileDescriptor p = cordova.getContext().getContentResolver().openFileDescriptor(u, "r");
                    if (p != null) { ok = p.getStatSize() != 0; p.close(); }
                } catch (Exception e) { ok = false; }
                cb.sendPluginResult(new PluginResult(PluginResult.Status.OK, ok));
            } });
            return true;
        }
        /* V52-2 💾 etiquetas (artista, álbum, título) de las canciones de la SD/USB al armar la lista, en segundo plano.
           Android las lee del archivo sin cargarlo entero. Solo lee: nunca cambia el archivo. */
        if ("songTags".equals(action)) {
            final JSONArray q = args.optJSONArray(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                JSONArray out = new JSONArray();
                for (int i = 0; q != null && i < q.length() && i < 200; i++) {
                    JSONObject x = q.optJSONObject(i); if (x == null) continue;
                    JSONObject r = new JSONObject();
                    android.media.MediaMetadataRetriever mr = new android.media.MediaMetadataRetriever();
                    try {
                        r.put("k", x.optString("k", ""));
                        String us = x.optString("uri", "");
                        Uri u = us.length() > 0 ? Uri.parse(us) : ContentUris.withAppendedId(collection(), x.optLong("mid", -1));
                        mr.setDataSource(cordova.getContext(), u);
                        String ar = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST);
                        String al = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM);
                        String ti = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE);
                        String tr = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER);
                        if (ar != null) r.put("artist", ar.trim()); if (al != null) r.put("album", al.trim()); if (ti != null) r.put("title", ti.trim());
                        if (tr != null) try { r.put("trk", Integer.parseInt(tr.replaceAll("/.*", "").trim())); } catch (Exception ignored) { }
                    } catch (Throwable e) { try { r.put("err", 1); } catch (Exception ignored) { } }
                    finally { try { mr.release(); } catch (Throwable ignored) { } }
                    out.put(r);
                }
                cb.success(out);
            } });
            return true;
        }
        /* V51c 📚: miniatura de la portada que trae el archivo (Android la saca sin leer todo el archivo). "" si no trae. */
        if ("songThumb".equals(action)) {
            final JSONObject q = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                String out = "";
                try {
                    String us = q == null ? "" : q.optString("uri", "");
                    int size = q == null ? 160 : Math.max(48, Math.min(600, q.optInt("size", 160)));
                    Uri u = us.length() > 0 ? Uri.parse(us) : ContentUris.withAppendedId(collection(), q.optLong("mid", -1));
                    android.graphics.Bitmap b = AutoArt.songArt(cordova.getContext(), u, size);
                    if (b != null) {
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bo);
                        out = android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
                    }
                } catch (Throwable e) { out = ""; }
                cb.sendPluginResult(new PluginResult(PluginResult.Status.OK, out));
            } });
            return true;
        }
        if ("volEvents".equals(action)) {
            volCallback = cb;
            PluginResult r = new PluginResult(PluginResult.Status.NO_RESULT);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
            return true;
        }
        if ("rescan".equals(action)) {
            final JSONArray dirs = args.optJSONArray(0);
            cordova.getThreadPool().execute(new Runnable() {
                public void run() { Library.rescan(cordova.getContext(), dirs, 8000); cb.success(); }
            });
            return true;
        }
        if ("pickAudio".equals(action)) {
            if (pickCallback != null) pickCallback.error("cancel");
            pickCallback = cb;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            pickVideoMode = false;
            try { cordova.startActivityForResult(this, i, REQ_PICK); }
            catch (Exception e) { pickCallback = null; cb.error("nopicker"); }
            return true;
        }
        if ("pickTree".equals(action)) {
            if (pickCallback != null) pickCallback.error("cancel");
            pickCallback = cb;
            Intent i = null;
            if (Build.VERSION.SDK_INT >= 29) {
                android.os.storage.StorageVolume v = Library.findVol(cordova.getContext(), args.optString(0, ""));
                if (v != null) { try { i = v.createOpenDocumentTreeIntent(); } catch (Exception ignored) { i = null; } }
            }
            if (i == null) i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            /* v51-12: abrir el selector ya en la carpeta de la canción */
            String ini = args.optString(1, "");
            if (ini.length() > 0 && Build.VERSION.SDK_INT >= 26) { try { i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(ini)); } catch (Exception ignored) { } }
            try { cordova.startActivityForResult(this, i, REQ_TREE); }
            catch (Exception e) { pickCallback = null; cb.error("nopicker"); }
            return true;
        }
        if ("listTree".equals(action)) {
            final String tree = args.optString(0, "");
            final boolean withLyr = args.optBoolean(1, false);   /* v48c */
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try {
                        Uri u = Uri.parse(tree);
                        if (!Library.uriAllowed(cordova.getContext(), u)) { cb.error("notallowed"); return; }
                        cb.success(Library.listTree(cordova.getContext(), u, withLyr));
                    } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("releaseUri".equals(action)) {
            try { cordova.getContext().getContentResolver().releasePersistableUriPermission(Uri.parse(args.optString(0, "")), Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
            cb.success();
            return true;
        }
        if ("organize".equals(action)) {
            final JSONObject job = args.optJSONObject(0);
            if (Build.VERSION.SDK_INT < 30) { cb.error("android11"); return true; }
            if (organizing) { cb.error("busy"); return true; }
            organizing = true;
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try { JSONObject r = organize(job, cb); PluginResult pr = new PluginResult(PluginResult.Status.OK, r); cb.sendPluginResult(pr); }
                    catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                    finally { organizing = false; }
                }
            });
            return true;
        }
        /* ---- v42: copiar y compartir links (canales y emisoras) ---- */
        if ("copyText".equals(action)) {
            final String text = args.optString(0, "");
            cordova.getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) cordova.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Prometeo", text));
                        cb.success();
                    } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        if ("shareText".equals(action)) {
            try {
                Intent s = new Intent(Intent.ACTION_SEND);
                s.setType("text/plain");
                s.putExtra(Intent.EXTRA_TEXT, args.optString(0, ""));
                String subject = args.optString(1, "");
                if (!subject.isEmpty()) s.putExtra(Intent.EXTRA_SUBJECT, subject);
                Intent ch = Intent.createChooser(s, subject.isEmpty() ? null : subject);
                ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                cordova.getActivity().startActivity(ch);
                cb.success();
            } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            return true;
        }
        /* ---- v47: compartir el archivo de una canción o un video con el menú de Android (la persona elige a dónde) ---- */
        /* V51: ⭐ que marcaste en el widget con Prometeo cerrado (opción A): la app las pone en Favoritas al abrirse */
        if ("widgetFavs".equals(action)) {
            try { cb.success(AutoPlayer.takeFavs(cordova.getContext())); } catch (Exception e) { cb.success(new JSONObject()); }
            return true;
        }
        if ("widgetData".equals(action)) {
            final JSONObject o = args.optJSONObject(0);
            cordova.getThreadPool().execute(new Runnable() { public void run() {
                try { cb.success(PrometeoWidgets.save(cordova.getContext(), o)); } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            } });
            return true;
        }
        if ("shareMedia".equals(action)) {
            try {
                JSONObject q = args.optJSONObject(0); if (q == null) q = new JSONObject();
                boolean video = q.optBoolean("video", false);
                String us = q.optString("uri", ""); long mid = q.optLong("mid", -1);
                Uri u;
                if (us.startsWith("content://")) u = Uri.parse(us);
                else if (mid >= 0) u = video ? Videos.uriOf(mid) : ContentUris.withAppendedId(collection(), mid);
                else { cb.error("noFile"); return true; }
                String mime = q.optString("mime", ""); if (mime.isEmpty() || mime.indexOf('/') < 0) mime = video ? "video/*" : "audio/*";
                Intent s = new Intent(Intent.ACTION_SEND);
                s.setType(mime);
                s.putExtra(Intent.EXTRA_STREAM, u);
                s.setClipData(android.content.ClipData.newRawUri(q.optString("name", ""), u));
                s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent ch = Intent.createChooser(s, null);
                ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                cordova.getActivity().startActivity(ch);
                cb.success();
            } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            return true;
        }
        /* ---- v48b: compartir VARIAS canciones a la vez (selección de la Biblioteca; nunca privados ni IPTV) ---- */
        if ("shareMany".equals(action)) {
            try {
                JSONArray L = args.optJSONArray(0); if (L == null || L.length() == 0) { cb.error("noFile"); return true; }
                java.util.ArrayList<Uri> us = new java.util.ArrayList<>();
                android.content.ClipData clip = null;
                for (int i = 0; i < L.length() && i < 10; i++) {
                    JSONObject q = L.optJSONObject(i); if (q == null) continue;
                    String su = q.optString("uri", ""); long mid = q.optLong("mid", -1);
                    Uri u = su.startsWith("content://") ? Uri.parse(su) : (mid >= 0 ? ContentUris.withAppendedId(collection(), mid) : null);
                    if (u == null) continue;
                    us.add(u);
                    if (clip == null) clip = android.content.ClipData.newRawUri(q.optString("name", ""), u); else clip.addItem(new android.content.ClipData.Item(u));
                }
                if (us.isEmpty()) { cb.error("noFile"); return true; }
                Intent s2 = new Intent(us.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
                s2.setType("audio/*");
                if (us.size() == 1) s2.putExtra(Intent.EXTRA_STREAM, us.get(0)); else s2.putParcelableArrayListExtra(Intent.EXTRA_STREAM, us);
                s2.setClipData(clip);
                s2.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent ch = Intent.createChooser(s2, null);
                ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                cordova.getActivity().startActivity(ch);
                cb.success();
            } catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
            return true;
        }
        /* ---- v42: probar un link (lista M3U, canal o emisora) antes de guardarlo: solo se conecta y se cierra ---- */
        if ("probeUrl".equals(action)) {
            final String url = args.optString(0, "");
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    JSONObject o = new JSONObject();
                    Net.Resp r = null;
                    try {
                        if (!url.matches("(?i)^https?://.+")) { o.put("ok", false); o.put("why", "proto"); cb.success(o); return; }
                        r = Net.open(url, null);
                        int code = r.getResponseCode();
                        o.put("ok", code < 400 || code == 0);
                        o.put("code", code);
                        String ct = r.getContentType();
                        o.put("ctype", ct == null ? "" : ct);
                        cb.success(o);
                    } catch (Exception e) {
                        try { o.put("ok", false); o.put("why", Net.why(e)); } catch (JSONException ignored) { }
                        cb.success(o);
                    } finally { if (r != null) r.disconnect(); }
                }
            });
            return true;
        }
        if ("scan".equals(action)) {
            if (!cordova.hasPermission(readPermission())) { cb.error("permission"); return true; }
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    try { cb.success(scan()); }
                    catch (Exception e) { cb.error(String.valueOf(e.getMessage())); }
                }
            });
            return true;
        }
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_VPERM) {
            CallbackContext c = vpermCallback; vpermCallback = null;
            if (c != null) c.success(videoAccess());
            return;
        }
        if (requestCode != REQ_PERM || permCallback == null) return;
        boolean ok = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        CallbackContext cb = permCallback;
        permCallback = null;
        cb.success(ok ? 1 : 0);
    }

    /** Solo la carpeta (sin el nombre del archivo ni /storage/emulated/0/): nunca sale del teléfono */
    private static String folderOf(String p) {
        if (p == null) return "";
        String f = p.replace('\\', '/');
        if (Build.VERSION.SDK_INT < 29) {
            int cut = f.lastIndexOf('/');
            if (cut >= 0) f = f.substring(0, cut + 1);
            f = f.replaceFirst("^/storage/(emulated/\\d+|[^/]+)/", "").replaceFirst("^/sdcard/", "");
        }
        return f;
    }

    /** Lista todas las canciones del teléfono, sin tonos de llamada, notificaciones ni alarmas. */
    private JSONArray scan() throws JSONException {
        JSONArray out = new JSONArray();
        ContentResolver cr = cordova.getContext().getContentResolver();
        String[] cols = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,   /* V51c 📚: álbum y número de pista para la Biblioteca con vistas */
                MediaStore.Audio.Media.TRACK,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.MIME_TYPE,
                /* carpeta: para dejar fuera notas de voz de WhatsApp, Telegram y grabaciones (privacidad) */
                Build.VERSION.SDK_INT >= 29 ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA,
                /* v42: en qué memoria está (interna o tarjeta SD) y cuándo llegó */
                Build.VERSION.SDK_INT >= 29 ? MediaStore.MediaColumns.VOLUME_NAME : MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DATE_ADDED
        };
        String where = MediaStore.Audio.Media.IS_RINGTONE + "=0 AND "
                + MediaStore.Audio.Media.IS_NOTIFICATION + "=0 AND "
                + MediaStore.Audio.Media.IS_ALARM + "=0 AND "
                + MediaStore.Audio.Media.SIZE + ">0";
        Cursor c = cr.query(collection(), cols, where, null, null);
        if (c == null) return out;
        try {
            int iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
            int iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME);
            int iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
            int iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST);
            int iAlbum = c.getColumnIndex(MediaStore.Audio.Media.ALBUM);
            int iTrack = c.getColumnIndex(MediaStore.Audio.Media.TRACK);
            int iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION);
            int iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE);
            int iMime = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE);
            int iPath = c.getColumnIndex(Build.VERSION.SDK_INT >= 29 ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA);
            int iRec = Build.VERSION.SDK_INT >= 31 ? c.getColumnIndex("is_recording") : -1;
            int iVol = Build.VERSION.SDK_INT >= 29 ? c.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME) : -1;
            int iDate = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(iId));
                o.put("name", c.isNull(iName) ? "" : c.getString(iName));
                o.put("title", c.isNull(iTitle) ? "" : c.getString(iTitle));
                o.put("artist", c.isNull(iArtist) ? "" : c.getString(iArtist));
                o.put("album", iAlbum < 0 || c.isNull(iAlbum) ? "" : c.getString(iAlbum));
                o.put("track", iTrack < 0 || c.isNull(iTrack) ? 0 : c.getInt(iTrack));
                o.put("duration", c.isNull(iDur) ? 0 : c.getLong(iDur));
                o.put("size", c.isNull(iSize) ? 0 : c.getLong(iSize));
                o.put("mime", c.isNull(iMime) ? "" : c.getString(iMime));
                o.put("folder", folderOf(iPath < 0 || c.isNull(iPath) ? "" : c.getString(iPath)));
                o.put("rec", iRec >= 0 && !c.isNull(iRec) && c.getInt(iRec) == 1);
                o.put("vol", iVol >= 0 && !c.isNull(iVol) ? c.getString(iVol) : Library.PRIMARY);
                o.put("date", iDate >= 0 && !c.isNull(iDate) ? c.getLong(iDate) * 1000 : 0);
                out.put(o);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /* ================= BLOQUEO DE AUDIOS PRIVADOS =================
       Lo verifica Android con la huella, el PIN o el patrón del propio teléfono. Prometeo no guarda ninguna clave.
       Solo métodos fuertes: el reconocimiento de cara de muchos teléfonos es "débil" y no se acepta. */
    private static final int REQ_AUTH = 4243;
    private CallbackContext authCallback;

    private boolean deviceSecure() {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager) cordova.getContext().getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isDeviceSecure();
        } catch (Exception e) { return false; }
    }

    private void authenticate(String title, String sub, final CallbackContext cb) {
        if (!deviceSecure()) { cb.error("nolock"); return; }
        if (authCallback != null) { authCallback.error("cancel"); authCallback = null; }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.hardware.biometrics.BiometricPrompt prompt = new android.hardware.biometrics.BiometricPrompt.Builder(cordova.getActivity())
                        .setTitle(title)
                        .setSubtitle(sub)
                        .setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        .build();
                prompt.authenticate(new android.os.CancellationSignal(), cordova.getActivity().getMainExecutor(),
                        new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                            @Override public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult r) { cb.success(1); }
                            @Override public void onAuthenticationError(int code, CharSequence msg) { cb.error("cancel"); }
                        });
            } else {
                /* Android 6 a 10: la pantalla de confirmación del bloqueo del teléfono (PIN, patrón o huella) */
                android.app.KeyguardManager km = (android.app.KeyguardManager) cordova.getContext().getSystemService(Context.KEYGUARD_SERVICE);
                @SuppressWarnings("deprecation")
                Intent i = km.createConfirmDeviceCredentialIntent(title, sub);
                if (i == null) { cb.error("nolock"); return; }
                authCallback = cb;
                cordova.startActivityForResult(this, i, REQ_AUTH);
            }
        } catch (Exception e) {
            cb.error("fail");
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, final Intent data) {
        if (requestCode == REQ_SYS) {
            sysResult = resultCode;
            java.util.concurrent.CountDownLatch l = sysLatch;
            if (l != null) l.countDown();
            return;
        }
        if (requestCode == REQ_PICK || requestCode == REQ_TREE) {
            final CallbackContext c = pickCallback; pickCallback = null;
            if (c == null) return;
            if (resultCode != android.app.Activity.RESULT_OK || data == null) { c.error("cancel"); return; }
            if (requestCode == REQ_TREE) {
                Uri tree = data.getData();
                if (tree == null) { c.error("cancel"); return; }
                try { cordova.getContext().getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
                c.success(tree.toString());
                return;
            }
            if (pickLyricMode) {   /* V52 📂 letra de Descargas: se lee aquí y Prometeo guarda su propia copia */
                pickLyricMode = false; final Uri lu = data.getData();
                if (lu == null) { c.error("cancel"); return; }
                cordova.getThreadPool().execute(new Runnable() { public void run() {
                    try { JSONObject o = new JSONObject(); String nm = "";
                        try (android.database.Cursor q = cordova.getContext().getContentResolver().query(lu, new String[]{ android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) { if (q != null && q.moveToFirst()) nm = q.getString(0); }
                        o.put("name", nm == null ? "" : nm); o.put("text", OpenWith.readText(cordova.getContext(), lu)); c.success(o); }
                    catch (Exception e) { c.error("read"); }
                } });
                return;
            }
            final boolean keepAll = pickVideoMode; pickVideoMode = false;
            final java.util.ArrayList<Uri> uris = new java.util.ArrayList<Uri>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) { Uri u = data.getClipData().getItemAt(i).getUri(); if (u != null) uris.add(u); }
            } else if (data.getData() != null) uris.add(data.getData());
            cordova.getThreadPool().execute(new Runnable() {
                public void run() {
                    JSONArray out = new JSONArray();
                    ContentResolver cr = cordova.getContext().getContentResolver();
                    for (Uri u : uris) {
                        try {
                            JSONObject o = Library.describeDoc(cordova.getContext(), u);
                            /* Si es una canción que Android ya conoce, se usa esa (no hace falta guardar el permiso) */
                            if (keepAll || o.optLong("mid", -1) < 0) { try { cr.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { } }
                            out.put(o);
                        } catch (Exception ignored) { }
                    }
                    c.success(out);
                }
            });
            return;
        }
        if (requestCode != REQ_AUTH) return;
        CallbackContext c = authCallback; authCallback = null;
        if (c == null) return;
        if (resultCode == android.app.Activity.RESULT_OK) c.success(1); else c.error("cancel");
    }

    /* ================= v42: AGREGAR MÚSICA, MEMORIAS Y ORDENAR ================= */
    private static final int REQ_PICK = 4244, REQ_TREE = 4245, REQ_SYS = 4246;
    private CallbackContext pickCallback, volCallback;
    private volatile java.util.concurrent.CountDownLatch sysLatch;
    private volatile int sysResult = 0;
    private volatile boolean organizing = false;

    /** Muestra una ventana del propio Android (por ejemplo "¿Permitir que Prometeo modifique estos archivos?") y espera la respuesta */
    private boolean askSystem(final android.app.PendingIntent pi) {
        final java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        sysLatch = l; sysResult = 0;
        cordova.getActivity().runOnUiThread(new Runnable() {
            public void run() {
                try {
                    cordova.setActivityResultCallback(PrometeoMusic.this);
                    cordova.getActivity().startIntentSenderForResult(pi.getIntentSender(), REQ_SYS, null, 0, 0, 0);
                } catch (Exception e) { sysResult = 0; l.countDown(); }
            }
        });
        try { l.await(); } catch (InterruptedException e) { return false; }
        sysLatch = null;
        return sysResult == android.app.Activity.RESULT_OK;
    }

    private void orgEvent(CallbackContext cb, JSONObject o) {
        PluginResult r = new PluginResult(PluginResult.Status.OK, o);
        r.setKeepCallback(true);
        cb.sendPluginResult(r);
    }

    /**
     * 🗂️ Ordenar mi música (Android 11+): job = {items:[{mid, vol, rel}], dels:[mid]}
     * - misma memoria: se cambia de carpeta (el archivo no se copia, no ocupa más)
     * - otra memoria (p. ej. del teléfono a la tarjeta SD): se copia y luego se borra el original;
     *   si Android no deja borrar el original, se borra la copia (así nunca queda repetida)
     * - dels: canciones repetidas que se quitan (el usuario lo eligió en la ventana de Prometeo)
     * Android muestra su propia ventana para pedir permiso sobre los archivos de otras apps.
     */
    private JSONObject organize(JSONObject job, CallbackContext cb) throws Exception {
        ContentResolver cr = cordova.getContext().getContentResolver();
        JSONObject res = new JSONObject();
        JSONObject ids = new JSONObject();
        JSONArray items = job == null ? null : job.optJSONArray("items");
        JSONArray dels = job == null ? null : job.optJSONArray("dels");
        int total = (items == null ? 0 : items.length()) + (dels == null ? 0 : dels.length());
        int moved = 0, failed = 0, skipped = 0, deleted = 0, done = 0;
        java.util.ArrayList<Uri> all = new java.util.ArrayList<Uri>();
        java.util.ArrayList<JSONObject> work = new java.util.ArrayList<JSONObject>();
        String[] cols = { MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE };
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i); if (it == null) continue;
            long mid = it.optLong("mid", -1); if (mid < 0) continue;
            Uri u = ContentUris.withAppendedId(collection(), mid);
            Cursor c = null;
            try {
                c = cr.query(u, cols, null, null, null);
                if (c == null || !c.moveToFirst()) { failed++; continue; }
                JSONObject w = new JSONObject();
                w.put("mid", mid); w.put("uri", u.toString());
                w.put("fromVol", c.getString(0)); w.put("fromRel", c.isNull(1) ? "" : c.getString(1));
                w.put("name", c.isNull(2) ? "" : c.getString(2)); w.put("mime", c.isNull(3) ? "audio/mpeg" : c.getString(3));
                String rel = it.optString("rel", "Music/Prometeo/"); if (!rel.endsWith("/")) rel += "/";
                w.put("vol", it.optString("vol", w.getString("fromVol"))); w.put("rel", rel);
                if (w.getString("vol").equals(w.getString("fromVol")) && rel.equalsIgnoreCase(w.getString("fromRel"))) { skipped++; continue; }
                work.add(w); all.add(u);
            } catch (Exception e) { failed++; }
            finally { if (c != null) c.close(); }
        }
        java.util.ArrayList<Uri> delUris = new java.util.ArrayList<Uri>();
        for (int i = 0; dels != null && i < dels.length(); i++) {
            long mid = dels.optLong(i, -1); if (mid < 0) continue;
            Uri u = ContentUris.withAppendedId(collection(), mid); delUris.add(u); all.add(u);
        }
        if (!all.isEmpty()) {
            /* Una sola ventana de Android para todos los archivos */
            if (!askSystem(MediaStore.createWriteRequest(cr, all))) { res.put("denied", true); res.put("skipped", skipped); return res; }
        }
        java.util.ArrayList<Uri[]> pending = new java.util.ArrayList<Uri[]>();   /* [original, copia] que falta borrar */
        java.util.ArrayList<Long> pendingMid = new java.util.ArrayList<Long>();
        byte[] buf = new byte[65536];
        for (JSONObject w : work) {
            done++;
            JSONObject ev = new JSONObject(); ev.put("type", "progress"); ev.put("done", done); ev.put("total", total); ev.put("name", w.optString("name")); orgEvent(cb, ev);
            Uri src = Uri.parse(w.getString("uri"));
            try {
                if (w.getString("vol").equals(w.getString("fromVol"))) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, w.getString("rel"));
                    if (cr.update(src, v, null, null) > 0) moved++; else failed++;
                } else {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, w.getString("name"));
                    v.put(MediaStore.MediaColumns.MIME_TYPE, w.getString("mime"));
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, w.getString("rel"));
                    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    Uri dst = cr.insert(MediaStore.Audio.Media.getContentUri(w.getString("vol")), v);
                    if (dst == null) { failed++; continue; }
                    boolean ok = false;
                    InputStream in = null; java.io.OutputStream os = null;
                    try {
                        in = cr.openInputStream(src); os = cr.openOutputStream(dst);
                        if (in != null && os != null) { int n; while ((n = in.read(buf)) > 0) os.write(buf, 0, n); ok = true; }
                    } catch (Exception e) { ok = false; }
                    finally { try { if (in != null) in.close(); } catch (Exception ignored) { } try { if (os != null) os.close(); } catch (Exception ignored) { ok = false; } }
                    if (!ok) { try { cr.delete(dst, null, null); } catch (Exception ignored) { } failed++; continue; }
                    android.content.ContentValues v2 = new android.content.ContentValues();
                    v2.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    cr.update(dst, v2, null, null);
                    boolean gone = false;
                    try { gone = cr.delete(src, null, null) > 0; } catch (Exception e) { gone = false; }
                    if (gone) { moved++; ids.put(String.valueOf(w.getLong("mid")), ContentUris.parseId(dst)); }
                    else { pending.add(new Uri[]{ src, dst }); pendingMid.add(w.getLong("mid")); }
                }
            } catch (Exception e) { failed++; }
        }
        java.util.ArrayList<Uri> delLeft = new java.util.ArrayList<Uri>();
        for (Uri u : delUris) {
            done++;
            boolean gone = false;
            try { gone = cr.delete(u, null, null) > 0; } catch (Exception e) { gone = false; }
            if (gone) deleted++; else delLeft.add(u);
        }
        if (!pending.isEmpty() || !delLeft.isEmpty()) {
            java.util.ArrayList<Uri> ask = new java.util.ArrayList<Uri>(delLeft);
            for (Uri[] p : pending) ask.add(p[0]);
            boolean ok = askSystem(MediaStore.createDeleteRequest(cr, ask));
            for (int i = 0; i < pending.size(); i++) {
                Uri[] p = pending.get(i);
                if (ok) { moved++; ids.put(String.valueOf(pendingMid.get(i)), ContentUris.parseId(p[1])); }
                else { try { cr.delete(p[1], null, null); } catch (Exception ignored) { } failed++; }   /* sin repetidas: se quita la copia */
            }
            if (ok) deleted += delLeft.size();
        }
        res.put("type", "done");
        res.put("moved", moved); res.put("failed", failed); res.put("skipped", skipped); res.put("deleted", deleted); res.put("ids", ids);
        return res;
    }

    /* Aviso cuando se conecta o se saca una tarjeta SD o memoria USB */
    private Object volWatch;
    private BroadcastReceiver volReceiver;
    private void volChanged() { volChanged(null, null); }
    /** v45: avisa a la app qué memoria cambió y cómo ("ejecting", "unmounted", "removed"…) para soltar sus archivos enseguida */
    private void volChanged(String name, String state) {
        if (state != null && !android.os.Environment.MEDIA_MOUNTED.equals(state)) Videos.frameRelease();
        /* v48d: «Seguir donde quedaste» del carro se revisa otra vez (la memoria se conectó o se quitó) */
        try { AutoService.resumeChanged(); new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(AutoService::resumeChanged, 4000); } catch (Exception ignored) { }
        CallbackContext c = volCallback; if (c == null) return;
        try {
            JSONObject o = new JSONObject(); o.put("type", "volumes");
            if (name != null) o.put("name", name);
            if (state != null) o.put("state", state);
            PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); c.sendPluginResult(r);
        } catch (JSONException ignored) { }
    }
    private void registerVolumeWatch() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.os.storage.StorageManager sm = (android.os.storage.StorageManager) cordova.getContext().getSystemService(Context.STORAGE_SERVICE);
                android.os.storage.StorageManager.StorageVolumeCallback cbk = new android.os.storage.StorageManager.StorageVolumeCallback() {
                    @Override public void onStateChanged(android.os.storage.StorageVolume v) { String n = null; try { n = Library.volName(v); } catch (Exception ignored) { } volChanged(n, v.getState()); }
                };
                sm.registerStorageVolumeCallback(cordova.getContext().getMainExecutor(), cbk);
                volWatch = cbk;
            } else {
                volReceiver = new BroadcastReceiver() { @Override public void onReceive(Context ctx, Intent intent) { String a = intent.getAction(); volChanged(null, Intent.ACTION_MEDIA_MOUNTED.equals(a) ? android.os.Environment.MEDIA_MOUNTED : "ejecting"); } };
                IntentFilter f = new IntentFilter();
                f.addAction(Intent.ACTION_MEDIA_MOUNTED); f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
                f.addAction(Intent.ACTION_MEDIA_REMOVED); f.addAction(Intent.ACTION_MEDIA_EJECT); f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
                f.addDataScheme("file");
                cordova.getContext().registerReceiver(volReceiver, f);
            }
        } catch (Exception ignored) { }
    }
    private void unregisterVolumeWatch() {
        try {
            if (volWatch != null && Build.VERSION.SDK_INT >= 30) {
                android.os.storage.StorageManager sm = (android.os.storage.StorageManager) cordova.getContext().getSystemService(Context.STORAGE_SERVICE);
                sm.unregisterStorageVolumeCallback((android.os.storage.StorageManager.StorageVolumeCallback) volWatch);
            }
            if (volReceiver != null) cordova.getContext().unregisterReceiver(volReceiver);
        } catch (Exception ignored) { }
        volWatch = null; volReceiver = null; volCallback = null;
    }

    /* ================= SESIÓN MULTIMEDIA ================= */
    private MediaSession session;
    private CallbackContext controlsCallback;
    private long lastDuration = 0;

    private synchronized MediaSession session() {
        if (session != null) return session;
        /* v44: la misma sesión la usa Android Auto (AutoService) */
        session = AutoService.shared(cordova.getContext());
        AutoService.appAlive = true;
        setLegacyFlags(session);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                if (justConnectedBluetooth()) return;
                /* v48b: el "play" que manda Android Auto al conectarse (por cable o inalámbrico) tampoco cuenta si estaba en pausa */
                if (!sessionPlaying && AutoService.carJustConnected()) return;
                /* Solo se marca si Prometeo estaba en pausa: si ya sonaba (p. ej. subiste al carro escuchando), no se toca */
                lastRemotePlayAt = sessionPlaying ? 0 : SystemClock.elapsedRealtime();
                if (radioMeta != null) RadioService.rnote(cordova.getContext(), "🔘 Android pidió ▶ (notificación, volante o auriculares)");
                sendControl("play", -1);
            }
            @Override public void onPause() { if (radioMeta != null) RadioService.rnote(cordova.getContext(), "🔘 Android pidió ⏸ (notificación, volante o auriculares)"); sendControl("pause", -1); }
            @Override public void onStop() { if (radioMeta != null) RadioService.rnote(cordova.getContext(), "🔘 Android pidió ⏹"); sendControl("pause", -1); }
            @Override public void onSkipToNext() { sendControl("next", -1); }
            @Override public void onSkipToPrevious() { sendControl("prev", -1); }
            @Override public void onSeekTo(long pos) { sendControl("seek", pos); }
            /* v44: 🚗 Android Auto: tocar una canción, lista o radio en la pantalla del carro, o buscar por voz */
            @Override public void onPlayFromMediaId(String id, android.os.Bundle extras) {
                /* v44c: con Prometeo escondido, Android toca la canción directamente (la parte web no puede arrancar sonido nuevo) */
                if (id != null && id.startsWith("info:")) { AutoPlayer.play(id, true); return; }   /* v48: avisos (sin emisoras, etc.) */
                if (!appVisible && autoPlayNative(id)) return;
                if (id != null && id.startsWith("r:")) autoStop();
                sendControlStr("playId", "id", id);
            }
            /* v48: «Ok Google, pon X en Prometeo»: se busca solo dentro de lo tuyo (también con la app escondida) */
            @Override public void onPlayFromSearch(String q, android.os.Bundle extras) {
                String id = AutoService.voice(cordova.getContext(), q);
                if (id == null) { AutoService.err(AutoService.lab(AutoService.catalog(cordova.getContext()), "notFound", "No encontré eso en tu Prometeo")); return; }
                onPlayFromMediaId(id, extras);
            }
        }, new Handler(Looper.getMainLooper()));
        return session;
    }

    @SuppressWarnings("deprecation")
    private static void setLegacyFlags(MediaSession s) {
        /* En Android 8+ ya no hace falta; en versiones viejas activa los botones del volante */
        s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
    }

    private void sendControlStr(String what, String key, String val) {
        CallbackContext cb = controlsCallback;
        if (cb == null) return;
        try {
            JSONObject o = new JSONObject(); o.put("action", what); o.put(key, val);
            PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); cb.sendPluginResult(r);
        } catch (JSONException ignored) { }
    }

    private void sendControl(String what, long pos) {
        /* v44c: si la canción la está tocando Android (Android Auto), los botones van directo a ese reproductor */
        if (autoActive() && autoCmd(what, pos)) return;
        /* v48: el carro tocaba solo (Prometeo cerrado) y la app aún no toma el relevo */
        if (AutoPlayer.active()) { if ("seek".equals(what)) AutoPlayer.seek(pos); else AutoPlayer.cmd(what); return; }
        CallbackContext cb = controlsCallback;
        if (cb == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("action", what);
            if (pos >= 0) o.put("pos", pos);
            PluginResult r = new PluginResult(PluginResult.Status.OK, o);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
        } catch (JSONException ignored) { }
    }

    /* Lo último que sonó de la música (para la notificación) */
    private volatile String musicTitle = "", musicArtist = "";

    /** Se apaga el servicio solo si ya no suena nada: ni radio ni música */
    private final Runnable stopIfIdle = new Runnable() {
        @Override public void run() {
            if (!radioWanted && !RadioService.music) RadioService.stop(cordova.getContext(), "ya no suena nada (radio quitada)");
        }
    };

    /** Play/pausa de una canción: arranca o actualiza la notificación de la música.
        En pausa se mantiene (para seguir desde el volante o la notificación). */
    private void musicState(boolean playing) {
        if (radioWanted) return;                      /* la radio manda */
        mainHandler.removeCallbacks(stopIfIdle);
        RadioService.sessionToken = session().getSessionToken();
        RadioService.art = musicArt;
        if (RadioService.running && RadioService.music) RadioService.updateMusic(cordova.getContext(), musicTitle, musicArtist, playing);
        else if (playing) RadioService.startMusic(cordova.getContext(), musicTitle, musicArtist, true);
    }

    private void setNowPlaying(JSONObject o) {
        if (o == null) return;
        final boolean isMusic = !"radio".equals(o.optString("kind", ""));
        final boolean rdRead = sessionPlaying;   /* v48e3: 🩺 el ▶/⏸ que se leyó al empezar (para ver si cambió mientras escribía) */
        MediaMetadata.Builder b = new MediaMetadata.Builder();
        String title = o.optString("title", "");
        b.putString(MediaMetadata.METADATA_KEY_TITLE, title);
        b.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title);
        String artist = o.optString("artist", "");
        /* v48: 📻 "Prometeo · Radio · ● En vivo" solo con la radio sonando (en pausa no) */
        if (isMusic) { radioMeta = null; AutoService.setLive(null, false); }
        else {
            radioMeta = o; radioLiveShown = rdRead;
            String lv = o.optString("live", "");
            if (rdRead && !lv.isEmpty()) artist = artist.isEmpty() ? lv : artist + " · " + lv;
            if (o.optString("rid", "").length() > 0) AutoService.setLive(o.optString("rid"), rdRead);
        }
        if (!artist.isEmpty()) {
            b.putString(MediaMetadata.METADATA_KEY_ARTIST, artist);
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist);
        }
        String album = o.optString("album", "");
        if (!album.isEmpty()) b.putString(MediaMetadata.METADATA_KEY_ALBUM, album);
        lastDuration = o.optLong("duration", 0);
        if (lastDuration > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, lastDuration);
        String art = o.optString("art", "");
        if (!art.isEmpty()) {
            try {
                byte[] bytes = Base64.decode(art, Base64.DEFAULT);
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp != null) {
                    int max = Math.max(bmp.getWidth(), bmp.getHeight());
                    if (max > 500) {
                        float k = 500f / max;
                        bmp = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bmp.getWidth() * k)), Math.max(1, Math.round(bmp.getHeight() * k)), true);
                    }
                    b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp);
                    b.putBitmap(MediaMetadata.METADATA_KEY_ART, bmp);
                    if (isMusic) musicArt = bmp;
                }
            } catch (Exception ignored) { }
        } else if (isMusic) musicArt = null;
        MediaSession s = session();
        s.setMetadata(b.build());
        if (!isMusic) RadioService.rnote(cordova.getContext(), "✍ escrito en la notificación: «" + title + "» / «" + artist + "» (leyó " + (rdRead ? "▶" : "⏸")
                + ", ahora " + (sessionPlaying ? "▶" : "⏸") + (rdRead != sessionPlaying ? " ⚠️ CAMBIÓ MIENTRAS ESCRIBÍA" : "") + ") · hilo " + Thread.currentThread().getName());
        if (!isMusic) { lastRadioText = title + "|" + artist; repostRadio(false); }   /* v48e4: que Android vuelva a leer el texto nuevo (también el nombre de la canción) */
        if (!s.isActive()) s.setActive(true);
        if (isMusic) {
            musicTitle = title; musicArtist = artist;
            final Bitmap wc = musicArt; final Context wctx = cordova.getContext();
            cordova.getThreadPool().execute(new Runnable() { public void run() { PrometeoWidgets.setCover(wctx, wc); PrometeoWidgets.updateAll(wctx); } });   /* v47: portada para los widgets */
            final Bitmap a = musicArt;
            cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
                if (!RadioService.music) return;
                RadioService.art = a;
                RadioService.updateMusic(cordova.getContext(), musicTitle, musicArtist, null);
            } });
        }
    }
    private volatile Bitmap musicArt;

    private volatile JSONObject radioMeta;
    private volatile boolean radioLiveShown = false;

    private void setPlayState(boolean playing, long positionMs) {
        final boolean was = sessionPlaying, wasSet = playStateSet;
        sessionPlaying = playing; playStateSet = true;
        /* v48: la radio pasó de sonar a pausa (o al revés, también al reconectar): cambia "● En vivo" */
        JSONObject rm = radioMeta;
        /* v48e5: el Chromecast manda «▶» cada segundo: si no cambió nada, no se toca la notificación */
        final boolean same = wasSet && was == playing;
        if (rm != null && positionMs < 0 && !same) RadioService.rnote(cordova.getContext(), "⇄ estado de la sesión: " + (playing ? "▶" : "⏸") + " · se reescribe el texto");
        if (rm != null && positionMs < 0 && !same) { try { setNowPlaying(rm); } catch (Exception ignored) { } }
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | (positionMs < 0 ? 0 : PlaybackState.ACTION_SEEK_TO) | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID | PlaybackState.ACTION_PLAY_FROM_SEARCH;
        PlaybackState st = new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        positionMs < 0 ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : positionMs, playing ? 1f : 0f, SystemClock.elapsedRealtime())
                .build();
        MediaSession s = session();
        s.setPlaybackState(st);
        if (!s.isActive()) s.setActive(true);
        if (rm != null && positionMs < 0 && !same) repostRadio(true);   /* v48e4: ya con el ▶/⏸ nuevo puesto */
    }

    /* ================= v49-2 (#24): 📡🔔 TRANSMITIENDO AL TV =================
       Mientras se transmite (radio, canal, video o canción), la notificación, la pantalla de bloqueo y el carro
       muestran lo que está en el TV: título, «Prometeo · Radio · Habitación», ▶/⏸ del TV. La salida es el TV
       (no «Este teléfono») y los botones de volumen del teléfono suben/bajan el TV.
       Al dejar de transmitir, todo vuelve a ser del teléfono (la app manda enseguida lo que hay). */
    private volatile boolean castNoteOn = false, castRemote = false;
    private String castNoteDev = "";
    private volatile Bitmap castArtLast;

    private volatile String castNoteTitle = "", castNoteSub = ""; private volatile boolean castNotePlaying = false;
    /* v49-5 (#35): baja el logo (máx. 1 MB, 6 s) y lo pone en la notificación si todavía se transmite lo mismo */
    private void castArtLater(final Context ctx, final String url, final String title) {
        new Thread(new Runnable() { public void run() {
            Bitmap bm = null;
            java.net.HttpURLConnection h = null;
            try {
                h = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                h.setConnectTimeout(4000); h.setReadTimeout(6000); h.setInstanceFollowRedirects(true);
                h.setRequestProperty("User-Agent", "PrometeoPlayer");
                String ct = h.getContentType() == null ? "" : h.getContentType();
                if (h.getResponseCode() < 400 && (ct.isEmpty() || ct.startsWith("image/") || ct.startsWith("application/octet"))) {
                    java.io.InputStream in = h.getInputStream();
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16 * 1024]; int n;
                    while ((n = in.read(buf)) > 0) { bo.write(buf, 0, n); if (bo.size() > 1024 * 1024) { bo = null; break; } }
                    if (bo != null) { byte[] by = bo.toByteArray(); bm = BitmapFactory.decodeByteArray(by, 0, by.length); }
                }
            } catch (Exception ignored) { } finally { if (h != null) try { h.disconnect(); } catch (Exception ignored) { } }
            if (bm == null) return;
            if (Math.max(bm.getWidth(), bm.getHeight()) > 500) {
                float k = 500f / Math.max(bm.getWidth(), bm.getHeight());
                bm = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(bm.getWidth() * k)), Math.max(1, Math.round(bm.getHeight() * k)), true);
            }
            final Bitmap fb = bm;
            mainHandler.post(new Runnable() { public void run() {
                if (!castNoteOn || !title.equals(castNoteTitle)) return;   /* ya se cambió de canal */
                try {
                    MediaSession s = session();
                    MediaMetadata cur = s.getController().getMetadata();
                    MediaMetadata.Builder b = cur == null ? new MediaMetadata.Builder() : new MediaMetadata.Builder(cur);
                    b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, fb); b.putBitmap(MediaMetadata.METADATA_KEY_ART, fb);
                    s.setMetadata(b.build());
                    castArtLast = fb;
                    RadioService.castShow(ctx, castNoteTitle, castNoteSub, castNotePlaying, fb);
                } catch (Exception ignored) { }
            } });
        } }).start();
    }

    private void castNote(JSONObject o) {
        final Context ctx = cordova.getContext();
        if (o == null || !o.optBoolean("on", false)) {
            if (!castNoteOn) return;
            castNoteOn = false; castArtLast = null;
            MediaSession s = session();
            if (castRemote) {
                try { s.setPlaybackToLocal(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()); } catch (Exception ignored) { }
                castRemote = false;
            }
            playStateSet = false;   /* que el próximo ▶/⏸ del teléfono se escriba sí o sí */
            lastRepost = "";
            RadioService.castEnd(ctx);
            /* ¿Qué queda en el teléfono? La radio, la música en pausa o nada */
            if (radioWanted) { RadioService.music = false; if (RadioService.running) RadioService.update(ctx, null); }
            else if (musicTitle.length() > 0) { RadioService.sessionToken = s.getSessionToken(); RadioService.art = musicArt; RadioService.startMusic(ctx, musicTitle, musicArtist, false); }
            else RadioService.stop(ctx, "dejaste de transmitir y en el teléfono no hay nada");
            RadioService.rnote(ctx, "📡 se dejó de transmitir → la notificación vuelve al teléfono");
            return;
        }
        final String title = o.optString("title", ""), sub = o.optString("sub", ""), dev = o.optString("dev", "TV"), kind = o.optString("kind", "");
        final boolean playing = o.optBoolean("playing", false);
        final long pos = o.optLong("pos", -1), dur = o.optLong("dur", 0);
        final boolean first = !castNoteOn;
        castNoteOn = true; castNoteDev = dev;
        MediaSession s = session();
        /* lo que se ve */
        MediaMetadata.Builder b = new MediaMetadata.Builder();
        b.putString(MediaMetadata.METADATA_KEY_TITLE, title);
        b.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title);
        b.putString(MediaMetadata.METADATA_KEY_ARTIST, sub);
        b.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, sub);
        b.putString(MediaMetadata.METADATA_KEY_ALBUM, "Prometeo Player");
        if (dur > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        Bitmap art = o.optBoolean("keepArt", false) ? castArtLast : null;   /* solo cambió ▶/⏸: misma portada */
        String a64 = o.optString("art", "");
        if (!a64.isEmpty()) {
            try {
                byte[] bytes = Base64.decode(a64, Base64.DEFAULT);
                art = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (art != null && Math.max(art.getWidth(), art.getHeight()) > 500) {
                    float k = 500f / Math.max(art.getWidth(), art.getHeight());
                    art = Bitmap.createScaledBitmap(art, Math.max(1, Math.round(art.getWidth() * k)), Math.max(1, Math.round(art.getHeight() * k)), true);
                }
                if (art != null) { b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art); b.putBitmap(MediaMetadata.METADATA_KEY_ART, art); }
            } catch (Exception ignored) { art = null; }
        }
        if (art != null && a64.isEmpty()) { b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art); b.putBitmap(MediaMetadata.METADATA_KEY_ART, art); }
        castArtLast = art;
        s.setMetadata(b.build());
        /* v49-5 (#35): logo del canal (dirección de la lista): se baja aparte y se pone cuando llega */
        final String artUrl = o.optString("artUrl", "");
        castNoteTitle = title; castNoteSub = sub; castNotePlaying = playing;
        if (art == null && artUrl.matches("(?i)^https?://\\S{4,}$")) castArtLater(ctx, artUrl, title);
        /* ▶/⏸ del TV (en vivo sin barra de tiempo) */
        final boolean live = pos < 0 || dur <= 0;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP
                | (live ? 0 : PlaybackState.ACTION_SEEK_TO);
        s.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        live ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : Math.max(0, pos), playing ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());
        sessionPlaying = playing; playStateSet = true;
        if (!s.isActive()) s.setActive(true);
        /* la salida es el TV: Android deja de decir «Este teléfono» y el volumen del teléfono maneja el TV.
           (v49-4: se quitó el #26 — Samsung esconde a ~1 min CUALQUIER música en pausa, también YouTube Music; no era el TV) */
        if (!castRemote) {
            try {
                int v = cast().volumePct();
                android.media.VolumeProvider vp = new android.media.VolumeProvider(
                        v < 0 ? android.media.VolumeProvider.VOLUME_CONTROL_FIXED : android.media.VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, Math.max(0, v)) {
                    @Override public void onSetVolumeTo(int volume) { tvVolume(this, volume); }
                    @Override public void onAdjustVolume(int direction) { if (direction != 0) tvVolume(this, getCurrentVolume() + direction * 5); }
                };
                s.setPlaybackToRemote(vp);
                castRemote = true;
            } catch (Exception e) { RadioService.rnote(ctx, "📡 Android no dejó marcar la salida como TV: " + e.getClass().getSimpleName()); }
        }
        /* la notificación (se publica de nuevo para que Samsung relea el texto) */
        RadioService.sessionToken = s.getSessionToken();
        RadioService.castShow(ctx, title, sub, playing, art);
        RadioService.rnote(ctx, "📡 notificación del TV" + (first ? " (empieza)" : "") + ": «" + title + "» / «" + sub + "» (" + (playing ? "▶" : "⏸") + ")"
                + (RadioService.running ? "" : " · ⚠ el servicio no está encendido"));
    }

    private void tvVolume(android.media.VolumeProvider vp, int v) {
        final int x = Math.max(0, Math.min(100, v));
        vp.setCurrentVolume(x);
        try { cast().command("volume", x); } catch (Exception ignored) { }
    }

    /** v48e4: Samsung/Android solo vuelve a leer el texto de la notificación cuando se publica de nuevo
        (el botón ▶/⏸ sí lo lee al momento). Sin esto, en pausa se quedaba «● En vivo» aunque ya se había quitado. */
    private void repostRadio(boolean log) {
        if (!RadioService.running || RadioService.music || AutoPlayer.active()) {
            if (log) RadioService.rnote(cordova.getContext(), "🔕 no se publicó de nuevo: " + (!RadioService.running ? "el servicio de la notificación no está encendido"
                    : RadioService.music ? "la notificación es de la música" : "toca el carro"));
            return;
        }
        String key = sessionPlaying + "|" + lastRadioText;
        if (key.equals(lastRepost)) return;   /* v48e5: nada cambió → no se vuelve a publicar */
        lastRepost = key;
        RadioService.playing = sessionPlaying;
        RadioService.update(cordova.getContext(), null);
        RadioService.rnote(cordova.getContext(), "🔔 notificación publicada de nuevo (" + (sessionPlaying ? "▶" : "⏸") + ") para que Android lea el texto");
    }
    private volatile String lastRepost = "", lastRadioText = "";
    private volatile boolean playStateSet = false;

    /* ================= RADIO CON EXOPLAYER ================= */
    private ExoPlayer radio;
    private CallbackContext radioCallback, tvCallback;
    private TvInline tvInline;
    private CastHelper castHelper;
    private CallbackContext castCallback;

    private CastHelper cast() {
        if (castHelper == null) castHelper = new CastHelper(cordova.getActivity(), new CastHelper.Events() {
            public void send(JSONObject o) {
                CallbackContext c = castCallback; if (c == null) return;
                PluginResult r = new PluginResult(PluginResult.Status.OK, o);
                r.setKeepCallback(true);
                c.sendPluginResult(r);
            }
        });
        return castHelper;
    }

    private void sendTv(JSONObject o) {
        CallbackContext c = tvCallback; if (c == null) return;
        PluginResult r = new PluginResult(PluginResult.Status.OK, o);
        r.setKeepCallback(true);
        c.sendPluginResult(r);
    }

    private EdPreview edPreview;
    private EdPreview edPrev() {
        if (edPreview == null) edPreview = new EdPreview(cordova.getActivity(), webView.getView(), new EdPreview.Events() { public void send(JSONObject o) { sendTv(o); } });
        return edPreview;
    }

    private TvInline inline() {
        if (tvInline == null) tvInline = new TvInline(cordova.getActivity(), webView.getView(), new TvInline.Events() { public void send(JSONObject o) { sendTv(o); } });
        return tvInline;
    }

    /* La app pasa a segundo plano: el TV pequeño se pausa (la radio y la música siguen) */
    @Override
    public void onPause(boolean multitasking) {
        super.onPause(multitasking);
        appVisible = false;
        if (tvInline != null) tvInline.pause();
        if (edPreview != null) edPreview.pause();
    }
    /** TV en "solo audio": sin video y con la calidad más baja (gasta menos datos y batería) */
    private boolean radioAudioOnly = false;

    private void radioEvent(String type, String value) {
        CallbackContext cb = radioCallback;
        if (cb == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("value", value == null ? "" : value);
            PluginResult r = new PluginResult(PluginResult.Status.OK, o);
            r.setKeepCallback(true);
            cb.sendPluginResult(r);
        } catch (JSONException ignored) { }
    }

    /* ================= RECONEXIÓN AUTOMÁTICA ================= */
    /* Si se cae la señal (túnel, wifi que se va), reintenta con calma: 2, 5, 10, 20 s y luego cada 30 s
       hasta unos 2 minutos. Si vuelve el internet antes, reconecta en ese momento. Si el link está malo, no insiste. */
    private static final long[] RETRY_DELAYS_MS = {2000, 5000, 10000, 20000, 30000, 30000, 30000};
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /* ================= v45: PANTALLA EN BLANCO AL VOLVER =================
       Si mientras Prometeo estaba atrás Android le quitó memoria a la pantalla (por abrir X, Instagram…),
       al volver se le pide redibujarse. Y si la parte web no contesta en 8 s, se recarga sola
       (la radio sigue sonando; la canción vuelve donde iba). */
    private volatile boolean trimmedInBg = false;
    private android.content.ComponentCallbacks2 trimCb;
    private int resumeSeq = 0;
    private void registerTrimWatch() {
        trimCb = new android.content.ComponentCallbacks2() {
            @Override public void onTrimMemory(int level) {
                if (appVisible) return;
                if (level > maxTrim) maxTrim = level;
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) { trimmedInBg = true; showCover(); }   /* V51a-2: ya con el logo, también en Recientes */
            }
            @Override public void onConfigurationChanged(android.content.res.Configuration c) { }
            @Override public void onLowMemory() { if (!appVisible) { trimmedInBg = true; maxTrim = 80; showCover(); } }
        };
        try { cordova.getActivity().getApplication().registerComponentCallbacks(trimCb); } catch (Exception ignored) { }
    }
    private void checkScreenOnResume() {
        final int seq = ++resumeSeq;
        final boolean hadCover = coverOn, trimmed = trimmedInBg; final int lvl = maxTrim;
        trimmedInBg = false; maxTrim = 0;
        backStart = android.os.SystemClock.uptimeMillis();
        /* V51a-2 🩺 #33: la página anota la vuelta (cuánto tiempo atrás y qué sonaba los pone ella) */
        final boolean canLook = android.os.Build.VERSION.SDK_INT >= 26;
        /* V52-2: con «mirar la pantalla» la nota de 🩺 espera a saber si de verdad se vio */
        jsBack("__pmBack&&__pmBack(" + lvl + "," + (hadCover || trimmed || canLook) + ")");
        if (hadCover && !canLook) watchFirstFrame(seq, 0);   /* V52-2: con «mirar», la tapa la quita screenLook (el rAF de la página mentía) */
        mainHandler.post(new Runnable() { public void run() { fixRootBg(); } });
        mainHandler.postDelayed(new Runnable() { public void run() { pushNet(); } }, 150);
        if (canLook) { mainHandler.postDelayed(new Runnable() { public void run() { screenLook(seq, 0); } }, 650); }
        mainHandler.postDelayed(new Runnable() { public void run() {
            if (seq != resumeSeq || !appVisible) return;
            final View v = webView == null ? null : webView.getView();
            if (v == null) return;
            /* v48e: siempre se redibuja al volver (antes solo si Android avisaba que le faltaba memoria) */
            repaint(v);
            if (canLook) return;   /* V52-2: el que decide es screenLook (mira los colores de verdad) */
            if (!(v instanceof WebView)) return;
            final WebView w = (WebView) v;
            final boolean[] answered = { false };
            try {
                w.evaluateJavascript("(function(){try{window.__pmFrameStart&&__pmFrameStart();return window.__pmAlive?__pmAlive():1}catch(e){return 1}})()",
                    new android.webkit.ValueCallback<String>() { public void onReceiveValue(String r) { answered[0] = true; } });
            } catch (Exception e) { return; }
            /* ¿se está dibujando de verdad? (dos cuadros seguidos en 1,5 s) */
            mainHandler.postDelayed(new Runnable() { public void run() { frameCheck(w, seq, 1); } }, 1500);
            /* la página no contesta nada en 8 s → recargar (como en la v47) */
            mainHandler.postDelayed(new Runnable() { public void run() {
                if (answered[0] || seq != resumeSeq || !appVisible) return;
                reloadPage(w);
            } }, 8000);
        } }, 700);
    }

    /* ================= V51a-2 · 🐞 NUNCA BLANCO AL VOLVER =================
       La WebView y la ventana usan el color de fondo del skin (si Android le quita la memoria de dibujo, se ve ese color, no blanco).
       Si Android avisó que le faltaba memoria mientras Prometeo estaba atrás, encima va una tapa con el logo (también en Recientes),
       y se quita con un fundido apenas la página vuelve a dibujar dos cuadros seguidos. */
    private volatile int maxTrim = 0;
    private volatile boolean coverOn = false;
    private android.widget.FrameLayout cover;
    private int bgColor = 0xFF0A0A0A;
    private long backStart = 0;
    private void applyBg(String col) {
        try { bgColor = android.graphics.Color.parseColor(col == null || col.isEmpty() ? "#0a0a0a" : col.trim()); } catch (Exception e) { bgColor = 0xFF0A0A0A; }
        try { View v = webView == null ? null : webView.getView(); if (v != null) v.setBackgroundColor(bgColor); } catch (Exception ignored) { }
        try { cordova.getActivity().getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bgColor)); } catch (Exception ignored) { }
        try { if (cover != null) cover.setBackgroundColor(bgColor); } catch (Exception ignored) { }
        fixRootBg();
    }
    private void showCover() {
        cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
            try {
                View v = webView == null ? null : webView.getView();
                if (v == null || !(v.getParent() instanceof android.view.ViewGroup)) return;
                android.view.ViewGroup parent = (android.view.ViewGroup) v.getParent();
                if (cover == null) {
                    android.app.Activity a = cordova.getActivity();
                    cover = new android.widget.FrameLayout(a);
                    cover.setClickable(true);
                    android.widget.ImageView logo = new android.widget.ImageView(a);
                    int id = a.getResources().getIdentifier("pm_vuelta_logo", "drawable", a.getPackageName());
                    if (id != 0) logo.setImageResource(id);
                    int px = (int) (112 * a.getResources().getDisplayMetrics().density);
                    cover.addView(logo, new android.widget.FrameLayout.LayoutParams(px, px, android.view.Gravity.CENTER));
                }
                cover.setBackgroundColor(bgColor);
                cover.animate().cancel(); cover.setAlpha(1f);
                if (cover.getParent() == null) parent.addView(cover, new android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                cover.bringToFront(); cover.setVisibility(View.VISIBLE);
                coverOn = true;
            } catch (Exception ignored) { }
        } });
    }
    private void hideCover(final long ms) {
        cordova.getActivity().runOnUiThread(new Runnable() { public void run() {
            if (cover == null || !coverOn) { coverOn = false; return; }
            coverOn = false;
            try { cover.animate().alpha(0f).setDuration(ms).withEndAction(new Runnable() { public void run() { if (!coverOn) cover.setVisibility(View.GONE); } }).start(); }
            catch (Exception e) { try { cover.setVisibility(View.GONE); } catch (Exception ignored) { } }
        } });
    }
    /** V52-2: archivo temporal de un recorte del servidor (solo dentro de la caché de Prometeo, carpeta srvtrim) */
    private Uri tmpfUri(JSONObject o) {
        String n = o.optString("tmpf", "").replaceAll("[^A-Za-z0-9.]", "");
        if (n.isEmpty() || n.startsWith(".")) return null;
        java.io.File f = new java.io.File(new java.io.File(cordova.getContext().getCacheDir(), "srvtrim"), n);
        return f.isFile() ? Uri.fromFile(f) : null;
    }
    private void jsBack(final String js) {
        try { final View v = webView == null ? null : webView.getView();
              if (v instanceof WebView) cordova.getActivity().runOnUiThread(new Runnable() { public void run() { try { ((WebView) v).evaluateJavascript("(function(){try{" + js + "}catch(e){}})()", null); } catch (Exception ignored) { } } }); }
        catch (Exception ignored) { }
    }
    /* cada 120 ms: ¿la página ya dibujó dos cuadros seguidos? → quitar la tapa con fundido. Tope 6 s (si no, la tapa se va igual
       y sigue el arreglo de siempre: redibujar y, si no suena nada, recargar) */
    private void watchFirstFrame(final int seq, final int n) {
        if (seq != resumeSeq || !appVisible) return;
        final View v = webView == null ? null : webView.getView();
        if (!(v instanceof WebView) || n >= 50) { hideCover(200); return; }
        final WebView w = (WebView) v;
        try {
            if (n == 0) w.evaluateJavascript("window.__pmFrameStart&&__pmFrameStart()", null);
            w.evaluateJavascript("(function(){try{return window.__pmFrameOk?1:0}catch(e){return 0}})()",
                new android.webkit.ValueCallback<String>() { public void onReceiveValue(String r) {
                    if (seq != resumeSeq) return;
                    if (r != null && r.replace("\"", "").trim().equals("1")) {
                        long ms = android.os.SystemClock.uptimeMillis() - backStart;
                        hideCover(250);
                        jsBack("__pmBackDrawn&&__pmBackDrawn(" + ms + ")");
                    } else mainHandler.postDelayed(new Runnable() { public void run() { watchFirstFrame(seq, n + 1); } }, 120);
                } });
        } catch (Exception e) { hideCover(200); }
    }

    /* ================= V52-2 · ⬜ PANTALLA EN BLANCO: MIRAR LO QUE DE VERDAD SE VE =================
       Antes se preguntaba a la página si dibujaba (requestAnimationFrame), pero la página puede seguir «dibujando» por dentro
       mientras Android no muestra nada (queda el fondo gris claro). Ahora se toma una foto chiquita de la ventana (PixelCopy):
       si casi toda es de un solo color, está en blanco → 1) re-enchufar la pantalla de Prometeo (quitarla y ponerla de nuevo),
       2) despertarla (onPause/onResume + capa nueva), 3) si no suena nada, recargar. Cada paso queda anotado en 🩺. */
    private void screenLook(final int seq, final int step) {
        if (seq != resumeSeq || !appVisible) return;
        if (android.os.Build.VERSION.SDK_INT < 26) return;
        final View v = webView == null ? null : webView.getView();
        if (v == null || v.getWidth() < 10 || v.getHeight() < 10) return;
        final android.app.Activity act = cordova.getActivity();
        /* si está la tapa (busto), se hace transparente un instante para mirar lo que hay DEBAJO */
        if (coverOn && cover != null) { try { cover.animate().cancel(); cover.setAlpha(0f); } catch (Exception ignored) { }
            v.postDelayed(new Runnable() { public void run() { screenCopy(seq, step, v, act); } }, 80); }
        else screenCopy(seq, step, v, act);
    }
    private void screenCopy(final int seq, final int step, final View v, final android.app.Activity act) {
        if (seq != resumeSeq || !appVisible) return;
        try {
            int[] loc = new int[2]; v.getLocationInWindow(loc);
            android.graphics.Rect r = new android.graphics.Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
            final android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(40, 88, android.graphics.Bitmap.Config.ARGB_8888);
            android.view.PixelCopy.request(act.getWindow(), r, bmp, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                public void onPixelCopyFinished(int res) {
                    if (seq != resumeSeq || !appVisible) return;
                    if (res != android.view.PixelCopy.SUCCESS) { if (coverOn) watchFirstFrame(seq, 0); return; }   /* no se pudo mirar: como antes */
                    boolean blank = isBlank(bmp);
                    long ms = android.os.SystemClock.uptimeMillis() - backStart;
                    if (!blank) {
                        jsBack("__pmScreenOk&&__pmScreenOk(" + ms + "," + step + ")");
                        if (coverOn) hideCover(step > 0 ? 250 : 120);
                        return;
                    }
                    screenFix(seq, step + 1, (View) v);
                }
            }, mainHandler);
        } catch (Throwable t) { if (coverOn) watchFirstFrame(seq, 0); /* sin poder mirar: queda el arreglo de siempre */ }
    }
    /** casi toda la foto de un solo color (±6) → en blanco */
    private static boolean isBlank(android.graphics.Bitmap b) {
        int w = b.getWidth(), h = b.getHeight(), n = w * h;
        int[] px = new int[n]; b.getPixels(px, 0, w, 0, 0, w, h);
        java.util.HashMap<Integer, Integer> cnt = new java.util.HashMap<>();
        int best = 0;
        for (int p : px) { int k = (((p >> 16) & 0xff) / 12) << 16 | (((p >> 8) & 0xff) / 12) << 8 | ((p & 0xff) / 12);
            Integer c = cnt.get(k); int nc = c == null ? 1 : c + 1; cnt.put(k, nc); if (nc > best) best = nc; }
        return best >= n * 0.985;
    }
    private void screenFix(final int seq, final int step, final View v) {
        if (seq != resumeSeq || !appVisible) return;
        showCover();   /* mientras se arregla: el busto sobre el color del skin, nunca blanco */
        String what;
        try {
            if (step == 1) {
                what = "reenchufar";
                android.view.ViewGroup parent = (android.view.ViewGroup) v.getParent();
                if (parent != null) {
                    int idx = parent.indexOfChild(v); android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
                    parent.removeView(v); parent.addView(v, idx, lp);
                    if (cover != null && cover.getParent() == parent) cover.bringToFront();
                    v.requestFocus();
                }
            } else if (step == 2) {
                what = "despertar";
                if (v instanceof WebView) { ((WebView) v).onPause(); ((WebView) v).onResume(); }
                v.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                mainHandler.postDelayed(new Runnable() { public void run() { try { v.setLayerType(View.LAYER_TYPE_HARDWARE, null); v.setLayerType(View.LAYER_TYPE_NONE, null); } catch (Exception ignored) { } } }, 120);
                repaint(v);
            } else if (step == 3) {
                what = "recargar";
                if (v instanceof WebView) {
                    final WebView w = (WebView) v;
                    w.evaluateJavascript("(function(){try{return window.__pmFramed?__pmFramed():0}catch(e){return 0}})()",
                        new android.webkit.ValueCallback<String>() { public void onReceiveValue(String r) {
                            String x = r == null ? "0" : r.replace("\"", "").trim();
                            if (x.equals("2")) { repaint(w); hideCover(250); jsBack("__pmScreenFix&&__pmScreenFix(9,'suena algo: no se recarga')"); }
                            else { jsBack("__pmScreenFix&&__pmScreenFix(3,'recargar')"); mainHandler.postDelayed(new Runnable() { public void run() { if (seq == resumeSeq && appVisible) reloadPage(w); } }, 250); }
                        } });
                }
                return;
            } else { hideCover(250); return; }
        } catch (Throwable t) { what = "error"; }
        jsBack("__pmScreenFix&&__pmScreenFix(" + step + ",'" + what + "')");
        mainHandler.postDelayed(new Runnable() { public void run() { screenLook(seq, step); } }, step == 1 ? 700 : 900);
    }
    /** V52-2: el fondo de la raíz (lo que se ve si la página no se dibuja) va con el color del skin, no gris claro */
    private void fixRootBg() {
        try {
            View root = cordova.getActivity().findViewById(android.R.id.content);
            if (root != null) root.setBackgroundColor(bgColor);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = cordova.getActivity().getWindow().getInsetsController();
                if (c != null && isDark(bgColor)) c.setSystemBarsAppearance(0, android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } catch (Throwable ignored) { }
    }
    private static boolean isDark(int c) { int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff; return (0.299 * r + 0.587 * g + 0.114 * b) < 140; }

    private void repaint(View v) {
        try { v.setVisibility(View.INVISIBLE); v.setVisibility(View.VISIBLE); v.requestLayout(); v.invalidate(); } catch (Exception ignored) { }
    }

    /* n = intento. 1 y 2: redibujar y volver a mirar. 3: si no suena nada, recargar; si suena algo, no se corta la música. */
    private void frameCheck(final WebView w, final int seq, final int n) {
        if (seq != resumeSeq || !appVisible) return;
        try {
            w.evaluateJavascript("(function(){try{return window.__pmFramed?__pmFramed():1}catch(e){return 1}})()",
                new android.webkit.ValueCallback<String>() { public void onReceiveValue(String r) {
                    if (seq != resumeSeq || !appVisible || r == null) return;
                    String x = r.replace("\"", "").trim();
                    if (x.equals("1")) return;                                   /* se dibuja bien */
                    if (n < 3) {
                        repaint(w);
                        try { w.evaluateJavascript("window.__pmRepaint&&__pmRepaint(" + n + ")", null); } catch (Exception ignored) { }
                        try { w.evaluateJavascript("window.__pmFrameStart&&__pmFrameStart()", null); } catch (Exception ignored) { }
                        mainHandler.postDelayed(new Runnable() { public void run() { frameCheck(w, seq, n + 1); } }, 1500);
                    } else if (x.equals("0")) {                                    /* sin dibujarse y sin música → recargar */
                        try { w.evaluateJavascript("window.__pmRepaint&&__pmRepaint(9)", null); } catch (Exception ignored) { }
                        mainHandler.postDelayed(new Runnable() { public void run() { if (seq == resumeSeq && appVisible) reloadPage(w); } }, 300);
                    } else {
                        repaint(w);                                                /* suena algo: no se recarga, otro intento de redibujo */
                    }
                } });
        } catch (Exception ignored) { }
    }

    private void reloadPage(WebView w) {
        try {
            String u = w.getUrl(); if (u == null) return;
            int h = u.indexOf('#'); if (h >= 0) u = u.substring(0, h);
            h = u.indexOf('?'); if (h >= 0) u = u.substring(0, h);
            w.loadUrl(u + "?recuperado=1");
        } catch (Exception ignored) { }
    }

    /* ================= v44c: 🚗 MÚSICA TOCADA POR ANDROID (Android Auto con Prometeo escondido) =================
       Cuando Prometeo no está en pantalla, Android no deja que la parte web empiece un sonido nuevo.
       Entonces la canción elegida en el carro la toca este reproductor, con la lista que mandó la app (catálogo).
       Al volver a Prometeo, la app sigue la misma canción desde el mismo segundo y este reproductor se apaga. */
    private volatile boolean appVisible = true;
    /* v48c: lo último que tocaba la parte web (para seguir en el carro si se cierra la app) */
    private volatile JSONObject webHint = null; private volatile boolean webPlaying = false; private volatile long webPos = 0, webAt = 0; private volatile String webKind = "";
    private ExoPlayer song;
    private int songFx = 0, autoErrors = 0;
    private Player.Listener songListener;
    private JSONArray autoQ;
    private int autoI = -1;
    private String autoSrc = "lib", autoCx = "lib";
    private volatile boolean autoHanded = false;
    private final Runnable takeoverSafety = new Runnable() { public void run() { if (autoHanded && AutoPlayer.active()) { AutoPlayer.release(); autoHanded = false; } } };   /* v48: ya se le pasó a la app lo que tocaba el carro solo */

    @Override
    public void onResume(boolean multitasking) {
        super.onResume(multitasking);
        appVisible = true;
        checkScreenOnResume();
        if (autoActive()) {
            JSONObject it = autoQ.optJSONObject(autoI);
            try {
                JSONObject o = new JSONObject();
                o.put("action", "autoHandoff"); o.put("id", it.optString("id")); o.put("src", autoSrc);
                o.put("pos", song.getCurrentPosition()); o.put("playing", song.getPlayWhenReady());
                CallbackContext cb = controlsCallback;
                if (cb != null) { PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); cb.sendPluginResult(r); }
            } catch (JSONException ignored) { }
        }
    }

    private boolean autoActive() { return song != null && autoQ != null && autoI >= 0; }

    private static boolean playableItem(JSONObject s) { return s != null && (s.optLong("m", -1) >= 0 || s.optString("u", "").length() > 0); }

    /** El carro eligió algo con Prometeo escondido. Devuelve false si lo debe hacer la app (radio, o canción sin archivo) */
    private boolean autoPlayNative(String id) {
        if (id == null || id.startsWith("r:")) return false;
        try {
            /* v48: el mismo catálogo que con la app cerrada (Música, ⭐, listas, artistas, álbumes, carpetas, "Seguir") */
            AutoService.Pick pk = AutoService.resolve(cordova.getContext(), id);
            if (pk == null) return false;
            JSONArray q = new JSONArray(); for (JSONObject x : pk.q) q.put(x);
            int at = pk.at; String from = AutoService.srcFor(pk.cx);
            AutoPlayer.release();
            /* la radio se apaga en el acto */
            radioWanted = false; cancelRetry();
            if (radio != null) { radio.stop(); radio.clearMediaItems(); }
            autoQ = q; autoI = at; autoSrc = from; autoCx = pk.cx; autoErrors = 0;
            autoLoad(true, pk.pos);
            /* si la app está despierta, que muestre la misma canción (sin tocarla) */
            JSONObject o = new JSONObject(); o.put("action", "autoNative"); o.put("id", q.getJSONObject(at).optString("id")); o.put("src", from);
            CallbackContext cb = controlsCallback;
            if (cb != null) { PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); cb.sendPluginResult(r); }
            return true;
        } catch (Exception e) { return false; }
    }

    private void ensureSong() {
        if (song != null) return;
        song = new ExoPlayer.Builder(cordova.getContext())
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .build();
        song.setHandleAudioBecomingNoisy(true);
        song.setWakeMode(C.WAKE_MODE_LOCAL);
        songFx = AudioFx.newSession(cordova.getContext());
        if (songFx > 0) { song.setAudioSessionId(songFx); AudioFx.attach(songFx); }   /* 🎚️ el mismo ecualizador */
        song.addListener(songListener = new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean playing) {
                if (!autoActive()) return;
                setPlayState(playing, song.getCurrentPosition());
                musicState(playing);
            }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_ENDED && autoActive()) autoMove(1, true);
            }
            @Override public void onPlayerError(PlaybackException error) {
                if (!autoActive()) return;
                if (++autoErrors < 5) autoMove(1, true); else { setPlayState(false, 0); }
            }
        });
    }

    private void autoLoad(boolean play, long pos) {
        JSONObject it = autoQ.optJSONObject(autoI);
        if (it == null) return;
        ensureSong();
        Uri u = it.optString("u", "").length() > 0 ? Uri.parse(it.optString("u")) : ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, it.optLong("m"));
        /* v48: 📚 audiolibro: donde quedó y su velocidad */
        if (AutoPlayer.book(it) && pos <= 0) pos = AutoPlayer.bookPos(cordova.getContext(), it);
        try { song.setPlaybackSpeed(AutoPlayer.book(it) ? (float) it.optDouble("sp", 1.0) : 1f); } catch (Exception ignored) { }
        try { song.setVolume((float) Math.max(0.05, Math.min(1.0, it.optDouble("lv", 1.0)))); } catch (Exception ignored) { }   /* v48: 🎚️ volumen parejo */
        song.setMediaItem(MediaItem.fromUri(u));
        song.prepare();
        if (pos > 0) song.seekTo(pos);
        song.setPlayWhenReady(play);
        try {
            JSONObject o = new JSONObject();
            o.put("title", it.optString("t")); o.put("artist", it.optString("a")); o.put("duration", it.optLong("d", 0));
            if (!it.optString("al").isEmpty()) o.put("album", it.optString("al"));
            /* v48: la portada que trae el archivo, o la del skin si no trae */
            try {
                Bitmap bmp = it.optLong("m", -1) >= 0 ? AutoArt.songArt(cordova.getContext(), it.optLong("m"), 320) : AutoArt.songArt(cordova.getContext(), u, 320);
                if (bmp == null) { JSONObject c = AutoService.catalog(cordova.getContext()); bmp = AutoArt.skinCover("note", c == null ? 0xff00e5ff : AutoService.acc(c), 320); }
                ByteArrayOutputStream bo = new ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, bo);
                o.put("art", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
            } catch (Exception ignored) { }
            setNowPlaying(o);
        } catch (Exception ignored) { }
        setPlayState(play, Math.max(0, pos));
        musicState(play);
    }

    private void autoMove(int dir, boolean auto) {
        int n = autoQ.length();
        int j = autoI + dir;
        if (j < 0) j = 0;
        if (j >= n) { song.pause(); song.seekTo(0); setPlayState(false, 0); return; }   /* se acabó la lista */
        if (!auto) autoErrors = 0;
        autoI = j;
        autoLoad(true, 0);
    }

    /** Botones del carro, del volante o de la notificación mientras toca Android */
    private boolean autoCmd(final String what, final long pos) {
        mainHandler.post(new Runnable() { public void run() {
            if (!autoActive()) return;
            switch (what) {
                case "play": song.play(); break;
                case "pause": song.pause(); break;
                case "next": if (AutoPlayer.book(autoQ.optJSONObject(autoI))) { song.seekTo(Math.min(Math.max(0, song.getDuration() - 500), song.getCurrentPosition() + 30000)); setPlayState(song.isPlaying(), song.getCurrentPosition()); } else autoMove(1, false); break;   /* v48: 📚 ⏩ 30 s */
                case "prev": if (AutoPlayer.book(autoQ.optJSONObject(autoI))) { song.seekTo(Math.max(0, song.getCurrentPosition() - 15000)); setPlayState(song.isPlaying(), song.getCurrentPosition()); } else if (song.getCurrentPosition() > 3000) { song.seekTo(0); setPlayState(song.isPlaying(), 0); } else autoMove(-1, false); break;
                case "seek": if (pos >= 0) { song.seekTo(pos); setPlayState(song.isPlaying(), pos); } break;
                default: break;
            }
        } });
        return "play".equals(what) || "pause".equals(what) || "next".equals(what) || "prev".equals(what) || "seek".equals(what);
    }

    private void autoStop() {
        if (song != null) { song.stop(); song.clearMediaItems(); }
        autoQ = null; autoI = -1;
    }
    private volatile boolean radioWanted = false;
    private String radioUrl;
    private int retryCount = 0;
    private boolean retryPending = false;
    private android.os.PowerManager.WakeLock retryLock;
    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() {
            retryPending = false;
            if (!radioWanted || radio == null || radioUrl == null) return;
            radio.stop();
            radio.setMediaItem(MediaItem.fromUri(freshUrl(radioUrl)));
            radio.prepare();
            radio.play();
        }
    };

    /* skey = marca de hora que ponen los reproductores de algunas emisoras (no es una clave):
       al reconectar se pone al día, igual que hace la página al darle play. El resto del link no se toca. */
    private static final java.util.regex.Pattern SKEY = java.util.regex.Pattern.compile("(?i)(skey(?:%3A|%3D|:|=))(\\d{10,13})");
    static String freshUrl(String u) {
        if (u == null) return null;
        java.util.regex.Matcher m = SKEY.matcher(u);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            long now = System.currentTimeMillis();
            String v = m.group(2).length() >= 13 ? String.valueOf(now) : String.valueOf(now / 1000);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(1) + v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private boolean retrying() { return retryCount > 0 && radioWanted; }

    private void scheduleRetry() {
        if (retryPending) return;
        if (retryCount >= RETRY_DELAYS_MS.length) {
            /* Se rindió: queda en pausa y avisa */
            radioWanted = false; cancelRetry();
            radioEvent("error", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED");
            return;
        }
        long delay = RETRY_DELAYS_MS[retryCount++];
        retryPending = true;
        holdRetryLock();
        radioEvent("state", "reconnecting");
        RadioService.setReconnecting(cordova.getContext(), true);
        mainHandler.postDelayed(retryRunnable, delay);
    }

    private void cancelRetry() {
        mainHandler.removeCallbacks(retryRunnable);
        RadioService.setReconnecting(cordova.getContext(), false);
        retryPending = false;
        if (!radioWanted) retryCount = 0;
        releaseRetryLock();
    }

    /** Volvió el internet: si estaba esperando para reintentar, lo hace ya. */
    private void retryNow() {
        if (!retryPending || !radioWanted) return;
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.postDelayed(retryRunnable, 500);
    }

    /* Mantiene el procesador despierto solo mientras reintenta (máximo 3 minutos), para que con la pantalla apagada no se duerma */
    private void holdRetryLock() {
        try {
            if (retryLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager) cordova.getContext().getSystemService(Context.POWER_SERVICE);
                retryLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Prometeo:radioReconnect");
                retryLock.setReferenceCounted(false);
            }
            retryLock.acquire(180000);
        } catch (Exception ignored) { }
    }

    private void releaseRetryLock() {
        try { if (retryLock != null && retryLock.isHeld()) retryLock.release(); } catch (Exception ignored) { }
    }

    /** ¿Fue un problema de señal/servidor (vale la pena reintentar) o un link malo (no insistir)? */
    /** Escribe el archivo y devuelve dónde quedó (para mostrárselo al usuario) */
    private static final String DL_REL = android.os.Environment.DIRECTORY_DOWNLOADS + "/Prometeo/";

    private java.io.File dlDir() {
        return new java.io.File(cordova.getContext().getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "Prometeo");
    }

    /** Busca un archivo NUESTRO en Descargas/Prometeo (Android solo nos deja ver los que creó esta instalación).
        LIKE: sin importar mayúsculas, por si la carpeta ya existía como "prometeo" */
    private android.net.Uri findOwn(String name) {
        android.database.Cursor c = null;
        try {
            c = cordova.getContext().getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{ MediaStore.MediaColumns._ID },
                    MediaStore.MediaColumns.DISPLAY_NAME + "=? COLLATE NOCASE AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                    new String[]{ name, DL_REL }, null);
            if (c != null && c.moveToFirst()) return android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
        } catch (Exception ignored) {
        } finally { if (c != null) c.close(); }
        return null;
    }

    /** v48e: «prometeo-copia-auto.json» y sus repetidos «prometeo-copia-auto (1).json», (2)… que Android creó cuando el
     *  nombre exacto no era nuestro. Devuelve el más reciente PROPIO y borra los demás repetidos propios (solo de esta
     *  instalación: los de antes no se ven aquí y no se tocan). */
    private android.net.Uri findOwnLatest(String name) {
        android.net.Uri exact = findOwn(name);
        String base = name.toLowerCase(java.util.Locale.ROOT).endsWith(".json") ? name.substring(0, name.length() - 5) : name;
        java.util.List<Long> ids = new java.util.ArrayList<>();
        android.database.Cursor c = null;
        try {
            c = cordova.getContext().getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{ MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME },
                    MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                    new String[]{ base + "%.json", DL_REL }, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
            while (c != null && c.moveToNext()) {
                String n = c.getString(1); if (n == null) continue;
                String rest = n.substring(Math.min(n.length(), base.length()));
                if (n.equalsIgnoreCase(name) || rest.matches("(?i) ?\\(\\d+\\)\\.json")) ids.add(c.getLong(0));
            }
        } catch (Exception ignored) {
        } finally { if (c != null) c.close(); }
        if (ids.isEmpty()) return exact;
        android.net.Uri keep = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ids.get(0));
        for (int i = 1; i < ids.size(); i++) {
            try { cordova.getContext().getContentResolver().delete(android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ids.get(i)), null, null); }
            catch (Exception ignored) { }
        }
        return keep;
    }

    /** overwrite=true: si ya existe (y es nuestro) se reescribe; si no (por ejemplo, después de reinstalar) se crea uno nuevo */
    private String saveDownload(String name, String text, boolean overwrite) throws Exception {
        byte[] data = text.getBytes("UTF-8");
        android.content.Context ctx = cordova.getContext();
        if (Build.VERSION.SDK_INT >= 29) {
            android.net.Uri uri = overwrite ? findOwnLatest(name) : null;
            if (uri != null) {
                java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri, "wt");
                if (os == null) throw new Exception("no se pudo escribir");
                try { os.write(data); } finally { os.close(); }
                try {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000);
                    ctx.getContentResolver().update(uri, v, null, null);
                } catch (Exception ignored) { }
                return "Download/Prometeo/" + name;
            }
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Prometeo");
            uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("no se pudo crear el archivo");
            java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) throw new Exception("no se pudo escribir");
            try { os.write(data); } finally { os.close(); }
            String real = name;
            android.database.Cursor c = null;
            try {
                c = ctx.getContentResolver().query(uri, new String[]{ MediaStore.MediaColumns.DISPLAY_NAME }, null, null, null);
                if (c != null && c.moveToFirst() && c.getString(0) != null) real = c.getString(0);
            } catch (Exception ignored) {
            } finally { if (c != null) c.close(); }
            return "Download/Prometeo/" + real;
        }
        /* Android 9 o menos: carpeta de la app (no necesita permisos) */
        java.io.File dir = dlDir();
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("no se pudo crear la carpeta");
        java.io.File f = new java.io.File(dir, name);
        if (!overwrite && f.exists()) {
            String base = name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
            for (int i = 1; f.exists() && i < 100; i++) f = new java.io.File(dir, base + " (" + i + ").json");
        }
        java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
        try { fo.write(data); } finally { fo.close(); }
        return f.getAbsolutePath();
    }

    private JSONArray listDownloads() throws Exception {
        JSONArray a = new JSONArray();
        if (Build.VERSION.SDK_INT >= 29) {
            android.database.Cursor c = null;
            try {
                c = cordova.getContext().getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{ MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE },
                        MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", new String[]{ DL_REL },
                        MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
                while (c != null && c.moveToNext()) {
                    String n = c.getString(1);
                    if (n == null || !n.toLowerCase(java.util.Locale.ROOT).endsWith(".json")) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)).toString());
                    o.put("name", n);
                    o.put("date", c.getLong(2) * 1000);
                    o.put("size", c.getLong(3));
                    a.put(o);
                }
            } finally { if (c != null) c.close(); }
            return a;
        }
        java.io.File[] fs = dlDir().listFiles();
        if (fs == null) return a;
        java.util.Arrays.sort(fs, new java.util.Comparator<java.io.File>() {
            public int compare(java.io.File x, java.io.File y) { return Long.compare(y.lastModified(), x.lastModified()); }
        });
        for (java.io.File f : fs) {
            if (!f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".json")) continue;
            JSONObject o = new JSONObject();
            o.put("id", f.getAbsolutePath()); o.put("name", f.getName()); o.put("date", f.lastModified()); o.put("size", f.length());
            a.put(o);
        }
        return a;
    }

    /** Solo archivos de Descargas/Prometeo (de esta app) */
    private boolean ownId(String id) {
        if (id.startsWith("content://")) return id.startsWith(MediaStore.Downloads.EXTERNAL_CONTENT_URI.toString() + "/");
        try { return new java.io.File(id).getCanonicalPath().startsWith(dlDir().getCanonicalPath() + java.io.File.separator); }
        catch (Exception e) { return false; }
    }

    private String readDownload(String id) throws Exception {
        if (!ownId(id)) throw new Exception("not allowed");
        InputStream in = id.startsWith("content://") ? cordova.getContext().getContentResolver().openInputStream(android.net.Uri.parse(id)) : new java.io.FileInputStream(id);
        if (in == null) throw new Exception("no se pudo leer");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); if (out.size() > 20 * 1024 * 1024) throw new Exception("too big"); }
        } finally { in.close(); }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private void deleteDownload(String id) throws Exception {
        if (!ownId(id)) throw new Exception("not allowed");
        if (id.startsWith("content://")) cordova.getContext().getContentResolver().delete(android.net.Uri.parse(id), null, null);
        else new java.io.File(id).delete();
    }

    static boolean isNetworkProblem(PlaybackException e) {
        switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED:
            case PlaybackException.ERROR_CODE_TIMEOUT:
            case PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW:
            case PlaybackException.ERROR_CODE_UNSPECIFIED:
                return true;
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
                /* 500-599 = el servidor de la emisora tuvo un problema momentáneo; 404 = link malo */
                Throwable c = e.getCause();
                if (c instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                    return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) c).responseCode >= 500;
                return false;
            default:
                return false;
        }
    }

    /* Aviso de Android cuando vuelve el internet (permiso normal, no muestra ningún aviso al usuario) */
    private android.net.ConnectivityManager.NetworkCallback netCallback;

    /* V52-2 📶: ¿hay internet de verdad? Lo dice Android (no el navegador interno, que a veces se queda en «sin conexión»
       después de cambiar de Wi-Fi a datos o de encender/apagar la VPN) */
    private volatile int lastNet = -1;
    boolean netOk() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) cordova.getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.Network n = cm.getActiveNetwork(); if (n == null) return false;
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) { return true; }
    }
    private void pushNet() {
        final int v = netOk() ? 1 : 0;
        lastNet = v;
        jsBack("window.__pmNet&&__pmNet(" + v + ")");
    }

    private void registerNetworkWatch() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) cordova.getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) {
                    mainHandler.post(new Runnable() { public void run() { retryNow(); } });
                    pushNet();
                }
                @Override public void onLost(android.net.Network network) { mainHandler.postDelayed(new Runnable() { public void run() { pushNet(); } }, 400); }
                @Override public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities nc) { pushNet(); }
            };
            cm.registerDefaultNetworkCallback(netCallback);
            pushNet();
        } catch (Exception ignored) { netCallback = null; }
    }

    private void unregisterNetworkWatch() {
        if (netCallback == null) return;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) cordova.getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) { }
        netCallback = null;
    }

    private int radioFx = 0;

    private void radioPlay(String url, String name) {
        if (radio == null) {
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setUserAgent("PrometeoPlayer/43")
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(15000)
                    .setReadTimeoutMs(20000);
            radio = new ExoPlayer.Builder(cordova.getContext())
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(cordova.getContext(), http)))
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                    .build();
            radio.setHandleAudioBecomingNoisy(true);   /* si se desconecta el Bluetooth, se pausa */
            radioFx = AudioFx.newSession(cordova.getContext());
            if (radioFx > 0) { radio.setAudioSessionId(radioFx); AudioFx.attach(radioFx); }   /* 🎚️ ecualizador */
            /* Mantiene el wifi y el procesador despiertos mientras suena la radio con la pantalla apagada */
            radio.setWakeMode(C.WAKE_MODE_NETWORK);
            radio.addListener(new Player.Listener() {
                @Override public void onIsPlayingChanged(boolean playing) {
                    if (radio == null) return;
                    if (playing) { retryCount = 0; cancelRetry(); radioEvent("state", "online"); return; }
                    int st = radio.getPlaybackState();
                    if (st == Player.STATE_BUFFERING) return;
                    /* Si se cayó la señal, decide onPlayerError / STATE_ENDED (reconectar), no "pausa" */
                    if (radioWanted && (radio.getPlayerError() != null || st == Player.STATE_ENDED || st == Player.STATE_IDLE)) return;
                    radioEvent("state", "paused");
                }
                @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                    /* Pausa hecha por Android (Bluetooth desconectado, llamada, otra app): no reconectar */
                    if (!playWhenReady) { radioWanted = false; cancelRetry(); }
                }
                @Override public void onPlaybackStateChanged(int s) {
                    if (s == Player.STATE_BUFFERING) { if (!retrying()) radioEvent("state", "connecting"); }
                    else if (s == Player.STATE_ENDED) {
                        /* Una radio en vivo no "termina": si el servidor cortó, es una caída → reconectar */
                        if (radioWanted) scheduleRetry(); else radioEvent("state", "paused");
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    /* v48e: 🩺 si la emisora corta la conexión mientras está en pausa, queda anotado */
                    if (!radioWanted) RadioService.note(cordova.getContext(), "📻 la emisora cortó la conexión estando en pausa (" + error.getErrorCodeName() + ")");
                    if (radioWanted && isNetworkProblem(error)) scheduleRetry();
                    else { radioWanted = false; cancelRetry(); radioEvent("error", error.getErrorCodeName()); }
                }
                /* "Sonando ahora": título que envían muchas emisoras (ICY) */
                @Override public void onMetadata(Metadata metadata) {
                    for (int i = 0; i < metadata.length(); i++) {
                        Metadata.Entry e = metadata.get(i);
                        if (e instanceof IcyInfo && ((IcyInfo) e).title != null) radioEvent("title", ((IcyInfo) e).title);
                    }
                }
            });
        }
        radio.setTrackSelectionParameters(radio.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, radioAudioOnly)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, radioAudioOnly)
                .setForceLowestBitrate(radioAudioOnly).build());
        cancelRetry();
        retryCount = 0;
        radioUrl = url;
        radioWanted = true;
        radio.stop();
        radio.setMediaItem(MediaItem.fromUri(url));
        radio.prepare();
        radio.play();
        radioEvent("state", "connecting");
        /* Servicio en primer plano: así Android no le corta el internet a la radio en segundo plano */
        mainHandler.removeCallbacks(stopIfIdle);
        RadioService.sessionToken = session().getSessionToken();
        RadioService.music = false;   /* la notificación pasa a ser de la radio */
        if (RadioService.running) RadioService.update(cordova.getContext(), name);
        else RadioService.start(cordova.getContext(), name);
    }

    /* ================= DESCARGAR LISTAS M3U ================= */
    /** Para "Agregar emisora": lee una página o un JSON (hasta 3 MB). Si el link ya es audio, NO lo descarga:
        solo avisa que es una transmisión. Solo se usa cuando el usuario lo pide. */
    private static JSONObject fetchPage(String address, boolean browser) throws Exception {
        URL url = new URL(address);
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(12000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", browser
                    ? "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + ") AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36 PrometeoPlayer/43"
                    : "PrometeoPlayer/43");
            c.setRequestProperty("Accept", browser ? "text/html,application/xhtml+xml,*/*;q=0.8" : "application/json,*/*");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(url, c.getHeaderField("Location"));
                c.disconnect();
                continue;
            }
            if (code >= 400) { c.disconnect(); throw new Exception("HTTP " + code); }
            String ct = c.getContentType() == null ? "" : c.getContentType().toLowerCase();
            JSONObject o = new JSONObject();
            o.put("url", url.toString());
            o.put("ctype", ct);
            boolean audio = ct.startsWith("audio/") || ct.contains("application/ogg") || ct.contains("octet-stream")
                    || c.getHeaderField("icy-name") != null || c.getHeaderField("icy-br") != null || c.getHeaderField("icy-metaint") != null;
            boolean playlist = ct.contains("mpegurl") || ct.contains("scpls") || ct.contains("x-scpls");
            if (audio && !playlist) { c.disconnect(); o.put("type", "audio"); return o; }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                out.write(buf, 0, n);
                if (total > 3 * 1024 * 1024) break;
            }
            in.close();
            c.disconnect();
            o.put("type", "text");
            o.put("text", new String(out.toByteArray(), StandardCharsets.UTF_8));
            return o;
        }
        throw new Exception("too many redirects");
    }

    private static String fetchText(String address) throws Exception {
        URL url = new URL(address);
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "PrometeoPlayer/43");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(url, c.getHeaderField("Location"));
                c.disconnect();
                continue;
            }
            if (code >= 400) { c.disconnect(); throw new Exception("HTTP " + code); }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 30 * 1024 * 1024) { in.close(); c.disconnect(); throw new Exception("too big"); }
                out.write(buf, 0, n);
            }
            in.close();
            c.disconnect();
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        throw new Exception("too many redirects");
    }

    /* ================= v47: 📱 WIDGETS ================= */
    static volatile PrometeoMusic live;
    private String pendingW, pendingA;
    private boolean hideAfter;   /* v47b: si el widget tuvo que abrir Prometeo, se vuelve a esconder solo */
    static boolean alive() { PrometeoMusic p = live; return p != null && p.controlsCallback != null; }

    /** Orden de un widget con Prometeo abierto (aunque esté escondido). false = hay que abrir la app */
    static boolean widgetCmd(final String c, final String a) {
        final PrometeoMusic p = live;
        if (p == null || p.controlsCallback == null) return false;
        p.mainHandler.post(new Runnable() { public void run() { p.widget(c, a); } });
        return true;
    }

    private void widget(String c, String a) {
        if ("prev".equals(c) || "next".equals(c)) { sendControl(c, -1); return; }
        if ("pp".equals(c) && autoActive()) { sendControl(sessionPlaying ? "pause" : "play", -1); return; }
        sendWidget(c, a);
    }

    private void sendWidget(String c, String a) {
        CallbackContext cb = controlsCallback;
        if (cb == null) { pendingW = c; pendingA = a; return; }
        try {
            JSONObject o = new JSONObject(); o.put("action", "widget"); o.put("w", c); o.put("id", a == null ? "" : a);
            PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); cb.sendPluginResult(r);
        } catch (JSONException ignored) { }
    }

    private void flushWidget() {
        if (pendingW == null) return;
        String c = pendingW, a = pendingA; pendingW = null; pendingA = null;
        if ("prev".equals(c) || "next".equals(c)) c = "pp";   /* recién abierta: que empiece a sonar */
        sendWidget(c, a);
        if (hideAfter) {
            hideAfter = false;
            mainHandler.postDelayed(new Runnable() { public void run() {
                try { cordova.getActivity().moveTaskToBack(true); } catch (Exception ignored) { }
            } }, 1500);
        }
    }

    private void widgetFromIntent(Intent i) {
        if (i == null || !i.hasExtra("pwC")) return;
        String c = i.getStringExtra("pwC"), a = i.getStringExtra("pwA");
        i.removeExtra("pwC"); i.removeExtra("pwA");
        if (c == null) return;
        pendingW = c; pendingA = a; hideAfter = true;
        if (controlsCallback != null) mainHandler.postDelayed(new Runnable() { public void run() { flushWidget(); } }, 300);
    }

    @Override
    public void onNewIntent(Intent intent) {
        try { widgetFromIntent(intent); } catch (Exception ignored) { }
        try { openFromIntent(intent); } catch (Exception ignored) { }
    }

    /* ---- V52 📥 «Abrir con Prometeo» ---- */
    private JSONObject pendingOpen = null; private CallbackContext openCallback = null;
    private void openFromIntent(final Intent i) {
        if (!OpenWith.is(i)) return;
        final Context ctx = cordova.getActivity().getApplicationContext();
        try { cordova.getActivity().setIntent(new Intent(Intent.ACTION_MAIN)); } catch (Exception ignored) { }   /* que no se repita al girar */
        cordova.getThreadPool().execute(new Runnable() { public void run() {
            JSONObject o = OpenWith.describe(ctx, i);
            if (o.optString("kind").isEmpty()) return;
            CallbackContext cb = openCallback;
            if (cb != null) { PluginResult r = new PluginResult(PluginResult.Status.OK, o); r.setKeepCallback(true); cb.sendPluginResult(r); }
            else pendingOpen = o;
        } });
    }

    @Override
    public void onDestroy() {
        if (live == this) live = null;
        try { PrometeoWidgets.stopped(cordova.getContext()); } catch (Exception ignored) { }   /* v47b: con la app cerrada no suena nada: ▶ en los widgets, y sus botones la abren */
        /* v44: la sesión no se destruye (la comparte Android Auto); queda avisando "Abre Prometeo" */
        /* v48: si el carro estaba tocando por Android (app escondida), sigue sonando con la app cerrada */
        final JSONArray hq = autoActive() ? autoQ : null; final int hi = autoI; final String hcx = autoCx;
        final long hpos = song != null ? song.getCurrentPosition() : 0; final boolean hplay = song != null && song.getPlayWhenReady();
        if (session != null) { AutoService.appAlive = false; AutoService.idle(cordova.getContext()); session = null; }
        radioWanted = false; cancelRetry(); unregisterNetworkWatch(); unregisterVolumeWatch();
        mainHandler.removeCallbacks(stopIfIdle);
        RadioService.controls = null; RadioService.music = false; RadioService.art = null;
        if (radio != null) { radio.release(); radio = null; }
        if (radioFx > 0) { AudioFx.detach(radioFx); radioFx = 0; }
        /* v48b: si sonaba una canción del carro, el MISMO reproductor sigue (no se para ni se recarga: sin saltito) */
        ExoPlayer pass = null; int passFx = 0;
        if (hq != null && song != null) { try { if (songListener != null) song.removeListener(songListener); } catch (Exception ignored) { } pass = song; passFx = songFx; song = null; songFx = 0; }
        if (song != null) { song.release(); song = null; } autoQ = null; autoI = -1;
        if (songFx > 0) { AudioFx.detach(songFx); songFx = 0; }
        if (pass == null) RadioService.stop(cordova.getContext(), "Prometeo se cerró");   /* v48b: si el carro sigue sonando, su aviso también */
        if (btRegistered) {
            try { ((AudioManager) cordova.getContext().getSystemService(Context.AUDIO_SERVICE)).unregisterAudioDeviceCallback(btCallback); } catch (Exception ignored) { }
            btRegistered = false;
        }
        if (noisyRegistered) { try { cordova.getContext().unregisterReceiver(noisyReceiver); } catch (Exception ignored) { } noisyRegistered = false; }
        if (hq != null) {
            try {
                java.util.List<JSONObject> l = new java.util.ArrayList<>(); for (int i = 0; i < hq.length(); i++) l.add(hq.getJSONObject(i));
                if (pass != null) AutoPlayer.adopt(cordova.getContext(), pass, passFx, l, hi, hcx);
                else AutoPlayer.startQueue(l, hi, hcx, hpos, hplay);
            } catch (Exception ignored) { }
        } else if (webHandoff()) {
            /* v48c: sonaba la app (▶ del teléfono o del carro con la app en pantalla) y el carro está conectado: sigue el carro */
        } else if (!AutoPlayer.active()) {
            try { AutoService.shared(cordova.getContext()).setActive(false); } catch (Exception ignored) { }
        }
        controlsCallback = null;
        radioCallback = null;
        tvCallback = null; VideoActivity.events = null; LocalVideoActivity.events = null; videoCallback = null;
        if (tvInline != null) { tvInline.release(); tvInline = null; }
        if (edPreview != null) { edPreview.release(); edPreview = null; }
        /* V51 (opción A, 11 dic): al cerrar Prometeo deslizando, el TV también se apaga (regla de doña Lola).
           El carro con Android Auto mantiene su excepción (arriba): eso es solo para el audio del carro. */
        if (castHelper != null) { try { if (castHelper.isConnected()) castHelper.disconnect(); } catch (Throwable ignored) { } castHelper.release(); castHelper = null; }
        castCallback = null;
    }

    /** v48c: al cerrar la app con el carro conectado, lo que sonaba en la app sigue en el carro (mismo segundo). */
    private boolean webHandoff() {
        try {
            JSONObject h = webHint;
            if (h == null || !webPlaying || !AutoService.carOn() || AutoPlayer.active()) return false;
            Context ctx = cordova.getContext();
            if ("radio".equals(webKind)) {
                String r = h.optString("r", "");
                if (r.isEmpty()) return false;
                AutoPlayer.play("r:" + r, true);
                return true;
            }
            JSONArray ids = h.optJSONArray("ids");
            if (ids == null || ids.length() == 0) return false;
            AutoService.Index ix = AutoService.index(ctx);
            java.util.List<JSONObject> l = new java.util.ArrayList<>();
            for (int i = 0; i < ids.length(); i++) { JSONObject it = ix.byId.get(ids.optString(i)); if (it != null) l.add(it); }
            if (l.isEmpty() || !ids.optString(0).equals(l.get(0).optString("id"))) return false;
            long pos = webPos + Math.max(0, SystemClock.elapsedRealtime() - webAt);
            AutoPlayer.startQueue(l, 0, h.optString("cx", "lib"), Math.max(0, pos - 300), true);
            return true;
        } catch (Exception e) { return false; }
    }

    /** Sirve el archivo original directamente a la página (no se copia nada). */
    @Override
    public CordovaPluginPathHandler getPathHandler() {
        if (pathHandler == null) {
            pathHandler = new CordovaPluginPathHandler(path -> {
                if (path != null && path.startsWith(MyServer.PREFIX)) return MyServer.serve(cordova.getContext(), path);   /* v48e: ☁️ Mi servidor */
                if (path != null && path.startsWith(PREFIX_VFRAME)) {
                    /* v44: un cuadro del video en un momento dado (para elegir el tramo al cortar): <id | u/b64>/<ms>.jpg */
                    try {
                        String rest = path.substring(PREFIX_VFRAME.length());
                        int sl = rest.lastIndexOf('/'); if (sl < 0) return null;
                        String who = rest.substring(0, sl), msS = rest.substring(sl + 1).replaceAll("[^0-9]", "");
                        long ms = msS.isEmpty() ? 0 : Long.parseLong(msS);
                        Uri u;
                        if (who.startsWith("jf/")) {   /* V52-2 🎬 <jf/servidor/video>: cuadro de un video de tu Jellyfin (antes salía negro) */
                            String[] q = who.split("/"); if (q.length < 3) return null;
                            u = Uri.parse(MyServer.jfUrl(cordova.getContext(), q[1].replaceAll("[^A-Za-z0-9_-]", ""), "/Videos/" + q[2].replaceAll("[^A-Za-z0-9]", "") + "/stream?static=true"));
                        } else if (who.startsWith("u/")) {
                            u = Uri.parse(new String(Base64.decode(who.substring(2), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8));
                            if (!"content".equals(u.getScheme()) || !Library.uriAllowed(cordova.getContext(), u)) return null;
                        } else { if (videoAccess() == 0) return null; u = Videos.uriOf(Long.parseLong(who.replaceAll("[^0-9]", ""))); }
                        byte[] jpg = Videos.frame(cordova.getContext(), u, ms, rest.contains("?exact") || path.endsWith("x.jpg"));
                        return jpg == null ? null : new WebResourceResponse("image/jpeg", null, new java.io.ByteArrayInputStream(jpg));
                    } catch (Exception e) { return null; }
                }
                if (path != null && path.startsWith(PREFIX_VTHUMB)) {
                    /* v43: miniatura de un video */
                    try {
                        String rest = path.substring(PREFIX_VTHUMB.length());
                        if (rest.startsWith("u/")) {
                            /* v43b: video de memoria USB o elegido a mano */
                            String b = rest.substring(2); int sl = b.indexOf('/'); if (sl >= 0) b = b.substring(0, sl);
                            Uri u = Uri.parse(new String(Base64.decode(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8));
                            if (!"content".equals(u.getScheme()) || !Library.uriAllowed(cordova.getContext(), u)) return null;
                            byte[] jpg = Videos.thumbDoc(cordova.getContext(), u);
                            return jpg == null ? null : new WebResourceResponse("image/jpeg", null, new java.io.ByteArrayInputStream(jpg));
                        }
                        if (videoAccess() == 0) return null;
                        String idp = path.substring(PREFIX_VTHUMB.length()).replaceAll("[^0-9].*$", "");
                        byte[] jpg = Videos.thumb(cordova.getContext(), Long.parseLong(idp));
                        if (jpg == null) return null;
                        return new WebResourceResponse("image/jpeg", null, new java.io.ByteArrayInputStream(jpg));
                    } catch (Exception e) { return null; }
                }
                if (path != null && path.startsWith(PREFIX_URI)) {
                    /* v42: canción elegida con el selector de Android (o de una memoria USB permitida) */
                    try {
                        String b = path.substring(PREFIX_URI.length());
                        int dot = b.indexOf('/'); if (dot >= 0) b = b.substring(0, dot);
                        Uri u = Uri.parse(new String(Base64.decode(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8));
                        if (!"content".equals(u.getScheme()) || !Library.uriAllowed(cordova.getContext(), u)) return null;
                        ContentResolver cr = cordova.getContext().getContentResolver();
                        InputStream in = cr.openInputStream(u);
                        if (in == null) return null;
                        String mime = cr.getType(u);
                        return new WebResourceResponse(mime != null && (mime.startsWith("audio/") || mime.startsWith("image/")) ? mime : "audio/mpeg", null, in);
                    } catch (Exception e) { return null; }
                }
                if (path == null || !path.startsWith(PREFIX)) return null;
                try {
                    long id = Long.parseLong(path.substring(PREFIX.length()).replaceAll("[^0-9]", ""));
                    if (!cordova.hasPermission(readPermission())) return null;
                    ContentResolver cr = cordova.getContext().getContentResolver();
                    Uri uri = ContentUris.withAppendedId(collection(), id);
                    InputStream in = cr.openInputStream(uri);
                    if (in == null) return null;
                    String mime = cr.getType(uri);
                    return new WebResourceResponse(mime != null ? mime : "audio/mpeg", null, in);
                } catch (Exception e) {
                    return null;
                }
            });
        }
        return pathHandler;
    }
}
