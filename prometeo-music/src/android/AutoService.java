package com.prometeo.music;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.MediaDescription;
import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.service.media.MediaBrowserService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 🚗 Android Auto.
 * v44: muestra la música, las listas y la radio que manda la app (catálogo; no sale del teléfono).
 * v48: 4 pestañas fijas (Inicio · Música · Listas · Radio), Música ordenada por Artistas/Álbumes/Carpetas,
 *      portadas con el color del skin y, con Prometeo CERRADO, suena igual (AutoPlayer) — solo cuando la
 *      persona toca algo en el carro. Nunca muestra audios privados 🔒 (la app no los manda).
 */
public class AutoService extends MediaBrowserService {
    private static MediaSession shared;
    private static AutoService alive;
    static volatile boolean appAlive = false;
    private static JSONObject catalog;
    private static Index index;

    /** La única sesión multimedia de Prometeo (la usan la app, el Bluetooth y Android Auto) */
    static synchronized MediaSession shared(Context ctx) {
        if (shared == null) {
            shared = new MediaSession(ctx.getApplicationContext(), "PrometeoPlayer");
            idle(ctx);
        }
        return shared;
    }

    /** v48: sin la app, el carro sigue funcionando: lo toca AutoPlayer (antes decía "Abre Prometeo en el teléfono") */
    static synchronized void idle(Context ctx) {
        if (shared == null) return;
        shared.setCallback(AutoPlayer.callback(ctx.getApplicationContext()), new android.os.Handler(android.os.Looper.getMainLooper()));
        if (!AutoPlayer.active()) AutoPlayer.publishIdle(ctx.getApplicationContext());
    }

