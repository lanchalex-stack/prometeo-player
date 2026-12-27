package com.prometeo.music;

import android.app.Activity;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaSeekOptions;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.MediaTrack;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;
import com.google.android.gms.common.api.ResultCallback;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Chromecast para Prometeo: buscar televisores/bocinas en tu Wi-Fi, conectar, mandar música, radio o TV,
 * y controlar play/pausa/adelantar. Usa el reproductor estándar de Google en el televisor.
 * Solo se conecta cuando el usuario toca "Transmitir".
 */
final class CastHelper {
    interface Events { void send(JSONObject o); }

    private final Activity act;
    private final Events events;
    private final Handler h = new Handler(Looper.getMainLooper());
    private CastContext cc;
    private boolean failed = false;
    private MediaRouter router;
    private MediaRouteSelector selector;      /* v50-2: TODOS los Chromecast (los que aceptan el reproductor de Google) */
    private MediaRouteSelector selPrometeo;   /* v50-2: los que además aceptan el receptor de Prometeo (logo 🔥) */
    private MediaRouteSelector selPropio;     /* V51: los que aceptan el receptor PROPIO (lo dibuja Prometeo) */
    static final String NS = "urn:x-cast:com.prometeo.player";   /* V51: canal para hablar con el receptor propio */
    private String lang = "";                 /* V51: idioma del teléfono (para la frase y «EN VIVO» en el TV) */
    private static final String RECEPTOR_GOOGLE = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID;
    private boolean scanning = false;
    private String receptorActual = CastOptionsProvider.RECEPTOR_PROPIO;
    /* V50 plan B: si el TV no carga la página propia, reconectar sola con el respaldo (730DF20B) y, si no, con Google */
    private String planRuta = null;          /* id del TV al que se está conectando */
    private String planSig = null;           /* receptor que toca si este falla (null = ninguno) */
    private boolean planCambiando = false;   /* true mientras se cambia de receptor (no avisar «desconectado» a la app) */
    private boolean planEsperaHola = false;  /* página propia arrancada, esperando que conteste */
    private boolean simularCaida = false;    /* 🧪 Diagnóstico: hacer como si GitHub estuviera caído */
    private boolean planArranco = false;     /* llegó alguna respuesta de Google (empezó o falló la sesión) */
    /* v51-8: el cambio de receptor espera a que el Chromecast cierre DE VERDAD la sesión anterior (antes: 1,2 s fijos,
       y el TV ignoraba la orden y volvía a abrir la página propia) */
    private String planPendiente = null;     /* receptor al que hay que pasar en cuanto el TV quede libre */
    private int planBuscar = 0;              /* intentos de encontrar otra vez el TV en la lista */
    private final Runnable planCambiar = new Runnable() { @Override public void run() { planSoltarYElegir(); } };
    private final Runnable planElegir = new Runnable() { @Override public void run() { planElegirTv(); } };
    /* v51-9: durante el plan B el teléfono BUSCA TVs activamente (como con la lista «Transmitir a…» abierta).
       Sin búsqueda, Google no prepara la conexión con el otro receptor: el TV quedaba elegido y nunca abría nada. */
    private boolean planBuscando = false;
    private long planBuscaDesde = 0;
    private final MediaRouter.Callback planRouterCb = new MediaRouter.Callback() { };
    private void planBusqueda(boolean on) {
        if (router == null || selector == null) return;
        try {
            if (on && !planBuscando) {
                router.addCallback(selector, planRouterCb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN | MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY);
                planBuscando = true; planBuscaDesde = android.os.SystemClock.elapsedRealtime();
                paso("buscando el TV…");
            } else if (!on && planBuscando) { router.removeCallback(planRouterCb); planBuscando = false; }
        } catch (Exception ignored) { }
    }
    private final Runnable planSinHola = new Runnable() { @Override public void run() {
        if (!planEsperaHola) return; planEsperaHola = false; planB("sinRespuesta");
    } };
    /* si el TV ni siquiera empieza (ni bien ni mal) en 15 s → también plan B */
    private final Runnable planNoEmpezo = new Runnable() { @Override public void run() {
        if (planArranco || planRuta == null) return;
        if (!planB("noEmpezo")) {
            paso("ningún receptor abrió en el TV");
            /* soltar el TV que quedó elegido sin sesión, para que la próxima conexión empiece limpia */
            try { MediaRouter.RouteInfo sel = router.getSelectedRoute(); if (sel != null && !sel.isDefault()) router.unselect(MediaRouter.UNSELECT_REASON_STOPPED); } catch (Exception ignored) { }
            planCambiando = false; planBusqueda(false); state("failed", null);
        }
    } };
    private CastServer server;
    private RemoteMediaClient rmc;
    private volatile boolean sentSubs = false;
    private String kind = "";       /* music | radio | tv */
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    CastHelper(Activity act, Events events) { this.act = act; this.events = events; }

    private void emit(JSONObject o) { try { events.send(o); } catch (Exception ignored) { } }

    /** true si el teléfono tiene los servicios de Google para Chromecast */
    boolean available() {
        init();
        return cc != null;
    }

    private void init() {
        if (cc != null || failed) return;
        try {
            cc = CastContext.getSharedInstance(act);
            /* v50-2: buscar con las dos «llaves»: un TV como el Vizio (Chromecast integrado) no acepta el receptor
               de Prometeo pero sí el de Google; así sale en la lista igual que los demás (opción A: sin marcas). */
            selPropio = new MediaRouteSelector.Builder()
                    .addControlCategory(CastMediaControlIntent.categoryForCast(CastOptionsProvider.RECEPTOR_PROPIO)).build();
            selPrometeo = new MediaRouteSelector.Builder()
                    .addControlCategory(CastMediaControlIntent.categoryForCast(CastOptionsProvider.RECEPTOR_PROMETEO)).build();
            /* V51: tres llaves: receptor propio → estilo de la V50 → reproductor de Google (todos salen en la lista) */
            selector = new MediaRouteSelector.Builder()
                    .addControlCategory(CastMediaControlIntent.categoryForCast(CastOptionsProvider.RECEPTOR_PROPIO))
                    .addControlCategory(CastMediaControlIntent.categoryForCast(CastOptionsProvider.RECEPTOR_PROMETEO))
                    .addControlCategory(CastMediaControlIntent.categoryForCast(RECEPTOR_GOOGLE)).build();
            router = MediaRouter.getInstance(act);
            cc.getSessionManager().addSessionManagerListener(sessionListener, CastSession.class);
            CastSession cur = cc.getSessionManager().getCurrentCastSession();
            if (cur != null && cur.isConnected()) attach(cur);
        } catch (Throwable e) {
            failed = true; cc = null;
        }
    }

