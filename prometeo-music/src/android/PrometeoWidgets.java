package com.prometeo.music;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * v47: 📱 los 3 widgets de Prometeo (mini, grande y mis radios).
 * Le mandan la orden a Prometeo; V51: si está cerrado, suena con el reproductor propio (AutoPlayer) sin abrir la app.
 * Cada widget guarda su propio color (igual que la app o un skin) y su fondo (oscuro, transparente o claro).
 * No se recopila nada: los datos se quedan en el teléfono (SharedPreferences de la app).
 */
public class PrometeoWidgets {
    static final String PREFS = "prometeo_widgets";
    static final String[] SKINS = {"neon", "fuego", "pink", "amatista", "esmeralda", "claro", "bn"};
    static final int MINI = 0, BIG = 1, RADIOS = 2;

    /* ---------- receptores (se declaran en el AndroidManifest) ---------- */
    public static class Mini extends AppWidgetProvider {
        @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { for (int id : ids) render(c, m, id, MINI); }
        @Override public void onDeleted(Context c, int[] ids) { forget(c, ids); }
    }
    public static class Big extends AppWidgetProvider {
        @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { for (int id : ids) render(c, m, id, BIG); }
        @Override public void onDeleted(Context c, int[] ids) { forget(c, ids); }
    }
    public static class Radios extends AppWidgetProvider {
        @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { for (int id : ids) render(c, m, id, RADIOS); }
        @Override public void onDeleted(Context c, int[] ids) { forget(c, ids); }
    }
    /** Los botones de los widgets llegan aquí */
    public static class Cmd extends BroadcastReceiver {
        @Override public void onReceive(Context ctx, Intent i) {
            String c = i.getStringExtra("c"), a = i.getStringExtra("a");
            if (c == null) return;
            if (PrometeoMusic.widgetCmd(c, a)) return;
            /* V51: Prometeo está cerrado → suena aquí mismo, sin abrir la app (boceto aprobado 11 dic).
               Solo si no se puede (recién instalada, sin lista guardada) se abre Prometeo, como antes. */
            boolean ok = false;
            try { ok = AutoPlayer.widget(ctx, c, a); } catch (Throwable ignored) { }
            if (!ok) { try { ctx.startActivity(openIntent(ctx, c, a)); } catch (Exception ignored) { } }
        }
    }

