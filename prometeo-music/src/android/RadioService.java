package com.prometeo.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.IBinder;

/**
 * Mantiene viva la reproducción (radio o música) cuando Prometeo está en segundo plano.
 * Android corta el internet a las apps que no están en primer plano, y algunos teléfonos
 * (p. ej. "Optimizar" de Samsung) cierran las apps que no avisan que están sonando.
 * Un "servicio en primer plano" de tipo reproducción multimedia es la forma oficial
 * de decirle al sistema "estoy reproduciendo audio, no me cortes".
 * Solo se activa mientras hay una emisora o una canción puesta. No envía datos a ningún lado.
 */
public class RadioService extends Service {
    private static final String CHANNEL = "prometeo_radio";
    private static final int NOTIF_ID = 4142;
    static final String ACT_PREV = "com.prometeo.music.PREV";
    static final String ACT_TOGGLE = "com.prometeo.music.TOGGLE";
    static final String ACT_NEXT = "com.prometeo.music.NEXT";

    /** Botones de la notificación (Android 12 o menos) → los mismos controles que el volante */
    interface Controls { void on(String what); }
    static volatile Controls controls;

    static volatile MediaSession.Token sessionToken;
    static volatile String title = "Prometeo Radio";
    static volatile boolean running = false;
    static volatile boolean reconnecting = false;

    /* ---- Música local ---- */
    static volatile boolean music = false;          /* true = la notificación es de la música, no de la radio */
    static volatile String artist = "";
    static volatile boolean playing = true;
    static volatile Bitmap art;

    /* ---- v49-2 (#24): 📡 transmitiendo al TV: la notificación dice lo que está en el TV, no lo del teléfono ---- */
    static volatile boolean cast = false;
    static volatile String castTitle = "", castSub = "";
    static volatile boolean castPlaying = false;
    static volatile Bitmap castArt;

    /** Pone (o actualiza) la notificación con lo que está en el TV. La vuelve a publicar para que Samsung relea el texto. */
    static void castShow(Context ctx, String t, String sub, boolean isPlaying, Bitmap a) {
        cast = true;
        castTitle = t == null ? "" : t; castSub = sub == null ? "" : sub; castPlaying = isPlaying; castArt = a;
        if (running) update(ctx, null); else launch(ctx);
    }

    /** Se dejó de transmitir: la notificación vuelve a ser la del teléfono (la app manda enseguida lo que hay). */
    static void castEnd(Context ctx) {
        if (!cast) return;
        cast = false; castArt = null;
        if (running) update(ctx, null);
    }

    /** Muestra "Reconectando…" en la notificación mientras se recupera la señal. */
    static void setReconnecting(Context ctx, boolean on) {
        if (reconnecting == on) return;
        reconnecting = on;
        update(ctx, null);
    }

    private static String reconnectingText() {
        String l = java.util.Locale.getDefault().getLanguage();
        if ("en".equals(l)) return "Reconnecting…";
        if ("fr".equals(l)) return "Reconnexion…";
        return "Reconectando…";   /* es y pt */
    }

    /** Se llama al darle play a una emisora (con la app abierta). */
    static void start(Context ctx, String t) {
        music = false;
        if (t != null && t.length() > 0) title = t;
        launch(ctx);
    }

    /** Se llama al darle play a una canción: protege la música igual que la radio. */
    static void startMusic(Context ctx, String t, String a, boolean isPlaying) {
        music = true;
        reconnecting = false;
        title = (t != null && t.length() > 0) ? t : "Prometeo Player";
        artist = a == null ? "" : a;
        playing = isPlaying;
        if (running) update(ctx, null); else launch(ctx);
    }

    /** Cambió la canción o pasó de play a pausa: solo actualiza la notificación. */
    static void updateMusic(Context ctx, String t, String a, Boolean isPlaying) {
        if (!music) return;
        if (t != null && t.length() > 0) title = t;
        if (a != null) artist = a;
        if (isPlaying != null) playing = isPlaying;
        if (!cast) update(ctx, null);   /* v49-2: mientras se transmite, la notificación es del TV */
    }