    /* ---------------- buscar aparatos ---------------- */
    private final MediaRouter.Callback routerCb = new MediaRouter.Callback() {
        @Override public void onRouteAdded(MediaRouter r, MediaRouter.RouteInfo route) { emitRoutes(); }
        @Override public void onRouteRemoved(MediaRouter r, MediaRouter.RouteInfo route) { emitRoutes(); }
        @Override public void onRouteChanged(MediaRouter r, MediaRouter.RouteInfo route) { emitRoutes(); }
    };

    void scan(boolean on) {
        init();
        if (router == null || selector == null) return;
        if (on && !scanning) { router.addCallback(selector, routerCb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN); scanning = true; }
        else if (!on && scanning) { router.removeCallback(routerCb); scanning = false; }
        if (on) emitRoutes();
    }

    JSONArray routes() {
        JSONArray a = new JSONArray();
        if (router == null || selector == null) return a;
        for (MediaRouter.RouteInfo r : router.getRoutes()) {
            if (r.isDefault() || !r.isEnabled() || !r.matchesSelector(selector)) continue;
            JSONObject o = new JSONObject();
            try {
                o.put("id", r.getId());
                o.put("name", r.getName());
                o.put("desc", r.getDescription() == null ? "" : r.getDescription());
                o.put("on", r.isSelected());
            } catch (Exception ignored) { }
            a.put(o);
        }
        return a;
    }

    private void emitRoutes() {
        JSONObject o = new JSONObject();
        try { o.put("type", "castRoutes"); o.put("list", routes()); } catch (Exception ignored) { }
        emit(o);
    }

    boolean connect(String id) { return connect(id, ""); }

    boolean connect(String id, String phoneLang) { return connect(id, phoneLang, false); }

    boolean connect(String id, String phoneLang, boolean simular) {
        init();
        simularCaida = simular;
        if (phoneLang != null && !phoneLang.isEmpty()) lang = phoneLang;
        if (router == null) return false;
        for (MediaRouter.RouteInfo r : router.getRoutes()) {
            if (r.getId().equals(id)) {
                /* v50-2: Prometeo decide solo: con logo si el TV acepta su receptor; si no, el reproductor de Google. */
                /* V51: el propio si el TV lo acepta; si no, el estilo de la V50; si tampoco, el de Google */
                String app = (selPropio != null && r.matchesSelector(selPropio)) ? CastOptionsProvider.RECEPTOR_PROPIO
                        : (selPrometeo != null && r.matchesSelector(selPrometeo)) ? CastOptionsProvider.RECEPTOR_PROMETEO : RECEPTOR_GOOGLE;
                planRuta = id; planEsperaHola = false; h.removeCallbacks(planSinHola);
                planSig = CastOptionsProvider.RECEPTOR_PROPIO.equals(app) ? CastOptionsProvider.RECEPTOR_PROMETEO
                        : CastOptionsProvider.RECEPTOR_PROMETEO.equals(app) ? RECEPTOR_GOOGLE : null;
                usar(app);
                planArranco = false; h.removeCallbacks(planNoEmpezo); h.postDelayed(planNoEmpezo, 15000);
                r.select(); return true;
            }
        }
        return false;
    }

    private boolean usar(String app) {
        try { if (!app.equals(receptorActual)) { cc.setReceiverApplicationId(app); receptorActual = app; } return true; }
        catch (Throwable e) { paso("no se pudo cambiar de receptor (" + e.getClass().getSimpleName() + ")"); return false; }
    }

    /* v51-8: cada paso del plan B queda en 🩺 Diagnóstico › Chromecast */
    private void paso(String txt) {
        JSONObject o = new JSONObject();
        try { o.put("type", "castPlanPaso"); o.put("txt", txt); } catch (Exception ignored) { }
        emit(o);
    }
    private static String nombreReceptor(String app) {
        return CastOptionsProvider.RECEPTOR_PROPIO.equals(app) ? "página de Prometeo"
             : CastOptionsProvider.RECEPTOR_PROMETEO.equals(app) ? "logo de Prometeo"
             : RECEPTOR_GOOGLE.equals(app) ? "Google" : String.valueOf(app);
    }

    /* Plan B: el receptor de ahora no sirvió → probar el siguiente en el mismo TV, sin que la app vea «desconectado».
       v51-8: 1) cerrar la sesión y ESPERAR a que el TV avise que cerró (onSessionEnded; tope 6 s);
              2) soltar el TV en el router si sigue elegido; 3) buscarlo otra vez en la lista y elegirlo con el otro receptor. */
    private boolean planB(String porque) {
        if (planSig == null || planRuta == null || router == null) return false;
        final String app = planSig;
        planSig = RECEPTOR_GOOGLE.equals(app) ? null : RECEPTOR_GOOGLE;
        planCambiando = true; simularCaida = false; planEsperaHola = false;
        h.removeCallbacks(planSinHola); h.removeCallbacks(planNoEmpezo); h.removeCallbacks(planCambiar); h.removeCallbacks(planElegir);
        JSONObject o = new JSONObject();
        try { o.put("type", "castPlanB"); o.put("why", porque); o.put("to", RECEPTOR_GOOGLE.equals(app) ? "google" : "respaldo"); } catch (Exception ignored) { }
        emit(o);
        planPendiente = app;
        planBusqueda(true);
        CastSession cur = null;
        try { cur = cc.getSessionManager().getCurrentCastSession(); } catch (Exception ignored) { }
        if (cur != null) {
            paso("cerrando la sesión en el TV…");
            try { cc.getSessionManager().endCurrentSession(true); } catch (Exception ignored) { }
            h.postDelayed(planCambiar, 6000);     /* si el TV nunca avisa que cerró */
        } else {
            h.postDelayed(planCambiar, 800);      /* no había sesión (el TV ni empezó): seguir enseguida */
        }
        return true;
    }

