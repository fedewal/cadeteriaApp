package today.scrappy.cadeteria;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Manda dónde está el cadete mientras trabaja, para el mapa del centro de
 * mando (hito 2). Es copia del de vendedoresApp: el mismo código de
 * seguimiento en las dos apps, cambian sólo la ruta, el Referer y el texto.
 *
 * <p>Es un servicio APARTE de {@link AvisosService}: ese es {@code dataSync} y
 * éste {@code location}, cada uno con su canal. Juntos, apagar uno (o que
 * Android le niegue el permiso a uno) se llevaría puesto al otro.
 *
 * <p>Es un servicio en PRIMER PLANO con notificación permanente. No es una
 * elección de diseño: desde Android 8 un servicio común se muere a los
 * minutos, y desde Android 10 la ubicación en segundo plano sólo llega a un
 * servicio de tipo {@code location}. La notificación además es lo correcto:
 * el cadete tiene que ver que lo están ubicando.
 *
 * <p>Se autentica con la MISMA cookie de sesión que el WebView: no hay
 * credencial adentro del APK, que es obligatorio si el repo es público.
 *
 * <p>Toma un punto cada 10 s pero los manda en tanda una vez por minuto
 * ({@code puntos} = JSON con lat, lon, precision y t en milisegundos). Si
 * la tanda no llega (sin señal, 302 por sesión vencida, servidor caído),
 * los puntos vuelven al buffer y salen con la tanda siguiente: el servidor
 * descarta los repetidos por la hora en que se tomaron, así que reenviar
 * no duplica nada.
 */
public class UbicacionService extends Service {

    private static final String TAG = "UbicacionService";

    private static final String RUTA = "/cadeteria/ubicacion/";
    private static final String REFERER = "/cadeteria/";

    /** Cada cuánto se pide una posición nueva: 10 s lo pidió Federico, para
     *  que la línea del mapa siga las calles y no corte esquinas. */
    private static final long CADA_MS = 10_000L;
    /** Cero a propósito: parado también cuenta. Es lo que permite que el
     *  mapa diga "de 10:05 a 10:35" en el mismo lugar. */
    private static final float MINIMO_METROS = 0f;
    /** Cada cuánto se sube el buffer: una conexión por minuto en vez de seis
     *  cuida la batería (la radio se despierta una vez y no seis). */
    private static final long ENVIO_MS = 60_000L;
    /** 600 puntos = 100 minutos sin señal. Pasado eso se tiran los más
     *  viejos: el buffer no crece sin techo en un teléfono que no vuelve a
     *  tener red. */
    private static final int MAX_PENDIENTES = 600;

    /*
     * GPS APAGADO MIENTRAS EL TELÉFONO ESTÁ QUIETO (2026-10-10). Federico
     * amanecía con el teléfono muerto: el GPS pedía un punto cada 10 s las 24
     * horas, también de noche en la mesa de luz. Ahora, a los 5 minutos sin
     * moverse más de 40 m -- o sin un solo punto de GPS, que adentro de un local
     * es el peor gasto: el GPS buscando sin encontrar --, se apaga el GPS y queda
     * armado el sensor de MOVIMIENTO SIGNIFICATIVO, que es de muy bajo consumo y
     * despierta al teléfono cuando arranca a caminar o a andar en auto. Ahí
     * vuelve el GPS. Así las horas extras se siguen registrando (se mueve) y la
     * noche no gasta nada (no se mueve).
     *
     * El mapa del centro de mando no pierde nada: muestra el último punto, que
     * es justamente donde está. Un teléfono sin ese sensor sigue como antes.
     *
     * 3 minutos desde la 0.12.0 (eran 5): en cada visita el GPS quedaba
     * prendido 5 minutos de más, y adentro de la casa del cliente es cuando
     * más gasta buscando señal.
     */
    private static final long QUIETO_MS = 3 * 60_000L;
    private static final float RADIO_QUIETO_M = 40f;
    /** Quieto y sin puntos nuevos, la tanda (que lleva la salud) sale cada 5
     *  minutos y no cada 1: despertar la radio también gasta. */
    private static final long LATIDO_QUIETO_MS = 5 * 60_000L;