    /* ---------- datos que manda la app ---------- */
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONObject data(Context c) {
        try { return new JSONObject(prefs(c).getString("data", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    /** Guarda lo que suena y redibuja. Devuelve cuántos widgets hay. */
    static int save(Context c, JSONObject d) {
        if (d == null) return count(c);
        try {
            d.put("at", System.currentTimeMillis());
            if (d.optBoolean("keepLogos")) {   /* los logos no cambiaron: se usan los que ya estaban */
                JSONObject old = data(c); JSONArray os = old.optJSONArray("st"), ns = d.optJSONArray("st");
                for (int i = 0; ns != null && os != null && i < ns.length(); i++) {
                    JSONObject n = ns.getJSONObject(i);
                    for (int j = 0; j < os.length(); j++) { JSONObject o = os.getJSONObject(j); if (o.optString("id").equals(n.optString("id"))) { n.put("logo", o.optString("logo", "")); break; } }
                }
                JSONObject nr = d.optJSONObject("r"), or = old.optJSONObject("r");
                if (nr != null && or != null && or.optString("id").equals(nr.optString("id"))) nr.put("logo", or.optString("logo", ""));
                d.remove("keepLogos");
            }
        } catch (Exception ignored) { }
        prefs(c).edit().putString("data", d.toString()).apply();
        updateAll(c);
        return count(c);
    }

    /** v47b: Prometeo se cerró: ya no suena nada (los widgets muestran ▶) */
    static void stopped(Context c) {
        try {
            JSONObject d = data(c);
            JSONObject m = d.optJSONObject("m"), r = d.optJSONObject("r");
            if (m != null) m.put("on", false);
            if (r != null) r.put("on", false);
            prefs(c).edit().putString("data", d.toString()).apply();
        } catch (Exception ignored) { }
        updateAll(c);
    }

    /** Portada de la canción (la misma que ve el carro). null = sin portada */
    static void setCover(Context c, Bitmap b) {
        File f = new File(c.getFilesDir(), "pw_cover.png");
        try {
            if (b == null) { f.delete(); return; }
            Bitmap s = scale(b, 256);
            FileOutputStream o = new FileOutputStream(f); s.compress(Bitmap.CompressFormat.PNG, 90, o); o.close();
        } catch (Exception ignored) { }
    }

    static Bitmap cover(Context c) {
        File f = new File(c.getFilesDir(), "pw_cover.png");
        if (!f.isFile()) return null;
        try { return BitmapFactory.decodeFile(f.getAbsolutePath()); } catch (Throwable e) { return null; }
    }

    static int count(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c); int n = 0;
        try {
            for (Class<?> k : new Class<?>[]{Mini.class, Big.class, Radios.class})
                n += m.getAppWidgetIds(new ComponentName(c, k)).length;
        } catch (Exception ignored) { }
        return n;
    }

    static void updateAll(Context c) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            Class<?>[] ks = {Mini.class, Big.class, Radios.class};
            for (int t = 0; t < 3; t++) for (int id : m.getAppWidgetIds(new ComponentName(c, ks[t]))) render(c, m, id, t);
        } catch (Exception ignored) { }
    }

    static int typeOf(Context c, int id) {
        try {
            android.appwidget.AppWidgetProviderInfo i = AppWidgetManager.getInstance(c).getAppWidgetInfo(id);
            if (i != null && i.provider != null) {
                String n = i.provider.getClassName();
                if (n.endsWith("$Big")) return BIG;
                if (n.endsWith("$Radios")) return RADIOS;
            }
        } catch (Exception ignored) { }
        return MINI;
    }

    static void forget(Context c, int[] ids) {
        SharedPreferences.Editor e = prefs(c).edit();
        for (int id : ids) { e.remove("skin_" + id); e.remove("bg_" + id); }
        e.apply();
    }

    /* ---------- estilo de cada widget ---------- */
    static String skinOf(Context c, int id) { return prefs(c).getString("skin_" + id, "app"); }
    static String bgOf(Context c, int id) { return prefs(c).getString("bg_" + id, "dark"); }
    static void setStyle(Context c, int id, String skin, String bg) {
        prefs(c).edit().putString("skin_" + id, skin).putString("bg_" + id, bg).apply();
    }

    /** color principal y los dos de la barra neón de cada skin (igual que en la app) */
    static int[] colors(String skin) {
        switch (skin == null ? "" : skin) {
            case "fuego": return new int[]{0xFFFF7A1A, 0xFFFF7A1A, 0xFFFFD23F};
            case "pink": return new int[]{0xFFFF6FB1, 0xFFFF6FB1, 0xFFB388FF};
            case "amatista": return new int[]{0xFFB388FF, 0xFFB388FF, 0xFF00E5FF};
            case "esmeralda": return new int[]{0xFF39FF6A, 0xFF39FF6A, 0xFF00E5FF};
            case "claro": return new int[]{0xFF0077B6, 0xFF0077B6, 0xFF00B4D8};
            case "bn": return new int[]{0xFFFFFFFF, 0xFFFFFFFF, 0xFF8A8A8A};
            default: return new int[]{0xFF00E5FF, 0xFF00E5FF, 0xFFFF4FD8};
        }
    }

    static int res(Context c, String type, String name) { return c.getResources().getIdentifier(name, type, c.getPackageName()); }
    static int id(Context c, String name) { return res(c, "id", name); }

    /* ---------- textos (español, inglés, portugués y francés, como la app) ---------- */
    static String tr(JSONObject d, String k) {
        String l = d.optString("lang", Locale.getDefault().getLanguage());
        int i = "en".equals(l) ? 1 : "pt".equals(l) ? 2 : "fr".equals(l) ? 3 : 0;
        String[] v;
        switch (k) {
            case "live": v = new String[]{"● EN VIVO", "● LIVE", "● AO VIVO", "● EN DIRECT"}; break;
            case "myRadios": v = new String[]{"Mis radios", "My radios", "Minhas rádios", "Mes radios"}; break;
            case "paused": v = new String[]{"En pausa · toca una emisora", "Paused · tap a station", "Em pausa · toque numa rádio", "En pause · touchez une station"}; break;
            case "start": v = new String[]{"Toca ▶ para empezar", "Tap ▶ to start", "Toque ▶ para começar", "Touchez ▶ pour commencer"}; break;
            case "open": v = new String[]{"Abrir app", "Open app", "Abrir app", "Ouvrir l'app"}; break;
            case "conn": v = new String[]{"◌ Conectando…", "◌ Connecting…", "◌ Conectando…", "◌ Connexion…"}; break;
            case "noSt": v = new String[]{"Marca ⭐ tus emisoras en Prometeo", "Star ⭐ your stations in Prometeo", "Marque ⭐ suas rádios no Prometeo", "Marquez ⭐ vos stations dans Prometeo"}; break;
            default: return k;
        }
        return v[i];
    }

    /* ---------- intents de los botones ---------- */
    static Intent openIntent(Context c, String cmd, String arg) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) i = new Intent();
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (cmd != null) {
            i.putExtra("pwC", cmd); i.putExtra("pwA", arg == null ? "" : arg);
            i.setData(Uri.parse("prometeo-widget://" + cmd + "/" + (arg == null ? "" : Uri.encode(arg))));
        }
        return i;
    }

    static PendingIntent open(Context c, int req, String cmd, String arg) {
        return PendingIntent.getActivity(c, req, openIntent(c, cmd, arg), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** V51: el botón le manda la orden a Prometeo (abierto) o al reproductor propio (cerrado), sin abrir la app */
    static PendingIntent cmd(Context c, int req, String cmd, String arg) {
        Intent i = new Intent(c, Cmd.class).putExtra("c", cmd).putExtra("a", arg == null ? "" : arg);
        i.setData(Uri.parse("prometeo-widget://" + cmd + "/" + (arg == null ? "" : Uri.encode(arg))));
        return PendingIntent.getBroadcast(c, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /* ---------- dibujar un widget ---------- */
    static void render(Context c, AppWidgetManager m, int id, int type) {
        try { m.updateAppWidget(id, build(c, id, type, skinOf(c, id), bgOf(c, id))); } catch (Exception ignored) { }
    }

    static RemoteViews build(Context c, int wid, int type, String skin, String bg) {
        JSONObject d = data(c);
        String sk = "app".equals(skin) ? d.optString("skin", "neon") : skin;
        int[] col = colors(sk);
        boolean light = "light".equals(bg);
        int txt = light ? 0xFF14161A : 0xFFFFFFFF, sub = light ? 0x99000000 : 0xB3FFFFFF, ic = light ? 0xFF1C1E22 : 0xFFFFFFFF;
        int acc = col[0];
        int ppBg = acc, ppIc = "claro".equals(sk) ? 0xFFFFFFFF : 0xFF000000;
        if ("bn".equals(sk) && light) { ppBg = 0xFF111111; ppIc = 0xFFFFFFFF; }
        String lay = type == BIG ? "pw_big" : type == RADIOS ? "pw_radios" : "pw_mini";
        RemoteViews v = new RemoteViews(c.getPackageName(), res(c, "layout", lay));
        v.setInt(id(c, "pw_root"), "setBackgroundResource", res(c, "drawable", "pw_bg_" + (light ? "light" : "clear".equals(bg) ? "clear" : "dark")));
        int btnBg = res(c, "drawable", light ? "pw_btn_light" : "pw_btn_dark");
        int req = wid * 32;
        v.setTextColor(id(c, "pw_title"), txt);
        v.setTextColor(id(c, "pw_sub"), sub);
        v.setOnClickPendingIntent(id(c, "pw_text"), open(c, req, null, null));

        if (type == RADIOS) { radios(c, v, d, col, light, txt, ppBg, ppIc, req); return v; }

        String kind = d.optString("kind", "idle");
        JSONObject mu = d.optJSONObject("m"), ra = d.optJSONObject("r");
        boolean playing = false; String title = "Prometeo Player", s2 = tr(d, "start");
        long pos = 0, dur = 0; boolean radio = "radio".equals(kind) && ra != null;
        if (radio) {
            title = ra.optString("name", "Radio"); playing = ra.optBoolean("on");
            String song = ra.optString("song", "");
            s2 = ra.optBoolean("conn") ? tr(d, "conn") : tr(d, "live") + (song.isEmpty() ? "" : " · " + song);   /* V51 (opción A) */
            v.setTextColor(id(c, "pw_sub"), acc == 0xFFFFFFFF && light ? 0xFF000000 : acc);
        } else if ("music".equals(kind) && mu != null) {
            title = mu.optString("t", title); playing = mu.optBoolean("on");
            dur = mu.optLong("dur", 0); pos = mu.optLong("pos", 0);
            if (playing) pos += Math.max(0, System.currentTimeMillis() - d.optLong("at", System.currentTimeMillis()));
            if (dur > 0) pos = Math.min(pos, dur);
            String a = mu.optString("a", "");
            if (type == BIG) s2 = (a.isEmpty() ? "" : a + " · ") + (dur > 0 ? fmt(pos) + " / " + fmt(dur) : "");
            else s2 = (a.isEmpty() ? "" : a + " · ") + "Prometeo";
        }
        v.setTextViewText(id(c, "pw_title"), title);
        v.setTextViewText(id(c, "pw_sub"), s2);
        /* portada */
        Bitmap cv = null;
        if (radio) { String lg = ra.optString("logo", ""); if (!lg.isEmpty()) cv = b64(lg); }
        else if ("music".equals(kind)) cv = cover(c);
        if (cv != null) v.setImageViewBitmap(id(c, "pw_cover"), round(cv, type == BIG ? 168 : 96, type == BIG ? 26 : 18));
        else v.setImageViewBitmap(id(c, "pw_cover"), placeholder(col, type == BIG ? 168 : 96, type == BIG ? 26 : 18, radio));
        v.setOnClickPendingIntent(id(c, "pw_cover"), open(c, req + 1, null, null));
        /* botones */
        v.setInt(id(c, "pw_pp_bg"), "setColorFilter", ppBg);
        v.setImageViewResource(id(c, "pw_pp_ic"), res(c, "drawable", playing ? "pw_ic_pause" : "pw_ic_play"));
        v.setInt(id(c, "pw_pp_ic"), "setColorFilter", ppIc);
        v.setOnClickPendingIntent(id(c, "pw_pp"), cmd(c, req + 2, "pp", null));
        for (String b : new String[]{"pw_prev", "pw_next"}) { v.setInt(id(c, b), "setBackgroundResource", btnBg); v.setInt(id(c, b), "setColorFilter", ic); }
        v.setOnClickPendingIntent(id(c, "pw_prev"), cmd(c, req + 3, "prev", null));
        v.setOnClickPendingIntent(id(c, "pw_next"), cmd(c, req + 4, "next", null));
        if (type == BIG) {
            boolean fav = radio ? ra.optBoolean("fav") : (mu != null && mu.optBoolean("fav"));
            boolean shuf = mu != null && mu.optBoolean("shuf");
            v.setInt(id(c, "pw_shuf"), "setBackgroundResource", btnBg);
            v.setInt(id(c, "pw_shuf"), "setColorFilter", shuf ? acc : ic);
            v.setViewVisibility(id(c, "pw_shuf"), radio ? View.INVISIBLE : View.VISIBLE);
            v.setInt(id(c, "pw_star"), "setBackgroundResource", btnBg);
            v.setImageViewResource(id(c, "pw_star"), res(c, "drawable", fav ? "pw_ic_star" : "pw_ic_star_o"));
            v.setInt(id(c, "pw_star"), "setColorFilter", fav ? 0xFFFFC83D : ic);
            v.setViewVisibility(id(c, "pw_star"), "idle".equals(kind) ? View.INVISIBLE : View.VISIBLE);
            v.setOnClickPendingIntent(id(c, "pw_shuf"), cmd(c, req + 5, "shuffle", null));
            v.setOnClickPendingIntent(id(c, "pw_star"), cmd(c, req + 6, "fav", null));
            v.setOnClickPendingIntent(id(c, "pw_logo"), open(c, req + 7, null, null));
            if (radio || dur <= 0) v.setViewVisibility(id(c, "pw_bar"), View.INVISIBLE);
            else { v.setViewVisibility(id(c, "pw_bar"), View.VISIBLE); v.setImageViewBitmap(id(c, "pw_bar"), bar(col, light, dur > 0 ? (float) pos / dur : 0)); }
        }
        return v;
    }

    static void radios(Context c, RemoteViews v, JSONObject d, int[] col, boolean light, int txt, int ppBg, int ppIc, int req) {
        JSONObject ra = d.optJSONObject("r");
        boolean on = ra != null && "radio".equals(d.optString("kind")) && ra.optBoolean("on");
        boolean conn = on && ra.optBoolean("conn");   /* V51 (opción A): «◌ Conectando…» con borde punteado hasta que suena */
        String curId = on ? ra.optString("id", "") : "";
        if (on) {
            v.setTextViewText(id(c, "pw_title"), ra.optString("name", "Radio"));
            String song = ra.optString("song", "");
            v.setTextViewText(id(c, "pw_sub"), conn ? tr(d, "conn") : tr(d, "live") + (song.isEmpty() ? "" : " · " + song));
            v.setTextColor(id(c, "pw_sub"), col[0] == 0xFFFFFFFF && light ? 0xFF000000 : col[0]);
            v.setInt(id(c, "pw_pp_bg"), "setColorFilter", ppBg);
            v.setImageViewResource(id(c, "pw_pp_ic"), res(c, "drawable", "pw_ic_pause"));
            v.setInt(id(c, "pw_pp_ic"), "setColorFilter", ppIc);
        } else {
            v.setTextViewText(id(c, "pw_title"), tr(d, "myRadios"));
            JSONArray st0 = d.optJSONArray("st");
            v.setTextViewText(id(c, "pw_sub"), st0 == null || st0.length() == 0 ? tr(d, "noSt") : tr(d, "paused"));
            v.setInt(id(c, "pw_pp_bg"), "setColorFilter", light ? 0x22000000 : 0x33FFFFFF);
            v.setImageViewResource(id(c, "pw_pp_ic"), res(c, "drawable", "pw_ic_play"));
            v.setInt(id(c, "pw_pp_ic"), "setColorFilter", light ? 0xFF555555 : 0xFFDDDDDD);
        }
        v.setOnClickPendingIntent(id(c, "pw_pp"), cmd(c, req + 2, "radioPP", null));
        JSONArray st = d.optJSONArray("st");
        Bitmap tOff = tile(light ? 0xFFE4E6EA : 0xFF1E1F23, light ? 0xFFD2D5DB : 0xFF2C2D33, false),
               tOn = conn ? tileDashed(light ? 0xFFFFFFFF : 0xFF14181A, col[0]) : tile(light ? 0xFFFFFFFF : 0xFF14181A, col[0], true);
        int lb = light ? 0xCC000000 : 0xD9FFFFFF;
        for (int i = 0; i < 8; i++) {
            String p = "pw_t" + i;
            boolean last = i == 7;
            JSONObject s = (!last && st != null && i < st.length()) ? st.optJSONObject(i) : null;
            if (!last && s == null) { v.setViewVisibility(id(c, p), View.INVISIBLE); continue; }
            v.setViewVisibility(id(c, p), View.VISIBLE);
            boolean glow = s != null && s.optString("id").equals(curId) && !curId.isEmpty();
            v.setImageViewBitmap(id(c, p + "_bg"), glow ? tOn : tOff);
            v.setTextColor(id(c, p + "_lb"), glow ? (col[0] == 0xFFFFFFFF && light ? 0xFF000000 : col[0]) : lb);
            if (last) {
                v.setTextViewText(id(c, p + "_tx"), "+");
                v.setTextColor(id(c, p + "_tx"), light ? 0xFF333333 : 0xFFFFFFFF);
                v.setTextViewText(id(c, p + "_lb"), tr(d, "open"));
                v.setViewVisibility(id(c, p + "_logo"), View.GONE);
                v.setOnClickPendingIntent(id(c, p), open(c, req + 8 + i, null, null));
                continue;
            }
            Bitmap lg = null; String l64 = s.optString("logo", ""); if (!l64.isEmpty()) lg = b64(l64);
            if (lg != null) { v.setImageViewBitmap(id(c, p + "_logo"), round(lg, 84, 18)); v.setViewVisibility(id(c, p + "_logo"), View.VISIBLE); v.setTextViewText(id(c, p + "_tx"), ""); }
            else { v.setViewVisibility(id(c, p + "_logo"), View.GONE); v.setTextViewText(id(c, p + "_tx"), s.optString("ab", "")); }
            v.setTextColor(id(c, p + "_tx"), glow ? (col[0] == 0xFFFFFFFF && light ? 0xFF000000 : col[0]) : txt);
            v.setTextViewText(id(c, p + "_lb"), s.optString("n", ""));
            v.setOnClickPendingIntent(id(c, p), cmd(c, req + 8 + i, "station", s.optString("id")));
        }
    }

    /* ---------- dibujos ---------- */
    static String fmt(long ms) { long s = Math.max(0, ms / 1000); long h = s / 3600, m = (s % 3600) / 60, x = s % 60; return (h > 0 ? h + ":" + (m < 10 ? "0" : "") : "") + m + ":" + (x < 10 ? "0" : "") + x; }

    static Bitmap b64(String s) {
        try { int k = s.indexOf(','); byte[] b = Base64.decode(k >= 0 ? s.substring(k + 1) : s, Base64.DEFAULT); return BitmapFactory.decodeByteArray(b, 0, b.length); }
        catch (Throwable e) { return null; }
    }

    static Bitmap scale(Bitmap b, int max) {
        int m = Math.max(b.getWidth(), b.getHeight()); if (m <= max) return b;
        float k = (float) max / m;
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
    }

    /** portada cuadrada con esquinas redondeadas (centerCrop) */
    static Bitmap round(Bitmap src, int size, int r) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        BitmapShader sh = new BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        float k = Math.max((float) size / src.getWidth(), (float) size / src.getHeight());
        Matrix mx = new Matrix(); mx.setScale(k, k); mx.postTranslate((size - src.getWidth() * k) / 2f, (size - src.getHeight() * k) / 2f);
        sh.setLocalMatrix(mx); p.setShader(sh);
        cv.drawRoundRect(new RectF(0, 0, size, size), r, r, p);
        return out;
    }

    /** sin portada: degradado del skin con una nota o una radio */
    static Bitmap placeholder(int[] col, int size, int r, boolean radio) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, size, size, (col[1] & 0x00FFFFFF) | 0xCC000000, (col[2] & 0x00FFFFFF) | 0xCC000000, Shader.TileMode.CLAMP));
        cv.drawRoundRect(new RectF(0, 0, size, size), r, r, p);
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG); t.setTextSize(size * 0.46f); t.setTextAlign(Paint.Align.CENTER);
        cv.drawText(radio ? "📻" : "🎵", size / 2f, size / 2f - (t.descent() + t.ascent()) / 2f, t);
        return out;
    }

    /** barra de tiempo neón del color del skin */
    static Bitmap bar(int[] col, boolean light, float f) {
        int w = 600, h = 12; f = Math.max(0, Math.min(1, f));
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(light ? 0x22000000 : 0x33FFFFFF);
        cv.drawRoundRect(new RectF(0, 0, w, h), h / 2f, h / 2f, p);
        if (f > 0) {
            p.setShader(new LinearGradient(0, 0, w, 0, col[1], col[2], Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(0, 0, Math.max(h, w * f), h), h / 2f, h / 2f, p);
        }
        return out;
    }

    /** cuadrito de una emisora (con brillo si es la que suena) */
    /** V51: emisora conectándose (1–3 s): borde punteado del color del skin */
    static Bitmap tileDashed(int fill, int stroke) {
        int s = 120, r = 30;
        Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(fill);
        cv.drawRoundRect(new RectF(8, 8, s - 8, s - 8), r - 4, r - 4, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(6); p.setColor(stroke);
        p.setPathEffect(new android.graphics.DashPathEffect(new float[]{14, 9}, 0));
        cv.drawRoundRect(new RectF(9, 9, s - 9, s - 9), r - 4, r - 4, p);
        return out;
    }

    static Bitmap tile(int fill, int stroke, boolean glow) {
        int s = 120, r = 30;
        Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (glow) {
            Paint g = new Paint(Paint.ANTI_ALIAS_FLAG); g.setStyle(Paint.Style.STROKE); g.setStrokeWidth(10);
            g.setColor((stroke & 0x00FFFFFF) | 0x55000000);
            cv.drawRoundRect(new RectF(5, 5, s - 5, s - 5), r, r, g);
        }
        p.setColor(fill);
        cv.drawRoundRect(new RectF(8, 8, s - 8, s - 8), r - 4, r - 4, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(glow ? 6 : 3); p.setColor(stroke);
        cv.drawRoundRect(new RectF(9, 9, s - 9, s - 9), r - 4, r - 4, p);
        return out;
    }
}
