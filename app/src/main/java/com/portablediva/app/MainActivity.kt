package com.portablediva.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private val virtualHost = "app.internal.diva"
    private val sessionToken = UUID.randomUUID().toString().replace("-", "")

    private lateinit var rootContainer: FrameLayout
    private lateinit var nativePvView: SurfaceView
    private lateinit var webView: WebView
    private lateinit var scanner: ChartScanner
    private lateinit var pak: PakStore
    private lateinit var nativeSfxPool: NativeSfxPool

    private val importExecutor = Executors.newSingleThreadExecutor()
    private val pendingImportFiles = ConcurrentHashMap<String, Pair<Uri, String>>()
    @Volatile
    private var pendingImportSlot: String? = null
    private lateinit var importFileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var modZipLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var fDumpLauncher: ActivityResultLauncher<Uri?>
    private lateinit var fDumpZipLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var modZipImporter: ModZipImporter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var nativePvPlayer: ExoPlayer? = null
    private var nativePvShouldPlay = false
    private var nativePvVideoW = 0
    private var nativePvVideoH = 0
    private data class PvClockSnapshot(
        val prepared: Boolean,
        val playing: Boolean,
        val basePosMs: Long,
        val baseElapsedMs: Long,
        val speed: Float
    ) {
        companion object {
            val EMPTY = PvClockSnapshot(false, false, 0L, 0L, 1.0f)
        }
    }

    @Volatile
    private var nativePvActive = false
    @Volatile
    private var pvClock = PvClockSnapshot.EMPTY
    @Volatile
    private var cachedPvFirstFrameRendered = false

    private var pvWatchLastRendered = -1
    private var pvWatchStuckTicks = 0
    private val pvFreezeWatchdog = object : Runnable {
        override fun run() {
            val p = nativePvPlayer ?: return
            try {
                if (nativePvActive && p.isPlaying && p.playbackState == Player.STATE_READY) {
                    val rendered = p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: -1
                    if (rendered >= 0 && rendered == pvWatchLastRendered) {
                        pvWatchStuckTicks++
                        if (pvWatchStuckTicks >= 4) {
                            pvWatchStuckTicks = 0
                            Log.w("DivaTouch", "PV video froze, restarting the decoder at ${p.currentPosition} ms")
                            p.seekTo(p.currentPosition)
                        }
                    } else {
                        pvWatchStuckTicks = 0
                    }
                    pvWatchLastRendered = rendered
                } else {
                    pvWatchStuckTicks = 0
                }
            } catch (_: Exception) {}
            if (nativePvPlayer === p) mainHandler.postDelayed(this, 500L)
        }
    }

    private val pvClockSyncRunnable = object : Runnable {
        override fun run() {
            try {
                val p = nativePvPlayer ?: return
                syncPvClockCache(p)
                if (nativePvActive && p.isPlaying) {
                    mainHandler.postDelayed(this, 150L)
                }
            } catch (_: Exception) {}
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        requestMaxRefreshRate()

        importFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val slot = pendingImportSlot
            pendingImportSlot = null
            if (slot == null || uri == null) return@registerForActivityResult
            handlePickedImportUri(slot, uri)
        }
        modZipImporter = ModZipImporter(this)
        ModZipImporter.cleanupStaleCache(this)
        modZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                handlePickedModZip(uri)
            } else {
                notifyModImportComplete(false, 0, "")
            }
        }

        fDumpLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
            if (tree != null) handlePickedFDump(tree, isZip = false) else notifyModImportComplete(false, 0, "")
        }
        fDumpZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { zip ->
            if (zip != null) handlePickedFDump(zip, isZip = true) else notifyModImportComplete(false, 0, "")
        }

        pak = PakStore(this)
        nativeSfxPool = NativeSfxPool(this, pak) { sfxMods.resolveSeFile(it) }
        scanner = ChartScanner(this, virtualHost)
        scanner.ensureImportFolders()

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateNativePvTransform(width, height)
            }
        }

        nativePvView = SurfaceView(this).apply {
            visibility = View.GONE
            setZOrderOnTop(false)
            setZOrderMediaOverlay(false)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        webView = createConfiguredWebView()
        rootContainer.addView(nativePvView)
        rootContainer.addView(webView)
        setContentView(rootContainer)
        enterImmersiveMode()
        webView.loadUrl("https://$virtualHost/$sessionToken/ui/main")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!::webView.isInitialized) {
                    finish()
                    return
                }
                try {
                    webView.evaluateJavascript("window.onAndroidBack ? window.onAndroidBack() : false") { res ->
                        if (res != "true") finish()
                    }
                } catch (_: Exception) {
                    finish()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        wv.setBackgroundColor(0xFF000000.toInt())
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        try { wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (_: Throwable) {}
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.isHorizontalScrollBarEnabled = false
        wv.isVerticalScrollBarEnabled = false
        wv.isLongClickable = false
        wv.setOnLongClickListener { true }
        wv.isHapticFeedbackEnabled = false
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { wv.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER) } catch (_: Throwable) {}
        }

        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = false
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false

        wv.addJavascriptInterface(DivaBridge(this, scanner, sessionToken), "PortableDivaBridge")
        wv.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val allowed = uri.scheme == "https" && uri.port == -1 && uri.host == virtualHost && (uri.path?.startsWith("/$sessionToken/") == true)
                return !allowed
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val uri = request.url
                if (uri.host != virtualHost) return null
                val path = uri.path ?: return null
                val prefix = "/$sessionToken/"
                if (!path.startsWith(prefix)) return null
                val rel = path.substring(prefix.length)
                if (rel.startsWith("pv3d-engine/")) {
                    return servePv3dEngine(rel.removePrefix("pv3d-engine/"))
                }
                if (rel.startsWith("pv3d/")) {
                    return servePv3dFile(rel.removePrefix("pv3d/"))
                }
                if (rel.startsWith("imported/")) {
                    return serveImported(uri, request.requestHeaders)
                }
                if (rel.startsWith("uimods/")) {
                    return serveUiMod(rel.removePrefix("uimods/"))
                }
                if (rel.startsWith("gb/")) {
                    return serveGameBanana(rel.removePrefix("gb/"), uri.encodedQuery)
                }
                return servePak(rel, request.requestHeaders)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w("DivaTouch", "WebView render process gone (didCrash=${detail.didCrash()}), recovering cleanly")
                mainHandler.post {
                    try {
                        releaseNativePvInternal()
                        if (::nativeSfxPool.isInitialized) {
                            try { nativeSfxPool.release() } catch (_: Exception) {}
                            if (::pak.isInitialized) {
                                nativeSfxPool = NativeSfxPool(this@MainActivity, pak) { sfxMods.resolveSeFile(it) }
                            }
                        }
                        if (view === webView) {
                            rootContainer.removeView(view)
                            try { view.destroy() } catch (_: Exception) {}
                            val replacement = createConfiguredWebView()
                            webView = replacement
                            rootContainer.addView(replacement)
                            replacement.loadUrl("https://$virtualHost/$sessionToken/ui/main")
                        }
                    } catch (e: Exception) {
                        Log.e("DivaTouch", "Failed to recover WebView after render process loss", e)
                    }
                }
                return true
            }
        }
        return wv
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(pvClockSyncRunnable)
        if (::webView.isInitialized) {
            try {
                webView.evaluateJavascript("window.onAndroidPause && window.onAndroidPause()", null)
            } catch (_: Exception) {}
        }
        nativePvPlayer?.let { p ->
            try {
                if (p.isPlaying) {
                    p.pause()
                    syncPvClockCache(p)
                }
            } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        requestMaxRefreshRate()
        nativePvPlayer?.let { p ->
            try {
                if (nativePvActive && nativePvShouldPlay && !p.isPlaying) {
                    p.play()
                    syncPvClockCache(p)
                }
            } catch (_: Exception) {}
        }
        if (::webView.isInitialized) {
            try {
                webView.evaluateJavascript("window.onAndroidResume && window.onAndroidResume()", null)
                webView.evaluateJavascript("window.refreshImportedSongs && window.refreshImportedSongs()", null)
            } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        importExecutor.shutdownNow()
        releaseNativePvInternal()
        if (::nativeSfxPool.isInitialized) {
            try { nativeSfxPool.release() } catch (_: Exception) {}
        }
        if (::webView.isInitialized) {
            try {
                rootContainer.removeView(webView)
                webView.destroy()
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    private fun updateNativePvTransform(viewW: Int, viewH: Int) {
        val vw = nativePvVideoW
        val vh = nativePvVideoH
        if (viewW <= 0 || viewH <= 0 || vw <= 0 || vh <= 0) return
        val scale = max(viewW.toFloat() / vw.toFloat(), viewH.toFloat() / vh.toFloat())
        val scaledW = ceil(vw * scale).toInt()
        val scaledH = ceil(vh * scale).toInt()
        val lp = nativePvView.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != scaledW || lp.height != scaledH) {
            nativePvView.layoutParams = FrameLayout.LayoutParams(scaledW, scaledH, Gravity.CENTER)
        }
    }

    private fun resolveImportedFileFromUrl(pvUrl: String): File? {
        val uri = try {
            Uri.parse(pvUrl)
        } catch (_: Exception) {
            return null
        }
        if (uri.scheme != "https" || uri.host != virtualHost) return null
        val segs = uri.pathSegments ?: return null
        if (segs.size < 5) return null
        if (segs[0] != sessionToken || segs[1] != "imported") return null
        val rootIdx = segs[2].toIntOrNull() ?: return null
        return scanner.resolveImportedFile(rootIdx, segs[3], segs[4])
    }

    private fun syncPvClockCache(player: ExoPlayer, speedOverride: Float? = null) {
        val st = player.playbackState
        val prep = st == Player.STATE_READY || st == Player.STATE_BUFFERING || st == Player.STATE_ENDED
        val playing = player.isPlaying && st != Player.STATE_ENDED
        val spd = speedOverride ?: pvClock.speed
        pvClock = PvClockSnapshot(
            prepared = prep,
            playing = playing,
            basePosMs = max(0L, player.currentPosition),
            baseElapsedMs = SystemClock.elapsedRealtime(),
            speed = spd
        )
    }

    private val lazyConvertLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun getLazyLock(file: File): Any {
        val key = try { file.parentFile?.canonicalPath ?: file.canonicalPath } catch (_: Exception) { file.absolutePath }
        return lazyConvertLocks.getOrPut(key) { Any() }
    }

    private fun ensureAudioReady(file: File): File {
        if (!file.name.endsWith(".ogg", ignoreCase = true)) return file
        val parent = file.parentFile ?: return file
        if (File(parent, "song.livemix").isFile) return file
        val m4a = File(parent, "${file.nameWithoutExtension}.m4a")
        if (m4a.isFile && m4a.length() > 0L) return m4a
        synchronized(getLazyLock(file)) {
            if (m4a.isFile && m4a.length() > 0L) return m4a
            if (!file.isFile) return file
            return try {
                OggQuadMixer.convertIfQuadOgg(file)
            } catch (e: Exception) {
                Log.w("DivaTouch", "Lazy quad-OGG mix failed for ${file.name}", e)
                file
            }
        }
    }

    private fun ensurePvReady(file: File): File {
        if (!file.name.endsWith(".usm", ignoreCase = true)) return file
        val parent = file.parentFile ?: return file
        val webm = File(parent, "${file.nameWithoutExtension}.webm")
        if (webm.isFile && webm.length() > 0L) return webm
        synchronized(getLazyLock(file)) {
            if (webm.isFile && webm.length() > 0L) return webm
            if (!file.isFile) return file
            return try {
                val ok = FileInputStream(file).use { fis -> UsmVideo.convertStreamToWebm(fis, webm) }
                if (ok && webm.isFile && webm.length() > 0L) {
                    try { file.delete() } catch (_: Exception) {}
                    webm
                } else {
                    try { webm.delete() } catch (_: Exception) {}
                    file
                }
            } catch (e: Exception) {
                Log.w("DivaTouch", "Lazy USM convert failed for ${file.name}", e)
                try { webm.delete() } catch (_: Exception) {}
                file
            }
        }
    }

    internal fun loadNativePv(pvUrl: String, muted: Boolean): Boolean {
        val rawFile = resolveImportedFileFromUrl(pvUrl) ?: return false
        val file = ensurePvReady(rawFile)
        if (!file.isFile || file.length() <= 0L) return false

        cachedPvFirstFrameRendered = false
        pvClock = PvClockSnapshot.EMPTY
        nativePvActive = true
        runOnUiThread {
            releaseNativePvPlayerOnly()
            nativePvView.visibility = View.VISIBLE
            webView.setBackgroundColor(Color.TRANSPARENT)
            nativePvVideoW = 0
            nativePvVideoH = 0
            pvClock = PvClockSnapshot.EMPTY
            cachedPvFirstFrameRendered = false

            try {
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(C.USAGE_GAME)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_ALL)
                    .build()
                val loadControl = DefaultLoadControl.Builder()
                    .setBufferDurationsMs(3_000, 12_000, 250, 500)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
                val trackSelector = DefaultTrackSelector(this).apply {
                    if (muted) {
                        setParameters(
                            buildUponParameters()
                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        )
                    }
                }
                val player = ExoPlayer.Builder(this)
                    .setAudioAttributes(audioAttrs, false)
                    .setLoadControl(loadControl)
                    .setTrackSelector(trackSelector)
                    .build()
                nativePvPlayer = player
                player.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                player.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
                player.setSeekParameters(SeekParameters.EXACT)
                player.setVideoSurfaceView(nativePvView)
                player.volume = if (muted) 0f else 1f
                player.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (nativePvPlayer !== player) return
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            nativePvVideoW = videoSize.width
                            nativePvVideoH = videoSize.height
                            updateNativePvTransform(rootContainer.width, rootContainer.height)
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        if (nativePvPlayer !== player) return
                        if (!cachedPvFirstFrameRendered) {
                            cachedPvFirstFrameRendered = true
                            syncPvClockCache(player)
                            notifyNativePvReady()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (nativePvPlayer !== player) return
                        syncPvClockCache(player)
                        if (playbackState == Player.STATE_READY) {
                            if (!cachedPvFirstFrameRendered) {
                                mainHandler.postDelayed({
                                    if (nativePvPlayer === player && !cachedPvFirstFrameRendered && player.playbackState == Player.STATE_READY) {
                                        cachedPvFirstFrameRendered = true
                                        syncPvClockCache(player)
                                        notifyNativePvReady()
                                    }
                                }, 350L)
                            }
                            if (nativePvShouldPlay && !player.playWhenReady) {
                                player.play()
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (nativePvPlayer !== player) return
                        syncPvClockCache(player)
                        mainHandler.removeCallbacks(pvClockSyncRunnable)
                        if (isPlaying && nativePvActive) {
                            mainHandler.postDelayed(pvClockSyncRunnable, 150L)
                        }
                    }

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int
                    ) {
                        if (nativePvPlayer !== player) return
                        syncPvClockCache(player)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.w("DivaTouch", "Native PV ExoPlayer error code=${error.errorCodeName} file=${file.name}", error)
                        if (nativePvPlayer === player) {
                            stopNativePv()
                            notifyNativePvError()
                        }
                    }
                })
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                player.playWhenReady = nativePvShouldPlay
                player.prepare()
                pvWatchLastRendered = -1
                pvWatchStuckTicks = 0
                mainHandler.removeCallbacks(pvFreezeWatchdog)
                mainHandler.postDelayed(pvFreezeWatchdog, 1500L)
            } catch (e: Exception) {
                Log.w("DivaTouch", "Failed to start native PV ${file.name}", e)
                releaseNativePvPlayerOnly()
                nativePvActive = false
                nativePvView.visibility = View.GONE
                webView.setBackgroundColor(0xFF000000.toInt())
                notifyNativePvError()
            }
        }
        return true
    }

    internal fun playNativePv() {
        runOnUiThread {
            nativePvShouldPlay = true
            nativePvPlayer?.let { p ->
                try {
                    if (p.playbackState == Player.STATE_IDLE) {
                        p.prepare()
                    }
                    p.setPlaybackSpeed(1.0f)
                    p.play()
                    syncPvClockCache(p, 1.0f)
                } catch (_: Exception) {}
            }
        }
    }

    internal fun pauseNativePv() {
        runOnUiThread {
            nativePvShouldPlay = false
            mainHandler.removeCallbacks(pvClockSyncRunnable)
            nativePvPlayer?.let { p ->
                try {
                    p.pause()
                    syncPvClockCache(p)
                } catch (_: Exception) {}
            }
        }
    }

    internal fun seekNativePv(timeMs: Int) {
        val clamped = max(0L, timeMs.toLong())
        runOnUiThread {
            nativePvPlayer?.let { p ->
                try {
                    p.setSeekParameters(SeekParameters.EXACT)
                    p.setPlaybackSpeed(1.0f)
                    p.seekTo(clamped)
                    val prev = pvClock
                    pvClock = PvClockSnapshot(
                        prepared = prev.prepared,
                        playing = prev.playing,
                        basePosMs = clamped,
                        baseElapsedMs = SystemClock.elapsedRealtime(),
                        speed = 1.0f
                    )
                } catch (_: Exception) {}
            }
        }
    }

    internal fun setNativePvSpeed(speed: Float) {
        val s = speed.coerceIn(0.80f, 1.20f)
        runOnUiThread {
            nativePvPlayer?.let { p ->
                try {
                    p.setPlaybackSpeed(s)
                    syncPvClockCache(p, s)
                } catch (_: Exception) {}
            }
        }
    }

    internal fun getNativePvTimeMs(): Int {
        val snap = pvClock
        if (!snap.prepared) return -1
        val pos = if (snap.playing) {
            snap.basePosMs + (max(0L, SystemClock.elapsedRealtime() - snap.baseElapsedMs) * snap.speed).toLong()
        } else {
            snap.basePosMs
        }
        return pos.toInt()
    }

    internal fun isNativePvPlaying(): Boolean {
        val snap = pvClock
        return snap.prepared && snap.playing
    }

    internal fun isNativePvReady(): Boolean {
        return cachedPvFirstFrameRendered
    }

    internal fun stopNativePv() {
        nativePvActive = false
        cachedPvFirstFrameRendered = false
        pvClock = PvClockSnapshot.EMPTY
        runOnUiThread {
            releaseNativePvPlayerOnly()
            nativePvView.visibility = View.GONE
            webView.setBackgroundColor(0xFF000000.toInt())
        }
    }

    private fun notifyNativePvReady() {
        runOnUiThread {
            try {
                webView.evaluateJavascript("window.onNativePvReady && window.onNativePvReady()", null)
            } catch (_: Exception) {}
        }
    }

    private fun notifyNativePvError() {
        runOnUiThread {
            try {
                webView.evaluateJavascript("window.onNativePvError && window.onNativePvError()", null)
            } catch (_: Exception) {}
        }
    }

    private fun releaseNativePvPlayerOnly() {
        mainHandler.removeCallbacks(pvClockSyncRunnable)
        mainHandler.removeCallbacks(pvFreezeWatchdog)
        nativePvShouldPlay = false
        pvClock = PvClockSnapshot.EMPTY
        cachedPvFirstFrameRendered = false
        val p = nativePvPlayer
        nativePvPlayer = null
        if (p != null) {
            try { p.clearVideoSurfaceView(nativePvView) } catch (_: Exception) {}
            try { p.stop() } catch (_: Exception) {}
            try { p.release() } catch (_: Exception) {}
        }
    }

    private fun releaseNativePvInternal() {
        nativePvActive = false
        releaseNativePvPlayerOnly()
    }

    private fun servePak(entryId: String, reqHeaders: Map<String, String>?): WebResourceResponse? {
        if (entryId.startsWith("se/")) {
            val sfxOverride = sfxMods.resolveSeFile(entryId)
            if (sfxOverride != null && sfxOverride.isFile) {
                val mime = guessMime(sfxOverride)
                val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store", "Content-Length" to sfxOverride.length().toString())
                return WebResourceResponse(mime, null, 200, "OK", headers, java.io.FileInputStream(sfxOverride))
            }
        }
        val entry = pak.getEntry(entryId) ?: return null
        val total = entry.origLength
        val rangeHeader = reqHeaders?.entries?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value

        if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            when (val parsed = HttpRangeParser.parseResult(rangeHeader, total)) {
                is RangeParseResult.Single -> {
                    val r = parsed.range
                    val stream = pak.openStream(entry, r.start, r.length) ?: return null
                    val headers = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes ${r.start}-${r.end}/$total",
                        "Content-Length" to r.length.toString()
                    )
                    return WebResourceResponse(entry.mime, null, 206, "Partial Content", headers, stream)
                }
                is RangeParseResult.Invalid -> {
                    val headers = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Content-Range" to "bytes */$total"
                    )
                    return WebResourceResponse("text/plain", "utf-8", 416, "Range Not Satisfiable", headers, null)
                }
                is RangeParseResult.MultiRangeUnsupported -> Unit
            }
        }

        val stream = pak.openStream(entry, 0L, total) ?: return null
        val encoding = if (entry.mime == "text/html") "utf-8" else null
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "Content-Length" to total.toString()
        )
        return WebResourceResponse(entry.mime, encoding, 200, "OK", headers, stream)
    }

    private fun servePv3dEngine(name: String): WebResourceResponse? {
        if (name != "divapv.js" && name != "divapv.wasm" && name != "m2vdec.js" && name != "m2vdec.wasm") return null
        return try {
            val mime = if (name.endsWith(".wasm")) "application/wasm" else "application/javascript"
            WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), assets.open("pv3d/$name"))
        } catch (e: Exception) {
            Log.w("DivaTouch", "3D PV engine asset missing: $name", e)
            null
        }
    }

    private fun serveGameBanana(path: String, query: String?): WebResourceResponse? {
        if (!path.matches(Regex("^[A-Za-z0-9/_]+$"))) return null
        val url = "https://gamebanana.com/apiv11/" + path + (if (query.isNullOrEmpty()) "" else "?$query")
        return try {
            val con = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 20000
                setRequestProperty("User-Agent", "PortableDIVA-ModBrowser")
                setRequestProperty("Accept", "application/json")
            }
            val code = con.responseCode
            val body = (if (code in 200..299) con.inputStream else con.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
            con.disconnect()
            WebResourceResponse("application/json", "utf-8", code, if (code in 200..299) "OK" else "Error",
                mapOf("Cache-Control" to "no-store"), java.io.ByteArrayInputStream(body))
        } catch (e: Exception) {
            Log.w("DivaTouch", "GameBanana call failed: $path", e)
            val msg = JSONObject().put("error", e.message ?: "offline").toString().toByteArray()
            WebResourceResponse("application/json", "utf-8", 502, "Bad Gateway", emptyMap(), java.io.ByteArrayInputStream(msg))
        }
    }

    private val uiMods by lazy { UiModReader(this, modZipImporter) }
    private val sfxMods by lazy { SfxModReader(this, modZipImporter) }

    private fun serveUiMod(path: String): WebResourceResponse? {
        val parts = path.split('/')
        if (parts.size == 3 && parts[1] == "skins" && parts[0].matches(Regex("^[A-Za-z0-9_-]+$")) && parts[2].matches(Regex("^[a-z0-9_]+\\.png$"))) {
            val sf = File(uiMods.root, "${parts[0]}/skins/${parts[2]}")
            return if (sf.exists()) WebResourceResponse("image/png", null, 200, "OK", mapOf("Cache-Control" to "max-age=3600"), java.io.FileInputStream(sf)) else null
        }
        if (parts.size == 1 && parts[0] == "active.json") {
            return WebResourceResponse("application/json", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                java.io.ByteArrayInputStream(uiMods.activeJson().toByteArray()))
        }
        if (parts.size != 2) return null
        val id = if (parts[0] == "active") (uiMods.activeList().lastOrNull() ?: "") else parts[0]
        val name = parts[1]
        val headers = mapOf("Cache-Control" to "no-store")
        if (parts[0] == "active" && name == "skin.png") {
            val sf = uiMods.activeSkinFile()
                ?: return WebResourceResponse("image/png", null, 404, "Not Found", headers, java.io.ByteArrayInputStream(ByteArray(0)))
            return WebResourceResponse("image/png", null, 200, "OK", headers, java.io.FileInputStream(sf))
        }
        if (id.isEmpty() || !id.matches(Regex("^[A-Za-z0-9_-]+$")) || !name.matches(Regex("^(map\\.json|aet\\.json|page\\d+\\.png)$"))) {
            return WebResourceResponse("application/json", "utf-8", 404, "Not Found", headers, java.io.ByteArrayInputStream("{}".toByteArray()))
        }
        val f = File(uiMods.root, "$id/$name")
        if (!f.exists()) return WebResourceResponse("application/json", "utf-8", 404, "Not Found", headers, java.io.ByteArrayInputStream("{}".toByteArray()))
        val mime = if (name.endsWith(".png")) "image/png" else "application/json"
        return WebResourceResponse(mime, if (mime == "application/json") "utf-8" else null, 200, "OK", headers, java.io.FileInputStream(f))
    }

    internal fun uiModsJson(): String = try { uiMods.listJson() } catch (_: Exception) { "[]" }
    internal fun setActiveUiMod(id: String) { try { uiMods.setActive(id) } catch (_: Exception) {} }
    internal fun setUiModEnabled(id: String, on: Boolean) { try { uiMods.setEnabled(id, on) } catch (_: Exception) {} }
    internal fun moveUiModPriority(id: String, delta: Int) { try { uiMods.movePriority(id, delta) } catch (_: Exception) {} }
    internal fun deleteUiMod(id: String) { try { uiMods.delete(id) } catch (_: Exception) {} }
    internal fun setUiModSkin(id: String, skin: String) { try { uiMods.setSkin(id, skin) } catch (_: Exception) {} }

    internal fun sfxModsJson(): String = try { sfxMods.listJson() } catch (_: Exception) { "[]" }
    internal fun setSfxModEnabled(id: String, on: Boolean) { try { sfxMods.setEnabled(id, on) } catch (_: Exception) {} }
    internal fun moveSfxModPriority(id: String, delta: Int) { try { sfxMods.movePriority(id, delta) } catch (_: Exception) {} }
    internal fun deleteSfxMod(id: String) { try { sfxMods.delete(id) } catch (_: Exception) {} }

    private data class GbQueueItem(
        val queueId: String,
        val fileUrl: String,
        val fileName: String,
        val md5: String,
        val kind: String,
        val modId: String,
        val title: String,
        @Volatile var status: String = "queued",
        @Volatile var done: Long = 0L,
        @Volatile var total: Long = 0L,
        @Volatile var speedBps: Long = 0L,
        @Volatile var detail: String = ""
    )

    private val gbQueue = java.util.concurrent.CopyOnWriteArrayList<GbQueueItem>()
    private val gbQueueRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val gbQueueSeq = java.util.concurrent.atomic.AtomicLong(1L)
    @Volatile private var gbCurrentId: String = ""
    @Volatile private var gbCancelCurrent = false

    private fun notifyGb(js: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
    }

    internal fun gbQueueJson(): String {
        val arr = org.json.JSONArray()
        for (it in gbQueue) {
            arr.put(JSONObject()
                .put("queueId", it.queueId)
                .put("modId", it.modId)
                .put("title", it.title)
                .put("fileName", it.fileName)
                .put("kind", it.kind)
                .put("status", it.status)
                .put("done", it.done)
                .put("total", it.total)
                .put("speedBps", it.speedBps)
                .put("detail", it.detail))
        }
        return arr.toString()
    }

    private fun pushGbQueueUpdate() {
        val json = JSONObject.quote(gbQueueJson())
        notifyGb("window.onGbQueueUpdate && window.onGbQueueUpdate(JSON.parse($json))")
    }

    internal fun gbDownload(fileUrl: String, fileName: String, md5: String, kind: String = "song", modId: String = "", title: String = "") {
        if (!fileUrl.matches(Regex("^https://gamebanana\\.com/dl/\\d+$"))) {
            notifyModImportComplete(false, 0, "That download link isn't from GameBanana.")
            return
        }
        if (gbQueue.any { it.fileUrl == fileUrl && (it.status == "queued" || it.status == "downloading" || it.status == "installing") }) {
            pushGbQueueUpdate()
            return
        }
        val qid = "q" + gbQueueSeq.getAndIncrement()
        val item = GbQueueItem(qid, fileUrl, fileName, md5, kind, modId, title.ifBlank { fileName })
        gbQueue.add(item)
        pushGbQueueUpdate()
        startGbQueueWorker()
    }

    private fun startGbQueueWorker() {
        if (!gbQueueRunning.compareAndSet(false, true)) return
        importExecutor.execute {
            try {
                while (true) {
                    val item = gbQueue.firstOrNull { it.status == "queued" } ?: break
                    gbCurrentId = item.queueId
                    gbCancelCurrent = false
                    processGbQueueItem(item)
                    gbQueue.remove(item)
                    gbCurrentId = ""
                    pushGbQueueUpdate()
                }
            } finally {
                gbCurrentId = ""
                gbQueueRunning.set(false)
                if (gbQueue.any { it.status == "queued" }) startGbQueueWorker()
            }
        }
    }

    private fun processGbQueueItem(item: GbQueueItem) {
        val safeName = item.fileName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "mod_pack.zip" }
        val dir = File(cacheDir, "gb").apply { mkdirs() }
        val out = File(dir, "${item.queueId}_$safeName")
        try {
            item.status = "downloading"
            item.detail = "Connecting..."
            pushGbQueueUpdate()
            val total = downloadFast(item.fileUrl, out, item)
            item.done = total
            item.total = total
            notifyGb("window.onGbProgress && window.onGbProgress($total,$total,${item.speedBps},${JSONObject.quote(item.queueId)})")

            item.status = "installing"
            item.detail = "Checking file..."
            pushGbQueueUpdate()
            notifyModImportProgress("Checking ${item.title}...")
            val digest = java.security.MessageDigest.getInstance("MD5")
            java.io.FileInputStream(out).use { ins ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    if (gbCancelCurrent) throw InterruptedException("cancelled")
                    val n = ins.read(buf); if (n < 0) break; digest.update(buf, 0, n)
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (item.md5.isNotBlank() && !got.equals(item.md5, ignoreCase = true)) {
                throw java.io.IOException("The file didn't finish properly. Try downloading it again.")
            }

            if (item.kind == "ui") {
                item.detail = "Adding UI mod..."
                pushGbQueueUpdate()
                val res = uiMods.import(out, "gb${item.modId}", item.title) { msg ->
                    item.detail = msg; notifyModImportProgress(msg)
                }
                val qTitle = JSONObject.quote(item.title)
                val qMsg = JSONObject.quote(res.message)
                notifyGb("window.onGbItemDone && window.onGbItemDone(${res.success},'ui',${JSONObject.quote(item.modId)},$qTitle,$qMsg)")
                notifyModImportComplete(res.success, if (res.success) 1 else 0, res.message)
                return
            }
            if (item.kind == "sfx") {
                item.detail = "Adding sounds..."
                pushGbQueueUpdate()
                val res = sfxMods.import(out, "gb${item.modId}", item.title) { msg ->
                    item.detail = msg; notifyModImportProgress(msg)
                }
                val qTitle = JSONObject.quote(item.title)
                val qMsg = JSONObject.quote(res.message)
                notifyGb("window.onGbItemDone && window.onGbItemDone(${res.success},'sfx',${JSONObject.quote(item.modId)},$qTitle,$qMsg)")
                notifyModImportComplete(res.success, if (res.success) 1 else 0, res.message)
                return
            }
            val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
                ?: scanner.ensureImportFolders().firstOrNull()
                ?: throw java.io.IOException("Could not access import folder")
            if (!rootDir.exists()) rootDir.mkdirs()
            item.detail = "Adding songs..."
            pushGbQueueUpdate()
            val res = modZipImporter.importFromUri(Uri.fromFile(out), safeName, rootDir) { msg ->
                item.detail = msg; notifyModImportProgress(msg)
            }
            val qTitle = JSONObject.quote(item.title)
            val qMsg = JSONObject.quote(res.message)
            notifyGb("window.onGbItemDone && window.onGbItemDone(${res.success},'song',${JSONObject.quote(item.modId)},$qTitle,$qMsg)")
            notifyModImportComplete(res.success, res.importedCount, res.message)
        } catch (e: InterruptedException) {
            val qTitle = JSONObject.quote(item.title)
            notifyGb("window.onGbItemDone && window.onGbItemDone(false,${JSONObject.quote(item.kind)},${JSONObject.quote(item.modId)},$qTitle,'Download cancelled.')")
            notifyModImportComplete(false, 0, "Download cancelled.")
        } catch (e: Exception) {
            Log.w("DivaTouch", "Mod download failed: ${item.title}", e)
            val msg = e.message ?: "Download failed."
            val qTitle = JSONObject.quote(item.title)
            notifyGb("window.onGbItemDone && window.onGbItemDone(false,${JSONObject.quote(item.kind)},${JSONObject.quote(item.modId)},$qTitle,${JSONObject.quote(msg)})")
            notifyModImportComplete(false, 0, msg)
        } finally {
            try { out.delete() } catch (_: Exception) {}
        }
    }

    private fun openGb(url: String, range: String?): java.net.HttpURLConnection {
        return (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 35000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "PortableDIVA-ModBrowser")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Connection", "keep-alive")
            if (range != null) setRequestProperty("Range", range)
        }
    }

    private fun downloadFast(url: String, out: File, item: GbQueueItem): Long {
        var finalUrl = url
        var total = -1L
        var ranges = false
        run {
            val c = openGb(url, "bytes=0-0")
            val code = c.responseCode
            if (code == 206) {
                ranges = true
                total = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
            } else if (code in 200..299) {
                total = c.contentLengthLong
            } else throw java.io.IOException("GameBanana answered $code")
            finalUrl = c.url.toString()
            try { c.inputStream.close() } catch (_: Exception) {}
            c.disconnect()
        }
        item.total = total.coerceAtLeast(0L)
        val done = java.util.concurrent.atomic.AtomicLong(0L)
        var lastPing = SystemClock.uptimeMillis()
        var lastBytes = 0L
        fun ping(force: Boolean = false) {
            val now = SystemClock.uptimeMillis()
            val dt = now - lastPing
            if (force || dt >= 250L) {
                val cur = done.get()
                if (dt > 0L) {
                    val inst = ((cur - lastBytes) * 1000L / dt).coerceAtLeast(0L)
                    item.speedBps = if (item.speedBps <= 0L) inst else (item.speedBps * 3 + inst) / 4
                }
                lastPing = now
                lastBytes = cur
                item.done = cur
                notifyGb("window.onGbProgress && window.onGbProgress($cur,$total,${item.speedBps},${JSONObject.quote(item.queueId)})")
                pushGbQueueUpdate()
            }
        }
        if (!ranges || total <= 2L * 1024 * 1024) {
            var attempt = 0
            while (true) {
                try {
                    done.set(0L); lastBytes = 0L
                    val c = openGb(finalUrl, null)
                    if (c.responseCode !in 200..299) throw java.io.IOException("GameBanana answered ${c.responseCode}")
                    if (total <= 0) { total = c.contentLengthLong; item.total = total.coerceAtLeast(0L) }
                    c.inputStream.use { ins -> FileOutputStream(out).use { os ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (gbCancelCurrent) throw InterruptedException("cancelled")
                            val n = ins.read(buf); if (n < 0) break
                            os.write(buf, 0, n); done.addAndGet(n.toLong()); ping()
                        }
                    } }
                    c.disconnect()
                    ping(true)
                    return done.get()
                } catch (e: InterruptedException) { throw e } catch (e: Exception) {
                    if (++attempt >= 4) throw java.io.IOException("The download keeps timing out. Check your connection and try again.")
                    Thread.sleep(1000L * attempt)
                }
            }
        }

        val raf = java.io.RandomAccessFile(out, "rw")
        raf.setLength(total)
        val channel = raf.channel
        val chunkSize = when {
            total >= 128L * 1024 * 1024 -> 6L * 1024 * 1024
            total >= 32L * 1024 * 1024 -> 4L * 1024 * 1024
            else -> 2L * 1024 * 1024
        }
        val workers = when {
            total >= 64L * 1024 * 1024 -> 8
            total >= 16L * 1024 * 1024 -> 6
            else -> 4
        }
        val nextOffset = java.util.concurrent.atomic.AtomicLong(0L)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Exception>()

        try {
            val threads = (0 until workers).map {
                Thread {
                    val buf = ByteArray(256 * 1024)
                    while (errors.isEmpty()) {
                        if (gbCancelCurrent) { errors.add(InterruptedException("cancelled")); return@Thread }
                        val chunkStart = nextOffset.getAndAdd(chunkSize)
                        if (chunkStart >= total) break
                        val chunkEnd = minOf(total - 1L, chunkStart + chunkSize - 1L)
                        var pos = chunkStart
                        var fails = 0
                        while (pos <= chunkEnd && errors.isEmpty()) {
                            try {
                                if (gbCancelCurrent) throw InterruptedException("cancelled")
                                val c = openGb(finalUrl, "bytes=$pos-$chunkEnd")
                                val code = c.responseCode
                                if (code == 429 || code == 503) {
                                    c.disconnect()
                                    if (++fails >= 8) throw java.io.IOException("Mirror busy ($code)")
                                    Thread.sleep(600L * fails)
                                    continue
                                }
                                if (code != 206) {
                                    c.disconnect()
                                    throw java.io.IOException("No range support ($code)")
                                }
                                c.inputStream.use { ins ->
                                    while (pos <= chunkEnd) {
                                        if (gbCancelCurrent) throw InterruptedException("cancelled")
                                        val want = minOf(buf.size.toLong(), chunkEnd - pos + 1L).toInt()
                                        val n = ins.read(buf, 0, want)
                                        if (n < 0) break
                                        val bb = java.nio.ByteBuffer.wrap(buf, 0, n)
                                        var wp = pos
                                        while (bb.hasRemaining()) {
                                            wp += channel.write(bb, wp)
                                        }
                                        pos += n
                                        done.addAndGet(n.toLong())
                                        fails = 0
                                        ping()
                                    }
                                }
                                c.disconnect()
                            } catch (e: InterruptedException) {
                                errors.add(e); return@Thread
                            } catch (e: Exception) {
                                if (++fails >= 6) { errors.add(e); return@Thread }
                                try { Thread.sleep(600L * fails) } catch (_: InterruptedException) {}
                            }
                        }
                    }
                }.apply { start() }
            }
            threads.forEach { it.join() }
        } finally {
            try { channel.force(true) } catch (_: Exception) {}
            try { channel.close() } catch (_: Exception) {}
            try { raf.close() } catch (_: Exception) {}
        }
        errors.peek()?.let { e ->
            if (e is InterruptedException) throw e
            Log.w("DivaTouch", "Parallel download fell back to single stream: ${e.message}")
            var attempt = 0
            while (true) {
                try {
                    done.set(0L); lastBytes = 0L
                    val c = openGb(url, null)
                    if (c.responseCode !in 200..299) throw java.io.IOException("GameBanana returned ${c.responseCode}")
                    val len = c.contentLengthLong
                    if (len > 0) { total = len; item.total = len }
                    c.inputStream.use { ins -> FileOutputStream(out).use { os ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (gbCancelCurrent) throw InterruptedException("cancelled")
                            val n = ins.read(buf); if (n < 0) break
                            os.write(buf, 0, n); done.addAndGet(n.toLong()); ping()
                        }
                        os.flush()
                    } }
                    c.disconnect()
                    ping(true)
                    return done.get()
                } catch (ie: InterruptedException) { throw ie } catch (ex: Exception) {
                    if (++attempt >= 3) throw java.io.IOException("Couldn't finish downloading. Check your connection and try again.")
                    Thread.sleep(1000L * attempt)
                }
            }
        }
        ping(true)
        return total
    }

    internal fun gbCancelItem(queueId: String) {
        if (queueId == gbCurrentId) {
            gbCancelCurrent = true
        } else {
            gbQueue.removeAll { it.queueId == queueId && it.status == "queued" }
            pushGbQueueUpdate()
        }
    }

    internal fun gbCancelDownload() {
        gbCancelCurrent = true
        gbQueue.removeAll { it.status == "queued" }
        pushGbQueueUpdate()
    }

    internal fun openGameBananaPage(url: String) {
        if (!url.startsWith("https://gamebanana.com/")) return
        runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) {
                Log.w("DivaTouch", "Could not open browser", e)
            }
        }
    }

    private fun servePv3dFile(rel: String): WebResourceResponse? {
        val base = getExternalFilesDir(null)?.let { File(it, "f3d") } ?: return null
        return try {
            val file = File(base, rel)
            if (!file.canonicalPath.startsWith(base.canonicalPath + File.separator)) return null
            if (!file.isFile && rel.startsWith("rom/")) {
                val (ins, size) = FDumpFolder.open(this, rel.removePrefix("rom/")) ?: return null
                val buffered = java.io.BufferedInputStream(ins, 512 * 1024)
                return WebResourceResponse("application/octet-stream", null, 200, "OK",
                    mapOf("Access-Control-Allow-Origin" to "*", "Content-Length" to size.toString()), buffered)
            }
            if (rel == "ui/modules.json" && (!file.isFile || file.length() < 10)) {
                val farcStream = FDumpFolder.open(this, "gm_module_tbl.farc")?.first
                    ?: FDumpFolder.open(this, "rom/gm_module_tbl.farc")?.first
                val extracted = farcStream?.use { it.readBytes() }?.let { FUiAssets.extractModulesJson(this, it, file) }
                if (extracted != null) {
                    return WebResourceResponse("application/json", "utf-8", 200, "OK",
                        mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store", "Content-Length" to extracted.size.toString()),
                        java.io.ByteArrayInputStream(extracted))
                }
            }
            if (!file.isFile && rel.startsWith("ui/")) {
                val asset = "fui/" + rel.removePrefix("ui/")
                val mime = when {
                    asset.endsWith(".json") -> "application/json"
                    asset.endsWith(".png") -> "image/png"
                    asset.endsWith(".webp") -> "image/webp"
                    else -> "application/octet-stream"
                }
                return try {
                    WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), assets.open(asset))
                } catch (e: java.io.IOException) { null }
            }
            if (!file.isFile) return null
            val isJson = file.name.endsWith(".json", ignoreCase = true)
            val mime = if (isJson) "application/json" else "application/octet-stream"
            val hdrs = if (rel == "ui/modules.json") {
                mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store", "Content-Length" to file.length().toString())
            } else {
                mapOf("Access-Control-Allow-Origin" to "*", "Content-Length" to file.length().toString())
            }
            WebResourceResponse(mime, if (isJson) "utf-8" else null, 200, "OK", hdrs, FileInputStream(file))
        } catch (e: Exception) {
            Log.w("DivaTouch", "3D PV file failed: $rel", e)
            null
        }
    }

    private fun serveImported(uri: Uri, reqHeaders: Map<String, String>?): WebResourceResponse? {
        val segs = uri.pathSegments
        if (segs.size < 5) return null
        val rootIdx = segs[2].toIntOrNull() ?: return null
        val rawFile = scanner.resolveImportedFile(rootIdx, segs[3], segs[4]) ?: return null
        val file = when {
            rawFile.name.endsWith(".ogg", ignoreCase = true) -> ensureAudioReady(rawFile)
            rawFile.name.endsWith(".usm", ignoreCase = true) -> ensurePvReady(rawFile)
            else -> rawFile
        }
        val mime = guessMime(file)
        val total = file.length()

        val rangeHeader = reqHeaders?.entries?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
        if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            when (val parsed = HttpRangeParser.parseResult(rangeHeader, total)) {
                is RangeParseResult.Single -> {
                    return serveFileRange(file, mime, total, parsed.range)
                }
                is RangeParseResult.Invalid -> {
                    val headers = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Content-Range" to "bytes */$total"
                    )
                    return WebResourceResponse("text/plain", "utf-8", 416, "Range Not Satisfiable", headers, null)
                }
                is RangeParseResult.MultiRangeUnsupported -> Unit
            }
        }

        return try {
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Accept-Ranges" to "bytes",
                "Content-Length" to total.toString()
            )
            WebResourceResponse(mime, null, 200, "OK", headers, FileInputStream(file))
        } catch (e: Exception) {
            Log.w("DivaTouch", "Failed reading imported file ${file.name}", e)
            null
        }
    }

    private fun serveFileRange(file: File, mime: String, total: Long, range: ByteRange): WebResourceResponse? {
        var fis: FileInputStream? = null
        return try {
            fis = FileInputStream(file)
            fis.channel.position(range.start)
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Accept-Ranges" to "bytes",
                "Content-Range" to "bytes ${range.start}-${range.end}/$total",
                "Content-Length" to range.length.toString()
            )
            WebResourceResponse(mime, null, 206, "Partial Content", headers, BoundedInputStream(fis, range.length))
        } catch (e: Exception) {
            try { fis?.close() } catch (_: Exception) {}
            Log.w("DivaTouch", "Range read failed for ${file.name}", e)
            null
        }
    }

    private class BoundedInputStream(
        private val inner: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val n = inner.read(b, off, min(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun available(): Int = min(remaining, Int.MAX_VALUE.toLong()).toInt()

        override fun close() = inner.close()
    }

    private fun guessMime(file: File): String {
        val lower = file.name.lowercase()
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4"
        if (lower.endsWith(".webm")) return "video/webm"
        if (lower.endsWith(".mkv")) return "video/x-matroska"
        if (lower.endsWith(".mov")) return "video/quicktime"
        if (lower.endsWith(".mp3")) return "audio/mpeg"
        if (lower.endsWith(".ogg")) return "audio/ogg"
        if (lower.endsWith(".wav")) return "audio/wav"
        if (lower.endsWith(".flac")) return "audio/flac"
        if (lower.endsWith(".m4a")) return "audio/mp4"
        if (lower.endsWith(".aac")) return "audio/aac"
        if (lower.endsWith(".opus")) return "audio/opus"
        if (lower.endsWith(".png")) return "image/png"
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg"
        if (lower.endsWith(".webp")) return "image/webp"
        return "application/octet-stream"
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveMode()
            requestMaxRefreshRate()
            if (::webView.isInitialized) webView.requestFocus()
        }
    }

    private fun requestMaxRefreshRate() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return
            val modes = disp.supportedModes
            if (modes.isNullOrEmpty()) return
            val curMode = disp.mode
            val sameResModes = if (curMode != null) {
                modes.filter {
                    it.physicalWidth == curMode.physicalWidth &&
                        it.physicalHeight == curMode.physicalHeight
                }
            } else {
                emptyList()
            }
            val pool = if (sameResModes.isNotEmpty()) sameResModes else modes.toList()
            val bestMode = pool.filter { it.refreshRate <= 125.0f }.maxByOrNull { it.refreshRate }
                ?: pool.maxByOrNull { it.refreshRate }
                ?: return
            val lp = window.attributes
            if (lp.preferredDisplayModeId != bestMode.modeId || lp.preferredRefreshRate != bestMode.refreshRate) {
                lp.preferredDisplayModeId = bestMode.modeId
                lp.preferredRefreshRate = bestMode.refreshRate
                window.attributes = lp
            }
        } catch (_: Exception) {}
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val ctrl = window.insetsController
            if (ctrl != null) {
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
        }
    }

    internal fun pickModZip() {
        runOnUiThread {
            try {
                modZipLauncher.launch(arrayOf("*/*"))
            } catch (e: Exception) {
                Log.w("DivaTouch", "Failed launching mod zip picker", e)
                notifyModImportComplete(false, 0, "Could not open file picker")
            }
        }
    }

    internal fun pickFDumpFolder() {
        runOnUiThread {
            try {
                fDumpLauncher.launch(null)
            } catch (e: Exception) {
                Log.w("DivaTouch", "Failed launching folder picker", e)
                notifyModImportComplete(false, 0, "Could not open folder picker")
            }
        }
    }

    internal fun pickFDump() {
        runOnUiThread {
            android.app.AlertDialog.Builder(this)
                .setTitle("Import Project Diva F Files")
                .setMessage("If your F files are extracted in a folder, choose Select Folder.\n\n" +
                    "If your F files are still in a zip file, choose Select Zip.\n\n" +
                    "Don't delete your zip or folder afterwards. The game reads from it, so deleting it will remove the F songs.")
                .setPositiveButton("Select Zip") { _, _ ->
                    try {
                        fDumpZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    } catch (e: Exception) {
                        Log.w("DivaTouch", "Failed launching zip picker", e)
                        notifyModImportComplete(false, 0, "Could not open the file picker")
                    }
                }
                .setNegativeButton("Select Folder") { _, _ -> pickFDumpFolder() }
                .setOnCancelListener { notifyModImportComplete(false, 0, "") }
                .show()
        }
    }

    private fun handlePickedFDump(tree: Uri, isZip: Boolean) {
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Log.w("DivaTouch", "Could not keep folder permission", e)
        }
        importExecutor.execute {
            val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
                ?: scanner.ensureImportFolders().firstOrNull()
            if (rootDir == null) {
                notifyModImportComplete(false, 0, "Could not access import folder")
                return@execute
            }
            if (!rootDir.exists()) rootDir.mkdirs()
            val dump = FDumpFolder(this)
            val res = try {
                if (isZip) dump.importZip(tree, rootDir) { notifyModImportProgress(it) }
                else dump.importTree(tree, rootDir) { notifyModImportProgress(it) }
            } catch (e: Throwable) {
                Log.w("DivaTouch", "F dump import failed", e)
                ModZipImporter.ImportResult(false, 0, emptyList(), e.message ?: "F dump import failed")
            }
            notifyModImportComplete(res.success, res.importedCount, res.message)
        }
    }

    private fun handlePickedModZip(uri: Uri) {
        importExecutor.execute {
            val displayName = queryDisplayName(uri)
            val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
                ?: scanner.ensureImportFolders().firstOrNull()
            if (rootDir == null) {
                notifyModImportComplete(false, 0, "Could not access import folder")
                return@execute
            }
            if (!rootDir.exists()) rootDir.mkdirs()
            val res = modZipImporter.importFromUri(uri, displayName, rootDir) { progressText ->
                notifyModImportProgress(progressText)
            }
            notifyModImportComplete(res.success, res.importedCount, res.message)
        }
    }

    private fun notifyModImportProgress(msg: String) {
        val js = "window.onModImportProgress && window.onModImportProgress(" + JSONObject.quote(msg) + ")"
        runOnUiThread {
            if (::webView.isInitialized) {
                try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
    }

    private fun notifyModImportComplete(success: Boolean, count: Int, msg: String) {
        val js = "window.onModImportComplete && window.onModImportComplete(" +
            (if (success) "true" else "false") + "," + count + "," + JSONObject.quote(msg) + ")"
        runOnUiThread {
            if (::webView.isInitialized) {
                try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
    }

    internal fun getImportedModPacksJson(): String {
        val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
            ?: scanner.ensureImportFolders().firstOrNull()
            ?: return "[]"
        return modZipImporter.getImportedModPacksJson(rootDir)
    }

    internal fun deleteImportedModPack(packId: String): Boolean {
        val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
            ?: scanner.ensureImportFolders().firstOrNull()
            ?: return false
        return modZipImporter.deleteImportedModPack(rootDir, packId)
    }

    internal fun pickImportFile(slotKey: String, acceptKinds: String) {
        mainHandler.post {
            pendingImportSlot = slotKey
            val mimes = when (acceptKinds.lowercase(Locale.ROOT)) {
                "audio" -> arrayOf("audio/*", "application/ogg")
                "video" -> arrayOf("video/*")
                "image" -> arrayOf("image/*")
                else -> arrayOf("*/*")
            }
            try {
                importFileLauncher.launch(mimes)
            } catch (e: Exception) {
                pendingImportSlot = null
                Log.w("DivaTouch", "Failed launching file picker for $slotKey", e)
                notifyFilePicked(slotKey, "", "Could not open file picker", "")
            }
        }
    }

    internal fun clearImportSlot(slotKey: String) {
        pendingImportFiles.remove(slotKey)
    }

    internal fun clearImportFiles() {
        pendingImportFiles.clear()
        pendingImportSlot = null
    }

    internal fun commitImportedSong(payloadJson: String) {
        importExecutor.execute {
            var createdDir: File? = null
            try {
                val payload = JSONObject(payloadJson)
                val rawTitle = payload.optString("title", "").trim()
                val starsObj = payload.optJSONObject("stars")

                val dscSlots = listOf(
                    "dsc_easy" to ("easy" to "pv_0_easy.dsc"),
                    "dsc_normal" to ("normal" to "pv_0_normal.dsc"),
                    "dsc_hard" to ("hard" to "pv_0_hard.dsc"),
                    "dsc_extreme" to ("extreme" to "pv_0_extreme.dsc"),
                    "dsc_extra_extreme" to ("extra_extreme" to "pv_0_extreme_1.dsc")
                )
                val selectedDscs = dscSlots.mapNotNull { (slot, info) ->
                    pendingImportFiles[slot]?.let { pair -> Triple(slot, info, pair) }
                }
                if (selectedDscs.isEmpty()) {
                    notifyImportComplete(false, "", "Select at least one .dsc chart")
                    return@execute
                }
                val audioPair = pendingImportFiles["audio"]
                if (audioPair == null) {
                    notifyImportComplete(false, "", "Select an audio file")
                    return@execute
                }

                val rootDir = getExternalFilesDir(null)?.let { File(it, "imported-charts") }
                    ?: scanner.ensureImportFolders().firstOrNull()
                    ?: throw IllegalStateException("Storage unavailable")
                if (!rootDir.exists() && !rootDir.mkdirs()) {
                    throw IllegalStateException("Could not create import folder")
                }

                val finalTitle = rawTitle.ifEmpty {
                    ChartScanner.guessTitleFromFileName(audioPair.second)
                }.ifEmpty { "Imported Song" }

                val baseSlug = finalTitle
                    .replace(Regex("[^A-Za-z0-9 _-]"), "")
                    .trim()
                    .replace(Regex("\\s+"), "_")
                    .take(48)
                    .ifEmpty { "song_${System.currentTimeMillis()}" }

                var targetDir = File(rootDir, baseSlug)
                var suffix = 2
                while (targetDir.exists()) {
                    targetDir = File(rootDir, "${baseSlug}_$suffix")
                    suffix++
                }
                if (!targetDir.mkdirs()) {
                    throw IllegalStateException("Could not create song folder")
                }
                createdDir = targetDir

                for ((_, info, pair) in selectedDscs) {
                    val (_, targetFileName) = info
                    val bytes = readUriBytes(pair.first, 16 * 1024 * 1024)
                        ?: throw IllegalStateException("Could not read ${pair.second}")
                    val err = DscValidator.validateError(bytes)
                    if (err != null) {
                        throw IllegalStateException(err)
                    }
                    File(targetDir, targetFileName).writeBytes(bytes)
                }

                val audioExt = extractSafeExt(
                    audioPair.second,
                    setOf("mp3", "ogg", "wav", "flac", "m4a", "aac", "opus"),
                    "ogg"
                )
                val audioFile = File(targetDir, "audio.$audioExt")
                copyUriToFile(audioPair.first, audioFile)
                if (audioExt == "ogg") {
                    OggQuadMixer.convertIfQuadOgg(audioFile)
                }

                pendingImportFiles["pv"]?.let { pvPair ->
                    val pvExt = extractSafeExt(
                        pvPair.second,
                        setOf("mp4", "webm", "m4v", "mkv", "mov"),
                        "mp4"
                    )
                    copyUriToFile(pvPair.first, File(targetDir, "pv.$pvExt"))
                }

                val imgExts = setOf("png", "jpg", "jpeg", "webp")
                pendingImportFiles["jacket"]?.let { jkPair ->
                    val jkExt = extractSafeExt(jkPair.second, imgExts, "png")
                    copyUriToFile(jkPair.first, File(targetDir, "jacket.$jkExt"))
                }
                pendingImportFiles["song_logo"]?.let { lgPair ->
                    val lgExt = extractSafeExt(lgPair.second, imgExts, "png")
                    copyUriToFile(lgPair.first, File(targetDir, "song_logo.$lgExt"))
                }
                pendingImportFiles["song_bg"]?.let { bgPair ->
                    val bgExt = extractSafeExt(bgPair.second, imgExts, "png")
                    copyUriToFile(bgPair.first, File(targetDir, "song_bg.$bgExt"))
                }

                File(targetDir, "song-name.txt").writeText(finalTitle + "\n", Charsets.UTF_8)

                val starsLines = StringBuilder()
                for ((_, info, _) in selectedDscs) {
                    val diffKey = info.first
                    val v = starsObj?.optDouble(diffKey, 8.0) ?: 8.0
                    val clamped = if (v.isFinite()) v.coerceIn(1.0, 10.0) else 8.0
                    starsLines.append(diffKey).append('=').append(String.format(Locale.US, "%.1f", clamped)).append('\n')
                }
                File(targetDir, "stars.txt").writeText(starsLines.toString(), Charsets.UTF_8)

                val namesObj = JSONObject()
                for ((slot, _, pair) in selectedDscs) {
                    namesObj.put(slot, pair.second)
                }
                namesObj.put("audio", audioPair.second)
                pendingImportFiles["pv"]?.let { namesObj.put("pv", it.second) }
                pendingImportFiles["jacket"]?.let { namesObj.put("jacket", it.second) }
                pendingImportFiles["song_logo"]?.let { namesObj.put("song_logo", it.second) }
                pendingImportFiles["song_bg"]?.let { namesObj.put("song_bg", it.second) }
                File(targetDir, "filenames.json").writeText(namesObj.toString(), Charsets.UTF_8)

                pendingImportFiles.clear()
                val songId = ChartScanner.computeSongId(0, targetDir.name)
                notifyImportComplete(true, songId, "")
            } catch (e: Exception) {
                Log.w("DivaTouch", "Chart import failed", e)
                try {
                    createdDir?.deleteRecursively()
                } catch (_: Exception) {}
                notifyImportComplete(false, "", e.message ?: "Import failed")
            }
        }
    }

    internal fun updateImportedSong(payloadJson: String) {
        importExecutor.execute {
            try {
                val payload = JSONObject(payloadJson)
                val songId = payload.optString("songId", "").trim()
                val rawTitle = payload.optString("title", "").trim()
                val starsObj = payload.optJSONObject("stars")
                val removeArr = payload.optJSONArray("removedSlots") ?: payload.optJSONArray("removeSlots")
                val removeSet = HashSet<String>()
                if (removeArr != null) {
                    for (i in 0 until removeArr.length()) {
                        val k = removeArr.optString(i, "").trim()
                        if (k.isNotEmpty()) removeSet.add(k)
                    }
                }
                val targetDir = scanner.resolveSongDir(songId)
                    ?: throw IllegalStateException("Song folder not found")

                val dscSlots = listOf(
                    "dsc_easy" to ("easy" to "pv_0_easy.dsc"),
                    "dsc_normal" to ("normal" to "pv_0_normal.dsc"),
                    "dsc_hard" to ("hard" to "pv_0_hard.dsc"),
                    "dsc_extreme" to ("extreme" to "pv_0_extreme.dsc"),
                    "dsc_extra_extreme" to ("extra_extreme" to "pv_0_extreme_1.dsc")
                )
                val newDscBytes = HashMap<String, Pair<String, ByteArray>>()
                for ((slot, info) in dscSlots) {
                    val pair = pendingImportFiles[slot] ?: continue
                    val bytes = readUriBytes(pair.first, 16 * 1024 * 1024)
                        ?: throw IllegalStateException("Could not read ${pair.second}")
                    val err = DscValidator.validateError(bytes)
                    if (err != null) throw IllegalStateException(err)
                    newDscBytes[slot] = info.second to bytes
                }

                val existingDscs = targetDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dsc", ignoreCase = true) } ?: emptyList()
                val slotByDiff = dscSlots.associate { (slot, info) -> info.first to slot }
                val willRemainExisting = existingDscs.count { f ->
                    val dk = ChartScanner.detectDifficultyFromFileName(f.name)
                    val sl = slotByDiff[dk]
                    sl == null || (!removeSet.contains(sl) && !newDscBytes.containsKey(sl))
                }
                if (willRemainExisting + newDscBytes.size == 0) {
                    throw IllegalStateException("At least one .dsc chart is required")
                }

                for ((slot, info) in dscSlots) {
                    val diffKey = info.first
                    val shouldDeleteOld = removeSet.contains(slot) || newDscBytes.containsKey(slot)
                    if (shouldDeleteOld) {
                        targetDir.listFiles()?.forEach { f ->
                            if (f.isFile && f.name.endsWith(".dsc", ignoreCase = true) &&
                                ChartScanner.detectDifficultyFromFileName(f.name) == diffKey
                            ) {
                                f.delete()
                            }
                        }
                    }
                    newDscBytes[slot]?.let { (targetFileName, bytes) ->
                        File(targetDir, targetFileName).writeBytes(bytes)
                    }
                }

                val audioExts = setOf("mp3", "ogg", "wav", "flac", "m4a", "aac", "opus")
                pendingImportFiles["audio"]?.let { audioPair ->
                    targetDir.listFiles()?.forEach { f ->
                        if (f.isFile && audioExts.contains(f.extension.lowercase(Locale.US))) f.delete()
                    }
                    val audioExt = extractSafeExt(audioPair.second, audioExts, "ogg")
                    val audioFile = File(targetDir, "audio.$audioExt")
                    copyUriToFile(audioPair.first, audioFile)
                    if (audioExt == "ogg") {
                        OggQuadMixer.convertIfQuadOgg(audioFile)
                    }
                }

                val pvExts = setOf("mp4", "webm", "m4v", "mkv", "mov")
                if (removeSet.contains("pv") || pendingImportFiles.containsKey("pv")) {
                    targetDir.listFiles()?.forEach { f ->
                        if (f.isFile && pvExts.contains(f.extension.lowercase(Locale.US))) f.delete()
                    }
                }
                pendingImportFiles["pv"]?.let { pvPair ->
                    val pvExt = extractSafeExt(pvPair.second, pvExts, "mp4")
                    copyUriToFile(pvPair.first, File(targetDir, "pv.$pvExt"))
                }

                val jkExts = setOf("png", "jpg", "jpeg", "webp")
                for (imgSlot in listOf("jacket", "song_logo", "song_bg")) {
                    if (removeSet.contains(imgSlot) || pendingImportFiles.containsKey(imgSlot)) {
                        targetDir.listFiles()?.forEach { f ->
                            if (f.isFile && jkExts.contains(f.extension.lowercase(Locale.US)) &&
                                f.nameWithoutExtension.equals(imgSlot, ignoreCase = true)
                            ) {
                                f.delete()
                            }
                        }
                    }
                    pendingImportFiles[imgSlot]?.let { imgPair ->
                        val imgExt = extractSafeExt(imgPair.second, jkExts, "png")
                        copyUriToFile(imgPair.first, File(targetDir, "$imgSlot.$imgExt"))
                    }
                }

                if (rawTitle.isNotEmpty()) {
                    File(targetDir, "song-name.txt").writeText(rawTitle + "\n", Charsets.UTF_8)
                }

                val starsLines = StringBuilder()
                val finalDscDiffs = targetDir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".dsc", ignoreCase = true) }
                    ?.map { ChartScanner.detectDifficultyFromFileName(it.name) }
                    ?.toSet() ?: emptySet()
                for ((_, info) in dscSlots) {
                    val diffKey = info.first
                    val hasDiff = finalDscDiffs.contains(diffKey)
                    if (hasDiff) {
                        val v = starsObj?.optDouble(diffKey, 8.0) ?: 8.0
                        val clamped = if (v.isFinite()) v.coerceIn(1.0, 10.0) else 8.0
                        starsLines.append(diffKey).append('=').append(String.format(Locale.US, "%.1f", clamped)).append('\n')
                    }
                }
                File(targetDir, "stars.txt").writeText(starsLines.toString(), Charsets.UTF_8)

                val namesFile = File(targetDir, "filenames.json")
                val namesObj = try {
                    if (namesFile.isFile) JSONObject(namesFile.readText(Charsets.UTF_8)) else JSONObject()
                } catch (_: Exception) {
                    JSONObject()
                }
                for (rk in removeSet) {
                    namesObj.remove(rk)
                }
                for ((slot, pair) in pendingImportFiles) {
                    namesObj.put(slot, pair.second)
                }
                namesFile.writeText(namesObj.toString(), Charsets.UTF_8)

                pendingImportFiles.clear()
                notifyImportComplete(true, songId, "")
            } catch (e: Exception) {
                Log.w("DivaTouch", "Song edit failed", e)
                notifyImportComplete(false, "", e.message ?: "Save failed")
            }
        }
    }

    internal fun deleteImportedSong(songId: String) {
        importExecutor.execute {
            try {
                val cleanId = songId.trim()
                if (cleanId.isEmpty()) throw IllegalStateException("Missing song ID")
                val targetDir = scanner.resolveSongDir(cleanId)
                    ?: throw IllegalStateException("Song folder not found")
                val allowedParents = scanner.ensureImportFolders().map { it.canonicalFile }
                val parentCanon = targetDir.canonicalFile.parentFile
                if (parentCanon == null || allowedParents.none { it == parentCanon }) {
                    throw SecurityException("Refusing to delete outside import folders")
                }
                val deleted = targetDir.deleteRecursively()
                if (!deleted && targetDir.exists()) {
                    throw IllegalStateException("Could not delete song folder")
                }
                pendingImportFiles.clear()
                notifyImportComplete(true, "", "")
            } catch (e: Exception) {
                Log.w("DivaTouch", "Song delete failed", e)
                notifyImportComplete(false, "", e.message ?: "Delete failed")
            }
        }
    }

    private fun handlePickedImportUri(slot: String, uri: Uri) {
        importExecutor.execute {
            try {
                val displayName = queryDisplayName(uri)
                if (slot.startsWith("dsc_")) {
                    val bytes = readUriBytes(uri, 16 * 1024 * 1024)
                    if (bytes == null) {
                        notifyFilePicked(slot, displayName, "Could not read file", "")
                        return@execute
                    }
                    val err = DscValidator.validateError(bytes)
                    if (err != null) {
                        pendingImportFiles.remove(slot)
                        notifyFilePicked(slot, displayName, err, "")
                        return@execute
                    }
                    pendingImportFiles[slot] = Pair(uri, displayName)
                    notifyFilePicked(slot, displayName, "", "")
                } else if (slot == "jacket" || slot == "song_logo" || slot == "song_bg") {
                    pendingImportFiles[slot] = Pair(uri, displayName)
                    val previewUrl = buildJacketPreviewDataUrl(uri)
                    notifyFilePicked(slot, displayName, "", previewUrl)
                } else {
                    pendingImportFiles[slot] = Pair(uri, displayName)
                    notifyFilePicked(slot, displayName, "", "")
                }
            } catch (e: Exception) {
                Log.w("DivaTouch", "Failed handling picked file for $slot", e)
                notifyFilePicked(slot, "", "Could not open file", "")
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "file"
    }

    private fun readUriBytes(uri: Uri, maxBytes: Int): ByteArray? {
        return contentResolver.openInputStream(uri)?.use { ins ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) throw IllegalStateException("File too large")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        val ins = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open selected file")
        ins.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        }
    }

    private fun extractSafeExt(fileName: String, allowed: Set<String>, fallback: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return if (ext in allowed) ext else fallback
    }

    private fun buildJacketPreviewDataUrl(uri: Uri): String {
        return try {
            val maxDim = 160
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            val srcMax = max(bounds.outWidth, bounds.outHeight)
            if (srcMax > maxDim * 2) {
                while ((srcMax / (sample * 2)) >= maxDim) sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return ""
            val scale = min(1.0f, maxDim.toFloat() / max(bmp.width, bmp.height).coerceAtLeast(1).toFloat())
            val outBmp = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bmp
            }
            val baos = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            if (outBmp !== bmp) outBmp.recycle()
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun notifyFilePicked(slot: String, fileName: String, errorMsg: String, previewUrl: String) {
        val js = "window.onAndroidFilePicked && window.onAndroidFilePicked(" +
            "${JSONObject.quote(slot)}, ${JSONObject.quote(fileName)}, ${JSONObject.quote(errorMsg)}, ${JSONObject.quote(previewUrl)});"
        mainHandler.post {
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
    }

    private fun notifyImportComplete(success: Boolean, songId: String, errorMsg: String) {
        val js = "window.onAndroidImportComplete && window.onAndroidImportComplete(" +
            "$success, ${JSONObject.quote(songId)}, ${JSONObject.quote(errorMsg)});"
        mainHandler.post {
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
            }
        }
    }

    class DivaBridge(
        private val activity: MainActivity,
        private val scanner: ChartScanner,
        private val token: String
    ) {
        @JavascriptInterface
        fun getImportedSongsJson(): String = scanner.scanAsJson(token)

        @JavascriptInterface
        fun loadNativePv(pvUrl: String, muted: Boolean): Boolean = activity.loadNativePv(pvUrl, muted)

        @JavascriptInterface
        fun playNativePv() = activity.playNativePv()

        @JavascriptInterface
        fun pauseNativePv() = activity.pauseNativePv()

        @JavascriptInterface
        fun seekNativePv(timeMs: Int) = activity.seekNativePv(timeMs)

        @JavascriptInterface
        fun getNativePvTimeMs(): Int = activity.getNativePvTimeMs()

        @JavascriptInterface
        fun isNativePvPlaying(): Boolean = activity.isNativePvPlaying()

        @JavascriptInterface
        fun isNativePvReady(): Boolean = activity.isNativePvReady()

        @JavascriptInterface
        fun setNativePvSpeed(speed: Float) = activity.setNativePvSpeed(speed)

        @JavascriptInterface
        fun stopNativePv() = activity.stopNativePv()

        @JavascriptInterface
        fun pickImportFile(slotKey: String, acceptKinds: String) = activity.pickImportFile(slotKey, acceptKinds)

        @JavascriptInterface
        fun pickModZip() = activity.pickModZip()

        @JavascriptInterface
        fun gbDownload(fileUrl: String, fileName: String, md5: String) = activity.gbDownload(fileUrl, fileName, md5)

        @JavascriptInterface
        fun gbDownloadKind(fileUrl: String, fileName: String, md5: String, kind: String, modId: String, title: String) =
            activity.gbDownload(fileUrl, fileName, md5, kind, modId, title)

        @JavascriptInterface
        fun uiModsJson(): String = activity.uiModsJson()

        @JavascriptInterface
        fun setActiveUiMod(id: String) = activity.setActiveUiMod(id)

        @JavascriptInterface
        fun setUiModEnabled(id: String, on: Boolean) = activity.setUiModEnabled(id, on)

        @JavascriptInterface
        fun deleteUiMod(id: String) = activity.deleteUiMod(id)

        @JavascriptInterface
        fun moveUiModPriority(id: String, delta: Int) = activity.moveUiModPriority(id, delta)

        @JavascriptInterface
        fun setUiModSkin(id: String, skin: String) = activity.setUiModSkin(id, skin)

        @JavascriptInterface
        fun sfxModsJson(): String = activity.sfxModsJson()

        @JavascriptInterface
        fun setSfxModEnabled(id: String, on: Boolean) = activity.setSfxModEnabled(id, on)

        @JavascriptInterface
        fun moveSfxModPriority(id: String, delta: Int) = activity.moveSfxModPriority(id, delta)

        @JavascriptInterface
        fun deleteSfxMod(id: String) = activity.deleteSfxMod(id)

        @JavascriptInterface
        fun gbQueueJson(): String = activity.gbQueueJson()

        @JavascriptInterface
        fun gbCancelItem(queueId: String) = activity.gbCancelItem(queueId)

        @JavascriptInterface
        fun gbCancelDownload() = activity.gbCancelDownload()

        @JavascriptInterface
        fun openGameBananaPage(url: String) = activity.openGameBananaPage(url)

        @JavascriptInterface
        fun pickFDumpFolder() = activity.pickFDumpFolder()

        @JavascriptInterface
        fun pickFDump() = activity.pickFDump()

        @JavascriptInterface
        fun saveSelfTestReport(html: String): String = activity.saveSelfTestReport(html)

        @JavascriptInterface
        fun getImportedModPacksJson(): String = activity.getImportedModPacksJson()

        @JavascriptInterface
        fun deleteImportedModPack(packId: String): Boolean = activity.deleteImportedModPack(packId)

        @JavascriptInterface
        fun clearImportSlot(slotKey: String) = activity.clearImportSlot(slotKey)

        @JavascriptInterface
        fun clearImportFiles() = activity.clearImportFiles()

        @JavascriptInterface
        fun commitImportedSong(payloadJson: String) = activity.commitImportedSong(payloadJson)

        @JavascriptInterface
        fun updateImportedSong(payloadJson: String) = activity.updateImportedSong(payloadJson)

        @JavascriptInterface
        fun deleteImportedSong(songId: String) = activity.deleteImportedSong(songId)

        @JavascriptInterface
        fun loadNativeSfxBase64(key: String, b64: String) = activity.loadNativeSfxBase64(key, b64)

        @JavascriptInterface
        fun loadNativeSfxPak(key: String, pakEntryId: String) = activity.loadNativeSfxPak(key, pakEntryId)

        @JavascriptInterface
        fun playNativeSfx(key: String, volume: Float): Boolean = activity.playNativeSfx(key, volume)
    }

    internal fun saveSelfTestReport(html: String): String {
        val name = "PortableDIVA_3D_SelfTest_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".html"
        return try {
            val bytes = html.toByteArray(Charsets.UTF_8)
            var shareUri: Uri? = null
            val where: String
            if (Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/html")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("could not create the file in Downloads")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException("could not write the report")
                shareUri = uri
                where = "Downloads/$name"
            } else {
                val dir = getExternalFilesDir(null) ?: filesDir
                val f = java.io.File(dir, name)
                f.writeBytes(bytes)
                where = f.absolutePath
            }
            val u = shareUri
            if (u != null) mainHandler.post {
                try {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/html"
                        putExtra(Intent.EXTRA_STREAM, u)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "Send 3D Self-Test report"))
                } catch (_: Exception) {}
            }
            "Saved to $where"
        } catch (e: Exception) {
            "Could not save the report: " + (e.message ?: e.toString())
        }
    }

    internal fun loadNativeSfxBase64(key: String, b64: String) {
        if (::nativeSfxPool.isInitialized) nativeSfxPool.loadFromBase64(key, b64)
    }

    internal fun loadNativeSfxPak(key: String, pakEntryId: String) {
        if (::nativeSfxPool.isInitialized) nativeSfxPool.loadFromPak(key, pakEntryId)
    }

    internal fun playNativeSfx(key: String, volume: Float): Boolean {
        return if (::nativeSfxPool.isInitialized) nativeSfxPool.play(key, volume) else false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) && ::webView.isInitialized) {
            try { webView.requestUnbufferedDispatch(ev) } catch (_: Throwable) {}
        }
        return super.dispatchTouchEvent(ev)
    }

    private var lastHatX = 0
    private var lastHatY = 0
    private var lastL2Down = false
    private var lastR2Down = false
    private var lastStickLXDir: Int = 0
    private var lastStickLYDir: Int = 0
    private var lastStickRXDir: Int = 0
    private var lastStickRYDir: Int = 0
    private var lastStickLStarDir: Int = 0
    private var lastStickRStarDir: Int = 0

    private fun isGamepadEvent(source: Int, device: InputDevice?): Boolean {
        val combined = source or (device?.sources ?: 0)
        return (combined and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
               (combined and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
               (combined and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD ||
               (combined and InputDevice.SOURCE_CLASS_JOYSTICK) != 0
    }

    private fun sendNativeGamepadBtn(gpIdx: Int, down: Boolean, device: InputDevice? = null) {
        if (!::webView.isInitialized) return
        val d = if (down) "true" else "false"
        val js = "(function(){var ov=document.getElementById('playtest-overlay');var fr=document.getElementById('playtest-frame');if(ov&&ov.classList.contains('open')&&fr&&fr.contentWindow){try{if(typeof fr.contentWindow.__onNativeGamepadBtn==='function'){fr.contentWindow.__onNativeGamepadBtn($gpIdx,$d,false);return;}}catch(e){}try{fr.contentWindow.postMessage({type:'NATIVE_GAMEPAD_BTN',gpIdx:$gpIdx,down:$d},window.location.origin);return;}catch(e){}}if(typeof window.__dispatchNativeGamepadBtn==='function'){window.__dispatchNativeGamepadBtn($gpIdx,$d,false);}})();"
        if (Looper.myLooper() == Looper.getMainLooper()) webView.evaluateJavascript(js, null) else webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun sendNativeGamepadAxis(lx: Float, ly: Float, rx: Float, ry: Float, device: InputDevice? = null) {
        if (!::webView.isInitialized) return
        val js = "(function(){var ov=document.getElementById('playtest-overlay');var fr=document.getElementById('playtest-frame');if(ov&&ov.classList.contains('open')&&fr&&fr.contentWindow){try{if(typeof fr.contentWindow.__onNativeGamepadAxis==='function'){fr.contentWindow.__onNativeGamepadAxis($lx,$ly,$rx,$ry,false);return;}}catch(e){}try{fr.contentWindow.postMessage({type:'NATIVE_GAMEPAD_AXIS',lx:$lx,ly:$ly,rx:$rx,ry:$ry},window.location.origin);return;}catch(e){}}if(typeof window.__dispatchNativeGamepadAxis==='function'){window.__dispatchNativeGamepadAxis($lx,$ly,$rx,$ry,false);}})();"
        if (Looper.myLooper() == Looper.getMainLooper()) webView.evaluateJavascript(js, null) else webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun mapKeyCodeToGamepadIndex(keyCode: Int, fromGamepad: Boolean): Int {
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> 0
            KeyEvent.KEYCODE_BUTTON_B -> 1
            KeyEvent.KEYCODE_BUTTON_X -> 2
            KeyEvent.KEYCODE_BUTTON_Y -> 3
            KeyEvent.KEYCODE_BUTTON_C -> 1
            KeyEvent.KEYCODE_BUTTON_Z -> 5
            KeyEvent.KEYCODE_BUTTON_L1 -> 4
            KeyEvent.KEYCODE_BUTTON_R1 -> 5
            KeyEvent.KEYCODE_BUTTON_L2 -> 6
            KeyEvent.KEYCODE_BUTTON_R2 -> 7
            KeyEvent.KEYCODE_BUTTON_SELECT -> 8
            KeyEvent.KEYCODE_BUTTON_START -> 9
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 10
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 11
            KeyEvent.KEYCODE_BUTTON_MODE -> 9
            KeyEvent.KEYCODE_DPAD_UP -> 12
            KeyEvent.KEYCODE_DPAD_DOWN -> 13
            KeyEvent.KEYCODE_DPAD_LEFT -> 14
            KeyEvent.KEYCODE_DPAD_RIGHT -> 15
            KeyEvent.KEYCODE_DPAD_CENTER -> 0
            KeyEvent.KEYCODE_BUTTON_1 -> 0
            KeyEvent.KEYCODE_BUTTON_2 -> 1
            KeyEvent.KEYCODE_BUTTON_3 -> 2
            KeyEvent.KEYCODE_BUTTON_4 -> 3
            KeyEvent.KEYCODE_BUTTON_5 -> 4
            KeyEvent.KEYCODE_BUTTON_6 -> 5
            KeyEvent.KEYCODE_BUTTON_7 -> 6
            KeyEvent.KEYCODE_BUTTON_8 -> 7
            KeyEvent.KEYCODE_BUTTON_9 -> 8
            KeyEvent.KEYCODE_BUTTON_10 -> 9
            KeyEvent.KEYCODE_BUTTON_11 -> 10
            KeyEvent.KEYCODE_BUTTON_12 -> 11
            KeyEvent.KEYCODE_BUTTON_13 -> 12
            KeyEvent.KEYCODE_BUTTON_14 -> 13
            KeyEvent.KEYCODE_BUTTON_15 -> 14
            KeyEvent.KEYCODE_BUTTON_16 -> 15
            KeyEvent.KEYCODE_BACK -> if (fromGamepad) 1 else -1
            else -> -1
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val fromGamepad = isGamepadEvent(event.source, event.device)
        val gpIdx = mapKeyCodeToGamepadIndex(event.keyCode, fromGamepad)
        val isHardwareDpad = event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER
        val isGamepadButton = event.keyCode in KeyEvent.KEYCODE_BUTTON_A..KeyEvent.KEYCODE_BUTTON_MODE ||
                              event.keyCode in KeyEvent.KEYCODE_BUTTON_1..KeyEvent.KEYCODE_BUTTON_16
        if (gpIdx >= 0 && (fromGamepad || isGamepadButton || isHardwareDpad)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) sendNativeGamepadBtn(gpIdx, true, event.device)
                return true
            } else if (event.action == KeyEvent.ACTION_UP) {
                sendNativeGamepadBtn(gpIdx, false, event.device)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val dev = event.device
        if (isGamepadEvent(event.source, dev) && event.action == MotionEvent.ACTION_MOVE) {
            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val curHatX = if (hx < -0.5f) -1 else if (hx > 0.5f) 1 else 0
            val curHatY = if (hy < -0.5f) -1 else if (hy > 0.5f) 1 else 0
            if (curHatX != lastHatX) {
                if (lastHatX == -1) sendNativeGamepadBtn(14, false, dev)
                if (lastHatX == 1) sendNativeGamepadBtn(15, false, dev)
                if (curHatX == -1) sendNativeGamepadBtn(14, true, dev)
                if (curHatX == 1) sendNativeGamepadBtn(15, true, dev)
                lastHatX = curHatX
            }
            if (curHatY != lastHatY) {
                if (lastHatY == -1) sendNativeGamepadBtn(12, false, dev)
                if (lastHatY == 1) sendNativeGamepadBtn(13, false, dev)
                if (curHatY == -1) sendNativeGamepadBtn(12, true, dev)
                if (curHatY == 1) sendNativeGamepadBtn(13, true, dev)
                lastHatY = curHatY
            }

            val l2Val = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
            val r2Val = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
            val l2Down = if (lastL2Down) l2Val > 0.08f else l2Val > 0.18f
            val r2Down = if (lastR2Down) r2Val > 0.08f else r2Val > 0.18f
            if (l2Down != lastL2Down) { lastL2Down = l2Down; sendNativeGamepadBtn(6, l2Down, dev) }
            if (r2Down != lastR2Down) { lastR2Down = r2Down; sendNativeGamepadBtn(7, r2Down, dev) }

            val lx = event.getAxisValue(MotionEvent.AXIS_X)
            val ly = event.getAxisValue(MotionEvent.AXIS_Y)
            val hasAxisZ = dev?.getMotionRange(MotionEvent.AXIS_Z, event.source) != null
            val rx = if (hasAxisZ) {
                event.getAxisValue(MotionEvent.AXIS_Z)
            } else if (dev?.getMotionRange(MotionEvent.AXIS_RX, event.source) != null) {
                event.getAxisValue(MotionEvent.AXIS_RX)
            } else {
                0f
            }
            val hasAxisRZ = dev?.getMotionRange(MotionEvent.AXIS_RZ, event.source) != null
            val ry = if (hasAxisRZ) {
                event.getAxisValue(MotionEvent.AXIS_RZ)
            } else if (dev?.getMotionRange(MotionEvent.AXIS_RY, event.source) != null) {
                event.getAxisValue(MotionEvent.AXIS_RY)
            } else {
                0f
            }
            fun quantizeAxis(v: Float, prev: Int): Int {
                return if (prev == 0) {
                    if (v < -0.32f) -1 else if (v > 0.32f) 1 else 0
                } else if (prev < 0) {
                    if (v > 0.32f) 1 else if (v > -0.16f) 0 else -1
                } else {
                    if (v < -0.32f) -1 else if (v < 0.16f) 0 else 1
                }
            }
            fun stickSector(x: Float, y: Float, prev: Int): Int {
                val mag = kotlin.math.hypot(x.toDouble(), y.toDouble()).toFloat()
                if (prev == 0) {
                    if (mag < 0.34f) return 0
                } else {
                    if (mag < 0.17f) return 0
                }
                return if (kotlin.math.abs(x) >= kotlin.math.abs(y)) (if (x > 0f) 1 else 3) else (if (y > 0f) 2 else 4)
            }

            val lDirX = quantizeAxis(lx, lastStickLXDir)
            val lDirY = quantizeAxis(ly, lastStickLYDir)
            val rDirX = quantizeAxis(rx, lastStickRXDir)
            val rDirY = quantizeAxis(ry, lastStickRYDir)
            val lStar = stickSector(lx, ly, lastStickLStarDir)
            val rStar = stickSector(rx, ry, lastStickRStarDir)

            if (lDirX != lastStickLXDir || lDirY != lastStickLYDir ||
                rDirX != lastStickRXDir || rDirY != lastStickRYDir ||
                lStar != lastStickLStarDir || rStar != lastStickRStarDir) {
                lastStickLXDir = lDirX
                lastStickLYDir = lDirY
                lastStickRXDir = rDirX
                lastStickRYDir = rDirY
                lastStickLStarDir = lStar
                lastStickRStarDir = rStar
                sendNativeGamepadAxis(lx, ly, rx, ry, dev)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    companion object {
    }
}
