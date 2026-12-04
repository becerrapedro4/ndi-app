package com.on.mobile

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.camera2.CaptureRequest
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.content.res.Configuration
import android.os.Build
import android.util.Rational
import android.view.SurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class OnMainActivity : ComponentActivity() {

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cualquier fallo queda anotado y se muestra al abrir la app otra vez.
        CrashLog.install(this)
        lastCrashText = CrashLog.take(this)?.let { CrashLog.summary(it) }
        // Always keep screen on while camera or monitor is active
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Si abrieron la app con «Abrir con ON App», el archivo va a Multimedia.
        collectViewIntent(intent)
        enableMulticast()
        // Los datos móviles no pueden llevarse el multicast de ON.
        bindToLocalNetwork(this)
        // Las IPs extra guardadas entran antes de que una pestaña cree el finder.
        OnDiscovery.configure(
            getSharedPreferences("on_monitor", MODE_PRIVATE)
                .getString("extra_ips", "").orEmpty()
        )
        setContent {
            OnAppTheme {
                OnBackdrop { AppRoot() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // «Abrir con ON App» con la app ya abierta: el archivo va a la lista.
        collectViewIntent(intent)
        // Con la app abierta, conectar una cámara lleva a su pestaña.
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) usbAttachSignal.intValue++
    }

    /** ON usa mDNS/multicast para descubrir fuentes: sin este lock el descubrimiento falla. */
    private fun enableMulticast() {
        MulticastLock.ensure(applicationContext)
    }

    /** Lock de multicast de Android. Sin él el sistema filtra el multicast entrante y
     *  el anuncio mDNS de la fuente ON deja de llegar a los receptores, aunque
     *  el monitor de la propia app la siga viendo por bucle local.
     *  Se guarda en un objeto: si el lock vive en una variable local, el recolector lo
     *  libera al primer GC —por ejemplo al empezar una grabación— y el envío ON
     *  desaparece de la red sin ningún aviso.
     */
    private object MulticastLock {

        private var lock: android.net.wifi.WifiManager.MulticastLock? = null

        /** El sistema esta entregando multicast ahora mismo. */
        val held: Boolean
            get() = lock?.isHeld == true

        /** Pide el lock una sola vez y lo conserva mientras viva la app. */
        fun ensure(context: Context) {
            if (lock?.isHeld == true) return
            runCatching {
                val wifi = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return
                lock = wifi.createMulticastLock("on-app")
                lock.setReferenceCounted(false)
                acquire()
            }
        }
    }

    /** Fija los sockets del proceso a una red local. Con datos móviles activos,
     *  Android manda el multicast por la interfaz por defecto (la celular): el
     *  anuncio ON no llega a la LAN y el monitor solo encuentra las fuentes del
     *  propio telefono, aunque la IP manual funcione por unicast.
     *  Se acepta cualquier placa local —Wi-Fi, Ethernet por adaptador USB-C o
     *  tethering USB— y solo se fija cuando la red por defecto no es local. Antes se
     *  exigía Wi-Fi: con el telefono en una LAN por cable el proceso quedaba atado a
     *  una Wi-Fi ausente y las fuentes de esa red no aparecían.
     */
    private var boundNetwork: Network? = null

    /** Placas que sirven para ON: la LAN del telefono, sea por aire o por cable. */
    private fun isLocalTransport(caps: NetworkCapabilities?): Boolean = caps != null && (
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
    )

    private fun bindToLocalNetwork(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return@runCatching false
        val active = manager.activeNetwork
        // Si la red por defecto ya es local no hay que tocar nada: fijarla a otra
        // tomaba mal las rutas y, con varias redes, reiniciaba la búsqueda sin parar.
        if (isLocalTransport(active?.let { manager.getNetworkCapabilities(it) })) {
            if (boundNetwork != null) {
                manager.bindProcessToNetwork(null)
                boundNetwork = null
            }
            return@runCatching false
        }
        val local = manager.allNetworks.firstOrNull { network ->
            isLocalTransport(manager.getNetworkCapabilities(network))
        } ?: return@runCatching false
        // Rebindeár cada dos segundos movía las tomas de libndi bajo sus pies y la
        // hacía caer al volver a buscar fuentes: sólo se cambia si cambió la red.
        if (boundNetwork == local) return@runCatching false
        manager.bindProcessToNetwork(local)
        boundNetwork = local
        true
    }.getOrDefault(false)

    /** Fija los sockets a una red local y rehace el finder si cambió la red. */
    private fun ensureLocalBinding(context: Context) {
        if (bindToLocalNetwork(context)) OnDiscovery.restart()
    }

    /** Red por la que sale la emisión: sin una placa local (Wi-Fi o cable) no hay ON
     * en la LAN. El estado de multicast dice si Android esta entregando el anuncio
     * mDNS de las demas fuentes.
     */
    private data class LocalNetwork(
        val local: Boolean,
        val transport: String,
        val address: String,
        val multicast: Boolean
    ) {
        val label: String
            get() {
                if (!local) return "datos móviles (sin red local)"
                val name = transport.ifBlank { "Red local" }
                return if (address.isBlank()) "$name sin dirección" else "$name $address"
            }
    }

    private fun localNetwork(context: Context): LocalNetwork {
        var transport = ""
        var address = ""
        runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return@runCatching
            val active = manager.activeNetwork
            val activeCaps = active?.let { manager.getNetworkCapabilities(it) }
            // La red activa manda; si es la celular se busca una placa local, que es
            // por donde tiene que salir ON.
            val network = if (isLocalTransport(activeCaps)) {
                active
            } else {
                manager.allNetworks.firstOrNull { candidate ->
                    isLocalTransport(manager.getNetworkCapabilities(candidate))
                }
            } ?: return@runCatching
            val caps = manager.getNetworkCapabilities(network)
            transport = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_USB) == true -> "USB"
                else -> "Red local"
            }
            // Dirección de esa red concreta: recorrer las interfaces elegía la placa
            // equivocada cuando hay cable y Wi-Fi a la vez.
            address = manager.getLinkProperties(network)?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress.orEmpty()
        }
        if (address.isBlank()) {
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                for (nic in interfaces) {
                    for (entry in nic.inetAddresses) {
                        val ip = entry as? Inet4Address ?: continue
                        if (ip.isLoopbackAddress || ip.isLinkLocalAddress) continue
                        address = ip.hostAddress.orEmpty()
                        break
                    }
                    if (address.isNotBlank()) break
                }
            }
        }
        return LocalNetwork(
            transport.isNotEmpty() || address.isNotBlank(),
            transport,
            address,
            MulticastLock.held
        )
    }

    /** Mantiene la pantalla encendida mientras la cámara o monitor están activos. */
    private val keepScreenOn = rememberSaveable { mutableStateOf(true) }

    /** Archivos abiertos con «Abrir con ON App»; la pestaña Multimedia los consume. */
    private val incomingMedia = rememberSaveable { mutableStateListOf<android.net.Uri>() }

    /** Guarda el archivo de un intent ACTION_VIEW para que Multimedia lo emita. */
    private fun collectViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (incomingMedia.none { it == uri }) incomingMedia.add(uri)
    }

    // ------------------------------------------------------------------- raíz ---

    @Composable
    private fun AppRoot() {
        val context = LocalContext.current
        val activity = context as? Activity
        val lifecycleOwner = LocalLifecycleOwner.current
        val scope = rememberCoroutineScope()
        val drawerState = rememberDrawerState(DrawerValue.Closed)

        // Si abrieron la app al conectar una cámara USB o al abrir un archivo con
        // «Abrir con ON App», arranca en esa pestaña.
        val openedFromUsb = activity?.intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        val openedFromMedia = activity?.intent?.action == Intent.ACTION_VIEW
        var screen by rememberSaveable {
            mutableStateOf(
                when {
                    openedFromUsb -> Screen.UVC
                    openedFromMedia -> Screen.MULTIMEDIA
                    else -> Screen.HOME
                }
            )
        }
        val on = remember { OnProtocol(context.applicationContext) }

        /** Cambia de pantalla cuidando que la cámara siga emitiendo donde corresponde. */
        val open: (Screen) -> Unit = { target ->
            screen = target
            if (target == Screen.CAMERA) {
                on.startCamera()
            } else {
                // La cámara sigue abierta mientras ON esté al aire: así la fuente no
                // se corta al abrir el monitor ni otra pestaña.
                on.stopCamera()
            }
        }

        // Permiso USB: apenas se conecta la cámara la app pide el acceso, aunque no
        // se esté en la pestaña Cámara USB. Si no se pide, el sistema no muestra el
        // aviso y el dispositivo queda sin autorizar (sólo lo abre otra app).
        val usbPermissionAction = remember { "${context.packageName}.USB_PERMISSION" }
        DisposableEffect(Unit) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
                    OnCameras.list(context)
                        .filter { !it.hasPermission }
                        .forEach { OnCameras.requestPermission(context, it, usbPermissionAction) }
                }
            }
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            onDispose { runCatching { context.unregisterReceiver(receiver) } }
        }

        LaunchedEffect(usbAttachSignal.intValue) {
            if (usbAttachSignal.intValue > 0) screen = Screen.UVC
        }

        // Un archivo abierto con «Abrir con ON App» lleva a Multimedia, que lo emite.
        LaunchedEffect(incomingMedia.size) {
            if (incomingMedia.isNotEmpty()) screen = Screen.MULTIMEDIA
        }

        // El visor de cámara ocupa toda la pantalla: en él se ocultan las barras del
        // sistema en portrait y en landscape. En el resto de pantallas se muestran.
        LaunchedEffect(screen, drawerState.isOpen) {
            setSystemBarsVisible(activity, screen != Screen.CAMERA || drawerState.isOpen)
        }
        DisposableEffect(Unit) {
            onDispose {
                setSystemBarsVisible(activity, true)
                on.stopCamera()
            }
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                MenuSheet(
                    screen = screen,
                    version = on.version,
                    onSelect = { target ->
                        open(target)
                        scope.launch { drawerState.close() }
                    }
                )
            }
        ) {
            Box(Modifier.fillMaxSize()) {
                when (screen) {
                    Screen.HOME -> ToolsHome(
                        onOpen = open,
                        onMenu = { scope.launch { drawerState.open() } }
                    )
                    Screen.CAMERA -> CameraScreen(
                        onMenu = { scope.launch { drawerState.open() } }
                    )
                    Screen.SETTINGS -> OnSettingsTab(
                        onMenu = { scope.launch { drawerState.open() } }
                    )
                    Screen.SCREEN -> ScreenTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.MULTIMEDIA -> MediaTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.UVC -> UvcTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.AUDIO -> AudioTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.MONITOR -> MonitorTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.ROUTER -> RouteTab(onMenu = { scope.launch { drawerState.open() } })
                    Screen.DISCOVERY -> DiscoveryTab(onMenu = { scope.launch { drawerState.open() } })
                }

                // Con la cámara al aire el resto de la app sigue usable: este aviso
                // recuerda qué se está emitiendo y vuelve al visor con un toque.
                if (screen != Screen.CAMERA && !pipActive.value && !monitorClean.value &&
                    on.running
                ) {
                    LivePill(
                        on = on.running,
                        onOpen = {
                            on.startCamera()
                            screen = Screen.CAMERA
                        },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(top = 8.dp)
                )
            }
        }
    }

    // ------------------------------------------------------ estado de la cámara --

    /** La app está en ventana flotante (picture-in-picture) mostrando el monitor. */
    private val pipActive = mutableStateOf(false)

    /** El monitor está en vista limpia: no se superpone ningún aviso de emisión. */
    private val monitorClean = mutableStateOf(false)

    /** Aviso flotante de emisión: se muestra sobre las demás pestañas mientras la
     * cámara sigue transmitiendo como fuente ON.
     */
    @Composable
    private fun LivePill(
        on: Boolean,
        onOpen: () -> Unit,
        modifier: Modifier = Modifier
    ) {
        Row(
            modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xFF00B300))  // Green color
                .border(1.dp, Color(0xFF00FF00).copy(alpha = 0.65f), RoundedCornerShape(50))
                .clickable { onOpen() }
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFF00FF00)))
            Text(
                buildString {
                    append("EN VIVO")
                    if (on) append(" · ON")
                },
                fontSize = 10.sp,
                fontWeight = androidx.compose.runtime.FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1
            )
        }
    }

    /** Pone la app en ventana flotante con la forma del vídeo del monitor. */
    private fun enterPip(activity: Activity?, aspect: Float = 16f / 9f) {
        if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (activity.isInPictureInPictureMode) return
        runCatching {
            val ratio = if (aspect >= 1f) Rational(16, 9) else Rational(9, 16)
            val params = androidx.activity.media PictureInPictureParams.Builder()
                .setAspectRatio(ratio)
                .build()
            activity.enterPictureInPictureMode(params)
        }
    }

    /** Último fallo no controlado, para mostrarlo en el estado de la cámara. */
    private var lastCrashText: String? = null

    /** Finder de ON compartido por toda la app: no se destruye nunca. */

    /** Estado compartido entre el visor y la pantalla de ajustes. */
    private class OnUi(val appContext: Context) {
        val session = OnSession(appContext)
        val previewView = androidx.camera.view.PreviewView(appContext).apply {
            implementationMode = androidx.camera.view.PreviewView.ImplementationMode.COMPATIBLE
            scaleType = androidx.camera.view.PreviewView.ScaleType.FIT_CENTER
        }

        /** Superficie del pipeline Camera2 (lentes físicas que CameraX no expone). */
        val surfaceView = android.view.SurfaceView(appContext)

        /** Visor propio: dibuja los cuadros de la cámara sin recomponer la pantalla. */
        val cameraView = OnPreviewView(appContext)

        /** Preferencias de las salidas en vivo (se configuran desde el menú). */
        val prefs = appContext.getSharedPreferences("on_app", Context.MODE_PRIVATE)

        init {
            session.setSurfaceView(surfaceView)
        }

        var running by mutableStateOf(false)
        var previewing by mutableStateOf(false)
        // Lente física oculta abierta con Camera2: su vista va en un SurfaceView propio.
        var camera2Active by mutableStateOf(false)
        var status by mutableStateOf("Vista previa")

        init {
            lastCrashText?.let { status = "Último fallo: $it" }
        }
        var facing by mutableIntStateOf(androidx.camera.core.CameraSelector.LENS_FACING_BACK)
        // Calidad, encuadre, audio y nombre salen de las preferencias: lo elegido en
        // «Ajustes ON» sigue ahí en la próxima apertura.
        var height by mutableIntStateOf(prefs.getInt("quality_height", 1080))
        var fps by mutableIntStateOf(prefs.getInt("quality_fps", 30))
        // Encuadre de la fuente ON: 16:9 recorta el sensor, 4:3 usa el sensor completo.
        var fullSensor by mutableStateOf(prefs.getBoolean("full_sensor", false))
        // La barra de zoom arranca cerrada: el visor queda despejado y la barra
        // sólo aparece cuando se pide desde el dock.
        var zoomShown by mutableStateOf(false)
        var withAudio by mutableStateOf(prefs.getBoolean("with_audio", true))
        var audioSource by mutableStateOf(
            androidx.media3.common.audio.AudioSource.values().first { it.name == prefs.getString("audio_source", androidx.media3.common.audio.AudioSource.MICROPHONE.name) }
        )
        var muted by mutableStateOf(false)
        var grid by mutableStateOf(true)
        var lenses by mutableStateOf(emptyList<OnCameraLens>())
        var lensIndex by mutableIntStateOf(0)
        var recording by mutableStateOf(false)
        var recordSeconds by mutableIntStateOf(0)
        var recordNotice by mutableStateOf<String?>(null)
        var connections by mutableIntStateOf(0)
        // Relación real del cuadro que entrega la lente (alto / ancho en vertical).
        var previewAspect by mutableFloatStateOf(0f)
        var zoom by mutableFloatStateOf(1f)
        var minZoom by mutableFloatStateOf(1f)
        var maxZoom by mutableFloatStateOf(1f)
        var exposure by mutableIntStateOf(0)
        var exposureRange by mutableStateOf(0..0)
        // Fps reales del sensor y nivel del micrófono para el medidor del visor.
        var measuredFps by mutableFloatStateOf(0f)
        var audioLevelLeft by mutableFloatStateOf(0f)
        var audioLevelRight by mutableFloatStateOf(0f)
        var audioGain by mutableFloatStateOf(prefs.getFloat("audio_gain", 1f))
        var version by mutableStateOf("")
        var ndiName by mutableStateOf(
            prefs.getString("on_name", defaultOnName).orEmpty().ifBlank { defaultOnName }
        )

        // Controles pro: arrancan cerrados para no tapar el visor.
        var proOpen by mutableStateOf(false)
        var proParam by mutableStateOf(ProParam.EV)

        // ISO y obturación se manejan por separado, como en la cámara del sistema:
        // al tocar uno queda manual y el otro sigue en automático compensando el brillo.
        var isoManual by mutableStateOf(false)
        var shutterManual by mutableStateOf(false)
        var autoIso by mutableIntStateOf(400)
        var autoShutterDen by mutableIntStateOf(60)
        var isoIndex by mutableIntStateOf(0)
        var shutterIndex by mutableIntStateOf(0)
        var evIndex by mutableIntStateOf(0)
        var wbIndex by mutableIntStateOf(0)
        var focusIndex by mutableIntStateOf(0)
        var exposureStep by mutableFloatStateOf(1f / 3f)
        var isoRange by mutableStateOf(100..6400)
        var shutterDen by mutableIntStateOf(30)
        var focusManual by mutableStateOf(false)
        var focusDistance by mutableFloatStateOf(0f)
        var minFocusDistance by mutableFloatStateOf(0f)
        var wbMode by mutableIntStateOf(androidx.camera.control.CaptureRequest.CONTROL_AWB_MODE_AUTO)
        var torch by mutableStateOf(false)
        var torchAvailable by mutableStateOf(false)

        /** Hay algún parámetro en manual: la exposición automática está apagada. */
        val aeManual: Boolean get() = isoManual || shutterManual
    }

    /** Pasos fotográficos: la regla se mueve de marca en marca, sin saltos raros. */
    private val isoStops = listOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
        1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400
    )
    private fun OnUi.isoValues(): List<Int> = isoStops.filter { it in isoRange }.ifEmpty { isoStops }

    private fun OnUi.shutterValues(): List<Int> =
        session.shutterValues(fps).ifEmpty { listOf(fps) }

    private fun OnUi.evCount(): Int =
        (exposureRange.last - exposureRange.first + 1).coerceAtLeast(1)

    private fun OnUi.wbLabel(): String =
        wbPresets[wbIndex.coerceIn(0, wbPresets.lastIndex)].first

    /** ISO que se está usando: el elegido a mano o el que compensa la exposición. */
    private fun OnUi.effectiveIso(): Int {
        val stops = isoValues()
        return if (isoManual) stops[isoIndex.coerceIn(0, stops.lastIndex)]
        else autoIso.coerceIn(stops.first(), stops.last())
    }

    /** Denominador de obturación en uso (1/den segundos). */
    private fun OnUi.effectiveShutterDen(): Int {
        val speeds = shutterValues()
        return if (shutterManual) speeds[shutterIndex.coerceIn(0, speeds.lastIndex)]
        else autoShutterDen.coerceIn(speeds.min(), speeds.max())
    }

    /** Etiqueta de EV: «0» en el centro y con signo a los lados. */
    private fun evText(index: Int, step: Float): String {
        val ev = index * step
        return if (abs(ev) < 0.01f) "0" else String.format("%+.1f", ev)
    }

    /** Rótulo de una marca de la regla: solo EV lleva números, cada 2 pasos. */
    private fun OnUi.proTickLabel(index: Int): String? {
        if (proParam != ProParam.EV) return null
        val ev = (exposureRange.first + index) * exposureStep
        val rounded = ev.roundToInt()
        if (abs(ev - rounded) > 0.02f) return null
        if (rounded % 2 != 0) return null
        return if (rounded == 0) "0" else String.format("%+d", rounded)
    }

    /** Cada parámetro indica si está en automático (como el icono «A» de MIUI). */
    private fun OnUi.proAuto(param: ProParam): Boolean = when (param) {
        ProParam.EV -> !aeManual
        ProParam.SHUTTER -> !shutterManual
        ProParam.ISO -> !isoManual
        ProParam.WB -> wbMode == CaptureRequest.CONTROL_AWB_MODE_AUTO
        ProParam.FOCUS -> !focusManual
    }

    /** Valor que muestra cada celda de la tira. */
    private fun OnUi.proValue(param: ProParam): String = when (param) {
        ProParam.EV -> if (aeManual) "—" else evText(evIndex, exposureStep)
        ProParam.SHUTTER -> "1/${effectiveShutterDen()}"
        ProParam.ISO -> effectiveIso().toString()
        ProParam.WB -> wbLabel()
        ProParam.FOCUS -> when {
            !focusManual -> "AF"
            focusDistance <= 0.01f -> "MF ∞"
            else -> String.format("MF %.2fm", 1f / focusDistance)
        }
    }

    private fun OnUi.proCount(): Int = when (proParam) {
        ProParam.EV -> evCount()
        ProParam.SHUTTER -> shutterValues().size
        ProParam.ISO -> isoValues().size
        ProParam.WB -> wbPresets.size
        ProParam.FOCUS -> if (minFocusDistance > 0f) focusSteps else 1
    }

    private fun OnUi.proIndex(): Int = when (proParam) {
        ProParam.EV -> evIndex - exposureRange.first
        ProParam.SHUTTER -> shutterIndex
        ProParam.ISO -> isoIndex
        ProParam.WB -> wbIndex
        ProParam.FOCUS -> focusIndex
    }

    private fun OnUi.proMin(): String = when (proParam) {
        ProParam.EV -> String.format("%+.1f", exposureRange.first * exposureStep)
        ProParam.SHUTTER -> "1/${shutterValues().first()}"
        ProParam.ISO -> isoValues().first().toString()
        ProParam.WB -> wbPresets.first().first
        ProParam.FOCUS -> "∞"
    }

    private fun OnUi.proMax(): String = when (proParam) {
        ProParam.EV -> String.format("%+.1f", exposureRange.last * exposureStep)
        ProParam.SHUTTER -> "1/${shutterValues().last()}"
        ProParam.ISO -> isoValues().last().toString()
        ProParam.WB -> wbPresets.last().first
        ProParam.FOCUS ->
            if (minFocusDistance > 0f) String.format("%.1fm", 1f / minFocusDistance) else "∞"
    }

    /** Aplica el valor elegido en la regla al parámetro seleccionado. */
    private fun OnUi.setProIndex(value: Int) {
        when (proParam) {
            ProParam.EV -> {
                evIndex = (exposureRange.first + value)
                    .coerceIn(exposureRange.first, exposureRange.last)
                applyEvComp()
            }
            ProParam.SHUTTER -> {
                shutterIndex = value
                shutterManual = true
                applyManualExposure()
            }
            ProParam.ISO -> {
                isoIndex = value
                isoManual = true
                applyManualExposure()
            }
            ProParam.WB -> {
                wbIndex = value
                applyWhiteBalance()
            }
            ProParam.FOCUS -> {
                focusIndex = value
                applyManualFocus()
            }
        }
    }

    private fun OnUi.applyManualExposure() {
        val stops = isoValues()
        val speeds = shutterValues()
        isoIndex = isoIndex.coerceIn(0, stops.lastIndex)
        shutterIndex = shutterIndex.coerceIn(0, speeds.lastIndex)
        shutterDen = speeds[shutterIndex]
        autoIso = autoIso.coerceIn(stops.first(), stops.last())
        autoShutterDen = autoShutterDen.coerceIn(speeds.min(), speeds.max())
        if (!isoManual && !shutterManual) {
            // Todo automático: manda la cámara y solo se aplica la compensación EV.
            session.setManualExposure(false)
            session.setExposure(evIndex.coerceIn(exposureRange.first, exposureRange.last))
            return
        }
        session.setManualExposureValues(effectiveIso(), 1_000_000_000L / effectiveShutterDen())
    }

    /** Cuando solo uno de los dos está en manual, el otro se ajusta solo para que el
     * cuadro no salte a negro ni a blanco (ISO u obturación automáticas).
     */
    private fun OnUi.autoExpose() {
        if (isoManual == shutterManual) return
        val luma = session.averageLuma
        if (luma <= 0.002f) return
        // 0,45 de luma equivale a un gris medio correctamente expuesto en vídeo.
        val stops = (ln(0.45f / luma) / ln(2f)).coerceIn(-0.4f, 0.4f)
        if (abs(stops) < 0.05f) return
        val factor = 2.0.pow(stops.toDouble())
        if (!isoManual) {
            val stopsList = isoValues()
            val next = (autoIso * factor).roundToInt()
                .coerceIn(stopsList.first(), stopsList.last())
            if (next == autoIso) return
            autoIso = next
        } else {
            val speeds = shutterValues()
            val ns = (1_000_000_000.0 / autoShutterDen * factor).toLong()
            val den = (1_000_000_000.0 / ns.coerceAtLeast(1L)).roundToInt()
                .coerceIn(speeds.min(), speeds.max())
            if (den == autoShutterDen) return
            autoShutterDen = den
        }
        applyManualExposure()
    }

    private fun OnUi.applyEvComp() {
        isoManual = false
        shutterManual = false
        session.setManualExposure(false)
        exposure = evIndex.coerceIn(exposureRange.first, exposureRange.last)
        session.setExposure(exposure)
    }

    private fun OnUi.applyWhiteBalance() {
        wbMode = wbPresets[wbIndex.coerceIn(0, wbPresets.lastIndex)].second
        session.setWhiteBalance(wbMode)
    }

    private fun OnUi.applyManualFocus() {
        focusManual = true
        focusDistance = minFocusDistance * focusIndex / (focusSteps - 1).toFloat()
        session.setManualFocus(true, focusDistance)
    }

    /** Botón «A»: devuelve el parámetro seleccionado a automático. */
    private fun OnUi.resetProParam() {
        when (proParam) {
            ProParam.EV -> {
                evIndex = 0.coerceIn(exposureRange.first, exposureRange.last)
                exposure = evIndex
                applyEvComp()
            }
            ProParam.ISO -> {
                isoManual = false
                applyManualExposure()
            }
            ProParam.SHUTTER -> {
                shutterManual = false
                applyManualExposure()
            }
            ProParam.WB -> {
                wbIndex = 0
                applyWhiteBalance()
            }
            ProParam.FOCUS -> {
                focusManual = false
                focusDistance = 0f
                session.setManualFocus(false, 0f)
            }
        }
    }

    /** Vuelve a aplicar los ajustes pro tras reiniciar la sesión. */
    private fun OnUi.applyPro() {
        applyManualExposure()
        session.setManualFocus(focusManual, focusDistance)
        session.setWhiteBalance(wbMode)
    }

    /** Combinaciones de resolución y fps que recorre el chip de calidad. */
    private val cameraQualityPresets = listOf(
        2160 to 30,
        1080 to 60,
        1080 to 50,
        1080 to 30,
        1080 to 25,
        1080 to 24,
        720 to 60,
        720 to 30
    )

    /** Pasa a la siguiente combinación de resolución y fps. */
    private fun OnUi.cycleQuality(lifecycleOwner: LifecycleOwner) {
        val current = cameraQualityPresets.indexOfFirst { it.first == height && it.second == fps }
        val next = cameraQualityPresets[(current + 1).mod(cameraQualityPresets.size)]
        height = next.first
        fps = next.second
        saveTransmissionSettings()
        restart(lifecycleOwner)
    }

    /** Ganancia del micrófono: 1×, 2×, 4× y 8×. */
    private val audioGainSteps = listOf(1f, 2f, 4f, 8f)

    private fun OnUi.cycleAudioGain() {
        val index = audioGainSteps.indexOfFirst { abs(it - audioGain) < 0.01f }
        val next = audioGainSteps[(index + 1).mod(audioGainSteps.size)]
        audioGain = next
        session.setAudioGain(next)
        saveTransmissionSettings()
    }

    /** Nombre por defecto de la fuente cámara. */
    private const val defaultOnName = "ON Mobile"

    /** Nombre limpio para ON: sin espacios sobrantes y con un tope de 60 caracteres. */
    private fun cleanOnName(raw: String): String =
        raw.trim().replace("\\n", " ").take(60).ifBlank { defaultOnName }

    /** Guarda en preferencias todo lo que se configura en «Ajustes ON». */
    private fun OnUi.saveTransmissionSettings() {
        prefs.edit()
            .putString("on_name", ndiName)
            .putInt("quality_height", height)
            .putInt("quality_fps", fps)
            .putBoolean("full_sensor", fullSensor)
            .putBoolean("with_audio", withAudio)
            .putString("audio_source", audioSource.name)
            .putFloat("audio_gain", audioGain)
            .apply()
    }

    /** Renombra la fuente; al aire la emisión se reinicia para anunciar el nombre nuevo. */
    private fun OnUi.setOnName(raw: String, lifecycleOwner: LifecycleOwner) {
        val clean = cleanOnName(raw)
        if (clean == ndiName) return
        ndiName = clean
        saveTransmissionSettings()
        restart(lifecycleOwner)
    }

    /** Fija resolución y fps de la fuente y reinicia el pipeline si hace falta. */
    private fun OnUi.setQuality(newHeight: Int, newFps: Int, lifecycleOwner: LifecycleOwner) {
        if (height == newHeight && fps == newFps) return
        height = newHeight
        fps = newFps
        saveTransmissionSettings()
        restart(lifecycleOwner)
    }

    /** Enciende o apaga el micrófono de la fuente ON. */
    private fun OnUi.setAudioSource(source: androidx.media3.common.audio.AudioSource, lifecycleOwner: LifecycleOwner) {
        when (source) {
            androidx.media3.common.audio.AudioSource.MICROPHONE -> {
                if (withAudio && !muted) return
                withAudio = true
                muted = false
            }
            androidx.media3.common.audio.AudioSource.SYSTEM -> {
                if (!withAudio) return
                withAudio = true
                muted = false
            }
            androidx.media3.common.audio.AudioSource.MIXED -> {
                if (withAudio && !muted) return
                withAudio = true
                muted = false
            }
        }
        saveTransmissionSettings()
        if (previewing) restart(lifecycleOwner) else session.setAudioEnabled(withAudio)
    }

    // ---------------------------------------------------------------- cámara ----

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private fun hasCameraPermissions(context: Context): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    @Composable
    private fun CameraScreen(
        on: OnUi,
        lifecycleOwner: LifecycleOwner,
        onMenu: () -> Unit
    ) {

        var previewing by mutableStateOf(false)
        var running by mutableStateOf(false)

        LaunchedEffect(Unit) {
            if (previewing) return
            // Antes de crear los sockets de ON, todo el proceso va por la Wi-Fi.
            ensureLocalBinding(LocalContext.current)
            // Si el lock se perdió (Wi-Fi reiniciado o un GC), se vuelve a pedir antes
            // de abrir la cámara: sin él la fuente ON no se anuncia en la red.
            MulticastLock.ensure(LocalContext.current)
            on.session.onStatus = { status = it }
            on.session.onRecordingStarted = {
                recording = true
                recordSeconds = 0
            }
            on.session.onRecordingFinished = { message ->
                recording = false
                recordNotice = message
            }
            on.session.onCameraReady = {
                Handler(Looper.getMainLooper()).post { refreshLens() }
            }
            on.session.onPreviewFrame = { bitmap -> on.cameraView.setFrame(bitmap) }
            on.session.onAudioLevel = { left, right ->
                audioLevelLeft = left
                audioLevelRight = right
            }
            on.session.start(previewView, lifecycleOwner, on.cameraRequest())
            // La ganancia elegida en «Ajustes ON» se aplica en cada apertura.
            on.session.setAudioGain(audioGain)
            previewing = true
            status = "Vista previa"
            previewView.scaleType = androidx.camera.view.PreviewView.ScaleType.FILL_CENTER
            Handler(Looper.getMainLooper()).postDelayed({ refreshLens() }, 1200)
        }

        // ... (resto del componente CameraScreen simplificado para este ejemplo)
        Column(Modifier.fillMaxSize()) {
            Text("ON Camera Screen", modifier = Modifier.fillMaxSize(), color = Color.White)
        }
    }

    // ---------------------------------------------------------------- estado visual --

    private enum class Screen {
        HOME, CAMERA, SETTINGS, SCREEN, MULTIMEDIA, UVC, AUDIO, MONITOR, ROUTER, DISCOVERY
    }

    /** Tipo de fuente de audio para la emisión ON. */
    private enum class AudioSource {
        MICROPHONE,
        SYSTEM,
        MIXED
    }

    /** Cámara USB conectada con la app ya abierta: lleva al visor de esa fuente. */
    private val usbAttachSignal = mutableIntStateOf(0)

    /** Archivos abiertos con «Abrir con ON App»; la pestaña Multimedia los consume. */
    private val incomingMedia = rememberSaveable { mutableStateListOf<android.net.Uri>() }

    /** Guarda el archivo de un intent ACTION_VIEW para que Multimedia lo emita. */
    private fun collectViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (incomingMedia.none { it == uri }) incomingMedia.add(uri)
    }

    // ------------------------------------------------------------------- raíz ---

    @Composable
    private fun OnAppTheme(content: @Composable () -> Unit) {
        val OnColors = androidx.compose.material3.lightColorScheme(
            primary = Color(0xFF00B300),  // Green
            onPrimary = Color(0xFF050505),
            primaryContainer = Color(0xFFCCFFCC),
            onPrimaryContainer = Color(0xFF004D00),
            secondary = Color(0xFF84FF84),
            background = Color(0xFF001F00),
            onBackground = Color(0xFFCCFFCC),
            surface = Color(0xFF002B00),
            onSurface = Color(0xFFCCFFCC),
            surfaceVariant = Color(0xFF003D00),
            onSurfaceVariant = Color(0xFF88FF88)
        )
        androidx.compose.material3.MaterialTheme(colorScheme = OnColors, content = content)
    }

    @Composable
    private fun OnBackdrop(content: @Composable () -> Unit) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF001F00),
                        OnColors.surface,
                        Color(0xFF001400)
                    )
                )
            )
        ) {
            content()
        }
    }

    // ... (resto de componentes simplificados para este ejemplo)
    // ToolsHome, CameraScreen, OnSettingsTab, MediaTab, etc. serían similares a la app NDI
    // pero con el tema verde y ajustes para el protocolo ON

    // ---------------------------------------------------------------- cámara ----

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private fun hasCameraPermissions(context: Context): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    // ... (métodos adicionales simplificados)

    // ---------------------------------------------------------------- menú --

    private enum class ProParam {
        EV, SHUTTER, ISO, WB, FOCUS
    }

    // Ísos y pasos de obturación
    private val isoStops = listOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
        1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400
    )

    private val focusSteps = 30

    // Rótulos de WB
    private val wbPresets = listOf(
        Pair("Automático", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_AUTO),
        pair("Sol", "Daylight"),
        pair("Nublado", "Cloudy"),
        pair("Sombra", "Tungsten"),
        pair("Fluorescente", "Fluorescent"),
        pair("Luz de día", "Daylight")
    )
}