package com.prometeo.music;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RemoteViews;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * v47: 🎨 "Color del widget". Sale al agregar el widget y con mantener presionado → ⚙️ Configurar.
 * Igual que la app (de fábrica) o uno de los 7 skins, y el fondo: oscuro, transparente o claro.
 */
public class WidgetConfig extends Activity {
    private int wid = AppWidgetManager.INVALID_APPWIDGET_ID, type;
    private String skin, bg;
    private FrameLayout preview;
    private LinearLayout opts, bgs;
    private JSONObject d;

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }

    private String tr(String k) {
        String l = d.optString("lang", java.util.Locale.getDefault().getLanguage());
        int i = "en".equals(l) ? 1 : "pt".equals(l) ? 2 : "fr".equals(l) ? 3 : 0;
        String[] v;
        switch (k) {
            case "title": v = new String[]{"🎨 Color del widget", "🎨 Widget color", "🎨 Cor do widget", "🎨 Couleur du widget"}; break;
            case "sub": v = new String[]{"Para cambiarlo después: mantén presionado el widget → ⚙️ Configurar.", "To change it later: press and hold the widget → ⚙️ Settings.", "Para mudar depois: segure o widget → ⚙️ Configurar.", "Pour le changer plus tard : appuyez longuement sur le widget → ⚙️ Configurer."}; break;
            case "app": v = new String[]{"Igual que la app", "Same as the app", "Igual ao app", "Comme l'app"}; break;
            case "bgT": v = new String[]{"Fondo", "Background", "Fundo", "Fond"}; break;
            case "dark": v = new String[]{"Oscuro", "Dark", "Escuro", "Sombre"}; break;
            case "clear": v = new String[]{"Transparente", "Transparent", "Transparente", "Transparent"}; break;
            case "light": v = new String[]{"Claro", "Light", "Claro", "Clair"}; break;
            case "done": v = new String[]{"✓ Listo", "✓ Done", "✓ Pronto", "✓ OK"}; break;
            case "note": v = new String[]{"«Igual que la app» cambia de color cuando cambias el skin en Prometeo. Si eliges otro, el widget se queda con ese.", "“Same as the app” changes when you change the skin in Prometeo. If you pick another one, the widget keeps it.", "«Igual ao app» muda quando você troca o skin no Prometeo. Se escolher outro, o widget fica com ele.", "« Comme l'app » change quand vous changez le skin dans Prometeo. Si vous en choisissez un autre, le widget le garde."}; break;
            case "neon": v = new String[]{"Neón", "Neon", "Neon", "Néon"}; break;
            case "fuego": v = new String[]{"Fuego", "Fire", "Fogo", "Feu"}; break;
            case "pink": v = new String[]{"Pink", "Pink", "Pink", "Pink"}; break;
            case "amatista": v = new String[]{"Amatista", "Amethyst", "Ametista", "Améthyste"}; break;
            case "esmeralda": v = new String[]{"Esmeralda", "Emerald", "Esmeralda", "Émeraude"}; break;
            case "claro": v = new String[]{"Claro", "Light", "Claro", "Clair"}; break;
            case "bn": v = new String[]{"Blanco y negro", "Black & white", "Preto e branco", "Noir et blanc"}; break;
            default: return k;
        }
        return v[i];
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Bundle x = getIntent() == null ? null : getIntent().getExtras();
        if (x != null) wid = x.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        setResult(RESULT_CANCELED, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid));
        if (wid == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return; }
        d = PrometeoWidgets.data(this);
        type = PrometeoWidgets.typeOf(this, wid);
        skin = PrometeoWidgets.skinOf(this, wid);
        bg = PrometeoWidgets.bgOf(this, wid);
        int acc = PrometeoWidgets.colors(d.optString("skin", "neon"))[0];

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF121212);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(26), dp(20), dp(24));
        sv.addView(root);

        TextView t = text(tr("title"), 22, Color.WHITE, true); root.addView(t);
        TextView s = text(tr("sub"), 13.5f, 0xFF9AA0A6, false); s.setPadding(0, dp(4), 0, dp(14)); root.addView(s);

        preview = new FrameLayout(this);
        GradientDrawable pb = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF2C3E5C, 0xFF1A2238});
        pb.setCornerRadius(dp(22)); preview.setBackground(pb);
        preview.setPadding(dp(14), dp(14), dp(14), dp(14));
        root.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(type == PrometeoWidgets.RADIOS ? 250 : type == PrometeoWidgets.BIG ? 200 : 104)));

        opts = new LinearLayout(this); opts.setOrientation(LinearLayout.VERTICAL); opts.setPadding(0, dp(16), 0, 0);
        root.addView(opts);

        TextView bt = text(tr("bgT"), 14, 0xFFCCCCCC, false); bt.setPadding(dp(2), dp(16), 0, dp(8)); root.addView(bt);
        bgs = new LinearLayout(this); bgs.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable bgb = new GradientDrawable(); bgb.setColor(0xFF1F1F1F); bgb.setCornerRadius(dp(14)); bgs.setBackground(bgb);
        root.addView(bgs, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        TextView nt = text(tr("note"), 12.5f, 0xFF8A8F96, false); nt.setPadding(dp(2), dp(14), 0, dp(4)); root.addView(nt);

        Button ok = new Button(this); ok.setText(tr("done")); ok.setAllCaps(false);
        ok.setTextSize(17); ok.setTypeface(Typeface.DEFAULT_BOLD); ok.setTextColor(acc == 0xFF0077B6 ? Color.WHITE : Color.BLACK);
        GradientDrawable okb = new GradientDrawable(); okb.setColor(acc); okb.setCornerRadius(dp(28)); ok.setBackground(okb);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)); olp.topMargin = dp(14);
        root.addView(ok, olp);
        ok.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            PrometeoWidgets.setStyle(WidgetConfig.this, wid, skin, bg);
            PrometeoWidgets.render(WidgetConfig.this, AppWidgetManager.getInstance(WidgetConfig.this), wid, type);
            setResult(RESULT_OK, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid));
            finish();
        } });
        setContentView(sv);
        paint();
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this); t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void paint() {
        /* vista previa: el mismo widget de verdad con los colores elegidos */
        preview.removeAllViews();
        try {
            RemoteViews rv = PrometeoWidgets.build(this, wid, type, skin, bg);
            View v = rv.apply(this, preview);
            preview.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Exception ignored) { }

        opts.removeAllViews();
        String[] keys = {"app", "neon", "fuego", "pink", "amatista", "esmeralda", "claro", "bn"};
        int sel = PrometeoWidgets.colors(d.optString("skin", "neon"))[0];
        LinearLayout row = null;
        for (int i = 0; i < keys.length; i++) {
            if (i % 2 == 0) { row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); opts.addView(row); }
            final String k = keys[i];
            LinearLayout b = new LinearLayout(this); b.setOrientation(LinearLayout.HORIZONTAL); b.setGravity(Gravity.CENTER_VERTICAL);
            b.setPadding(dp(14), 0, dp(10), 0);
            GradientDrawable bd = new GradientDrawable(); bd.setColor(0xFF1F1F1F); bd.setCornerRadius(dp(16));
            if (k.equals(skin)) bd.setStroke(dp(2), sel);
            b.setBackground(bd);
            View dot = new View(this);
            GradientDrawable dd;
            if ("app".equals(k)) dd = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF00E5FF, 0xFFFF4FD8});
            else { int[] c = PrometeoWidgets.colors(k); dd = new GradientDrawable(); dd.setColor(c[0]); }
            dd.setShape(GradientDrawable.OVAL); dd.setStroke(dp(1), 0x33FFFFFF); dot.setBackground(dd);
            b.addView(dot, new LinearLayout.LayoutParams(dp(26), dp(26)));
            TextView tx = text(tr(k), 15, Color.WHITE, k.equals(skin)); tx.setPadding(dp(10), 0, 0, 0); tx.setSingleLine(true);
            b.addView(tx);
            b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { skin = k; paint(); } });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
            lp.setMargins(i % 2 == 0 ? 0 : dp(5), dp(5), i % 2 == 0 ? dp(5) : 0, dp(5));
            row.addView(b, lp);
        }

        bgs.removeAllViews();
        for (final String k : new String[]{"dark", "clear", "light"}) {
            TextView b = text(tr(k), 15, k.equals(bg) ? Color.BLACK : 0xFFDDDDDD, k.equals(bg));
            b.setGravity(Gravity.CENTER);
            if (k.equals(bg)) { GradientDrawable g = new GradientDrawable(); g.setColor(sel); g.setCornerRadius(dp(14)); b.setBackground(g); if (sel == 0xFF0077B6) b.setTextColor(Color.WHITE); }
            b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { bg = k; paint(); } });
            bgs.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
    }
}