    /*
     * SONDA (1.1.1, 2026-12-21). En el Samsung A17 el sensor de movimiento
     * significativo no dispara nunca con la app en segundo plano: el GPS de
     * Damián (desde el 3/12) y de Matías (desde el 9/12) se apagaba a los 3
     * minutos de abrirse el horario de visitas y no volvía en todo el día
     * (medido en nginx: el servicio seguía mandando cada 5 minutos, quieto).
     * Ahora, quieto, cada SONDA_CADA_MS se prende el GPS para un punto: si el
     * teléfono se movió más de RADIO_QUIETO_M sigue prendido, si no se vuelve
     * a apagar apenas llega el punto, o a los SONDA_SIN_SENAL_MS sin ninguno.
     * Abrir la app también lo prende (onStartCommand).
     */
    private static final long SONDA_CADA_MS = 5 * 60_000L;
    /*
     * 1.1.2 (2026-12-22): Damián manejó 85 km con la 1.1.1 sin un solo punto, y en el
     * servidor no se sabía si la sonda corría y no enganchaba o si no corría. Lo más
     * probable: la sonda tenía 1 minuto y nada mantenía despierto al teléfono, que
     * dormido para el reloj de la app. Ahora tiene 2 minutos despierto (`despierto`) y
     * mira también la ubicación por red: un punto de red NUNCA se manda (ver pedirA en
     * onCreate), solo dice si se movió más de RADIO_RED_M, que es más que el peor salto
     * de WiFi medido (1,5 km). Lo que pase queda en el DIAGNÓSTICO.
     */
    private static final long SONDA_SIN_SENAL_MS = 2 * 60_000L;
    private static final float RADIO_RED_M = 2000f;

    /*
     * GPS SOLO ALREDEDOR DE LAS VISITAS (0.12.0, 2026-11-30). El servidor dice
     * en cada tanda (`X-Jornada`, el mismo contrato que vendedoresApp) si el
     * cadete está entre 2 h antes y 2 h después de alguna visita suya. Fuera de
     * eso, GPS y sensor de movimiento apagados: manejar de noche o el domingo ya
     * no lo prende. Un horario fijo no servía: con horas extra o giras se trabaja
     * fuera de él, y lo que manda es la agenda.
     */
    /** Lo que dijo el servidor en la última tanda. Arranca en true: sin saber,
     *  es mejor tomar puntos que perder el arranque de una visita. */
    private volatile boolean enJornada = true;
    /** Fuera de las visitas sólo se late cada 15 min para enterarse si empezó. */
    private static final long LATIDO_FUERA_MS = 15 * 60_000L;

