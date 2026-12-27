# Avisos de terceros · Third-party notices

**Prometeo Player V44** © 2026 Lanchalex. Todos los derechos reservados ([LICENSE](LICENSE)).

Prometeo Player incluye el software de código abierto que se lista abajo. Cada componente conserva su propia licencia. **Todos usan la Apache License, Version 2.0**, cuyo texto completo está en [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt) y en https://www.apache.org/licenses/LICENSE-2.0.

*Prometeo Player includes the open source software listed below. Each component keeps its own license. All of them use the Apache License, Version 2.0 (full text in [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt)).*

La lista sale del reporte de Gradle `:app:dependencies` (`releaseRuntimeClasspath`) de la compilación (V41, más los módulos de Media3 que se agregaron en la V43): son exactamente las librerías que van dentro del APK.

---

## Apache Cordova (cordova-android 15.1.0)

- **Autor:** The Apache Software Foundation
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/apache/cordova-android
- **Uso en Prometeo:** convierte Prometeo en app de Android (CordovaLib y `cordova.js`).

Aviso NOTICE de Apache Cordova:

```
Apache Cordova
Copyright 2015-2020 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
```

## AndroidX Media3 (ExoPlayer)

- **Autor:** The Android Open Source Project
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/androidx/media

| Librería | Versión |
|---|---|
| `androidx.media3:media3-common` | 1.9.4 |
| `androidx.media3:media3-container` | 1.9.4 |
| `androidx.media3:media3-database` | 1.9.4 |
| `androidx.media3:media3-datasource` | 1.9.4 |
| `androidx.media3:media3-decoder` | 1.9.4 |
| `androidx.media3:media3-exoplayer-dash` | 1.9.4 |
| `androidx.media3:media3-exoplayer-hls` | 1.9.4 |
| `androidx.media3:media3-exoplayer-rtsp` | 1.9.4 |
| `androidx.media3:media3-transformer` | 1.9.4 |
| `androidx.media3:media3-exoplayer` | 1.9.4 |
| `androidx.media3:media3-extractor` | 1.9.4 |
| `androidx.media3:media3-ui` | 1.9.4 |

## AndroidX

- **Autor:** The Android Open Source Project
- **Licencia:** Apache License 2.0
- **Código fuente:** https://android.googlesource.com/platform/frameworks/support

| Librería | Versión |
|---|---|
| `androidx.activity:activity` | 1.8.0 |
| `androidx.annotation:annotation-experimental` | 1.4.1 |
| `androidx.annotation:annotation-jvm` | 1.8.1 |
| `androidx.annotation:annotation` | 1.8.1 |
| `androidx.appcompat:appcompat-resources` | 1.7.1 |
| `androidx.appcompat:appcompat` | 1.7.1 |
| `androidx.arch.core:core-common` | 2.2.0 |
| `androidx.arch.core:core-runtime` | 2.2.0 |
| `androidx.collection:collection` | 1.2.0 |
| `androidx.concurrent:concurrent-futures` | 1.1.0 |
| `androidx.core:core-ktx` | 1.13.0 |
| `androidx.core:core-splashscreen` | 1.0.1 |
| `androidx.core:core` | 1.13.0 |
| `androidx.cursoradapter:cursoradapter` | 1.0.0 |
| `androidx.customview:customview-poolingcontainer` | 1.0.0 |
| `androidx.customview:customview` | 1.0.0 |
| `androidx.drawerlayout:drawerlayout` | 1.0.0 |
| `androidx.emoji2:emoji2-views-helper` | 1.3.0 |
| `androidx.emoji2:emoji2` | 1.3.0 |
| `androidx.exifinterface:exifinterface` | 1.3.6 |
| `androidx.fragment:fragment` | 1.5.4 |
| `androidx.interpolator:interpolator` | 1.0.0 |
| `androidx.lifecycle:lifecycle-common` | 2.6.2 |
| `androidx.lifecycle:lifecycle-livedata-core` | 2.6.2 |
| `androidx.lifecycle:lifecycle-livedata` | 2.6.2 |
| `androidx.lifecycle:lifecycle-process` | 2.6.2 |
| `androidx.lifecycle:lifecycle-runtime` | 2.6.2 |
| `androidx.lifecycle:lifecycle-viewmodel-savedstate` | 2.6.2 |
| `androidx.lifecycle:lifecycle-viewmodel` | 2.6.2 |
| `androidx.loader:loader` | 1.0.0 |
| `androidx.profileinstaller:profileinstaller` | 1.3.1 |
| `androidx.recyclerview:recyclerview` | 1.3.0 |
| `androidx.resourceinspection:resourceinspection-annotation` | 1.0.1 |
| `androidx.savedstate:savedstate` | 1.2.1 |
| `androidx.startup:startup-runtime` | 1.1.1 |
| `androidx.tracing:tracing` | 1.0.0 |
| `androidx.vectordrawable:vectordrawable-animated` | 1.1.0 |
| `androidx.vectordrawable:vectordrawable` | 1.1.0 |
| `androidx.versionedparcelable:versionedparcelable` | 1.1.1 |
| `androidx.viewpager:viewpager` | 1.0.0 |
| `androidx.webkit:webkit` | 1.14.0 |

