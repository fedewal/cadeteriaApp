# Cadetería — app Android

Caparazón Android de la pantalla del cadete de ClearWater (`/cadeteria/` en el
backend de Scrappy).

**No es un port.** La pantalla vive en Django y se ve en un WebView: un cambio
le llega al cadete recargando, sin publicar un APK nuevo.

Lo que aporta sobre abrir la URL en Chrome: el ícono en el launcher, arrancar
sin la barra del navegador, avisar cuando hay una versión nueva, los avisos de
administración con el teléfono en el bolsillo y, desde la 0.7.0, **la ubicación
del cadete para el mapa del centro de mando** — el mismo seguimiento que
[vendedoresApp](https://github.com/fedewal/vendedoresApp).

La pantalla también se puede instalar **sin este APK**: Chrome en el teléfono,
entrar a `/cadeteria/` y "Agregar a pantalla de inicio". El APK existe para
distribuirla y actualizarla igual que la de vendedores.

## Instalación

Bajar el APK de [Releases](../../releases), abrirlo en el teléfono y aceptar
"instalar apps de orígenes desconocidos" cuando Android lo pida.

Después de instalar, **en cada teléfono**, o el seguimiento se corta con la
pantalla apagada:

1. **Ubicación → Permitir todo el tiempo.** La app la pide al abrir (primero
   "mientras se usa", después "todo el tiempo"); si Android manda a los ajustes:
   Ajustes → Aplicaciones → Cadetería → Permisos → Ubicación → "Permitir todo el
   tiempo".
2. **Batería sin restricciones** (Ajustes → Aplicaciones → Cadetería → Batería).
   One UI mata los servicios en segundo plano y el rastreo se corta a las pocas
   horas.
3. **Notificaciones permitidas**: los dos servicios en primer plano necesitan
   su notificación.

El cadete necesita **usuario y contraseña**. Los crea administración con:

```bash
python manage.py crear_cadetes <usuario> --instalador "<su nombre en el CRM>"
python manage.py crear_cadetes <usuario> --clave   # la imprime una sola vez
```

El nombre del instalador tiene que ser **exactamente** el que figura en el
campo `Instalador` de las coordinaciones del CRM, o el cadete no ve ninguna
visita.

## Qué hace

- **`MainActivity`** — el WebView. Mantiene la cookie de sesión entre aperturas
  (si no, habría que loguearse cada vez), manda los esquemas que no son páginas
  (`tel:`, `whatsapp:`) al sistema, deja que "atrás" navegue dentro del sitio, y
  si el login deja al cadete en el índice del admin de Django lo devuelve a la
  pantalla del día. Eso último no es teórico: pasó probando vendedoresApp
  v0.1.0, y sin barra de navegador la app queda encerrada.
- **`UbicacionService`** — servicio en primer plano (`location`) que toma **un
  punto cada 10 s, mandados en tanda cada minuto** a `POST /cadeteria/ubicacion/`
  (`puntos` = JSON con `lat`, `lon`, `precision` y `t`, la hora del teléfono en
  milisegundos). Parado también toma puntos: es lo que deja ver cuánto estuvo en
  cada lugar. Si la tanda no llega (sin señal, sesión vencida → 302), los puntos
  esperan a la siguiente, hasta 600 (100 minutos); el servidor descarta los
  repetidos. Es un servicio **aparte** de `AvisosService` (`dataSync`), con su
  propio canal de notificación: sin permiso de ubicación los avisos siguen
  andando. `ArranqueReceiver` levanta los dos al reiniciar el teléfono.
  Para cuidar la batería el GPS se apaga a los 3 minutos sin moverse (vuelve con
  el sensor de movimiento) y, desde la 0.12.0, **fuera de las visitas**: el
  servidor contesta cada tanda con `X-Jornada` (`1` = entre 2 h antes y 2 h
  después de alguna visita del cadete, `0` = no). Con `0` la app suelta el GPS y
  el sensor y vuelve a preguntar cada 15 minutos. Es el mismo contrato que
  vendedoresApp.
- **`Actualizaciones`** — pregunta a la API de Releases de GitHub al abrir y al
  volver al frente (cada 15 minutos como mucho). Es obligatoria: el cartel no
  se cierra, la app baja el APK (`DownloadManager`) y el instalador del sistema
  hace el resto. Falla en silencio: sin señal o con GitHub caído no encierra al
  cadete. El cartel se recuerda por pantalla y no por proceso: hasta la 0.11.0,
  si Android rearmaba la pantalla, el cartel no volvía hasta reiniciar el
  teléfono. Por eso el servidor frena por su lado las pantallas a un APK
  anterior a `CADETERIA_APK_MINIMA` (back, `cadeteria/middleware.py`).
- **Fotos y video al cerrar un evento** (0.11.0) — la página tiene un
  `<input type="file">` por caso y `MainActivity.onShowFileChooser` los
  atiende:
  - **Foto**: con `capture`, la cámara; sin `capture`, un selector con la
    galería y la cámara. Si se eligen varias de la galería se devuelven
    **todas** (`ClipData`); hasta la 0.10 llegaba la foto vacía de la cámara,
    por eso el servidor no le pone `multiple` a un APK viejo.
  - **Video**: con `capture`, la cámara con tope de 60 segundos
    (`EXTRA_DURATION_LIMIT`), grabando en un archivo propio de la app
    (`Movies/Cadeteria`, como la foto en `Pictures/Cadeteria`) para leerlo sin
    depender de que la cámara preste el suyo. Ya achicado, esa grabación se
    borra: es adentro de la casa del cliente y la galería la ve cualquier app.
    Sin `capture`, los videos del teléfono. Si dura más de 62 s se avisa y no se entrega nada. Si no,
    **`AchicarVideo` lo achica antes de dárselo a la página**: 480 p de lado
    corto, H.264 a 1 Mb/s y sin audio (desde la 0.11.2; un minuto queda en unos
    7,5 MB), con un
    cartel "Preparando el video… NN %". Usa Media3 Transformer.
  - Achicar no puede tirar la app ni dejarla trabada: todo Media3 vive en
    `AchicarVideo`, que se carga recién al elegir un video, y ante cualquier
    falla, o si tarda más de 2 minutos, se entrega el video original (la página
    lo frena si pasa de 28 MB). Por lo mismo el manifiesto saca el
    `appComponentFactory` que trae androidx.core: el arranque de la app es el
    mismo que sin Media3.
  - Volver de la cámara o la galería no busca versión nueva: con un selector
    abierto o contestado hace menos de 5 minutos, `onResume` no llama a
    `Actualizaciones`, para que el cartel obligatorio no corte un cierre a la
    mitad. Pasado eso (y siempre al abrir la app) se chequea como siempre.

- **Ubicación para la página** (1.1.0) — al abrir un equipo, la página pide
  `navigator.geolocation` y el servidor avisa si el teléfono está lejos de esa
  visita. `onGeolocationPermissionsShowPrompt` la da sólo a nuestro sitio y sólo
  si la app ya tiene el permiso de ubicación. El servidor no la pide a un APK
  anterior (`version_app.da_ubicacion` en el back).
- **Permisos obligatorios** — mientras falle algo crítico de Salud
  (`saludProblemas()`), la página traba la app con un cartel que lleva a
  `scrappy://salud` y se va solo al volver con todo bien (`_permisos.html` en el
  back). Crítico: ubicación precisa y todo el tiempo, GPS prendido, sin ahorro de
  batería ni límite para la app, cámara y notificaciones (1.1.0), y micrófono e
  instalar actualizaciones (1.1.1). Todos los permisos de la app.
- **GPS que vuelve solo** (1.1.1) — quieto, cada 5 minutos se prende para un
  punto y sigue prendido si el teléfono se movió más de 40 m. En el Samsung A17
  el sensor de movimiento no despertaba nunca al GPS. Abrir la app también lo
  prende.

No hay ninguna credencial dentro del APK: la autenticación es la cookie de
sesión del propio WebView. Eso es lo que permite que este repo sea público.

## Compilar

Necesita el SDK de Android y un JDK 17+ (sirve el que trae Android Studio).

```bash
echo "sdk.dir=C:/ruta/al/Android/Sdk" > local.properties
JAVA_HOME="/c/Program Files/Android/Android Studio/jbr" ./gradlew assembleDebug
```

`local.properties` va con **barras normales**: con `\` el formato .properties
las lee como escapes y el build muere en `java.io.IOException: Invalid file
path`, que no dice nada del problema real.

**Una sola dependencia, Media3**, y es a propósito: con `minSdk 26` todo lo
demás que usa la app está en la plataforma. En vendedoresApp se probó con
`appcompat` y arrastraba la stdlib de Kotlin en dos versiones incompatibles
(`Duplicate class kotlin.*`); sacarla resolvió eso de raíz. Media3 entró en la
0.11.0 para achicar el video en el teléfono (hacerlo a mano con `MediaCodec`
son cientos de líneas frágiles) y lleva el APK de 34 KB a unos 3,3 MB. Si
vuelve el `Duplicate class kotlin.*`, se alinea con
`implementation platform('org.jetbrains.kotlin:kotlin-bom:1.9.24')`.

Para firmar una release hace falta un `keystore.properties` en la raíz (no está
en el repo):

```properties
storeFile=C:/ruta/al/cadeteria-release.jks
storePassword=...
keyAlias=cadeteria
keyPassword=...
```

Es un keystore **propio**: el de vendedoresApp no sirve, porque son dos
`applicationId` distintos y Android los trata como dos apps sin relación.

⚠ **Si se pierde el keystore, la app no se puede volver a actualizar nunca**:
Android rechaza una actualización firmada con otra clave y hay que desinstalar y
reinstalar en cada teléfono.

## Qué NO hace todavía

La pantalla es de **sólo lectura**: muestra las visitas del día leídas del CRM
en vivo. Mientras Creator siga siendo el sistema de registro, lo que el cadete
carga sigue yendo por ahí, y la propia pantalla lo dice.

Falta el resto del flujo del prototipo —entrar a la coordinación, el evento, los
repuestos, el cierre con firma— que es donde vive el verificador y necesita los
interruptores de escritura en el CRM.
