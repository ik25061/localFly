package com.example.localfly

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.ExifInterface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.bumptech.glide.Glide
import com.example.localfly.fragments.*
import com.example.localfly.network.ApiConfig
import com.example.localfly.network.LikeStateStore
import com.example.localfly.network.MetadataSyncManager
import com.example.localfly.network.PlaylistSyncManager
import com.example.localfly.network.RescanManager
import com.example.localfly.network.RetrofitClient
import com.example.localfly.network.ServerReachability
import com.example.localfly.network.SessionManager
import com.example.localfly.network.SongAdminStore
import com.example.localfly.utils.CoverPlaceholder
import com.example.localfly.utils.FontApplier
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.*
import kotlin.math.max

@UnstableApi
class MainActivity : AppCompatActivity() {

    private lateinit var bottomNav: BottomNavigationView
    private lateinit var sessionManager: SessionManager
    private lateinit var rescanProgressLayout: View
    private lateinit var rescanProgressBar: ProgressBar
    private lateinit var rescanMessage: TextView

    // Mini reproductor
    private lateinit var miniPlayer: View
    private lateinit var miniPlayerInfo: View
    private lateinit var ivMiniCover: ImageView
    private lateinit var tvNowPlayingTitle: TextView
    private lateinit var tvNowPlayingArtist: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnMiniLike: ImageButton
    private lateinit var btnMiniDislike: ImageButton
    private lateinit var btnNext: ImageButton

    private val serverBaseUrl get() = ApiConfig.BASE_URL

    var playbackService: PlaybackService? = null
        private set
    private var isBound = false