    private void planSoltarYElegir() {
        if (planPendiente == null || router == null) return;
        h.removeCallbacks(planCambiar);
        boolean soltar = false;
        try { MediaRouter.RouteInfo sel = router.getSelectedRoute(); soltar = sel != null && !sel.isDefault(); } catch (Exception ignored) { }
        if (soltar) {
            paso("soltando el TV…");
            try { router.unselect(MediaRouter.UNSELECT_REASON_STOPPED); } catch (Exception ignored) { }
        }
        planBuscar = 0;
        h.removeCallbacks(planElegir); h.postDelayed(planElegir, soltar ? 1500 : 500);
    }

    private void planElegirTv() {
        if (planPendiente == null || router == null || planRuta == null) return;
        MediaRouter.RouteInfo tv = null;
        try { for (MediaRouter.RouteInfo r : router.getRoutes()) if (r.getId().equals(planRuta)) { tv = r; break; } } catch (Exception ignored) { }
        long buscando = android.os.SystemClock.elapsedRealtime() - planBuscaDesde;
        if (tv != null && tv.isEnabled() && buscando < 3000) { h.postDelayed(planElegir, 3000 - buscando); return; }
        if (tv == null || !tv.isEnabled()) {
            /* el TV a veces sale un momento de la lista al soltarlo: buscarlo hasta 8 s */
            if (++planBuscar <= 16) { h.postDelayed(planElegir, 500); return; }
            paso("el TV no volvió a la lista");
            planPendiente = null; planCambiando = false; planBusqueda(false); state("failed", null); return;
        }
        final String app = planPendiente; planPendiente = null;
        if (!usar(app)) { planCambiando = false; planBusqueda(false); state("failed", null); return; }
        paso("conectando con el " + nombreReceptor(app) + "…");
        planArranco = false; h.removeCallbacks(planNoEmpezo); h.postDelayed(planNoEmpezo, 15000);
        tv.select();
    }

    void disconnect() {
        planSig = null; planRuta = null; planEsperaHola = false; planPendiente = null; planCambiando = false; planBusqueda(false);
        h.removeCallbacks(planSinHola); h.removeCallbacks(planNoEmpezo); h.removeCallbacks(planCambiar); h.removeCallbacks(planElegir);
        if (cc == null) return;
        try { cc.getSessionManager().endCurrentSession(true); } catch (Exception ignored) { }
    }