## Google Cast SDK (Chromecast)

- **Componente:** `com.google.android.gms:play-services-cast-framework:22.1.0` (y sus dependencias de Google Play services)
- **Autor:** © Google LLC
- **Licencia:** Android Software Development Kit License Agreement — https://developer.android.com/studio/terms (gratuita; **no** es de código abierto)
- **Uso en Prometeo:** botón 📡 para transmitir música, radio y TV a un Chromecast o televisor/bocina con Chromecast incorporado, en la misma red Wi-Fi. Solo se activa cuando el usuario toca 📡. En el televisor se usa el reproductor estándar de Google (Default Media Receiver); Prometeo no tiene servidores propios.
- **Servicio:** al transmitir, el televisor descarga la radio o el canal directamente de su dirección; la música del teléfono se la pasa Prometeo por la red Wi-Fi local, con una dirección temporal que cambia en cada conexión.
- Chromecast, Google Cast y Google TV son marcas de Google LLC.

## AndroidX MediaRouter

- **Componente:** `androidx.mediarouter:mediarouter:1.7.0` — © The Android Open Source Project — Apache License 2.0 (`LICENSES/Apache-2.0.txt`). Busca los aparatos con Chromecast en tu Wi-Fi.

## Guava

- **Autor:** The Guava Authors
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/google/guava

| Librería | Versión |
|---|---|
| `com.google.guava:failureaccess` | 1.0.2 |
| `com.google.guava:guava` | 33.3.1-android |

## Kotlin Standard Library

- **Autor:** JetBrains s.r.o. and Kotlin Programming Language contributors
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/JetBrains/kotlin

| Librería | Versión |
|---|---|
| `org.jetbrains.kotlin:kotlin-stdlib-common` | 2.1.21 |
| `org.jetbrains.kotlin:kotlin-stdlib-jdk7` | 2.1.21 |
| `org.jetbrains.kotlin:kotlin-stdlib-jdk8` | 2.1.21 |
| `org.jetbrains.kotlin:kotlin-stdlib` | 2.1.21 |

## kotlinx.coroutines

- **Autor:** JetBrains s.r.o. and Kotlin Programming Language contributors
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/Kotlin/kotlinx.coroutines