    private SensorManager sensores;
    private Sensor movimiento;
    private boolean quieto = false;
    /** Prendido sólo para ver si se movió (ver SONDA). */
    private boolean sondeando = false;
    private long quietoDesdeMs;
    /** Donde empezó la quietud actual y desde cuándo (hora del teléfono). */
    private Location ancla;
    private long anclaDesdeMs;
    private long ultimoFixMs;
    private long gpsDesdeMs;
    private long ultimoEnvioMs;
    private PowerManager energia;
    /** Despierto durante la sonda: sin esto el teléfono se duerme con el GPS buscando. */
    private PowerManager.WakeLock despierto;
    /*
     * DIAGNÓSTICO (1.1.2): qué hizo el GPS (cada sonda y cómo terminó, cuándo se durmió y
     * por qué, cuándo volvió) viaja con la tanda en `gps` y el servidor lo anota en su
     * log. Como los puntos: si la tanda no llega, vuelve al buffer.
     */
    private final ArrayList<JSONObject> eventos = new ArrayList<>();
    private static final int MAX_EVENTOS = 100;
    private final TriggerEventListener alMoverse = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent evento) {
            // El sensor es de un solo disparo: se desarma solo al avisar.
            reloj.post(new Runnable() {
                @Override
                public void run() {
                    despertar("sensor de movimiento");
                }
            });
        }
    };

    /** Cuándo se anotó el último punto de GPS (hora del teléfono), o 0. Lo
     *  muestra la sección de Salud: es la prueba de que todo lo demás anda. */
    static volatile long ultimoPuntoMs = 0L;

    private LocationManager gestor;
    private LocationListener oyente;
    /** Siempre bajo su propio candado: lo tocan el main looper y el hilo
     *  del envío. */
    private final ArrayList<JSONObject> pendientes = new ArrayList<>();
    private final Handler reloj = new Handler(Looper.getMainLooper());
    private final Runnable cadaMinuto = new Runnable() {
        @Override
        public void run() {
            revisarQuietud();
            if (quieto && enJornada
                    && System.currentTimeMillis() - quietoDesdeMs >= SONDA_CADA_MS) {
                sondear();
            }
            boolean sinNada;
            synchronized (pendientes) {
                sinNada = pendientes.isEmpty();
            }
            long desde = System.currentTimeMillis() - ultimoEnvioMs;
            boolean saltear = (!enJornada && desde < LATIDO_FUERA_MS)
                    || (quieto && sinNada && desde < LATIDO_QUIETO_MS);
            if (!saltear) {
                enviarTanda();
            }
            reloj.postDelayed(this, ENVIO_MS);
        }
    };

    public static void arrancar(Context contexto) {
        // Sin el permiso ni se intenta: con targetSdk 34, un servicio de tipo
        // `location` que llama a startForeground sin permiso de ubicación
        // revienta con SecurityException (y al arrancar el teléfono, con un
        // cartel de "la app se detuvo" que nadie entiende).
        if (contexto.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            contexto.startForegroundService(new Intent(contexto, UbicacionService.class));
        } catch (Exception e) {
            // Android puede negarse a arrancarlo con la app en segundo plano.
            // La próxima vez que se abra la app se vuelve a intentar.
            Log.w(TAG, "no se pudo arrancar el seguimiento", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            startForeground(NotificacionFija.ID, NotificacionFija.crear(this));
        } catch (SecurityException e) {
            // Con targetSdk 34, un servicio `location` arrancado sin la app a
            // la vista (al reiniciar el teléfono, o un reinicio de START_STICKY)
            // necesita "todo el tiempo"; con "mientras se usa" esto revienta
            // y Android muestra "la app se detuvo". Se baja callado y vuelve
            // a arrancar la próxima vez que se abra la app.
            Log.w(TAG, "sin permiso para seguir en segundo plano", e);
            stopSelf();
            return;
        }

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            // Sin permiso no hay nada que hacer; la Activity lo vuelve a
            // pedir y a arrancar el servicio cuando lo tenga.
            stopSelf();
            return;
        }

        gestor = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        energia = (PowerManager) getSystemService(Context.POWER_SERVICE);
        despierto = energia.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cadeteria:sonda");
        despierto.setReferenceCounted(false);
        oyente = new LocationListener() {
            @Override
            public void onLocationChanged(Location punto) {
                anotar(punto);
            }

            // En API 26 estos tres siguen siendo abstractos en algunos
            // fabricantes: se implementan vacíos para no reventar ahí.
            @Override
            public void onProviderEnabled(String proveedor) { }

            @Override
            public void onProviderDisabled(String proveedor) { }
        };

        // SÓLO GPS (pedido de Federico, 2026-09-27). Antes se pedía también la
        // ubicación por red (antena/WiFi) para tener algo adentro de un local,
        // y resultó peor que nada: un punto de WiFi puede DECLARAR 40 m de
        // precisión y estar a 1,5 km (medido: saltos de 1.500 m ida y vuelta
        // en 20 s, 290 km/h, con precisión declarada de 42-46 m), así que ni
        // el filtro por precisión del mapa los caza. Adentro de un local el
        // GPS no engancha y no llega nada: el mapa muestra el último punto
        // bueno con su antigüedad, que es la verdad.
        sensores = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        movimiento = sensores == null ? null
                : sensores.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
        gpsDesdeMs = System.currentTimeMillis();
        pedirA(LocationManager.GPS_PROVIDER);
        reloj.postDelayed(cadaMinuto, ENVIO_MS);
        evento("servicio", movimiento == null ? "sin sensor de movimiento" : null);
    }

    /** Cada minuto: ¿hace 3 que no se mueve, o que el GPS no encuentra nada? */
    private void revisarQuietud() {
        if (!enJornada || quieto || movimiento == null) {
            return;
        }
        long ahora = System.currentTimeMillis();
        // La sonda se rige sólo por su punto (`anotar`) o por SONDA_SIN_SENAL_MS.
        boolean sinMoverse = !sondeando && ancla != null && ahora - anclaDesdeMs >= QUIETO_MS;
        boolean sinSenal = ahora - Math.max(ultimoFixMs, gpsDesdeMs)
                >= (sondeando ? SONDA_SIN_SENAL_MS : QUIETO_MS);
        if (sinMoverse || sinSenal) {
            dormir(sondeando ? "sonda sin señal en " + (ahora - gpsDesdeMs) / 1000 + " s"
                    : sinMoverse ? "sin moverse" : "sin señal");
        }
    }

    private void dormir(String motivo) {
        sondeando = false;
        soltarDespierto();
        try {
            if (!sensores.requestTriggerSensor(alMoverse, movimiento)) {
                evento("sensor no armado", motivo);
                soloGps();
                return;  // no se pudo armar: mejor seguir con el GPS prendido
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "no se pudo armar el sensor de movimiento", e);
            evento("sensor no armado", motivo);
            soloGps();
            return;
        }
        quieto = true;
        quietoDesdeMs = System.currentTimeMillis();
        try {
            gestor.removeUpdates(oyente);
        } catch (SecurityException e) {
            Log.w(TAG, "no se pudo soltar el GPS", e);
        }
        evento("quieto", motivo);
    }

    private void despertar(String por) {
        if (!enJornada || !quieto) {
            return;
        }
        quieto = false;
        sondeando = false;
        ancla = null;
        gpsDesdeMs = System.currentTimeMillis();
        pedirA(LocationManager.GPS_PROVIDER);
        evento("despierto", por);
    }

    /** Quieto: el GPS se prende para un punto, con el ancla de la quietud. */
    private void sondear() {
        sensores.cancelTriggerSensor(alMoverse, movimiento);
        quieto = false;
        sondeando = true;
        gpsDesdeMs = System.currentTimeMillis();
        despierto.acquire(SONDA_SIN_SENAL_MS + 60_000L);  // con techo: nunca queda tomado
        pedirA(LocationManager.GPS_PROVIDER);
        pedirA(LocationManager.NETWORK_PROVIDER);
        evento("sonda", gestor.isProviderEnabled(LocationManager.GPS_PROVIDER)
                ? null : "GPS del teléfono apagado");
    }

    /** La sonda vio que se movió: GPS como siempre, sin la red. */
    private void seMovioEnSonda(String como) {
        sondeando = false;
        gpsDesdeMs = System.currentTimeMillis();  // 3 minutos para engancharse, como siempre
        soltarDespierto();
        soloGps();
        evento("sonda se movió", como);
    }

    /** Suelta la red (y todo) y vuelve a pedir solo GPS. */
    private void soloGps() {
        try {
            gestor.removeUpdates(oyente);
        } catch (SecurityException e) {
            Log.w(TAG, "no se pudo soltar la red", e);
        }
        pedirA(LocationManager.GPS_PROVIDER);
    }

    private void soltarDespierto() {
        if (despierto != null && despierto.isHeld()) {
            despierto.release();
        }
    }

    /** Anota un evento para el diagnóstico (ver DIAGNÓSTICO) y en el logcat. */
    private void evento(String que, String detalle) {
        Log.i(TAG, que + (detalle == null ? "" : ": " + detalle));
        try {
            JSONObject e = new JSONObject();
            e.put("t", System.currentTimeMillis());
            e.put("e", que);
            if (detalle != null) {
                e.put("d", detalle);
            }
            if (energia != null) {
                e.put("idle", energia.isDeviceIdleMode());
                e.put("pantalla", energia.isInteractive());
            }
            synchronized (eventos) {
                eventos.add(e);
                int sobran = eventos.size() - MAX_EVENTOS;
                if (sobran > 0) {
                    eventos.subList(0, sobran).clear();
                }
            }
        } catch (Exception ex) {
            Log.w(TAG, "no se pudo anotar el evento", ex);
        }
    }

    /** Fuera de las visitas: GPS apagado y sin sensor de movimiento (no hay
     *  nada que seguir). Al volver: GPS prendido en el acto. */
    private void cambiarJornada(boolean ahora) {
        if (ahora == enJornada) {
            return;
        }
        enJornada = ahora;
        if (!ahora) {
            if (sensores != null && movimiento != null) {
                sensores.cancelTriggerSensor(alMoverse, movimiento);
            }
            quieto = false;
            sondeando = false;
            soltarDespierto();
            try {
                gestor.removeUpdates(oyente);
            } catch (SecurityException e) {
                Log.w(TAG, "no se pudo soltar el GPS", e);
            }
            evento("jornada", "sin visitas cerca: GPS apagado");
        } else {
            ancla = null;
            gpsDesdeMs = System.currentTimeMillis();
            pedirA(LocationManager.GPS_PROVIDER);
            evento("jornada", "con visitas cerca: GPS prendido");
        }
    }

    private void pedirA(String proveedor) {
        try {
            // Aunque la ubicación esté apagada AHORA: Android acepta el pedido
            // y entrega en cuanto se prende. Antes se pedía sólo si estaba
            // prendida al arrancar, y prenderla después no servía de nada
            // hasta reiniciar la app.
            gestor.requestLocationUpdates(proveedor, CADA_MS, MINIMO_METROS, oyente);
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "no se pudo escuchar " + proveedor, e);
        }
    }

    private void anotar(Location punto) {
        if (LocationManager.NETWORK_PROVIDER.equals(punto.getProvider())) {
            // Solo en la sonda, para saber si se movió: nunca se manda (ver SONDA_SIN_SENAL_MS).
            if (sondeando && enJornada && ancla != null) {
                float lejos = punto.distanceTo(ancla);
                if (lejos > Math.max(RADIO_RED_M, 2 * punto.getAccuracy())) {
                    seMovioEnSonda("por red, a " + Math.round(lejos) + " m (precisión "
                            + Math.round(punto.getAccuracy()) + " m)");
                }
            }
            return;
        }
        if (!LocationManager.GPS_PROVIDER.equals(punto.getProvider())) {
            return;  // sólo GPS: ver el comentario de pedirA en onCreate
        }
        if (!enJornada) {
            return;
        }
        ultimoPuntoMs = punto.getTime();
        long ahora = System.currentTimeMillis();
        ultimoFixMs = ahora;
        float distancia = ancla == null ? Float.MAX_VALUE : punto.distanceTo(ancla);
        boolean seMovio = distancia > RADIO_QUIETO_M;
        if (seMovio) {
            ancla = punto;
            anclaDesdeMs = ahora;
        }
        try {
            JSONObject p = new JSONObject();
            p.put("lat", punto.getLatitude());
            p.put("lon", punto.getLongitude());
            p.put("precision", Math.round(punto.getAccuracy()));
            // La hora en que el teléfono TOMÓ el punto, no la del envío: la
            // tanda sale hasta un minuto después (o cien, sin señal).
            p.put("t", punto.getTime());
            devolver(Collections.singletonList(p), false);
        } catch (Exception e) {
            // put() sólo falla con NaN/Infinity: ese punto no sirve.
            Log.w(TAG, "punto inválido", e);
        }
        if (sondeando) {
            // El primer punto con el GPS recién prendido suele ser impreciso:
            // moverse es pasar también su precisión, o cada sonda lo dejaría prendido.
            String donde = (distancia == Float.MAX_VALUE ? "sin punto anterior"
                    : "a " + Math.round(distancia) + " m") + " (precisión "
                    + Math.round(punto.getAccuracy()) + " m, en "
                    + (ahora - gpsDesdeMs) / 1000 + " s)";
            if (distancia > Math.max(RADIO_QUIETO_M, punto.getAccuracy())) {
                seMovioEnSonda("por GPS, " + donde);  // sigue prendido como siempre
            } else {
                dormir("sonda con punto " + donde);
            }
        }
    }

    /** Agrega al buffer (al principio si son reintentos, para no desordenar
     *  la línea) y recorta los más viejos pasado el techo. */
    private void devolver(List<JSONObject> puntos, boolean alPrincipio) {
        synchronized (pendientes) {
            pendientes.addAll(alPrincipio ? 0 : pendientes.size(), puntos);
            int sobran = pendientes.size() - MAX_PENDIENTES;
            if (sobran > 0) {
                pendientes.subList(0, sobran).clear();
            }
        }
    }

    private void enviarTanda() {
        // Sale SIEMPRE, aunque no haya puntos: la tanda lleva la salud del
        // teléfono, y es justo cuando no hay puntos (GPS apagado, ahorro de
        // batería) que el centro de mando tiene que saber por qué.
        final List<JSONObject> tanda;
        synchronized (pendientes) {
            tanda = new ArrayList<>(pendientes);
            pendientes.clear();
        }
        final List<JSONObject> diagnostico;
        synchronized (eventos) {
            diagnostico = new ArrayList<>(eventos);
            eventos.clear();
        }
        // Un error revisando la salud NUNCA puede frenar la ubicación: corre en
        // el looper principal, y una excepción acá mataba el proceso entero a
        // cada minuto (pasó en vendedores v0.3.0). Sin salud, la tanda sale igual.
        String saludLeida;
        try {
            saludLeida = Salud.paraElServidor(this).toString();
        } catch (Exception e) {
            Log.w(TAG, "no se pudo revisar la salud", e);
            saludLeida = "{}";
        }
        final String salud = saludLeida;
        ultimoEnvioMs = System.currentTimeMillis();
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection con = null;
                boolean llego = false;
                try {
                    String base = BuildConfig.BASE_URL;
                    String cookies = CookieManager.getInstance().getCookie(base);
                    if (cookies == null || !cookies.contains("sessionid")) {
                        // Todavía no entró nunca, o salió. La tanda se tira a
                        // propósito: guardarla sería acumular ubicaciones de
                        // alguien sin sesión. (Una sesión VENCIDA sí manda
                        // la cookie y vuelve 302: esa tanda espera, abajo.)
                        llego = true;
                        return;
                    }
                    URL url = new URL(base + RUTA);
                    con = (HttpURLConnection) url.openConnection();
                    con.setRequestMethod("POST");
                    con.setConnectTimeout(15000);
                    con.setReadTimeout(15000);
                    con.setDoOutput(true);
                    con.setInstanceFollowRedirects(false);
                    con.setRequestProperty("Content-Type",
                            "application/x-www-form-urlencoded; charset=UTF-8");
                    con.setRequestProperty("Cookie", cookies);
                    String csrf = leerCookie(cookies, "csrftoken");
                    if (csrf != null) {
                        con.setRequestProperty("X-CSRFToken", csrf);
                        // Django compara el Referer en HTTPS.
                        con.setRequestProperty("Referer", base + REFERER);
                    }

                    String cuerpo = "puntos=" + URLEncoder.encode(
                            new JSONArray(tanda).toString(), "UTF-8")
                            + "&salud=" + URLEncoder.encode(salud, "UTF-8")
                            + "&gps=" + URLEncoder.encode(
                                    new JSONArray(diagnostico).toString(), "UTF-8");
                    try (OutputStream salida = con.getOutputStream()) {
                        salida.write(cuerpo.getBytes(StandardCharsets.UTF_8));
                    }
                    int codigo = con.getResponseCode();
                    String jornada = con.getHeaderField("X-Jornada");
                    if (jornada != null) {
                        final boolean ahora = "1".equals(jornada);
                        reloj.post(new Runnable() {
                            @Override
                            public void run() {
                                cambiarJornada(ahora);
                            }
                        });
                    }
                    // 302 = sesión vencida y 5xx = servidor caído: la tanda
                    // espera (hasta el techo del buffer). Otro 4xx (un 403 a
                    // quien entró pero no es vendedor/cadete activo) no se
                    // arregla reintentando: se tira, o serían 600 puntos
                    // reenviados cada minuto para siempre.
                    llego = codigo == 204 || (codigo >= 400 && codigo < 500);
                    if (codigo != 204) {
                        Log.w(TAG, "el servidor no tomó la tanda: " + codigo
                                + (llego ? " (se descarta)" : " (se reintenta)"));
                    }
                } catch (Exception e) {
                    Log.w(TAG, "no se pudo mandar la tanda", e);
                } finally {
                    if (con != null) {
                        con.disconnect();
                    }
                    if (!llego) {
                        devolver(tanda, true);
                        synchronized (eventos) {
                            eventos.addAll(0, diagnostico);
                            int sobran = eventos.size() - MAX_EVENTOS;
                            if (sobran > 0) {
                                eventos.subList(0, sobran).clear();
                            }
                        }
                    }
                }
            }
        }).start();
    }

    private static String leerCookie(String cookies, String nombre) {
        for (String parte : cookies.split(";")) {
            String limpia = parte.trim();
            if (limpia.startsWith(nombre + "=")) {
                return limpia.substring(nombre.length() + 1);
            }
        }
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Cada vez que se abre la app (`arrancar` en onResume): GPS prendido,
        // aunque el sensor de movimiento no lo haya despertado (ver SONDA).
        if (quieto) {
            despertar("app abierta");
        }
        // Que Android lo vuelva a levantar si lo mata por memoria.
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        reloj.removeCallbacks(cadaMinuto);
        soltarDespierto();
        if (sensores != null && movimiento != null) {
            sensores.cancelTriggerSensor(alMoverse, movimiento);
        }
        if (gestor != null && oyente != null) {
            try {
                gestor.removeUpdates(oyente);
            } catch (SecurityException e) {
                Log.w(TAG, "no se pudo soltar el listener", e);
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