    /* v51-7: portada metida dentro del archivo (MP3/M4A/FLAC…), reducida a 600 px como la que saca la app. Solo lee. */
    private byte[] portadaDelArchivo(String uri, long mid) {
        android.media.MediaMetadataRetriever mr = new android.media.MediaMetadataRetriever();
        try {
            android.net.Uri u = !uri.isEmpty() ? android.net.Uri.parse(uri)
                    : mid >= 0 ? android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mid) : null;
            if (u == null) return null;
            mr.setDataSource(act, u);
            byte[] b = mr.getEmbeddedPicture();
            if (b == null || b.length == 0) return null;
            android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
            op.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, op);
            int big = Math.max(op.outWidth, op.outHeight), sample = 1;
            while (big / (sample * 2) >= 600) sample *= 2;
            op = new android.graphics.BitmapFactory.Options(); op.inSampleSize = sample;
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, op);
            if (bm == null) return null;
            int w = bm.getWidth(), h2 = bm.getHeight(); float k = Math.min(1f, 600f / Math.max(w, h2));
            if (k < 1f) { android.graphics.Bitmap sc = android.graphics.Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h2 * k)), true); if (sc != bm) bm.recycle(); bm = sc; }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out); bm.recycle();
            return out.toByteArray();
        } catch (Throwable e) { return null; }
        finally { try { mr.release(); } catch (Throwable ignored) { } }
    }

    /* ---------------- sesión ---------------- */
    private final SessionManagerListener<CastSession> sessionListener = new SessionManagerListener<CastSession>() {
        @Override public void onSessionStarting(CastSession s) { if (planCambiando) paso("el TV está abriendo el receptor…"); else state("connecting", s); }
        @Override public void onSessionStarted(CastSession s, String id) {
            planArranco = true; h.removeCallbacks(planNoEmpezo); planBusqueda(false);
            attach(s);
            /* v51-8: anotar qué receptor abrió de verdad el TV (para ver si el cambio funcionó) */
            String abierto = null;
            try { abierto = s.getApplicationMetadata() == null ? null : s.getApplicationMetadata().getApplicationId(); } catch (Exception ignored) { }
            if (abierto != null) {
                if (planCambiando || !abierto.equals(receptorActual)) paso("el TV abrió: " + nombreReceptor(abierto));
                if (!abierto.equals(receptorActual)) receptorActual = abierto;
            }
            /* plan B: la página propia tiene que contestar «hola»; mientras tanto la app sigue en «Conectando…» */
            if (CastOptionsProvider.RECEPTOR_PROPIO.equals(receptorActual) && planSig != null) {
                planEsperaHola = true; h.removeCallbacks(planSinHola); h.postDelayed(planSinHola, 10000);
                /* 🧪 «Probar plan B»: no se pregunta «hola» → como si la página no contestara */
                if (!simularCaida) { JSONObject m = new JSONObject(); try { m.put("hola", 1); } catch (Exception ignored) { } message(m); }
                return;
            }
            planCambiando = false; state("connected", s);
        }
        @Override public void onSessionStartFailed(CastSession s, int err) {
            planArranco = true; h.removeCallbacks(planNoEmpezo);
            if (planB("noArranco" + err)) return;
            if (planCambiando) paso("ningún receptor abrió en el TV (código " + err + ")");
            planCambiando = false; planBusqueda(false); state("failed", s);
        }
        @Override public void onSessionEnding(CastSession s) { }
        @Override public void onSessionEnded(CastSession s, int err) {
            detach();
            /* v51-8: el TV ya cerró la sesión anterior → ahora sí cambiar de receptor */
            if (planCambiando) { if (planPendiente != null) { h.removeCallbacks(planCambiar); h.postDelayed(planCambiar, 700); } return; } planEsperaHola = false; h.removeCallbacks(planSinHola); state("disconnected", s, err); }
        @Override public void onSessionResuming(CastSession s, String id) { }
        @Override public void onSessionResumed(CastSession s, boolean wasSuspended) { attach(s); state("connected", s); }
        @Override public void onSessionResumeFailed(CastSession s, int err) { detach(); state("disconnected", s, err); }
        @Override public void onSessionSuspended(CastSession s, int reason) { state("suspended", s, reason); }
    };

    private void state(String st, CastSession s) { state(st, s, Integer.MIN_VALUE); }

    /* v48e: con el código de Google (err) la app sabe si el TV cerró solo (reconectar) o lo tomó otra app (no) */
    private void state(String st, CastSession s, int err) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "cast"); o.put("state", st);
            if (err != Integer.MIN_VALUE) o.put("err", err);
            String name = "";
            try { if (s != null && s.getCastDevice() != null) name = s.getCastDevice().getFriendlyName(); } catch (Exception ignored) { }
            o.put("device", name == null ? "" : name);
        } catch (Exception ignored) { }
        emit(o);
    }

    private final RemoteMediaClient.Callback mediaCb = new RemoteMediaClient.Callback() {
        @Override public void onStatusUpdated() { emitStatus(-1, -1); }
    };
    private final RemoteMediaClient.ProgressListener progressCb = new RemoteMediaClient.ProgressListener() {
        @Override public void onProgressUpdated(long pos, long dur) { emitStatus(pos, dur); }
    };

    /* V51b 🖼️: un GIF va al TV tal cual (y se mueve) solo con la pantalla de Prometeo y si pesa ≤ 2 MB.
       Con el modo sencillo / reproductor de Google, o si pesa más, va el primer cuadro como foto (JPEG). */
    byte[] gifSiConviene(byte[] b) {
        try {
            if (b == null || b.length < 6 || b[0] != 'G' || b[1] != 'I' || b[2] != 'F') return b;
            if (b.length <= 2000000 && CastOptionsProvider.RECEPTOR_PROPIO.equals(receptorActual)) return b;   /* V51b-2: 2 MB como el teléfono */
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length);
            if (bm == null) return b;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bo); bm.recycle();
            return bo.toByteArray();
        } catch (Throwable e) { return b; }
    }

    /* V51: mensajito al receptor propio (idioma, «Siguiente»). A los otros receptores no se les manda nada. */
    void message(JSONObject o) {
        if (o == null || cc == null) return;
        try {
            if (o.has("lang")) lang = o.optString("lang", lang);
            if (!CastOptionsProvider.RECEPTOR_PROPIO.equals(receptorActual)) return;
            CastSession s = cc.getSessionManager().getCurrentCastSession();
            if (s != null && s.isConnected()) s.sendMessage(NS, o.toString());
        } catch (Throwable ignored) { }
    }

    /* V51-3: lo que el receptor propio le cuenta al teléfono (sonando, en pausa, error, «inicio» = la página arrancó)
       → 🩺 Diagnóstico. Solo viaja dentro de tu Wi-Fi. */
    private final com.google.android.gms.cast.Cast.MessageReceivedCallback rxCb = new com.google.android.gms.cast.Cast.MessageReceivedCallback() {
        @Override public void onMessageReceived(com.google.android.gms.cast.CastDevice d, String ns, String msg) {
            JSONObject o = new JSONObject();
            try { o.put("type", "castRx"); o.put("msg", msg == null ? "" : (msg.length() > 300 ? msg.substring(0, 300) : msg)); } catch (Exception ignored) { }
            emit(o);
            /* plan B: la página propia contestó → todo bien, ahora sí «conectado» */
            if (planEsperaHola && !simularCaida) {
                planEsperaHola = false; h.removeCallbacks(planSinHola);
                final CastSession cs = cc == null ? null : cc.getSessionManager().getCurrentCastSession();
                h.post(new Runnable() { @Override public void run() { planCambiando = false; state("connected", cs); } });
            }
        }
    };
    private CastSession rxSession;

    private void attach(CastSession s) {
        if (s != rxSession) {
            try { if (rxSession != null) rxSession.removeMessageReceivedCallbacks(NS); } catch (Throwable ignored) { }
            rxSession = null;
            try { s.setMessageReceivedCallbacks(NS, rxCb); rxSession = s; } catch (Throwable ignored) { }
        }
        if (!lang.isEmpty()) { JSONObject m = new JSONObject(); try { m.put("lang", lang); } catch (Exception ignored) { } message(m); }
        RemoteMediaClient c = s.getRemoteMediaClient();
        if (c == rmc) return;
        detachClient();
        rmc = c;
        if (rmc != null) { rmc.registerCallback(mediaCb); rmc.addProgressListener(progressCb, 1000); }
    }

    private void detachClient() {
        if (rmc != null) { try { rmc.unregisterCallback(mediaCb); rmc.removeProgressListener(progressCb); } catch (Exception ignored) { } }
        rmc = null;
    }

    private void detach() {
        try { if (rxSession != null) rxSession.removeMessageReceivedCallbacks(NS); } catch (Throwable ignored) { }
        rxSession = null;
        detachClient();
        if (server != null) { server.stop(); server = null; }
        stopIcy();
        keepAwake(false);
    }

    private void emitStatus(long pos, long dur) {
        if (rmc == null) return;
        JSONObject o = new JSONObject();
        try {
            int ps = rmc.getPlayerState();
            String st = ps == MediaStatus.PLAYER_STATE_PLAYING ? "playing"
                    : ps == MediaStatus.PLAYER_STATE_PAUSED ? "paused"
                    : ps == MediaStatus.PLAYER_STATE_BUFFERING || ps == MediaStatus.PLAYER_STATE_LOADING ? "buffering" : "idle";
            o.put("type", "castStatus"); o.put("state", st); o.put("kind", kind);
            /* De qué pedido es este estado: mientras el televisor siga con lo anterior, se informa el pedido anterior */
            MediaInfo mi = null;
            try { mi = rmc.getMediaInfo(); } catch (Exception ignored) { }
            boolean mine = mi != null && sentUrl != null && sentUrl.equals(mi.getContentId());
            o.put("req", mine ? sentReq : prevReq);
            if (ps == MediaStatus.PLAYER_STATE_IDLE) {
                int r = rmc.getIdleReason();
                o.put("idle", r == MediaStatus.IDLE_REASON_FINISHED ? "finished" : r == MediaStatus.IDLE_REASON_ERROR ? "error"
                        : r == MediaStatus.IDLE_REASON_CANCELED ? "canceled" : r == MediaStatus.IDLE_REASON_INTERRUPTED ? "interrupted" : "none");
            }
            o.put("pos", pos >= 0 ? pos : rmc.getApproximateStreamPosition());
            o.put("dur", dur >= 0 ? dur : rmc.getStreamDuration());
            try { CastSession cs = cc == null ? null : cc.getSessionManager().getCurrentCastSession(); if (cs != null) o.put("vol", Math.round(cs.getVolume() * 100)); } catch (Exception ignored) { }
            o.put("subs", sentSubs);
        } catch (Exception ignored) { }
        emit(o);
    }

    /* ---------------- mandar algo al televisor ---------------- */
    /**
     * o = {kind:'music'|'radio'|'tv', url?, mid?, ext?, mime?, title, artist?, pos?(ms), dur?(ms)}
     * Devuelve null si se mandó, o un texto con el problema.
     */
    String load(final JSONObject o) {
        CastSession s = cc == null ? null : cc.getSessionManager().getCurrentCastSession();
        if (s == null || !s.isConnected()) return "noSession";
        attach(s);
        if (rmc == null) return "noSession";
        kind = o.optString("kind", "radio");
        wantReq = o.optInt("req", 0);
        final int myGen = ++gen;
        stopIcy();   /* V51: lo que se leía de la emisora anterior ya no sirve */
        String url = o.optString("url", "");
        String mime = o.optString("mime", "");
        boolean video = "video".equals(kind);
        boolean music = "music".equals(kind) || video;
        boolean relay = !music && o.optBoolean("relay", false);
        if (server != null && !"radio".equals(kind)) server.stopLive();   /* ya no se necesita la radio en pedacitos */
        if (server != null && !"tv".equals(kind)) server.stopFf();   /* V52 🎬 la conversión anterior ya no sirve (V52-2: en canales se decide más abajo) */
        if (music || relay) {
            try {
                if (server == null) server = new CastServer(act);
                server.start();
            } catch (Exception e) { return "server"; }
            if (CastServer.localIp() == null) return "noWifi";
            keepAwake(true);
        } else keepAwake(false);
        /* v49-5 (#35): portada o logo para el TV.
           art  = imagen que manda la app (portada de la canción del teléfono/SD o logo de la emisora) → la sirve el teléfono.
           logo = dirección del logo del canal (de la lista M3U): por el puente si el canal va por el puente; si no, directo
                  (igual que el canal: en ese caso el TV ya habla con ese sitio). */
        try {
            if (o.optString("image", "").isEmpty()) {
                String art = o.optString("art", ""), logo = o.optString("logo", "");
                if (!art.isEmpty() && server != null) {
                    int c = art.indexOf(',');
                    if (art.startsWith("data:") && c > 0) art = art.substring(c + 1);
                    String u = server.urlForArt(gifSiConviene(android.util.Base64.decode(art, android.util.Base64.DEFAULT)));
                    if (u != null) o.put("image", u);
                } else if (art.isEmpty() && o.optBoolean("artFile", false) && "music".equals(kind) && server != null) {
                    /* v51-7: con la app en segundo plano la portada la saca Android del archivo (SD/USB o teléfono) */
                    byte[] pic = gifSiConviene(portadaDelArchivo(o.optString("uri", ""), o.optLong("mid", -1)));
                    String u = pic == null ? null : server.urlForArt(pic);
                    if (u != null) o.put("image", u);
                } else if (logo.matches("(?i)^https?://\\S{4,}$")) {
                    String u = (relay && server != null) ? server.relayFor(logo, "jpg") : logo;
                    if (u != null) o.put("image", u);
                }
            }
        } catch (Exception ignored) { }
        if (video && !o.optString("jfurl", "").isEmpty()) {
            /* V52-2 🎬 video de tu Jellyfin, como VIDEO (barra de tiempo y Control del TV, no «EN VIVO»).
               Dirección de la casa (192.168…, 10…, 172.16–31…) → el TV va directo al servidor.
               Tailscale (100.64–127…, .ts.net) u otra → el teléfono hace de puente (el TV no llega a Tailscale). */
            String ju = o.optString("jfurl", "");
            if (!ju.matches("(?i)^https?://\\S+$")) return "noFile";
            String host = "";
            try { host = android.net.Uri.parse(ju).getHost(); if (host == null) host = ""; } catch (Exception ignored) { }
            boolean lan = host.matches("^(192\\.168\\.|10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.).*");
            String ext = o.optString("ext", ju.contains(".m3u8") ? "m3u8" : "mp4");
            url = lan ? ju : server.relayFor(ju, ext);
            if (url == null) return "noWifi";
            if (mime.isEmpty()) mime = ju.contains(".m3u8") ? "application/x-mpegURL" : "video/mp4";
            server.setSubtitle(null);
            try { JSONObject ci = new JSONObject(); ci.put("type", "castInfo"); ci.put("kind", "video"); ci.put("mode", lan ? "jfLan" : "jfRelay"); ci.put("req", wantReq); emit(ci); } catch (Exception ignored) { }
            send(o, url, mime);
            return null;
        }
        if (video) {
            /* v43: 🎬 video del teléfono (y sus subtítulos, si le cargaste unos) */
            long mid = o.optLong("mid", -1);
            String du = o.optString("uri", "");
            String key = o.optString("key", String.valueOf(mid));
            url = du.isEmpty() ? server.urlForVideo(mid, o.optString("ext", "mp4")) : server.urlForDoc(android.net.Uri.parse(du), o.optString("ext", "mp4"));
            if (url == null) return "noWifi";
            if (mime.isEmpty()) mime = "video/mp4";
            String subUrl = null;
            try {
                android.content.SharedPreferences vp = Videos.prefs(act);
                String su = vp.getString("s_" + key, null);
                if (su != null) subUrl = server.setSubtitle(Subs.prepare(act, android.net.Uri.parse(su), "c" + key, vp.getLong("o_" + key, 0)).vtt);
                else server.setSubtitle(null);
            } catch (Exception ignored) { }
            try { if (subUrl != null) o.put("subUrl", subUrl); } catch (Exception ignored) { }
            send(o, url, mime);
            return null;
        }
        if (music) {
            /* v49: canción de la tarjeta SD / USB o elegida a mano → por su dirección «content://» (antes: «no está en la memoria del teléfono») */
            String du = o.optString("uri", "");
            String srv = o.optString("srv", "");
            if (!srv.isEmpty()) {
                /* v49-4 (#31): ☁️ canción de Mi servidor: el teléfono hace de puente (la clave no sale del teléfono) */
                String sid = o.optString("sid", "");
                if (!CastServer.srvEndpointOk("stream?id=" + sid)) return "noFile";
                url = server.urlForSrv(srv, "stream?id=" + sid, o.optString("ext", "mp3"));
                String cov = o.optString("cover", "");
                if (url != null && !cov.isEmpty() && CastServer.srvEndpointOk("getCoverArt?id=" + cov + "&size=600")) {
                    String cu = server.urlForSrv(srv, "getCoverArt?id=" + cov + "&size=600", "jpg");
                    try { if (cu != null) o.put("image", cu); } catch (Exception ignored) { }
                }
            } else url = du.isEmpty() ? server.urlFor(o.optLong("mid", -1), o.optString("ext", "mp3")) : server.urlForDoc(android.net.Uri.parse(du), o.optString("ext", "mp3"));
            if (url == null) return "noWifi";
            if (mime.isEmpty() || mime.startsWith("application/")) mime = CastServer.audioMime(o.optString("ext", "mp3"));
            send(o, url, mime);
            return null;
        }
        if (!relay) {
            if (mime.isEmpty()) mime = guessMime(url, "tv".equals(kind));
            if ("tv".equals(kind) && FfTv.available(act)) {
                /* V52 🎬: antes de mandarlo directo se mira qué sonido trae (la 1.ª vez ~1–2 s; después se recuerda) */
                final String src0 = url, mime0 = mime, k0 = kind;
                new Thread(new Runnable() { public void run() {
                    final String codec = FfTv.probeAudio(act, src0);
                    if (myGen != gen) return;
                    if (FfTv.needsAudio(codec)) {
                        final boolean[] ready = { false };
                        h.post(new Runnable() { public void run() {
                            try { if (server == null) server = new CastServer(act); server.start(); } catch (Exception e) { send(o, src0, mime0); return; }
                            if (CastServer.localIp() == null) { send(o, src0, mime0); return; }
                            keepAwake(true);
                            new Thread(new Runnable() { public void run() { if (!ffSend(o, src0, codec, k0, src0, myGen)) h.post(new Runnable() { public void run() { if (myGen == gen) send(o, src0, mime0); } }); } }).start();
                        } });
                    } else h.post(new Runnable() { public void run() { if (myGen == gen) { if (server != null) server.stopFf(); send(o, src0, mime0); } } });
                } }, "prometeo-cast-ff").start();
                return null;
            }
            if (server != null) server.stopFf();
            send(o, url, mime);
            return null;
        }
        /* Puente: el teléfono averigua qué es (lista HLS, lista de radio o audio directo) y se lo pasa al televisor */
        final String src = url;
        final String k = kind;
        new Thread(new Runnable() { public void run() {
            String[] info = null;
            String err = "";
            try { info = CastServer.probe(src); } catch (Exception ex) { err = Net.why(ex); }
            final String[] fi = info;
            final String why = err;
            /* V52 🎬: canal con un sonido que el Chromecast no entiende → FFmpeg convierte SOLO el sonido (automático, sin aviso) */
            if (fi != null && "tv".equals(k) && myGen == gen && FfTv.available(act)) {
                String codec = FfTv.probeAudio(act, fi[0]);
                if (FfTv.needsAudio(codec) && ffSend(o, fi[0], codec, k, src, myGen)) return;
            }
            h.post(new Runnable() { public void run() {
                if (myGen != gen) return;   /* ya se pidió otra cosa */
                CastServer sv = server;
                if (sv != null) sv.stopFf();
                String u = null, mime = fi == null ? "" : fi[2], mode = "relay";
                /* Radio en chorro (MP3/AAC): en pedacitos, así el televisor arranca enseguida.
                   Si el pedido dice plain:true (ya se probó en pedacitos y no anduvo), va como chorro. */
                boolean audio = mime.equals("audio/mpeg") || mime.equals("audio/aac");
                if (fi != null && sv != null && "radio".equals(k) && "0".equals(fi[1]) && audio && !o.optBoolean("plain", false)) {
                    u = sv.hlsFor(fi[0], mime.equals("audio/aac"));
                    if (u != null) {
                        mode = "hls";
                        mime = "application/x-mpegURL";
                        try { o.put("seg", fi[2].equals("audio/aac") ? "aac" : "mp3"); } catch (Exception ignored) { }
                    }
                }
                if (u == null && fi != null && sv != null) {
                    u = sv.relayFor(fi[0], "1".equals(fi[1]) ? "m3u8" : CastServer.extOf(fi[0]));
                    try { if (fi.length > 3) o.put("seg", fi[3]); } catch (Exception ignored) { }
                }
                info(k, fi, mode, src, why);
                if (u == null) { loadError(k, 0); return; }
                send(o, u, mime);
                if ("radio".equals(k) && fi != null && "0".equals(fi[1]) && o.optBoolean("icy", false)) startIcy(fi[0], o.optInt("req", 0), myGen);
            } });
        } }, "prometeo-cast-probe").start();
        return null;
    }

    /** V52 🎬: arranca FFmpeg, espera 2 pedacitos y le manda al TV la versión con el sonido convertido. Corre fuera del hilo principal. */
    private boolean ffSend(final JSONObject o, String upstream, final String codec, final String k, final String src, final int myGen) {
        CastServer sv = server; if (sv == null) return false;
        final String fu = sv.ffFor(act, upstream, codec);
        if (fu == null) return false;
        long t0 = System.currentTimeMillis();
        FfTv.Job J = sv.ffJob();
        while (J != null && J.alive() && !J.ready() && myGen == gen && System.currentTimeMillis() - t0 < 25000) { try { Thread.sleep(250); } catch (Exception ignored) { } }
        final boolean ok = J != null && J.alive() && J.ready();
        final String ffWhy = J == null ? "" : (J.lastLog() + (J.alive() ? "" : " (FFmpeg se detuvo)"));
        final String ffState = J == null ? "" : J.state();
        final long waited = System.currentTimeMillis() - t0;
        h.post(new Runnable() { public void run() {
            if (myGen != gen) return;
            JSONObject e = new JSONObject();
            try { e.put("type", "castInfo"); e.put("kind", k); e.put("mode", ok ? "ff" : "fffail"); e.put("mime", "video/mp2t"); e.put("seg", "ts"); e.put("codec", codec);
                String host = ""; try { host = new java.net.URL(src).getHost(); } catch (Exception ignored) { } e.put("host", host); e.put("req", wantReq); e.put("why", ffWhy); e.put("ffState", ffState); e.put("wait", waited); } catch (Exception ignored) { }
            emit(e);
            if (!ok) { if (server != null) server.stopFf(); loadError(k, 0); return; }
            try { o.put("seg", "ts"); } catch (Exception ignored) { }
            send(o, fu, "application/x-mpegURL");
            ffWatch(myGen, 0);
        } });
        return true;
    }
    /** V52-2 🩺: cada 15 s (el primer minuto) se anota cómo va la conversión: pedacitos, el último hace cuánto, y si FFmpeg dijo algo */
    private void ffWatch(final int myGen, final int n) {
        h.postDelayed(new Runnable() { public void run() {
            if (myGen != gen || server == null) return;
            FfTv.Job J = server.ffJob(); if (J == null) return;
            JSONObject e = new JSONObject();
            try { e.put("type", "castInfo"); e.put("mode", "ffstate"); e.put("ffState", J.state()); e.put("why", J.lastLog()); e.put("alive", J.alive()); e.put("req", wantReq); } catch (Exception ignored) { }
            emit(e);
            if (J.alive() && n < 3) ffWatch(myGen, n + 1);
        } }, 15000);
    }

    /* ---------------- V51 · 📻 la canción que suena (ICY) mientras el TV toca la radio ---------------- */
    private IcyReader icy = null;

    private void stopIcy() { IcyReader r = icy; icy = null; if (r != null) r.stop(); }

    private void startIcy(final String url, final int req, final int myGen) {
        stopIcy();
        icy = new IcyReader(url, new IcyReader.Out() {
            public void title(final String t, final String name) { h.post(new Runnable() { public void run() {
                if (myGen != gen) return;
                JSONObject e = new JSONObject();
                try { e.put("type", "castSong"); e.put("t", t); e.put("n", name == null ? "" : name); e.put("req", req); } catch (Exception ignored) { }
                emit(e);
            } }); }
            public void done(final String why) { h.post(new Runnable() { public void run() {
                if (myGen != gen) return;
                icy = null;
                JSONObject e = new JSONObject();
                try { e.put("type", "castSongEnd"); e.put("why", why); e.put("req", req); } catch (Exception ignored) { }
                emit(e);
            } }); }
        });
    }

    private int gen = 0;
    private int sentReq = 0, prevReq = 0;
    private String sentUrl = null;

    private int wantReq = 0;

    /** Para el diagnóstico (botón v41): qué se averiguó de la emisora o canal y cómo se mandó */
    private void info(String k, String[] fi, String mode, String src, String why) {
        JSONObject e = new JSONObject();
        try {
            e.put("type", "castInfo"); e.put("kind", k); e.put("mode", fi == null ? "fail" : mode);
            e.put("mime", fi == null ? "" : fi[2]); e.put("seg", fi != null && fi.length > 3 ? fi[3] : "");
            String host = ""; try { host = new java.net.URL(src).getHost(); } catch (Exception ignored) { }
            e.put("host", host); e.put("req", wantReq); e.put("why", why == null ? "" : why);
        } catch (Exception ignored) { }
        emit(e);
    }

    private void loadError(String k, int code) {
        JSONObject e = new JSONObject();
        try { e.put("type", "castStatus"); e.put("state", "idle"); e.put("idle", "error"); e.put("kind", k); e.put("code", code); e.put("req", wantReq); } catch (Exception ignored) { }
        emit(e);
    }

    private void send(JSONObject o, String url, String mime) {
        if (rmc == null) { loadError(kind, -1); return; }
        if (sentReq != o.optInt("req", 0)) prevReq = sentReq;
        sentReq = o.optInt("req", 0);
        sentUrl = url;
        boolean video = "video".equals(kind);
        boolean music = "music".equals(kind) || video;
        MediaMetadata md = new MediaMetadata(video ? MediaMetadata.MEDIA_TYPE_MOVIE : ("music".equals(kind) ? MediaMetadata.MEDIA_TYPE_MUSIC_TRACK : ("tv".equals(kind) ? MediaMetadata.MEDIA_TYPE_MOVIE : MediaMetadata.MEDIA_TYPE_MUSIC_TRACK)));
        md.putString(MediaMetadata.KEY_TITLE, o.optString("title", "Prometeo"));
        String artist = o.optString("artist", "");
        if (!artist.isEmpty()) md.putString(music ? MediaMetadata.KEY_ARTIST : MediaMetadata.KEY_SUBTITLE, artist);
        String img = o.optString("image", "");   /* v49-4 (#31): portada en el TV (canciones de Mi servidor, por el puente) */
        if (!img.isEmpty()) try { md.addImage(new com.google.android.gms.common.images.WebImage(android.net.Uri.parse(img))); } catch (Exception ignored) { }
        MediaInfo.Builder mb = new MediaInfo.Builder(url)
                .setStreamType(music ? MediaInfo.STREAM_TYPE_BUFFERED : MediaInfo.STREAM_TYPE_LIVE)
                .setContentType(mime)
                .setMetadata(md);
        if (music && o.optLong("dur", 0) > 0) mb.setStreamDuration(o.optLong("dur"));
        /* V51: datos para lo que dibuja el receptor propio (tipo, idioma, de dónde suena, «Siguiente», país). Nada privado. */
        try {
            JSONObject cd = o.optJSONObject("cd"); if (cd == null) cd = new JSONObject();
            cd.put("k", kind);
            if (cd.optString("lang", "").isEmpty() && !lang.isEmpty()) cd.put("lang", lang); else if (!cd.optString("lang", "").isEmpty()) lang = cd.optString("lang");
            mb.setCustomData(cd);
        } catch (Exception ignored) { }
        String subUrl = o.optString("subUrl", "");
        sentSubs = video && !subUrl.isEmpty();
        if (video && !subUrl.isEmpty()) {
            MediaTrack tr = new MediaTrack.Builder(1, MediaTrack.TYPE_TEXT).setName("Subtítulos").setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                    .setContentId(subUrl).setContentType("text/vtt").setLanguage("es").build();
            java.util.List<MediaTrack> tl = new java.util.ArrayList<>(); tl.add(tr);
            mb.setMediaTracks(tl);
        }
        /* Listas HLS: decirle al televisor de qué son los pedacitos (sin esto, las de radio en AAC no suenan) */
        String seg = o.optString("seg", "");
        try {
            if (seg.equals("aac") || seg.equals("mp3")) mb.setHlsSegmentFormat(seg);
            else if (seg.equals("fmp4")) { mb.setHlsSegmentFormat("fmp4"); if ("tv".equals(kind)) mb.setHlsVideoSegmentFormat("fmp4"); }
        } catch (Throwable ignored) { }
        MediaLoadRequestData.Builder rb = new MediaLoadRequestData.Builder()
                .setMediaInfo(mb.build())
                .setAutoplay(true)
                .setCurrentTime(music ? Math.max(0, o.optLong("pos", 0)) : 0);
        if (video && !subUrl.isEmpty()) rb.setActiveTrackIds(new long[]{ 1 });
        MediaLoadRequestData req = rb.build();
        final String k = kind;
        try {
            rmc.load(req).setResultCallback(new ResultCallback<RemoteMediaClient.MediaChannelResult>() {
                @Override public void onResult(RemoteMediaClient.MediaChannelResult r) {
                    if (r.getStatus().isSuccess()) return;
                    loadError(k, r.getStatus().getStatusCode());
                }
            });
        } catch (Exception e) { loadError(k, -2); }
    }

    private static String guessMime(String url, boolean tv) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int q = u.indexOf('?'); if (q >= 0) u = u.substring(0, q);
        if (u.contains(".m3u8")) return "application/x-mpegURL";
        if (u.endsWith(".mpd")) return "application/dash+xml";
        if (u.endsWith(".mp4") || u.endsWith(".m4v")) return "video/mp4";
        if (u.endsWith(".ts")) return "video/mp2t";
        if (u.endsWith(".aac") || u.endsWith(".aacp")) return "audio/aac";
        if (u.endsWith(".ogg") || u.endsWith(".opus")) return "audio/ogg";
        if (u.endsWith(".mp3")) return "audio/mpeg";
        return tv ? "application/x-mpegURL" : "audio/mpeg";
    }

    void command(String c, long ms) {
        if (rmc == null) return;
        try {
            switch (c) {
                case "play": rmc.play(); break;
                case "pause": rmc.pause(); stopIcy(); break;
                case "toggle": if (rmc.isPlaying()) rmc.pause(); else rmc.play(); break;
                case "stop": rmc.stop(); stopIcy(); keepAwake(false); if (server != null) { server.stopLive(); server.closeClients(); } break;
                case "seek": rmc.seek(new MediaSeekOptions.Builder().setPosition(Math.max(0, ms)).build()); break;
                /* v44: control del video en el TV */
                case "volume": { CastSession s = cc == null ? null : cc.getSessionManager().getCurrentCastSession(); if (s != null) s.setVolume(Math.max(0, Math.min(100, ms)) / 100.0); break; }
                case "subs": rmc.setActiveMediaTracks(ms > 0 ? new long[]{ 1 } : new long[0]); break;
                default: break;
            }
        } catch (Exception ignored) { }
    }

    boolean isConnected() {
        if (cc == null) return false;
        CastSession s = cc.getSessionManager().getCurrentCastSession();
        return s != null && s.isConnected();
    }

    /** v49-2: volumen del TV en % (−1 si no se sabe), para los botones de volumen del teléfono mientras se transmite */
    int volumePct() {
        try { CastSession s = cc == null ? null : cc.getSessionManager().getCurrentCastSession(); return s == null ? -1 : (int) Math.round(s.getVolume() * 100); }
        catch (Exception e) { return -1; }
    }

    String deviceName() {
        try { CastSession s = cc.getSessionManager().getCurrentCastSession(); return s.getCastDevice().getFriendlyName(); }
        catch (Exception e) { return ""; }
    }

    /* Mientras el Chromecast toca tu música, el teléfono no se duerme ni apaga el Wi-Fi (le está pasando la canción) */
    @SuppressWarnings("deprecation")
    private void keepAwake(boolean on) {
        try {
            if (on) {
                if (wake == null) {
                    PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
                    wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prometeo:cast");
                    wake.setReferenceCounted(false);
                }
                if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L);
                if (wifi == null) {
                    WifiManager wm = (WifiManager) act.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "prometeo:cast");
                    wifi.setReferenceCounted(false);
                }
                if (!wifi.isHeld()) wifi.acquire();
            } else {
                if (wake != null && wake.isHeld()) wake.release();
                if (wifi != null && wifi.isHeld()) wifi.release();
            }
        } catch (Exception ignored) { }
    }

    void release() {
        scan(false);
        detach();
        try { if (cc != null) cc.getSessionManager().removeSessionManagerListener(sessionListener, CastSession.class); } catch (Exception ignored) { }
    }
}