    static void err(String m) {
        if (shared == null) return;
        shared.setPlaybackState(new PlaybackState.Builder().setState(PlaybackState.STATE_ERROR, 0, 0f).setErrorMessage(m)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID | PlaybackState.ACTION_PLAY_FROM_SEARCH).build());
    }

    /* ---------------- catálogo (lo manda la app) ---------------- */
    private static File file(Context ctx) { return new File(ctx.getFilesDir(), "auto_catalog.json"); }

    static void setCatalog(Context ctx, String json) {
        boolean skinChanged;
        synchronized (AutoService.class) {
            int oldAcc = catalog == null ? 0 : acc(catalog);
            try {
                JSONObject c = new JSONObject(json);
                catalog = c; index = null;
                skinChanged = oldAcc != 0 && oldAcc != acc(c);
                FileOutputStream fo = new FileOutputStream(file(ctx));
                try { fo.write(json.getBytes(StandardCharsets.UTF_8)); } finally { fo.close(); }
            } catch (Exception e) { return; }
        }
        if (skinChanged) AutoArt.clear(ctx);
        refresh();
    }

    /** Pide al carro que vuelva a leer lo que está abierto */
    static void refresh() {
        AutoService s = alive;
        if (s == null) return;
        try {
            for (String k : new String[]{ ROOT, "home", "music", "lists", "radio", "fav", "top", "recent", "artists", "albums", "folders", "all" }) s.notifyChildrenChanged(k);
        } catch (Exception ignored) { }
    }

    static synchronized JSONObject catalog(Context ctx) {
        if (catalog != null) return catalog;
        try {
            File f = file(ctx);
            if (!f.isFile()) return null;
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            try { int off = 0, n; while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n; } finally { in.close(); }
            catalog = new JSONObject(new String(b, StandardCharsets.UTF_8));
            index = null;
        } catch (Exception e) { catalog = null; }
        return catalog;
    }

    static int acc(JSONObject c) {
        try { String h = c.optString("acc", "#00e5ff").replace("#", ""); return 0xff000000 | Integer.parseInt(h, 16); } catch (Exception e) { return 0xff00e5ff; }
    }

    static String lab(JSONObject c, String k, String def) {
        JSONObject L = c == null ? null : c.optJSONObject("labels");
        String v = L == null ? "" : L.optString(k, "");
        return v.isEmpty() ? def : v;
    }

    static String nSongs(JSONObject c, int n) {
        return (n == 1 ? lab(c, "s1", "1 canción") : lab(c, "sN", "{0} canciones")).replace("{0}", String.format(Locale.getDefault(), "%,d", n));
    }

    /* ---------------- índice: canciones por id, artistas, álbumes y carpetas ---------------- */
    static final class Index {
        final Map<String, JSONObject> byId = new HashMap<>();
        final List<JSONObject> all = new ArrayList<>();         /* orden de la app */
        final List<JSONObject> az = new ArrayList<>();          /* A–Z por título */
        final Map<String, List<JSONObject>> artists = new LinkedHashMap<>();
        final Map<String, List<JSONObject>> albums = new LinkedHashMap<>();
        final Map<String, List<JSONObject>> folders = new LinkedHashMap<>();
    }

    static Collator collator() { Collator k = Collator.getInstance(); k.setStrength(Collator.PRIMARY); return k; }

    static synchronized Index index(Context ctx) {
        if (index != null) return index;
        JSONObject c = catalog(ctx);
        Index ix = new Index();
        if (c == null) return ix;
        JSONArray a = c.optJSONArray("music");
        String unk = lab(c, "unknown", "Desconocido");
        Map<String, List<JSONObject>> ar = new HashMap<>(), al = new HashMap<>(), fo = new HashMap<>();
        /* v48b: artistas que solo cambian en signos, mayúsculas o tildes van juntos, con el nombre que más se repite */
        Map<String, Map<String, Integer>> arNames = new HashMap<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject s = a.optJSONObject(i);
            if (s == null || !playable(s)) continue;
            ix.byId.put(s.optString("id"), s); ix.all.add(s);
            String an = s.optString("a", "").trim().isEmpty() ? unk : s.optString("a").trim();
            String ak = artistKey(an); if (ak.isEmpty()) ak = an;
            put(ar, ak, s);
            Map<String, Integer> nm = arNames.get(ak); if (nm == null) { nm = new HashMap<>(); arNames.put(ak, nm); }
            Integer cnt = nm.get(an); nm.put(an, cnt == null ? 1 : cnt + 1);
            put(al, s.optString("al", "").trim().isEmpty() ? unk : s.optString("al").trim(), s);
            put(fo, s.optString("f", "").trim().isEmpty() ? unk : s.optString("f").trim(), s);
        }
        final Collator k = collator();
        Comparator<JSONObject> byTitle = new Comparator<JSONObject>() { public int compare(JSONObject x, JSONObject y) { return k.compare(x.optString("t"), y.optString("t")); } };
        ix.az.addAll(ix.all); Collections.sort(ix.az, byTitle);
        Map<String, List<JSONObject>> arShown = new HashMap<>();
        for (Map.Entry<String, List<JSONObject>> e : ar.entrySet()) {
            String best = null; int bc = -1;
            for (Map.Entry<String, Integer> n : arNames.get(e.getKey()).entrySet()) if (n.getValue() > bc || (n.getValue() == bc && n.getKey().compareTo(best) < 0)) { best = n.getKey(); bc = n.getValue(); }
            List<JSONObject> prev = arShown.get(best); if (prev == null) arShown.put(best, e.getValue()); else prev.addAll(e.getValue());
        }
        sorted(arShown, ix.artists, k, byTitle); sorted(al, ix.albums, k, byTitle); sorted(fo, ix.folders, k, byTitle);
        index = ix;
        return ix;
    }
    private static void put(Map<String, List<JSONObject>> m, String key, JSONObject s) {
        List<JSONObject> l = m.get(key); if (l == null) { l = new ArrayList<>(); m.put(key, l); } l.add(s);
    }
    private static void sorted(Map<String, List<JSONObject>> in, Map<String, List<JSONObject>> out, final Collator k, Comparator<JSONObject> byTitle) {
        List<String> keys = new ArrayList<>(in.keySet());
        Collections.sort(keys, new Comparator<String>() { public int compare(String x, String y) { return k.compare(x, y); } });
        for (String key : keys) { List<JSONObject> l = in.get(key); Collections.sort(l, byTitle); out.put(key, l); }
    }

    static String artistKey(String a) { return norm(a).replaceAll("[^\\p{L}\\p{N}]+", ""); }

    static boolean playable(JSONObject s) { return s != null && (s.optLong("m", -1) >= 0 || s.optString("u", "").length() > 0); }

    static JSONObject station(Context ctx, String id) {
        JSONObject c = catalog(ctx);
        JSONArray a = c == null ? null : c.optJSONArray("radio");
        for (int i = 0; a != null && i < a.length(); i++) { JSONObject r = a.optJSONObject(i); if (r != null && id.equals(r.optString("id"))) return r; }
        return null;
    }

    static List<JSONObject> radios(Context ctx) {
        List<JSONObject> favs = new ArrayList<>(), rest = new ArrayList<>();
        JSONObject c = catalog(ctx);
        JSONArray a = c == null ? null : c.optJSONArray("radio");
        for (int i = 0; a != null && i < a.length(); i++) { JSONObject r = a.optJSONObject(i); if (r == null) continue; (r.optBoolean("fav") ? favs : rest).add(r); }
        favs.addAll(rest);
        return favs;
    }

    /** Lista de ids (⭐, 🔥, 🕘 o una playlist) → canciones que se pueden tocar */
    private static List<JSONObject> idList(Index ix, JSONArray ids) {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; ids != null && i < ids.length(); i++) { JSONObject s = ix.byId.get(ids.optString(i)); if (s != null) out.add(s); }
        return out;
    }
    static JSONObject playlist(JSONObject c, String id) {
        JSONArray ls = c == null ? null : c.optJSONArray("lists");
        for (int i = 0; ls != null && i < ls.length(); i++) { JSONObject p = ls.optJSONObject(i); if (p != null && id.equals(p.optString("id"))) return p; }
        return null;
    }

    /** Las canciones de un "contexto": lib · az · fav · top · recent · pl:<id> · ar:<nombre> · al:<nombre> · fo:<carpeta> */
    static List<JSONObject> ctxSongs(Context ctx, String cx) {
        JSONObject c = catalog(ctx);
        Index ix = index(ctx);
        if (c == null || cx == null) return new ArrayList<>();
        if ("lib".equals(cx)) return ix.all;
        if ("az".equals(cx)) return ix.az;
        if ("fav".equals(cx)) return idList(ix, c.optJSONArray("fav"));
        if ("top".equals(cx)) return idList(ix, c.optJSONArray("top"));
        if ("recent".equals(cx)) return idList(ix, c.optJSONArray("recent"));
        if (cx.startsWith("pl:")) { JSONObject p = playlist(c, cx.substring(3)); return p == null ? new ArrayList<JSONObject>() : idList(ix, p.optJSONArray("ids")); }
        List<JSONObject> l = null;
        if (cx.startsWith("ar:")) l = ix.artists.get(Uri.decode(cx.substring(3)));
        else if (cx.startsWith("al:")) l = ix.albums.get(Uri.decode(cx.substring(3)));
        else if (cx.startsWith("fo:")) l = ix.folders.get(Uri.decode(cx.substring(3)));
        return l == null ? new ArrayList<JSONObject>() : l;
    }

    /** Para la app (al volver): de dónde viene la cola. ⭐ es la playlist pfav. */
    static String srcFor(String cx) {
        if (cx == null) return "lib";
        if (cx.startsWith("pl:")) return cx;
        if ("fav".equals(cx)) return "pl:pfav";
        return "lib";
    }

    /** Lo que tocó la persona en el carro → cola + posición. null = no es una canción (radio, aviso…) */
    static final class Pick { List<JSONObject> q; int at; String cx; long pos; }

    static Pick resolve(Context ctx, String id) {
        if (id == null) return null;
        Pick p = new Pick();
        if ("mix".equals(id) || "mixfav".equals(id)) {
            List<JSONObject> l = new ArrayList<>(ctxSongs(ctx, "mix".equals(id) ? "lib" : "fav"));
            if (l.isEmpty()) return null;
            Collections.shuffle(l); p.q = l; p.at = 0; p.cx = "mix".equals(id) ? "lib" : "fav"; return p;
        }
        if ("resume".equals(id)) {
            JSONObject r = resumeInfo(ctx);
            if (r == null || r.has("r")) return null;   /* emisora: la pone AutoPlayer / la app */
            p.cx = r.optString("cx", "lib");
            p.q = ctxSongs(ctx, p.cx);
            p.at = find(p.q, r.optString("id"));
            if (p.at < 0) { p.cx = "lib"; p.q = ctxSongs(ctx, "lib"); p.at = find(p.q, r.optString("id")); }
            if (p.at < 0) return null;
            p.pos = Math.max(0, r.optLong("pos", 0));
            return p;
        }
        String cx, sid;
        if (id.startsWith("q:")) {                      /* v48: q:<contexto>|<id de canción> */
            int k = id.lastIndexOf('|'); if (k < 0) return null;
            cx = id.substring(2, k); sid = id.substring(k + 1);
        } else if (id.startsWith("s:")) { cx = "lib"; sid = id.substring(2); }                       /* catálogo viejo (v44) */
        else if (id.startsWith("pls:")) { String r = id.substring(4); int k = r.indexOf(':'); if (k < 0) return null; cx = "pl:" + r.substring(0, k); sid = r.substring(k + 1); }
        else return null;
        p.cx = cx; p.q = ctxSongs(ctx, cx); p.at = find(p.q, sid);
        return p.at < 0 ? null : p;
    }
    private static int find(List<JSONObject> l, String sid) { for (int i = 0; i < l.size(); i++) if (sid.equals(l.get(i).optString("id"))) return i; return -1; }

    /** "Seguir donde quedaste": lo más nuevo entre lo que guardó la app y lo que tocó el carro solo */
    static JSONObject resumeInfo(Context ctx) {
        JSONObject c = catalog(ctx);
        Index ix = index(ctx);
        /* v48b: lo ÚLTIMO que oíste: una canción (en su segundo) o una emisora (en vivo)
           v48d (opción A): si esa canción está en una memoria que no está conectada, lo último que SÍ se puede oír */
        List<JSONObject> cand = new ArrayList<>();
        for (JSONObject r : new JSONObject[]{ c == null ? null : c.optJSONObject("resume"), AutoPlayer.lastPlayed(ctx), AutoPlayer.lastRadioInfo(ctx) }) {
            if (r == null) continue;
            if (r.has("r")) { if (station(ctx, r.optString("r")) == null) continue; }
            else if (ix.byId.get(r.optString("id")) == null) continue;   /* ya no está, o es privada */
            cand.add(r);
        }
        Collections.sort(cand, (a, b) -> Long.compare(b.optLong("at"), a.optLong("at")));
        for (JSONObject r : cand) if (r.has("r") || canOpen(ctx, ix.byId.get(r.optString("id")))) return r;
        /* nada de eso se puede oír: la más reciente de «Recientes» que sí esté (desde el principio) */
        for (JSONObject s : ctxSongs(ctx, "recent")) {
            if (!canOpen(ctx, s)) continue;
            try { JSONObject r = new JSONObject(); r.put("id", s.optString("id")); r.put("cx", "lib"); r.put("pos", 0); r.put("at", 0); return r; } catch (Exception ignored) { }
        }
        return null;
    }
    /** v48d: ¿se puede abrir el archivo de esta canción ahora? (memoria USB/SD sacada = no) */
    static boolean canOpen(Context ctx, JSONObject s) {
        if (!playable(s)) return false;
        try {
            android.net.Uri u = s.optString("u", "").length() > 0 ? android.net.Uri.parse(s.optString("u"))
                    : android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, s.optLong("m"));
            android.os.ParcelFileDescriptor p = ctx.getContentResolver().openFileDescriptor(u, "r");
            if (p == null) return false;
            p.close(); return true;
        } catch (Exception e) { return false; }
    }

    /** v48c: cambió «lo último que oíste»: el carro vuelve a pedir Inicio y Recientes */
    static void resumeChanged() {
        AutoService s = alive;
        if (s == null) return;
        try { s.notifyChildrenChanged("home"); s.notifyChildrenChanged(ROOT); s.notifyChildrenChanged("recentRoot"); } catch (Exception ignored) { }
    }

    /* ---------------- 📻 la emisora que suena (para "● En vivo · sonando") ---------------- */
    static volatile String liveRadio = null;
    static volatile boolean liveOn = false;
    static void setLive(String id, boolean on) {
        boolean ch = (id == null ? liveRadio != null : !id.equals(liveRadio)) || on != liveOn;
        liveRadio = id; liveOn = on;
        AutoService s = alive;
        if (ch && s != null) { try { s.notifyChildrenChanged("radio"); } catch (Exception ignored) { } }
    }

    /** ▶ sin nada elegido solo cuenta si Android Auto lleva un rato conectado (no el "play" automático al conectar) */
    private static volatile long browserAt = 0;
    /** v48b: cuándo se conectó Android Auto (el carro). Al conectarse manda "play" solo: eso no debe hacer sonar nada. */
    private static volatile long carAt = 0;
    static boolean carJustConnected() { return carAt > 0 && android.os.SystemClock.elapsedRealtime() - carAt < 10000; }
    private static boolean isCar(String pkg) {
        return pkg != null && (pkg.equals("com.google.android.projection.gearhead") || pkg.startsWith("com.google.android.apps.automotive") || pkg.startsWith("com.android.car"));
    }

    /** v48c: Android Auto está conectado ahora mismo */
    static boolean carOn() { return alive != null && carAt > 0; }
    static boolean carJustTouchable() { return alive != null && browserAt > 0 && android.os.SystemClock.elapsedRealtime() - browserAt > 8000; }

    /* ---------------- quién puede ver el catálogo ---------------- */
    private static final String[] TRUSTED = {
            "com.google.android.projection.gearhead",          /* Android Auto */
            "com.google.android.apps.automotive.templates.host",
            "com.android.car.media", "com.android.car.carlauncher",
            "com.google.android.carassistant", "com.google.android.googlequicksearchbox",   /* "Ok Google" */
            "com.android.systemui", "com.android.bluetooth"
    };
    private boolean trusted(String pkg, int uid) {
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID || uid == 0) return true;
        try {
            String[] owned = getPackageManager().getPackagesForUid(uid);
            boolean match = false;
            if (owned != null) for (String o : owned) if (o.equals(pkg)) match = true;
            if (!match) return false;
            for (String t : TRUSTED) if (t.equals(pkg)) return true;
            /* apps del sistema (la radio del carro, etc.) */
            return (getPackageManager().getApplicationInfo(pkg, 0).flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) { return false; }
    }

    /* ---------------- el carro pregunta qué mostrar ---------------- */
    private static final String ROOT = "root";

    @Override public void onCreate() {
        super.onCreate();
        alive = this;
        setSessionToken(shared(this).getSessionToken());
        if (!appAlive) idle(this);
    }

    @Override public void onDestroy() {
        if (alive == this) { alive = null; browserAt = 0; carAt = 0; }
        /* se desconectó el carro: si no suena nada y la app está cerrada, se suelta todo (la posición queda guardada) */
        if (!appAlive) AutoPlayer.releaseIfIdle(getApplicationContext());
        super.onDestroy();
    }

    @Override public BrowserRoot onGetRoot(String pkg, int uid, Bundle hints) {
        /* v48: solo Android Auto, el asistente y el sistema; otras apps no pueden leer tu música */
        if (!trusted(pkg, uid)) return null;
        if (browserAt == 0) browserAt = android.os.SystemClock.elapsedRealtime();
        if (isCar(pkg)) carAt = android.os.SystemClock.elapsedRealtime();
        try { grantUriPermission(pkg, AutoArt.base(this), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION); } catch (Exception ignored) { }
        Bundle extras = new Bundle();
        extras.putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1);   /* filas */
        extras.putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1);
        /* Recientes del sistema (tarjeta de "seguir escuchando" del carro) */
        if (hints != null && hints.getBoolean(BrowserRoot.EXTRA_RECENT)) return new BrowserRoot("recentRoot", extras);
        return new BrowserRoot(ROOT, extras);
    }

    private MediaBrowser.MediaItem folder(String id, String title, String sub, Uri icon) {
        return new MediaBrowser.MediaItem(new MediaDescription.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).setIconUri(icon).build(), MediaBrowser.MediaItem.FLAG_BROWSABLE);
    }
    private MediaBrowser.MediaItem playable(String id, String title, String sub, Uri icon) {
        return new MediaBrowser.MediaItem(new MediaDescription.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).setIconUri(icon).build(), MediaBrowser.MediaItem.FLAG_PLAYABLE);
    }
    private MediaBrowser.MediaItem songItem(String cx, JSONObject s, int acc) {
        long m = s.optLong("m", -1);
        return playable("q:" + cx + "|" + s.optString("id"), s.optString("t"), s.optString("a"), m >= 0 ? AutoArt.song(this, m, acc) : AutoArt.cover(this, "note", acc));
    }

    @Override public void onLoadChildren(String parentId, Result<List<MediaBrowser.MediaItem>> result) {
        List<MediaBrowser.MediaItem> out = new ArrayList<>();
        try { children(parentId, out); } catch (Exception ignored) { }
        result.sendResult(out);
    }

    private void children(String parentId, List<MediaBrowser.MediaItem> out) throws Exception {
        JSONObject c = catalog(this);
        if (c == null) { out.add(playable("info:open", "Abre Prometeo una vez en el teléfono", "Prometeo Player", AutoArt.cover(this, "note", 0xff00e5ff))); return; }
        int acc = acc(c);
        Index ix = index(this);
        if ("recentRoot".equals(parentId)) {          /* tarjeta "seguir escuchando" del sistema: solo lo último */
            JSONObject r = resumeInfo(this);
            if (r != null && r.has("r")) { JSONObject st = station(this, r.optString("r")); if (st != null) out.add(playable("resume", st.optString("n"), lab(c, "live", "● En vivo"), AutoArt.radio(this, st.optString("id"), acc))); return; }
            JSONObject s = r == null ? null : ix.byId.get(r.optString("id"));
            if (s != null) out.add(playable("resume", s.optString("t"), s.optString("a"), s.optLong("m", -1) >= 0 ? AutoArt.song(this, s.optLong("m"), acc) : AutoArt.cover(this, "note", acc)));
            return;
        }
        if (ROOT.equals(parentId)) {                  /* 4 pestañas fijas, íconos blancos */
            out.add(folder("home", lab(c, "home", "Inicio"), "", AutoArt.tab(this, "home")));
            out.add(folder("music", lab(c, "music", "Música"), "", AutoArt.tab(this, "music")));
            out.add(folder("lists", lab(c, "lists", "Listas"), "", AutoArt.tab(this, "lists")));
            out.add(folder("radio", lab(c, "radio", "Radio"), "", AutoArt.tab(this, "radio")));
            return;
        }
        switch (parentId) {
            case "home": {
                JSONObject r = resumeInfo(this);
                JSONObject st = r != null && r.has("r") ? station(this, r.optString("r")) : null;
                JSONObject s = r == null || st != null ? null : ix.byId.get(r.optString("id"));
                if (st != null) out.add(playable("resume", lab(c, "resume", "Seguir donde quedaste"), st.optString("n") + " · " + lab(c, "live", "● En vivo"), AutoArt.cover(this, "play", acc)));
                else if (s != null) out.add(playable("resume", lab(c, "resume", "Seguir donde quedaste"), s.optString("t") + (s.optString("a").isEmpty() ? "" : " · " + s.optString("a")), AutoArt.cover(this, "play", acc)));
                if (!ix.all.isEmpty()) out.add(playable("mix", lab(c, "mix", "Mezclar todo"), nSongs(c, ix.all.size()), AutoArt.cover(this, "mix", acc)));
                int nf = ctxSongs(this, "fav").size();
                if (nf > 0) out.add(folder("fav", lab(c, "fav", "Favoritas"), nSongs(c, nf), AutoArt.cover(this, "star", acc)));
                if (ctxSongs(this, "top").size() > 0) out.add(folder("top", lab(c, "top", "Lo más escuchado"), lab(c, "topSub", ""), AutoArt.cover(this, "fire", acc)));
                if (ctxSongs(this, "recent").size() > 0) out.add(folder("recent", lab(c, "recent", "Recientes"), lab(c, "recentSub", ""), AutoArt.cover(this, "clock", acc)));
                if (out.isEmpty()) out.add(playable("info:music", lab(c, "noMusic", "Aún no tienes canciones"), lab(c, "addOnPhone", "Agrégalas en el teléfono, con el carro estacionado"), AutoArt.cover(this, "note", acc)));
                return;
            }
            case "music": {
                if (ix.all.isEmpty()) { out.add(playable("info:music", lab(c, "noMusic", "Aún no tienes canciones"), lab(c, "addOnPhone", "Agrégalas en el teléfono, con el carro estacionado"), AutoArt.cover(this, "note", acc))); return; }
                String az = lab(c, "az", "A–Z");
                out.add(playable("mix", lab(c, "mix", "Mezclar todo"), nSongs(c, ix.all.size()), AutoArt.cover(this, "mix", acc)));
                out.add(folder("artists", lab(c, "artists", "Artistas"), az, AutoArt.cover(this, "artist", acc)));
                out.add(folder("albums", lab(c, "albums", "Álbumes"), az, AutoArt.cover(this, "album", acc)));
                out.add(folder("folders", lab(c, "folders", "Carpetas"), lab(c, "foldSub", "Como en tu teléfono"), AutoArt.cover(this, "folder", acc)));
                out.add(folder("all", lab(c, "all", "Todas las canciones"), az, AutoArt.cover(this, "az", acc)));
                return;
            }
            case "artists": for (Map.Entry<String, List<JSONObject>> e : ix.artists.entrySet()) out.add(folder("ar:" + Uri.encode(e.getKey()), e.getKey(), nSongs(c, e.getValue().size()), AutoArt.cover(this, "artist", acc))); return;
            case "albums": for (Map.Entry<String, List<JSONObject>> e : ix.albums.entrySet()) {
                    JSONObject first = e.getValue().get(0); long m = first.optLong("m", -1);
                    String who = first.optString("a", "");
                    out.add(folder("al:" + Uri.encode(e.getKey()), e.getKey(), (who.isEmpty() ? "" : who + " · ") + nSongs(c, e.getValue().size()), m >= 0 ? AutoArt.song(this, m, acc) : AutoArt.cover(this, "album", acc)));
                } return;
            case "folders": for (Map.Entry<String, List<JSONObject>> e : ix.folders.entrySet()) {
                    String k = e.getKey(), name = k.replaceAll("/+$", ""); int sl = name.lastIndexOf('/'); if (sl >= 0 && sl < name.length() - 1) name = name.substring(sl + 1);
                    out.add(folder("fo:" + Uri.encode(k), name, nSongs(c, e.getValue().size()), AutoArt.cover(this, "folder", acc)));
                } return;
            case "all": { List<JSONObject> l = ix.az; for (int i = 0; i < l.size() && i < 1500; i++) out.add(songItem("az", l.get(i), acc)); return; }
            case "lists": {
                int nf = ctxSongs(this, "fav").size();
                if (nf > 0) out.add(folder("fav", lab(c, "fav", "Favoritas"), nSongs(c, nf), AutoArt.cover(this, "star", acc)));
                JSONArray ls = c.optJSONArray("lists");
                for (int i = 0; ls != null && i < ls.length(); i++) {
                    JSONObject p = ls.getJSONObject(i);
                    int n = idList(ix, p.optJSONArray("ids")).size();
                    if (n > 0) out.add(folder("pl:" + p.optString("id"), p.optString("n"), nSongs(c, n), AutoArt.cover(this, "list", acc)));
                }
                if (out.isEmpty()) out.add(playable("info:lists", lab(c, "noLists", "Aún no tienes listas"), lab(c, "addOnPhone", "Agrégalas en el teléfono, con el carro estacionado"), AutoArt.cover(this, "list", acc)));
                return;
            }
            case "radio": {
                List<JSONObject> rs = radios(this);
                if (rs.isEmpty()) { out.add(playable("info:radio", lab(c, "noRadio", "Aún no tienes emisoras"), lab(c, "noRadioSub", "Agrégalas en el teléfono, con el carro estacionado"), AutoArt.cover(this, "radio", acc))); return; }
                for (JSONObject r : rs) {
                    String id = r.optString("id");
                    /* v48b: favorita = ⭐ dorada (emoji: Android Auto la dibuja igual en todos los carros) */
                    String sub = (liveOn && id.equals(liveRadio)) ? lab(c, "liveNow", "● En vivo · sonando") : ((r.optBoolean("fav") ? "⭐ " : "") + r.optString("sub")).trim();
                    out.add(playable("r:" + id, r.optString("n"), sub, AutoArt.radio(this, id, acc)));
                }
                return;
            }
            default:
                if ("fav".equals(parentId) || "top".equals(parentId) || "recent".equals(parentId) || parentId.startsWith("pl:")
                        || parentId.startsWith("ar:") || parentId.startsWith("al:") || parentId.startsWith("fo:")) {
                    List<JSONObject> l = ctxSongs(this, parentId);
                    for (int i = 0; i < l.size() && i < 1500; i++) out.add(songItem(parentId, l.get(i), acc));
                }
        }
    }

    /* ---------------- 🎙️ «Ok Google» — busca solo dentro de lo tuyo ---------------- */
    static String norm(String s) {
        return Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).trim();
    }

    /** Voz: «pon X en Prometeo». Devuelve el id a tocar (canción, artista, álbum, lista o emisora) o null */
    static String voice(Context ctx, String query) {
        JSONObject c = catalog(ctx);
        if (c == null) return null;
        String q = norm(query);
        Index ix = index(ctx);
        if (q.isEmpty()) return ix.all.isEmpty() ? null : "mix";
        /* «pon la radio» → la última emisora */
        if (q.equals("radio") || q.equals("la radio") || q.equals("the radio") || q.equals("a radio") || q.equals("une radio")) {
            String last = AutoPlayer.lastRadio(ctx);
            if (last != null && station(ctx, last) != null) return "r:" + last;
            List<JSONObject> rs = radios(ctx); return rs.isEmpty() ? null : "r:" + rs.get(0).optString("id");
        }
        for (JSONObject s : ix.all) if (norm(s.optString("t")).equals(q)) return "q:lib|" + s.optString("id");
        for (JSONObject r : radios(ctx)) if (norm(r.optString("n")).equals(q)) return "r:" + r.optString("id");
        for (String a : ix.artists.keySet()) if (norm(a).equals(q)) return "q:ar:" + Uri.encode(a) + "|" + ix.artists.get(a).get(0).optString("id");
        for (String a : ix.albums.keySet()) if (norm(a).equals(q)) return "q:al:" + Uri.encode(a) + "|" + ix.albums.get(a).get(0).optString("id");
        JSONArray ls = c.optJSONArray("lists");
        for (int i = 0; ls != null && i < ls.length(); i++) {
            JSONObject p = ls.optJSONObject(i); if (p == null || !norm(p.optString("n")).equals(q)) continue;
            List<JSONObject> l = idList(ix, p.optJSONArray("ids")); if (!l.isEmpty()) return "q:pl:" + p.optString("id") + "|" + l.get(0).optString("id");
        }
        /* si no es exacto: lo que contenga las palabras */
        for (JSONObject s : ix.all) if (norm(s.optString("t") + " " + s.optString("a")).contains(q)) return "q:lib|" + s.optString("id");
        for (JSONObject r : radios(ctx)) if (norm(r.optString("n")).contains(q)) return "r:" + r.optString("id");
        for (String a : ix.artists.keySet()) if (norm(a).contains(q)) return "q:ar:" + Uri.encode(a) + "|" + ix.artists.get(a).get(0).optString("id");
        for (String a : ix.albums.keySet()) if (norm(a).contains(q)) return "q:al:" + Uri.encode(a) + "|" + ix.albums.get(a).get(0).optString("id");
        return null;
    }
}
