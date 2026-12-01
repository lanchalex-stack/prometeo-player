package com.prometeo.music;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.SeekBar;

import org.json.JSONObject;

/**
 * v46: barra de tiempo del video "neón": delgada, con degradado del color del skin a un segundo color,
 * y bolita blanca con brillo del color del skin. Los colores los manda la página: bar = {a:'#00e5ff', b:'#ff4fd8'}.
 */
final class NeonBar {
    private NeonBar() { }

    static int[] colors(JSONObject bar) {
        int a = 0xFF00E5FF, b = 0xFFFF4FD8;
        if (bar != null) {
            try { a = Color.parseColor(bar.optString("a", "#00e5ff")); } catch (Exception ignored) { }
            try { b = Color.parseColor(bar.optString("b", "#ff4fd8")); } catch (Exception ignored) { }
        }
        return new int[]{a, b};
    }

    private static int dp(Context c, float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics())); }

    static void style(Context c, SeekBar seek, int a, int b) {
        int h = dp(c, 4);
        GradientDrawable track = new GradientDrawable(); track.setColor(0x33FFFFFF); track.setCornerRadius(h);
        GradientDrawable buf = new GradientDrawable(); buf.setColor(0x59FFFFFF); buf.setCornerRadius(h);
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{a, b}); fill.setCornerRadius(h);
        Drawable[] layers = {track, new ClipDrawable(buf, Gravity.START, ClipDrawable.HORIZONTAL), new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)};
        LayerDrawable ld = new LayerDrawable(layers);
        ld.setId(0, android.R.id.background); ld.setId(1, android.R.id.secondaryProgress); ld.setId(2, android.R.id.progress);
        for (int i = 0; i < 3; i++) { ld.setLayerHeight(i, h); ld.setLayerGravity(i, Gravity.CENTER_VERTICAL | Gravity.FILL_HORIZONTAL); }
        seek.setProgressDrawable(ld);
        seek.setProgressTintList(null); seek.setProgressBackgroundTintList(null); seek.setSecondaryProgressTintList(null);
        /* bolita blanca con aro del color del skin (el "brillo") */
        GradientDrawable thumb = new GradientDrawable(); thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.WHITE); thumb.setStroke(dp(c, 4), (a & 0x00FFFFFF) | 0x99000000);
        thumb.setSize(dp(c, 20), dp(c, 20));
        seek.setThumb(thumb); seek.setThumbTintList(null);
        seek.setSplitTrack(false);
    }
}
