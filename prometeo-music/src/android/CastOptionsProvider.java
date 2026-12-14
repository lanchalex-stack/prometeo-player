package com.prometeo.music;

import android.content.Context;

import com.google.android.gms.cast.framework.CastOptions;
import com.google.android.gms.cast.framework.OptionsProvider;
import com.google.android.gms.cast.framework.SessionProvider;
import com.google.android.gms.cast.framework.media.CastMediaOptions;

import java.util.List;

/**
 * Configuración de Chromecast (Google Cast).
 * V51: usa el RECEPTOR PROPIO de Prometeo (Custom Receiver, página docs/receptor/ en GitHub Pages): lo que se ve en el TV
 * lo dibuja Prometeo (marca, portada, barra cian, «Siguiente», «● EN VIVO» en el idioma del teléfono). Si un TV no lo
 * acepta, CastHelper usa el estilo de la V50 (730DF20B) y, si tampoco, el reproductor normal de Google.
 * El TV solo baja la página e imágenes de GitHub Pages; no hay servidores de Prometeo de por medio.
 * La notificación y los controles de la pantalla de bloqueo los pone Prometeo (no el SDK), para no duplicarlos.
 */
public class CastOptionsProvider implements OptionsProvider {
    /** V51 · receptor propio de Prometeo (Custom Receiver, cuenta lanchalex@gmail.com). */
    static final String RECEPTOR_PROPIO = "605583FA";
    /** V50 · receptor de Google con el estilo de Prometeo (Styled Media Receiver). Queda de respaldo. */
    static final String RECEPTOR_PROMETEO = "730DF20B";

    @Override
    public CastOptions getCastOptions(Context context) {
        CastMediaOptions media = new CastMediaOptions.Builder()
                .setNotificationOptions(null)
                .setMediaSessionEnabled(false)
                .build();
        return new CastOptions.Builder()
                .setReceiverApplicationId(RECEPTOR_PROPIO)
                .setStopReceiverApplicationWhenEndingSession(true)
                .setCastMediaOptions(media)
                .build();
    }

    @Override
    public List<SessionProvider> getAdditionalSessionProviders(Context context) {
        return null;
    }
}