    private static void launch(Context ctx) {
        Intent i = new Intent(ctx, RadioService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } catch (Exception e) {
            /* Si Android no deja iniciarlo (p. ej. desde segundo plano), sigue sonando igual que antes */
            if (running) update(ctx, null);
        }
    }

    /** Cambia el texto de la notificación (otra emisora) sin reiniciar el servicio. */
    static void update(Context ctx, String t) {
        if (t != null && t.length() > 0) title = t;
        if (!running) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, build(ctx));
        } catch (Exception ignored) { }
    }

    static void stop(Context ctx) { stop(ctx, "Prometeo la apagó"); }
    static void stop(Context ctx, String why) {
        if (running) note(ctx, "🔔 notificación apagada: " + why);
        try { ctx.stopService(new Intent(ctx, RadioService.class)); } catch (Exception ignored) { }
    }

    /* v48e: registro para 🩺 Diagnóstico «— Notificación y radio en segundo plano —» (quién y por qué se apagó) */
    private static volatile long lastNoteAt = 0;
    static synchronized void note(Context ctx, String txt) {
        try {
            if (ctx == null) return;
            lastNoteAt = System.currentTimeMillis();
            android.content.SharedPreferences sp = ctx.getSharedPreferences("prometeo_diag", Context.MODE_PRIVATE);
            org.json.JSONArray a; try { a = new org.json.JSONArray(sp.getString("svc", "[]")); } catch (Exception e) { a = new org.json.JSONArray(); }
            String t = new java.text.SimpleDateFormat("M/d HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
            a.put(t + " " + txt);
            org.json.JSONArray b = new org.json.JSONArray(); for (int i = Math.max(0, a.length() - 30); i < a.length(); i++) b.put(a.optString(i));
            sp.edit().putString("svc", b.toString()).apply();
        } catch (Exception ignored) { }
    }
    /* v48e3: 🩺 «Radio ▶/⏸ y notificación»: cada play/pausa y cada texto que se escribe (quién y en qué orden) */
    private static volatile int rseq = 0;
    static synchronized int rnote(Context ctx, String txt) {
        int n = ++rseq;
        try {
            if (ctx == null) return n;
            android.content.SharedPreferences sp = ctx.getSharedPreferences("prometeo_diag", Context.MODE_PRIVATE);
            org.json.JSONArray a; try { a = new org.json.JSONArray(sp.getString("radio", "[]")); } catch (Exception e) { a = new org.json.JSONArray(); }
            String t = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date());
            /* v48e5: si es igual a la anterior, se junta en una sola línea con contador («×N»), para que no se llene */
            String prev = a.length() > 0 ? a.optString(a.length() - 1) : "";
            String prevTxt = prev.length() > 13 ? prev.substring(13).replaceAll(" ×\\d+$", "") : "";
            if (prevTxt.equals(txt)) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(" ×(\\d+)$").matcher(prev);
                int cnt = m.find() ? Integer.parseInt(m.group(1)) + 1 : 2;
                a.put(a.length() - 1, t + " " + txt + " ×" + cnt);
            } else a.put(t + " " + txt);
            org.json.JSONArray b = new org.json.JSONArray(); for (int i = Math.max(0, a.length() - 60); i < a.length(); i++) b.put(a.optString(i));
            sp.edit().putString("radio", b.toString()).apply();
        } catch (Exception ignored) { }
        return n;
    }
    static String rnotes(Context ctx) {
        try { return ctx.getSharedPreferences("prometeo_diag", Context.MODE_PRIVATE).getString("radio", "[]"); } catch (Exception e) { return "[]"; }
    }
    static String notes(Context ctx) {
        try { return ctx.getSharedPreferences("prometeo_diag", Context.MODE_PRIVATE).getString("svc", "[]"); } catch (Exception e) { return "[]"; }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build(this);
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF_ID, n);
            running = true;
        } catch (Exception e) {
            running = false;
            note(this, "🔔 Android no dejó mostrar la notificación (" + e.getClass().getSimpleName() + ")");
            stopSelf();
            return START_NOT_STICKY;
        }
        /* Botón tocado en la notificación */
        String act = intent == null ? null : intent.getAction();
        if (act != null) {
            Controls c = controls;
            if (c == null) { note(this, "🔔 botón de la notificación con Prometeo ya cerrado → se apaga"); stopSelf(); return START_NOT_STICKY; }   /* Prometeo ya no está abierto */
            if (ACT_PREV.equals(act)) c.on("prev");
            else if (ACT_NEXT.equals(act)) c.on("next");
            else if (ACT_TOGGLE.equals(act)) c.on((cast ? castPlaying : playing) ? "pause" : "play");
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        /* si nadie de Prometeo pidió apagarla en los últimos 3 s, fue Android/Samsung */
        if (running && System.currentTimeMillis() - lastNoteAt > 3000) note(this, "🔔 notificación apagada por Android (Prometeo no lo pidió)" + ((cast ? castPlaying : playing) ? " · sonando" : " · en pausa") + (cast ? " · transmitiendo al TV" : ""));
        running = false;
        reconnecting = false;
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForegroundLegacy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundLegacy() { stopForeground(true); }

    /* Si el usuario cierra Prometeo desde "recientes", se apaga la reproducción también */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        note(this, "🔔 cerraste Prometeo desde recientes → se apaga");
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private static PendingIntent actionIntent(Context ctx, String action, int req) {
        Intent i = new Intent(ctx, RadioService.class).setAction(action);
        int fl = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        return Build.VERSION.SDK_INT >= 26 ? PendingIntent.getForegroundService(ctx, req, i, fl) : PendingIntent.getService(ctx, req, i, fl);
    }

    @SuppressWarnings("deprecation")
    private static Notification build(Context ctx) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Radio", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Radio sonando en segundo plano");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(ctx, CHANNEL);
        } else {
            b = new Notification.Builder(ctx);
        }
        /* Ícono pequeño monocromo del sistema: el ícono de la app (a color, adaptativo) se ve como una mancha blanca en la barra */
        b.setSmallIcon(android.R.drawable.ic_media_play)
         .setContentTitle(cast ? castTitle : title)
         .setOngoing(true)
         .setShowWhen(false)
         .setVisibility(Notification.VISIBILITY_PUBLIC)
         .setCategory(Notification.CATEGORY_TRANSPORT);
        if (cast) b.setContentText(castSub);
        else if (music) b.setContentText(artist.length() > 0 ? artist : "Prometeo Player");
        else b.setContentText(reconnecting ? reconnectingText() : "Prometeo Radio");
        Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
        if (open != null) {
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            b.setContentIntent(PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        /* Con la sesión multimedia, Android muestra los controles (pausa, siguiente) en la notificación y la pantalla de bloqueo */
        Notification.MediaStyle style = new Notification.MediaStyle();
        if (sessionToken != null) style.setMediaSession(sessionToken);
        if (music || cast) {
            Bitmap a = cast ? castArt : art;
            final boolean pl = cast ? castPlaying : playing;
            if (a != null) b.setLargeIcon(a);
            /* Android 13+ arma los botones solo desde la sesión; en Android 12 o menos van aquí */
            if (Build.VERSION.SDK_INT < 33) {
                b.addAction(new Notification.Action.Builder(Icon.createWithResource(ctx, android.R.drawable.ic_media_previous), "Anterior", actionIntent(ctx, ACT_PREV, 1)).build());
                b.addAction(new Notification.Action.Builder(Icon.createWithResource(ctx, pl ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                        pl ? "Pausa" : "Play", actionIntent(ctx, ACT_TOGGLE, 2)).build());
                b.addAction(new Notification.Action.Builder(Icon.createWithResource(ctx, android.R.drawable.ic_media_next), "Siguiente", actionIntent(ctx, ACT_NEXT, 3)).build());
                style.setShowActionsInCompactView(0, 1, 2);
            }
        }
        b.setStyle(style);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }
}
