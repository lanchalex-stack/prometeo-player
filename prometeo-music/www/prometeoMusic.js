var exec = require('cordova/exec');

/* v48e3: 🩺 «función:línea ← la que la llamó» (hasta 3), para saber quién mandó cada ▶/⏸ o texto de la radio */
function who() {
    var L = String(new Error().stack || '').split('\n'), out = [];
    for (var i = 3; i < L.length && out.length < 3; i++) {
        var m = L[i].match(/at (?:async )?([^\s(]+) \(.*:(\d+):\d+\)/) || L[i].match(/at .*:(\d+):\d+/);
        if (!m) continue;
        out.push(m.length > 2 ? m[1].replace(/^Object\./, '') + ':' + m[2] : '(sin nombre):' + m[1]);
    }
    return out.join(' ← ');
}

function call(action) {
    return new Promise(function (ok, fail) {
        exec(ok, fail, 'PrometeoMusic', action, []);
    });
}

module.exports = {
    /** true si ya tiene permiso de leer la música */
    hasPermission: function () { return call('hasPermission').then(function (r) { return r === 1; }); },
    /** muestra la ventana de permiso de Android; true si el usuario aceptó */
    requestPermission: function () { return call('requestPermission').then(function (r) { return r === 1; }); },
    /** lista de canciones: [{id,name,title,artist,duration,size,mime,folder,rec,vol,date}] */
    scan: function () { return call('scan'); },
    /** dirección para reproducir una canción sin copiarla */
    url: function (id) { return '/__prometeo_music__/' + id; },
    /** lo que muestra el carro por Bluetooth: {title, artist, album, duration(ms), art(base64 JPEG)} */
    nowPlaying: function (info) {
        info = info || {};
        if (info.kind === 'radio') { try { info._src = who(); } catch (e) { } }   /* v48e3: 🩺 quién la mandó */
        return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'nowPlaying', [info]); });
    },
    /** play/pausa y posición actual (ms) para el carro; kind 'music' protege la música en segundo plano */
    playState: function (playing, posMs, kind) {
        var src = ''; if (kind === 'radio') { try { src = who(); } catch (e) { } }   /* v48e3: 🩺 quién la mandó */
        return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'playState', [!!playing, Math.round(posMs || 0), kind || '', src]); });
    },
    /* ---- Radio con ExoPlayer ---- */
    /** eventos de la radio: fn({type:'state', value:'connecting'|'online'|'paused'} | {type:'title', value} | {type:'error', value}) */
    onRadio: function (fn) {
        exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'radioEvents', []);
    },
    /** mode 'tv' = canal de TV en solo audio (sin video, calidad más baja) */
    radioPlay: function (url, name, mode) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'radioPlay', [url, name || '', mode || '']); }); },
    radioPause: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'radioPause', []); }); },
    gifMake: function (o, onProg) { return new Promise(function (ok, fail) { exec(function (j) { if (j && j.type === 'progress') { if (onProg) onProg(j.p); } else if (j && j.type === 'done') ok(j); else fail(j && j.type === 'cancel' ? 'cancel' : (j && j.msg) || 'error'); }, fail, 'PrometeoMusic', 'gifMake', [o || {}]); }); },
    gifCancel: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'gifCancel', []); }); },
    wavePeaks: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'wavePeaks', [o || {}]); }); },
    onOpen: function (fn) { exec(function (o) { if (o && fn) fn(o); }, function () {}, 'PrometeoMusic', 'openEvents', []); },
    openCopySong: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'openCopySong', [o]); }); },
    lyricDownloads: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'lyricDownloads', []); }); },
    jfProbe: function (url) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfProbe', [url]); }); },
    jfQuick: function (id, url, op, secret) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfQuick', [id, url, op, secret || '']); }); },
    jfLogin: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfLogin', [o]); }); },
    jfPlay: function (id, item, maxH, live, cast) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfPlay', [id, item, maxH || 0, !!live, !!cast]); }); },
    jfDlInfo: function (id, item) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfDlInfo', [id, item]); }); },
    jfDl: function (id, item, name, ext, onProg) { return new Promise(function (ok, fail) { exec(function (r) { if (r && r.p) { if (onProg) onProg(r); } else ok(r); }, fail, 'PrometeoMusic', 'jfDl', [id, item, name, ext]); }); },
    jfDlStop: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfDlStop', []); }); },
    jfUrl: function (id, path) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'jfUrl', [id, path]); }); },
    clipRead: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'clipRead', []); }); },
    srvProbe: function (url) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvProbe', [url]); }); },
    srvMode: function (id) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvMode', [id]); }); },
    recStart: function (url, name) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'recStart', [url, name || '']); }); },
    recStop: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'recStop', []); }); },
    recState: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'recState', []); }); },
    radioStop: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'radioStop', []); }); },
    /* ---- TV / IPTV ---- */
    /** abre el canal a pantalla completa con ExoPlayer */
    /** opts (opcional): {list:[{n,u,g,f}], i, s:{textos}, aspect, quality} para cambiar de canal dentro del reproductor */
    playVideo: function (url, title, errorText, opts) {
        return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'playVideo', [url, title || '', errorText || '', opts || null]); });
    },
    /* ---- Chromecast ---- */
    castAvailable: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castAvailable', []); }); },
    castScan: function (on) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castScan', [on !== false]); }); },
    castConnect: function (id, lang, sim) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castConnect', [id, lang || '', !!sim]); }); },
    /* V51: mensaje al receptor propio (p. ej. «Siguiente: …» al día) */
    /* V51: ⭐ pendientes del widget */
    widgetFavs: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'widgetFavs', []); }); },
    castMsg: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castMsg', [o]); }); },
    castDisconnect: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castDisconnect', []); }); },
    /** o = {kind:'music'|'radio'|'tv', url | mid+ext+mime, title, artist, pos, dur} */
    castLoad: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castLoad', [o]); }); },
    /** 'play' | 'pause' | 'toggle' | 'stop' | 'seek' (ms) */
    castCmd: function (c, ms) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castCmd', [c, Math.round(ms || 0)]); }); },
    /** avisos: {type:'cast', state, device} | {type:'castRoutes', list} | {type:'castStatus', state, idle, pos, dur, kind} */
    onCast: function (fn) { exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'castEvents', []); },
    /** guarda un archivo de texto en Descargas/Prometeo; devuelve la ruta */
    /* Copias de seguridad en Descargas/Prometeo. overwrite=true reescribe la copia automática */
    saveDownload: function (name, text, overwrite) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'saveDownload', [name, text, !!overwrite]); }); },
    listDownloads: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'listDownloads', []); }); },
    readDownload: function (id) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'readDownload', [id]); }); },
    deleteDownload: function (id) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'deleteDownload', [id]); }); },
    /* Ecualizador de la radio y la TV: {on, bands:[5 dB], bass:0..100, virt:0..100} */
    audioFx: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'audioFx', [o]); }); },
    /** TV en pequeño dentro de la app: rect = {x, y, w, h, vw} del recuadro en la página */
    tvInline: function (url, rect) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'tvInline', [url, rect]); }); },
    /** mueve u oculta ({show:false}) el recuadro del TV pequeño */
    tvInlineRect: function (rect) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'tvInlineRect', [rect]); }); },
    /** 'play' | 'pause' | 'toggle' */
    tvInlineCmd: function (cmd) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'tvInlineCmd', [cmd]); }); },
    tvClose: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'tvClose', []); }); },
    /** avisos del reproductor de TV: fn({type:'fav'|'watch'|'audio'|'settings'|'closed', ...}) */
    onTv: function (fn) {
        exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'tvEvents', []);
    },
    /** descarga el texto de una lista M3U */
    fetchText: function (url) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'fetchText', [url]); }); },
    /* ---- Agregar emisora fácil ---- */
    /** lee una página (o JSON) del link que el usuario pegó: {type:'text'|'audio', url, ctype, text} */
    fetchPage: function (url, asBrowser) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'fetchPage', [url, asBrowser !== false]); }); },
    /** servidores de Radio Browser (buscados por DNS, como pide el proyecto) */
    rbServers: function () { return call('rbServers'); },
    /* ---- Audios privados ---- */
    /** true si el teléfono tiene bloqueo de pantalla (huella, PIN, patrón o contraseña) */
    lockStatus: function () { return call('lockStatus').then(function (r) { return r === 1; }); },
    /** pide la huella, el PIN o el patrón del teléfono; se cumple si es correcto, falla con 'cancel' | 'nolock' | 'fail' */
    authenticate: function (title, subtitle) {
        return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'authenticate', [title || '', subtitle || '']); });
    },
    /** abre los ajustes de seguridad de Android para poner un bloqueo de pantalla */
    openLockSettings: function () { return call('openLockSettings'); },
    /* ---- v42: Agregar música, memorias (SD / USB) y ordenar ---- */
    /** memorias del teléfono: [{name, label, removable, primary, mounted, free, total, indexed, songs}] */
    volumes: function () { return call('volumes'); },
    /** v46: el video suena dentro del editor. c = open {mid|uri, at, rect} · rect {x,y,w,h,vw,show} · cmd {c, a, b} · close.
     *  Los avisos llegan por onTv como {type:'edprev', state:'pos'|'playing'|'paused'|'full'|'error', ms, playing} */
    edPrev: function (c, o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'edPrev', [c, o || {}]); }); },
    /** v45d: {name, code, target, sdk, release} de la app instalada */
    appInfo: function () { return call('appInfo'); },
    /** v48e: bytes que ocupa cada carpeta interna de Prometeo {nombre: bytes} (🩺 Diagnóstico › Espacio) */
    spaceInfo: function () { return call('spaceInfo'); },
    /** v48e: ☁️ Mi servidor. srvSave({id,url,user,pass}) guarda (la clave cifrada en el teléfono; vacía = no cambiarla) */
    srvSave: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvSave', [o || {}]); }); },
    srvDelete: function (id) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvDelete', [id]); }); },
    diagRadio: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'diagRadio', []); }); },
    diagLog: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'diagLog', []); }); },
    /** V51a-2 🐞: color de fondo del skin para la parte nativa (nunca blanco al volver) */
    /** V51b-2: mandar Prometeo atrás sin cerrarlo (botón Atrás en «Ahora») */
    toBack: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'toBack', []); }); },
    setBg: function (c) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'setBg', [String(c || '')]); }); },
    netNow: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'netNow', []); }); },
    diagNote: function (t) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'diagNote', [String(t || '')]); }); },
    srvHas: function (id) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvHas', [id]); }); },
    /** dirección local que reenvía a TU servidor: endpoint = 'getAlbumList2?type=newest' */
    srvUrl: function (id, endpoint) { var b = btoa(unescape(encodeURIComponent(endpoint))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); return '/__prometeo_srv__/' + id + '/' + b; },
    /** v45c: true si el archivo de la canción {mid, uri} todavía se puede abrir */
    /** V51c: miniatura (JPEG base64) de la portada que trae el archivo; '' si no trae */
    srvTmpGet: function (id, sid, ext) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvTmpGet', [id, sid, ext]); }); },
    srvTmpDrop: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'srvTmpDrop', []); }); },
    openWhere: function (what, uri) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'openWhere', [what, uri || '']); }); },
    openStore: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'openStore', []); }); },
    songTags: function (L) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'songTags', [L]); }); },
    songThumb: function (s) { return new Promise(function (ok) { exec(function (r) { ok(r || ''); }, function () { ok(''); }, 'PrometeoMusic', 'songThumb', [s || {}]); }); },
    fileOk: function (s) { return new Promise(function (ok) { exec(function (r) { ok(r !== false); }, function () { ok(true); }, 'PrometeoMusic', 'fileOk', [s || {}]); }); },
    /** aviso cuando se conecta o se saca una tarjeta / memoria USB: fn({type:'volumes'}) */
    onVolumes: function (fn) { exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'volEvents', []); },
    /** le pide a Android que vuelva a revisar carpetas: dirs = [{vol, rel}] */
    rescan: function (dirs) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'rescan', [dirs || []]); }); },
    /** selector de archivos de Android (varias canciones): [{uri, name, size, mime, mid}] */
    pickAudio: function () { return call('pickAudio'); },
    /** permitir una carpeta o memoria USB (vol = nombre de la memoria): devuelve el permiso (tree) */
    pickTree: function (vol, initial) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'pickTree', [vol || '', initial || '']); }); },
    findRenamed: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'findRenamed', [o || {}]); }); },
    /** canciones dentro de una carpeta permitida: [{uri, name, size, mime, folder}] */
    listTree: function (tree, withLyr) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'listTree', [tree, !!withLyr]); }); },
    releaseUri: function (uri) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'releaseUri', [uri]); }); },
    /** dirección para reproducir una canción elegida con el selector */
    uriUrl: function (uri) { var b = btoa(unescape(encodeURIComponent(uri))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); return '/__prometeo_uri__/' + b + '/a'; },
    /** mover canciones a Música/Prometeo: job = {items:[{mid, vol, rel}], dels:[mid]}; onProgress({done,total,name}) */
    organize: function (job, onProgress) {
        return new Promise(function (ok, fail) {
            exec(function (ev) { if (ev && ev.type === 'progress') { if (onProgress) onProgress(ev); } else ok(ev); }, fail, 'PrometeoMusic', 'organize', [job]);
        });
    },
    /* ---- v42: links de canales y emisoras ---- */
    copyText: function (text) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'copyText', [text]); }); },
    /** v47: lo que suena, para los widgets. Devuelve cuántos widgets hay en la pantalla de inicio */
    widgetData: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'widgetData', [o || {}]); }); },
    /** v47: comparte el archivo de una canción o video. o = {mid, uri, video, mime, name} */
    /** v48b: compartir varias canciones [{mid|uri, name}] (máx. 10) */
    shareMany: function (L) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'shareMany', [L || []]); }); },
    shareMedia: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'shareMedia', [o || {}]); }); },
    shareText: function (text, subject) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'shareText', [text, subject || '']); }); },
    /** prueba un link (solo se conecta y se cierra): {ok, code, ctype, why} */
    probeUrl: function (url) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'probeUrl', [url]); }); },
    /* ---- v44: ✂️ cortar video / 🎵 extraer audio ---- */
    /** fn({type:'progress', p} | {type:'done', uri, name, kind, mid} | {type:'error', msg}) */
    onEditEvents: function (fn) { exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'editEvents', []); },
    /** "Nombre_001" libre (video = true busca en Películas) */
    /** v48b: la app ya suena tras abrirla con el carro tocando: apaga el del carro y dice su segundo ({pos}) */
    carHint: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'carHint', [o || {}]); }); },
    autoTakeover: function () { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'autoTakeover', []); }); },
    /** v48: 📝 letra del mismo nombre en la misma carpeta: {text, kind:'lrc'|'txt'} o {} */
    lyricsFind: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'lyricsFind', [o || {}]); }); },
    /** v48: 🎤 pantalla encendida (true/false) */
    keepScreen: function (on) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'keepScreen', [!!on]); }); },
    editNextName: function (base, video) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'editNextName', [base || 'Prometeo', !!video]); }); },
    /** job = {kind:'cut'|'mp3'|'m4a', mid | uri, a(ms), b(ms), name} */
    editStart: function (job) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'editStart', [job]); }); },
    editCancel: function () { return call('editCancel'); },
    editDelete: function (uri) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'editDelete', [uri]); }); },
    /* ---- v44: 🚗 Android Auto ---- */
    /** v44c: apaga el reproductor de Android Auto (lo hace solo cuando la app vuelve a tocar algo) */
    autoStop: function () { return call('autoStop'); },
    autoCatalog: function (json) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'autoCatalog', [json]); }); },
    /* ---- v43: 🎬 videos del teléfono ---- */
    /** 1 = todos los videos, 2 = acceso limitado (solo los elegidos), 0 = sin permiso */
    hasVideoPermission: function () { return call('hasVideoPermission').then(function (r) { return +r || 0; }); },
    requestVideoPermission: function () { return call('requestVideoPermission').then(function (r) { return +r || 0; }); },
    /** v43b: elegir videos sueltos con el selector de Android: [{uri, name, size, mime, mid}] */
    pickVideo: function () { return call('pickVideo'); },
    /** v43b: duración (ms) de videos de memoria USB: {uri: ms} */
    videoDurations: function (uris) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'videoDurations', [uris || []]); }); },
    /** [{id, name, title, duration, size, mime, folder, vol, date, w, h}] */
    scanVideos: function () { return call('scanVideos'); },
    /** "Seguir viendo": {id:{p, d, t}} */
    videoState: function () { return call('videoState'); },
    videoMovePos: function (from, to) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'videoMovePos', [from, to]); }); },
    /** avisos del reproductor de video: fn({type:'watch'|'closed'|'cast'|'error', id, pos}) */
    onVideoEvents: function (fn) { exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'videoEvents', []); },
    /** abre el reproductor: job = {items:[{id, n}], i, repeat, s:{textos}} */
    playLocal: function (job) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'playLocal', [job]); }); },
    /** 📸 captura del canal en pantalla pequeña: {ok, black} */
    castNote: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castNote', [o || {}]); }); },   /* v49-2 (#24) */
    castShot: function (o) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'castShot', [o || {}]); }); },   /* v49 */
    tvShot: function (name) { return new Promise(function (ok, fail) { exec(ok, fail, 'PrometeoMusic', 'tvShot', [name || 'TV']); }); },
    /** botones del volante / del carro: fn({action:'play'|'pause'|'next'|'prev'|'seek', pos}) */
    onControl: function (fn) {
        exec(function (ev) { if (ev && fn) fn(ev); }, function () {}, 'PrometeoMusic', 'controls', []);
    }
};