| Librería | Versión |
|---|---|
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.6.4 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.6.4 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` | 1.6.4 |

## JetBrains Java Annotations

- **Autor:** JetBrains s.r.o.
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/JetBrains/java-annotations

| Librería | Versión |
|---|---|
| `org.jetbrains:annotations` | 13.0 |

## JSpecify

- **Autor:** The JSpecify Authors
- **Licencia:** Apache License 2.0
- **Código fuente:** https://github.com/jspecify/jspecify

| Librería | Versión |
|---|---|
| `org.jspecify:jspecify` | 1.0.0 |

---

## Servicios externos · External services

Estos servicios **no van dentro del APK**. Prometeo solo se conecta a ellos cuando el usuario lo pide.

### Radio Browser (radio-browser.info)

- **Qué es:** directorio comunitario, libre y gratuito de emisoras de radio por internet.
- **Uso en Prometeo:** la pestaña "🔍 Buscar" de *Agregar emisora* envía solo el texto que escribió el usuario y muestra los resultados. Prometeo no envía qué emisoras escucha cada persona.
- **Condiciones:** el proyecto permite usar su API en software gratuito y no gratuito (comercial). Prometeo se identifica como `PrometeoPlayer/41` y busca sus servidores por DNS, como pide el proyecto.
- **Sitio:** https://www.radio-browser.info · **API:** https://api.radio-browser.info · **Código:** https://github.com/segler-alex/radiobrowser-api

### Emisoras, canales y proveedores de transmisión

Las emisoras, los canales de TV y las listas M3U los agrega cada usuario. Prometeo no trae ni recomienda contenido. Cuando reconoce un link de StreamTheWorld (Triton Digital), StreamGuys o Zeno.fm, usa su link público y permanente de transmisión; nunca genera ni falsifica tokens de acceso. Esas marcas pertenecen a sus dueños.

## Funciones de Android usadas · Android platform features

- **BiometricPrompt / KeyguardManager** (sistema Android): pedir huella, PIN o patrón para los audios privados. Es parte de Android, no una librería adicional.

---

## Contenido propio de Prometeo · Original content

- **Código, diseño y textos** (`www/index.html`, `docs/index.html`, plugin `prometeo-music`): Lanchalex. Desarrollado con asistencia de **Meta AI** y **Claude (Anthropic)**.
- **Ícono** (`res/icon/android/`): imagen generada con **Meta AI** por Lanchalex.

## Marcas · Trademarks

Prometeo Player es un proyecto independiente. No está afiliado ni respaldado por Google, The Apache Software Foundation, JetBrains, Meta, Anthropic ni Radio Browser. Android es una marca de Google LLC. "Apache", "Apache Cordova" y el logo de la pluma son marcas de The Apache Software Foundation. Kotlin es una marca de JetBrains s.r.o. Los demás nombres son marcas de sus respectivos dueños.


## jump3r (versión en Java de LAME 3.98.4) — GNU LGPL 2.1 o posterior

Prometeo usa jump3r para guardar como **MP3** el audio que se extrae de un video (V44).

- Autores: Ken Händel (port a Java) y los autores de LAME (http://lame.sourceforge.net).
- Licencia: GNU Lesser General Public License, versión 2.1 o posterior. El texto completo está en
  `prometeo-music/src/android/lame/COPYING_jump3r.txt`.
- El código se usa **sin cambios**, solo se movió al paquete `com.prometeo.lame` (carpetas `mp3/` y `mpg/`).
  Se quitó la clase `lowlevel/LameEncoder` (usa `javax.sound`, que no existe en Android) y en su lugar
  Prometeo usa su propia envoltura `Mp3Enc.java`.
- Código fuente tomado del proyecto lamejs (https://github.com/zhuker/lamejs, carpeta `src/main/java`).
- El código fuente completo de jump3r va publicado junto con el de Prometeo en este repositorio, para que
  cualquiera pueda modificarlo o reemplazarlo como permite la LGPL.

## FFmpeg n7.1 — GNU LGPL 3.0 o posterior (V52)

Prometeo usa FFmpeg para **convertir solo el sonido** de algunos canales de TV (por ejemplo AAC-LATM o MP2) a AAC cuando se
mandan al Chromecast, que no entiende ese sonido. El video pasa tal cual. Todo ocurre en el teléfono.

- Autores: los desarrolladores de FFmpeg (https://ffmpeg.org).
- Armado solo con partes LGPL: `--enable-version3 --disable-gpl --disable-nonfree`, como librerías compartidas
  (`libavcodec`, `libavformat`, `libavutil`, `libavfilter`, `libswresample`) + el programa `ffmpeg` (`libffmpegexec.so`).
  La persona puede reemplazarlas por otras compiladas por ella, como permite la LGPL.
- Licencia: GNU Lesser General Public License 3.0 o posterior (`LICENSES/LGPL-3.0.txt`, que se apoya en `LICENSES/GPL-3.0.txt`).
- Receta exacta con la que se arma (código fuente oficial de FFmpeg n7.1 sin cambios): `ffmpeg/armar_ffmpeg.sh` y
  `ffmpeg/ffmpeg_github_actions.yml` en este repositorio.

## Mbed TLS 3.6.2 — Apache License 2.0 (V52)

FFmpeg usa Mbed TLS para abrir canales por `https://`. © The Mbed TLS Contributors. Licencia: `LICENSES/Apache-2.0.txt`.