    private lateinit var connectivityManager: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var isServerOnline = false
    private var connectivityPollJob: Job? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op: la notif. de MediaSession no depende de esto */ }

    // ===== SERVICE CONNECTION =====
    /**
     * Observadores del estado de reproducción (descargas, listas...).
     * `onStateChanged` del servicio es de un solo suscriptor y NowPlayingActivity
     * lo pisa al abrirse: este multiplexor mantiene vivos a los fragmentos
     * (p. ej. Descargas se refresca solo cuando una canción se auto-elimina).
     */
    private val playbackObservers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addPlaybackObserver(observer: () -> Unit) {
        if (!playbackObservers.contains(observer)) playbackObservers.add(observer)
    }

    fun removePlaybackObserver(observer: () -> Unit) {
        playbackObservers.remove(observer)
    }

    private fun notifyPlaybackObservers() {
        for (observer in playbackObservers) {
            try { observer() } catch (_: Exception) { }
        }
    }

    /** Notificación única de cambio de estado (mini reproductor + observadores). */
    private fun onPlaybackStateChanged() {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            refreshMiniPlayer()
            notifyPlaybackObservers()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as PlaybackService.LocalBinder
            playbackService = binder.getService()
            isBound = true
            playbackService?.onStateChanged = { onPlaybackStateChanged() }
            refreshMiniPlayer()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        sessionManager = SessionManager(this)
        applyFontScale()

        super.onCreate(savedInstanceState)

        SongAdminStore.ensureContext(applicationContext)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Punto 1: sin esto, el sistema pinta su propia franja gris encima de
        // nuestro fondo personalizado en la barra de estado/navegación.
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        setContentView(R.layout.activity_main)

        bottomNav = findViewById(R.id.bottomNavigation)
        rescanProgressLayout = findViewById(R.id.layoutRescanProgress)
        rescanProgressBar = findViewById(R.id.pbRescan)
        rescanMessage = findViewById(R.id.tvRescanMessage)

        setupNavigation()
        setupMiniPlayer()
        setupRescanObserver()
        setupSystemBars()
        setupServerConnectivityMonitoring()
        requestNotificationPermissionIfNeeded()

        applyBackgroundAppearance()
        FontApplier.apply(window.decorView, sessionManager.getFontFamily())

        if (savedInstanceState == null) {
            replaceFragment(HomeFragment())
            handleIntent(intent)
        }

        // Sin servidor solo tiene sentido la pestaña de Descargas: se aplica con
        // el último estado conocido y se corrige en cuanto responda el ping.
        applyConnectivityNavigation(ServerReachability.isOnline)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val current = supportFragmentManager.findFragmentById(R.id.container)
                // Sin servidor la raíz de la app es Descargas (el resto de
                // pestañas están ocultas), así que "atrás" no debe llevar a Inicio.
                val online = ServerReachability.isOnline
                val atRoot = if (online) current is HomeFragment else current is DownloadsFragment
                if (!atRoot) {
                    bottomNav.selectedItemId = if (online) R.id.nav_home else R.id.nav_downloads
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // Punto 5: aplica de verdad el tamaño de letra elegido en Ajustes.
    // Antes se llamaba desde applyAppSettings(); esa función se perdió y con
    // ella la única línea que realmente escalaba la tipografía del sistema.
    private fun applyFontScale() {
        val scale = when (sessionManager.getTextSize()) {
            "Extra pequeño" -> 0.75f
            "Normal" -> 1.0f
            "Grande" -> 1.25f
            "Extra grande" -> 1.45f
            else -> 1.0f
        }
        val configuration = resources.configuration
        configuration.fontScale = scale
        val metrics = resources.displayMetrics
        @Suppress("DEPRECATION")
        metrics.scaledDensity = configuration.fontScale * metrics.density
        @Suppress("DEPRECATION")
        resources.updateConfiguration(configuration, metrics)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Punto 4: además del margen inferior para la barra de navegación, se
    // restaura el padding superior para la barra de estado/notch — sin esto
    // el contenido de cada pantalla queda pegado arriba del todo.
    private fun setupSystemBars() {
        val root = findViewById<View>(R.id.rootMain)
        val container = findViewById<View>(R.id.container)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            container?.setPadding(systemBars.left, systemBars.top, systemBars.right, 0)
            bottomNav.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = systemBars.bottom + (8 * resources.displayMetrics.density).toInt()
            }
            insets
        }
    }

    private fun setupNavigation() {
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> replaceFragment(HomeFragment())
                R.id.nav_search -> replaceFragment(SearchFragment())
                R.id.nav_downloads -> replaceFragment(DownloadsFragment())
                R.id.nav_playlists -> replaceFragment(PlaylistsFragment())
                R.id.nav_ai -> replaceFragment(AIFragment())
                else -> false
            }
            true
        }
    }

    /**
     * Oculta las pestañas que dependen del servidor (Inicio, Buscador, Listas y
     * Asistente) mientras el servidor no responda: sin conexión solo tiene
     * sentido "Descargas". Al volver la conexión se restauran todas y no se
     * fuerza ningún cambio de pantalla (el usuario sigue donde estaba).
     */
    private fun applyConnectivityNavigation(online: Boolean) {
        if (!::bottomNav.isInitialized) return
        // El monitor de conectividad puede invocar esto desde un hilo propio
        // (NetworkCallback) o al terminar una comprobación en segundo plano:
        // tocar la vista del menú fuera del hilo principal provoca
        // CalledFromWrongThreadException.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { applyConnectivityNavigation(online) }
            return
        }

        listOf(R.id.nav_home, R.id.nav_search, R.id.nav_playlists, R.id.nav_ai).forEach { id ->
            bottomNav.menu.findItem(id)?.isVisible = online
        }
        bottomNav.menu.findItem(R.id.nav_downloads)?.isVisible = true

        if (online) return

        // Offline: asegurarse de que lo que se ve es Descargas (la pantalla
        // actual podría ser Inicio u otra sección que ya no está accesible).
        // Solo si la actividad está en primer plano: si está en segundo plano
        // (p. ej. con el reproductor a pantalla completa abierto mientras
        // suena la música) onSaveInstanceState ya pasó y un commit() lanzaría
        // "Can not perform this action after onSaveInstanceState", cerrando la
        // app. Al volver a primer plano (onResume) se reaplica este estado.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val current = supportFragmentManager.findFragmentById(R.id.container)
        if (current !is DownloadsFragment) {
            bottomNav.selectedItemId = R.id.nav_downloads
            // Refuerzo: si por lo que sea la selección no cambió el fragmento
            // (el ítem está oculto), se muestra Descargas directamente.
            if (supportFragmentManager.findFragmentById(R.id.container) !is DownloadsFragment) {
                replaceFragment(DownloadsFragment())
            }
        }
    }

    /** Punto único de actualización del estado "servidor alcanzable". */
    private fun setServerOnline(online: Boolean) {
        ServerReachability.isOnline = online
        isServerOnline = online
        applyConnectivityNavigation(online)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == "com.example.localfly.ACTION_OPEN_ARTIST") {
            val artistName = intent.getStringExtra("artist_name")
            if (!artistName.isNullOrBlank()) {
                openArtistByName(artistName)
            }
        }
    }

    private fun openArtistByName(name: String) {
        lifecycleScope.launch {
            try {
                val response = RetrofitClient.api.getArtists(sessionManager.getUserId(), search = name)
                if (response.isSuccessful && response.body() != null) {
                    val artists = response.body()!!.items
                    val match = artists.find { it.name.equals(name, ignoreCase = true) } ?: artists.firstOrNull()
                    if (match != null) {
                        val fragment = CollectionDetailFragment.newInstance(match.id, match.name, "ARTIST", match.coverId)
                        replaceFragment(fragment, addToBackStack = true)
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error opening artist from intent", e)
            }
        }
    }

    private fun replaceFragment(fragment: Fragment, addToBackStack: Boolean = false): Boolean {
        if (isFinishing || isDestroyed) return false
        // Tras onSaveInstanceState (actividad en segundo plano) un commit()
        // lanza IllegalStateException ("Can not perform this action after
        // onSaveInstanceState"). Se descarta la operación en ese caso para no
        // cerrar la app; la navegación se reajusta al volver a primer plano.
        if (supportFragmentManager.isStateSaved) return false
        val transaction = supportFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
        if (addToBackStack) transaction.addToBackStack(null)
        transaction.commit()
        supportFragmentManager.executePendingTransactions()
        FontApplier.apply(window.decorView, sessionManager.getFontFamily())
        return true
    }

    override fun onResume() {
        super.onResume()
        FontApplier.apply(window.decorView, sessionManager.getFontFamily())
        // NowPlayingActivity pisa `onStateChanged` mientras está abierta; al
        // volver aquí volvemos a ser los dueños para que el mini reproductor y
        // los fragmentos (p. ej. Descargas) sigan refrescándose.
        if (isBound) playbackService?.onStateChanged = { onPlaybackStateChanged() }
        refreshMiniPlayer()
        notifyPlaybackObservers()
        // Reaplica el estado de conectividad al volver a primer plano: si el
        // servidor cayó mientras estaba en segundo plano (p.j. con el
        // reproductor abierto) y no se pudo redirigir entonces, se hace ahora.
        applyConnectivityNavigation(isServerOnline)
    }

    // ===== MINI REPRODUCTOR (punto 6) =====

    private fun setupMiniPlayer() {
        miniPlayer = findViewById(R.id.miniPlayer)
        miniPlayerInfo = findViewById(R.id.miniPlayerInfo)
        ivMiniCover = findViewById(R.id.ivMiniCover)
        tvNowPlayingTitle = findViewById(R.id.tvNowPlayingTitle)
        tvNowPlayingArtist = findViewById(R.id.tvNowPlayingArtist)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnMiniLike = findViewById(R.id.btnMiniLike)
        btnMiniDislike = findViewById(R.id.btnMiniDislike)
        btnNext = findViewById(R.id.btnNext)

        miniPlayerInfo.setOnClickListener {
            if (playbackService?.currentSong != null) {
                startActivity(Intent(this, NowPlayingActivity::class.java))
            }
        }
        btnPlayPause.setOnClickListener { playbackService?.togglePlayPause() }
        btnMiniLike.setOnClickListener { playbackService?.toggleLike() }
        btnMiniDislike.setOnClickListener { playbackService?.dislikeCurrentSong() }
        btnNext.setOnClickListener { playbackService?.next() }
    }

    private fun refreshMiniPlayer() {
        val song = playbackService?.currentSong
        if (song == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        tvNowPlayingTitle.text = song.title
        tvNowPlayingArtist.text = if (song.artist != null) "Artista: ${song.artist}" else "Artista desconocido"

        val coverUrl = "$serverBaseUrl/cover/${song.id}"
        Glide.with(this)
            .load(coverUrl)
            .placeholder(CoverPlaceholder.drawable(song.id))
            .error(CoverPlaceholder.drawable(song.id))
            .centerCrop()
            .into(ivMiniCover)

        btnMiniLike.setImageResource(
            if (LikeStateStore.isLiked(song)) R.drawable.ic_like_on else R.drawable.ic_like_off
        )
        btnMiniDislike.setImageResource(R.drawable.ic_dislike_off)

        val isPlaying = playbackService?.player?.isPlaying == true
        btnPlayPause.setImageResource(
            if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        btnNext.alpha = if (playbackService?.hasNext() == true) 1f else 0.4f
    }

    private fun setupRescanObserver() {
        lifecycleScope.launch {
            RescanManager.progress.collect { state ->
                if (state.phase == "idle" || state.phase == "done") {
                    rescanProgressLayout.visibility = View.GONE
                } else {
                    rescanProgressLayout.visibility = View.VISIBLE
                    rescanProgressBar.isIndeterminate = (state.pct <= 0)
                    if (state.pct > 0) rescanProgressBar.progress = state.pct
                    rescanMessage.text = state.message
                }
            }
        }
    }

    // ===== CONECTIVIDAD CON EL SERVIDOR (punto 3) =====
    // No es "hay internet o no": es un ping real y corto a /api/config/ip.
    // ConnectivityManager solo actúa como disparador para revisar antes; además
    // se hace polling cada 15s por si el servidor cae sin que cambie la red
    // del móvil (p. ej. se apaga el PC).
    private fun setupServerConnectivityMonitoring() {
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        lifecycleScope.launch { checkServerReachabilityNow() }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                lifecycleScope.launch { checkServerReachabilityNow() }
            }
            override fun onLost(network: Network) {
                // Android puede emitir onLost al cambiar de Wi-Fi a datos móviles
                // aunque otra red ya esté disponible. No declarar offline a ciegas:
                // volver a comprobar el endpoint configurado antes de cambiar la cola.
                lifecycleScope.launch {
                    delay(1000)
                    checkServerReachabilityNow()
                }
            }
        }
        connectivityManager.registerNetworkCallback(request, networkCallback!!)

        connectivityPollJob?.cancel()
        connectivityPollJob = lifecycleScope.launch {
            while (true) {
                delay(15000)
                checkServerReachabilityNow()
            }
        }
    }

    fun rerollRandomGradient() {
        randomGradientForThisSession = null
        applyBackgroundAppearance()
    }

    private suspend fun checkServerReachabilityNow() {
        val reachable = ServerReachability.isServerReachable()
        val changed = isServerOnline != reachable
        // Actualiza ServerReachability, el flag local y la barra de navegación
        // (sin servidor solo se muestra Descargas).
        setServerOnline(reachable)
        if (!changed || !reachable) return

        // El servidor volvió: sincronizar metadatos pendientes...
        lifecycleScope.launch {
            val pendingLikes = sessionManager.getPendingLikes()
            val pendingDislikes = sessionManager.getPendingDislikes()
            com.example.localfly.utils.LocalLogger.log(
                this@MainActivity,
                "Servidor reconectado: ${pendingLikes.size} likes y ${pendingDislikes.size} dislikes pendientes de sincronizar"
            )
            MetadataSyncManager.syncPendingEdits(sessionManager)
        }

        // ...sincronizar playlists pendientes...
        lifecycleScope.launch {
            PlaylistSyncManager.sync(sessionManager)
            (supportFragmentManager.findFragmentById(R.id.container) as? PlaylistsFragment)?.reloadAfterSync()
        }
        // ...y disparar la auto-descarga inteligente (hasta 500 temas offline).
        lifecycleScope.launch {
            val helper = DownloadManagerHelper.getInstance(this@MainActivity)
            helper.autoDownloadSmart(sessionManager)
        }
    }

    // ===== Fondo personalizado =====

    private var backgroundJob: Job? = null
    private var cachedOriginalBitmap: Bitmap? = null
    private var cachedUriString: String? = null
    private var cachedBlurredBitmap: Bitmap? = null
    private var cachedBlurValue: Int = -1
    private var cachedRotationValue: Int = -1
    private var cachedFitMode: String? = null
    private var compositedBackgroundBitmap: Bitmap? = null

    fun applyBackgroundAppearance() {
        val root = findViewById<View>(R.id.rootMain) ?: return
        backgroundJob?.cancel()

        val mode = sessionManager.getBackgroundMode().lowercase()
        val fallbackSolid = parseColorSafely(sessionManager.getBackgroundSolidColor(), "#121212")
        val alphaPct = sessionManager.getBackgroundAlphaPct()
        val alpha = (alphaPct * 255) / 100

        when (mode) {
            "random_gradient" -> {
                val (start, end) = getOrPickRandomGradientForThisSession()
                val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(start, end)).apply {
                    this.alpha = alpha
                }
                applyFinalBackground(root, base)
            }
            "solid" -> {
                val base = ColorDrawable(fallbackSolid).apply { this.alpha = alpha }
                applyFinalBackground(root, base)
            }
            "gradient" -> {
                val start = parseColorSafely(sessionManager.getBackgroundGradientStart(), "#1DB954")
                val end = parseColorSafely(sessionManager.getBackgroundGradientEnd(), "#121212")
                val base = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(start, end)).apply {
                    this.alpha = alpha
                }
                applyFinalBackground(root, base)
            }
            "image" -> {
                backgroundJob = lifecycleScope.launch {
                    delay(80)
                    val bitmap = withContext(Dispatchers.IO) { buildImageBackgroundBitmap() }
                    val base: Drawable = if (bitmap != null) {
                        BitmapDrawable(resources, bitmap).apply { this.alpha = alpha }
                    } else {
                        ColorDrawable(fallbackSolid).apply { this.alpha = alpha }
                    }
                    applyFinalBackground(root, base)
                }
            }
            else -> {
                applyFinalBackground(root, ColorDrawable(fallbackSolid).apply { this.alpha = 255 })
            }
        }
    }

    // Un degradado aleatorio por apertura de la app — se guarda en memoria
    // (no en SessionManager) para que sea el mismo mientras la app sigue
    // abierta, y distinto la próxima vez que se lance.
    private var randomGradientForThisSession: Pair<Int, Int>? = null

    private val randomGradientPresets = listOf(
        "#4A148C" to "#F06292",
        "#0D47A1" to "#26C6DA",
        "#FF6F00" to "#EC407A",
        "#1B5E20" to "#29B6F6",
        "#6A1B9A" to "#283593",
        "#AD1457" to "#6A1B9A",
        "#004D40" to "#00838F",
        "#BF360C" to "#4A148C",
        "#1A237E" to "#00ACC1",
        "#880E4F" to "#3949AB"
    )

    private fun getOrPickRandomGradientForThisSession(): Pair<Int, Int> {
        randomGradientForThisSession?.let { return it }
        val (s, e) = randomGradientPresets.random()
        val picked = parseColorSafely(s, "#1DB954") to parseColorSafely(e, "#121212")
        randomGradientForThisSession = picked
        return picked
    }

    @Suppress("DEPRECATION")
    private fun applyFinalBackground(root: View, base: Drawable) {
        val finalDrawable: Drawable =
            if (sessionManager.getBackgroundMode().lowercase() == "image") {
                val behindColor = parseColorSafely(sessionManager.getBackgroundOverlayColor(), "#66000000")
                val behindAlpha = (sessionManager.getBackgroundOverlayAlphaPct() * 255) / 100
                val behind = ColorDrawable(behindColor).apply { this.alpha = behindAlpha }
                LayerDrawable(arrayOf(behind, base))
            } else {
                base
            }

        // ANTI-GHOSTING: se pre-compone siempre sobre negro opaco para evitar
        // el efecto "texto fantasma" al hacer scroll con transparencia < 100%.
        val opaqueDrawable: Drawable =
            if (finalDrawable.getOpacity() == PixelFormat.OPAQUE) {
                finalDrawable
            } else {
                compositeOverOpaqueBlack(finalDrawable)
            }

        window.setBackgroundDrawable(opaqueDrawable)
        root.background = null
    }

    private fun compositeOverOpaqueBlack(drawable: Drawable): Drawable {
        val w = max(resources.displayMetrics.widthPixels, 1)
        val h = max(resources.displayMetrics.heightPixels, 1)
        var bitmap = compositedBackgroundBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width != w || bitmap.height != h) {
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            compositedBackgroundBitmap = bitmap
        }
        bitmap.eraseColor(Color.BLACK)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        return BitmapDrawable(resources, bitmap)
    }

    // Punto 7: ahora entrega SIEMPRE un bitmap del tamaño exacto de la
    // pantalla, ya recortado/ajustado según el modo elegido — antes se
    // estiraba sin más al pintarse como fondo de la ventana.
    private fun buildImageBackgroundBitmap(): Bitmap? {
        val uriString = sessionManager.getBackgroundImageUri()?.trim() ?: return null
        if (uriString.isBlank()) return null
        val uri = try { Uri.parse(uriString) } catch (_: Exception) { null }
        if (uri == null || (uri.scheme.isNullOrBlank() && !uriString.startsWith("/"))) return null

        val rotation = sessionManager.getBackgroundImageRotation()
        val blur = sessionManager.getBackgroundBlur()
        val fitMode = sessionManager.getBackgroundImageFitMode()

        if (uriString == cachedUriString && rotation == cachedRotationValue &&
            blur == cachedBlurValue && fitMode == cachedFitMode && cachedBlurredBitmap != null) {
            return cachedBlurredBitmap!!.copy(cachedBlurredBitmap!!.config ?: Bitmap.Config.ARGB_8888, true)
        }

        val original = if (uriString == cachedUriString && cachedOriginalBitmap != null) {
            cachedOriginalBitmap!!
        } else {
            // decodeBackgroundBitmap ya corrige la orientación EXIF de la foto.
            val decoded = decodeBackgroundBitmap(uri) ?: return null
            cachedOriginalBitmap?.recycle()
            cachedOriginalBitmap = decoded
            cachedUriString = uriString
            decoded
        }

        return try {
            val screenW = max(resources.displayMetrics.widthPixels, 1)
            val screenH = max(resources.displayMetrics.heightPixels, 1)

            var result = original
            if (rotation != 0) {
                val m = Matrix().apply { setRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(original, 0, 0, original.width, original.height, m, true)
                result = rotated
            }

            // Encajar (recortar o dejar bandas, según el modo) al tamaño exacto de pantalla.
            val fitted = fitBitmapToScreen(result, screenW, screenH, fitMode)
            if (fitted !== result && result !== original) result.recycle()
            result = fitted

            if (blur > 0) {
                val blurred = blurBitmap(result, blur)
                if (blurred !== result) {
                    if (result !== original) result.recycle()
                    result = blurred
                }
            }

            cachedBlurredBitmap?.recycle()
            cachedBlurredBitmap = result.copy(result.config ?: Bitmap.Config.ARGB_8888, true)
            cachedBlurValue = blur
            cachedRotationValue = rotation
            cachedFitMode = fitMode

            if (result === original) result.copy(result.config ?: Bitmap.Config.ARGB_8888, true) else result
        } catch (e: Exception) {
            Log.e("MainActivity", "Error procesando fondo", e)
            null
        }
    }

    /**
     * Escala [src] al tamaño exacto [targetW]x[targetH]:
     *  - "cover" (por defecto): recorta el sobrante, sin bandas ni estiramiento.
     *  - "fit_width": ajusta al ancho completo, puede dejar banda arriba/abajo.
     *  - "fit_height": ajusta al alto completo, puede dejar banda a los lados.
     */
    private fun fitBitmapToScreen(src: Bitmap, targetW: Int, targetH: Int, fitMode: String): Bitmap {
        val srcW = src.width
        val srcH = src.height
        if (srcW <= 0 || srcH <= 0) return src

        val scale = when (fitMode) {
            "fit_width" -> targetW.toFloat() / srcW
            "fit_height" -> targetH.toFloat() / srcH
            else -> max(targetW.toFloat() / srcW, targetH.toFloat() / srcH) // cover
        }

        val scaledW = (srcW * scale).toInt().coerceAtLeast(1)
        val scaledH = (srcH * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, scaledW, scaledH, true)

        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val left = (targetW - scaledW) / 2f
        val top = (targetH - scaledH) / 2f
        canvas.drawBitmap(scaled, left, top, Paint(Paint.FILTER_BITMAP_FLAG))
        if (scaled !== src) scaled.recycle()
        return out
    }

    private fun decodeBackgroundBitmap(uri: Uri?): Bitmap? {
        if (uri == null) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val maxDimension = 1800
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > maxDimension || bounds.outHeight / sampleSize > maxDimension) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null

            // Corrige la orientación EXIF (fotos de cámara/galería que vienen
            // "giradas" solo por metadato) para no depender del botón manual.
            val exifDegrees = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    when (ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                    )) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                } ?: 0
            } catch (_: Exception) { 0 }

            if (exifDegrees == 0) return decoded
            val m = Matrix().apply { setRotate(exifDegrees.toFloat()) }
            val corrected = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (corrected !== decoded) decoded.recycle()
            corrected
        } catch (e: Exception) {
            null
        }
    }

    private fun blurBitmap(bitmap: Bitmap, blur: Int): Bitmap {
        val factor = (blur / 7) + 1
        if (factor <= 1) return bitmap
        return try {
            val small = Bitmap.createScaledBitmap(bitmap, bitmap.width / factor, bitmap.height / factor, true)
            val result = Bitmap.createScaledBitmap(small, bitmap.width, bitmap.height, true)
            if (small !== bitmap) small.recycle()
            result
        } catch (e: Exception) { bitmap }
    }

    private fun parseColorSafely(hex: String?, fallback: String): Int {
        return try {
            Color.parseColor(hex ?: fallback)
        } catch (_: Exception) {
            Color.parseColor(fallback)
        }
    }

    // ===== CICLO DE VIDA (bind del servicio de reproducción) =====

    override fun onStart() {
        super.onStart()
        if (isBound) return
        Intent(this, PlaybackService::class.java).apply { action = PlaybackService.ACTION_LOCAL_BIND }.also { intent ->
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    bindService(intent, connection, BIND_AUTO_CREATE)
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error bindeando PlaybackService", e)
                }
            }, 100)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        backgroundJob?.cancel()
        connectivityPollJob?.cancel()
        networkCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (e: Exception) { }
        }
        cachedOriginalBitmap?.recycle()
        cachedBlurredBitmap?.recycle()
        // compositedBackgroundBitmap NO se recicla aquí: el drawable de la ventana
        // todavía puede estar referenciándolo durante el último frame en vuelo.
    }
}
