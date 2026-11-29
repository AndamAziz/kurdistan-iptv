package com.kurdistan.iptv

import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    /** what radio mode's notification shows, and the session it is built around */
    companion object {
        /** how long the player's controls stay up after the last touch or key */
        const val AUTO_HIDE_MS = 4000L
        @Volatile var liveSession: MediaSession? = null
        @Volatile var nowTitle: String = ""
    }

    /* Many IPTV / Xtream servers only answer to VLC's user agent... */
    private val UA = "VLC/3.0.20 LibVLC/3.0.20"

    /* ...but a panel behind Cloudflare blocks it, so fall back to a browser. */
    private val BROWSER_UA = "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /* Fake host used by the page to route downloads through native code,
       which is not subject to the WebView's CORS rules. */
    private val PROXY_HOST = "kiptv.local"

    /** every container the player can be asked for, in fallback order */
    private val ORDER: List<String?> =
        listOf(MimeTypes.APPLICATION_M3U8, null, MimeTypes.VIDEO_MP2T, MimeTypes.APPLICATION_MPD)

    /* a live channel that drops is picked up again and again, a little
       slower each time, so a server's hiccup never ends the picture */
    private val MAX_RECONNECTS = 15
    private val RECONNECT_DELAY_MS = 1200L

    /** how streams are reached: agents, certificates, DNS, the other output */
    private lateinit var net: StreamNet
    /** the ways to ask for the item on screen, which one is in use, which failed */
    private var ways: List<Way> = emptyList()
    private var wayIdx = 0
    private val waysTried = HashSet<String>()
    /** every way tried for the item on screen and what it got - shown with an error */
    private val waysTrail = ArrayList<String>()
    /** when the item on screen was first asked for: a server that is truly
     *  down gets its error in well under a minute, not after every way */
    private var itemStartAt = 0L
    private val WAYS_BUDGET_MS = 45_000L

    private lateinit var webView: WebView
    private lateinit var playerLayer: View
    private lateinit var playerView: PlayerView
    private lateinit var loading: ProgressBar
    private lateinit var errorBox: LinearLayout
    private lateinit var txtError: TextView
    private lateinit var txtTitle: TextView

    private val handler = Handler(Looper.getMainLooper())

    /* ---------- updating from inside the app ----------
       Two builds come out of the same code. The one from GitHub / Uptodown
       may install its own update (it carries REQUEST_INSTALL_PACKAGES); the
       one from Google Play may not - Play forbids it - so it asks Google
       Play for its own full-screen update instead (StoreUpdate.kt). Either
       way the person never leaves the app to fetch a file. The Amazon build
       does neither: the Amazon Appstore updates it, so the page shows no
       update row there. */
    private val storeUpdate = StoreUpdate(this) { st -> updToPage(st, 0, 0) }

    /** progress and outcome back to the page: window.kiptvUpd(state, done, total) */
    private fun updToPage(st: String, a: Long, b: Long) = runOnUiThread {
        if (::webView.isInitialized)
            webView.evaluateJavascript("window.kiptvUpd&&window.kiptvUpd('$st',$a,$b)", null)
    }

    /** true for the GitHub / Uptodown build, false for the Google Play and Amazon ones */
    private fun canSelfInstall(): Boolean = try {
        @Suppress("DEPRECATION")
        val p = packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        p.requestedPermissions?.contains("android.permission.REQUEST_INSTALL_PACKAGES") == true
    } catch (e: Exception) { false }

    private fun playUpdate(resumeOnly: Boolean = false) = storeUpdate.run(resumeOnly)

    private lateinit var topBar: View

    private var player: ExoPlayer? = null
    private var currentUrl: String? = null
    private var currentTitle: String? = null

    /** the queue the next / previous buttons walk through */
    private var urls: List<String> = emptyList()
    private var titles: List<String> = emptyList()

    /** some channels only answer to their own agent / referrer */
    private var uas: List<String?> = emptyList()
    /** films and episodes whose address does not say so ("v":1 from the page) */
    private var vodSet: Set<String> = emptySet()

    /** a subtitle file the page made ready for one stream (OpenSubtitles, or Kurdish by Claude) */
    private data class SubF(val path: String, val lang: String, val label: String, val def: Boolean)
    private var subsByUrl: Map<String, List<SubF>> = emptyMap()

    /** what the page says it can get for a stream: language -> ready / avail / none / try / nokey */
    private class SubLang(val l: String, val s: String)
    private val subInfoByUrl = HashMap<String, List<SubLang>>()
    private val subInfoAt = HashMap<String, Long>()
    /** "address|language" -> percent, while the page is getting that subtitle */
    private val subBusy = HashMap<String, Int>()
    /** "address|language" -> why the last try failed, kept on the row until it is tried again */
    private val subErr = HashMap<String, String>()
    /** address -> the page's reason when it could not tell what can be had ("id": the title is not known) */
    private val subWhy = HashMap<String, String>()

    /* While the player covers it, the page is GONE, and Chromium holds back a hidden page's
       timers (after a few minutes to one wake-up a minute). A subtitle asked for from inside the
       player - above all the Kurdish one, translated piece by piece with a short wait between
       pieces - then crawled or seemed never to start, while the same tap on the film's page
       worked at once. While the player waits on the page for subtitles, the page is kept shown
       UNDER the player: the player layer is opaque and on top, and the page takes no touch and
       no remote focus while the player is open. job -> when it stops waiting for it. */
    private val pageJobs = HashMap<String, Long>()
    /** how long the page is kept awake for one subtitle after its last sign of life */
    private val SUB_JOB_MS = 10 * 60 * 1000L
    private val pageTimer = Handler(Looper.getMainLooper())
    private var webFocusable = true
    private var webFocusableTouch = true
    private var webDescFocus = ViewGroup.FOCUS_BEFORE_DESCENDANTS

    private fun wakePage(job: String, maxMs: Long) {
        pageJobs[job] = SystemClock.elapsedRealtime() + maxMs
        pageTimer.postDelayed({ pageDone(job, onlyIfDue = true) }, maxMs + 50)
        if (playerLayer.visibility == View.VISIBLE && webView.visibility != View.VISIBLE) {
            webView.isFocusable = false
            webView.isFocusableInTouchMode = false
            webView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            webView.visibility = View.VISIBLE
        }
    }

    private fun pageDone(job: String, onlyIfDue: Boolean = false) {
        if (onlyIfDue) {
            val until = pageJobs[job] ?: return
            if (SystemClock.elapsedRealtime() < until) return
        }
        if (pageJobs.remove(job) == null) return
        if (pageJobs.isEmpty() && playerLayer.visibility == View.VISIBLE) webView.visibility = View.GONE
    }

    /** the page as it was before it was kept awake under the player */
    private fun pageFocusBack() {
        pageJobs.clear()
        webView.descendantFocusability = webDescFocus
        webView.isFocusable = webFocusable
        webView.isFocusableInTouchMode = webFocusableTouch
    }

    /* A finger is on the screen. The settings list is drawn again whenever a subtitle moves on
       (every percent), when the page answers, when the tracks change: a row taken away between
       the finger going down and coming up never gets its tap, so a language seemed not to answer.
       While a finger is down the list is only marked to be drawn again, and is drawn when it lifts. */
    private var fingerDown = false
    private var panelStale = false

    private val SUB_ROWS = listOf("ku-ai", "en", "ar", "fa", "tr", "fr", "de", "es")
    private var refs: List<String?> = emptyList()
    private var curUa: String? = null
    private var curRef: String? = null
    private var builtUa: String? = null
    private var builtRef: String? = null

    private var startAtMs = 0L
    private val posTicker = object : Runnable {
        override fun run() {
            try { reportPosition() } catch (e: Exception) { /* never crash on a tick */ }
            handler.postDelayed(this, 5000)
        }
    }

    private var plan: List<String?> = emptyList()
    private var lastIndex = -1
    private var step = 0
    private var hasPlayed = false
    private var reconnects = 0
    /** the address the stream really lives at, once we have followed it */
    private var probed = false
    private var resolvedUrl: String? = null
    /** set when we have given up: stops every retry loop dead */
    private var dead = false

    /* ---- picture shape + screen lock: they change only how the picture is
       shown and whether the screen takes touches, never how a stream opens ---- */
    private val ASPECT_NAMES = arrayOf("Fit", "Fill", "Zoom", "16:9", "4:3")
    private var aspectIdx = 0
    private var locked = false
    private lateinit var btnAspect: TextView
    private lateinit var btnLock: TextView
    /** Fit / ⚙ / 🔒 - a row of our own at the bottom, under the seek bar */
    private lateinit var bottomBar: LinearLayout
    private lateinit var btnUnlock: TextView
    private lateinit var lockOverlay: View
    private lateinit var txtHint: TextView
    private val hideUnlock = Runnable { if (locked) btnUnlock.visibility = View.GONE }
    private val hideHint = Runnable { txtHint.visibility = View.GONE }

    /* ---- audio / subtitles / quality: choose among the tracks the stream
       already has - how the stream is opened stays exactly the same ---- */
    private lateinit var btnTracks: TextView
    private lateinit var panelScrim: View
    private lateinit var panel: ScrollView
    private lateinit var panelBox: LinearLayout
    private var qualityPinned = false
    /** the app's language, sent by the page (en / ku / ar) */
    @Volatile private var uiLang = "en"
    private val SUB_SCALES = floatArrayOf(0.8f, 1f, 1.3f, 1.6f)

    /* ---- how fast a film plays, and keeping the sound on with the app away.
       Neither changes how a stream is opened. ---- */
    private val SPEEDS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
    /** lets the system show play / pause on the lock screen and headsets */
    private var session: MediaSession? = null

    /* ---- swipe up / down: left half = brightness, right half = volume ---- */
    private lateinit var swipe: SwipeGesture
    private var swipeStartBright = 0.5f
    private var swipeStartVol = 0
    /** the brightness picked in the player this session (-1 = the phone's own) */
    private var playerBrightness = -1f

    /* ---- picture-in-picture: Home while watching keeps it playing small ---- */
    private var inPip = false
    private var stopped = false
    /** when the small window last ended (it can end just before the app stops) */
    private var pipEndedAt = 0L

    /** the server's answer when a stream is refused (403, 404 ...), shown with the error */
    private var lastHttp = 0

    /** Android TV / Google TV / Fire TV: no touch screen, used with a remote */
    private val isTv: Boolean by lazy {
        val mode = try {
            (getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType
        } catch (e: Exception) { 0 }
        fun has(feature: String) = try { packageManager.hasSystemFeature(feature) } catch (e: Exception) { false }
        /* A box that does not call itself a television in its UI mode (many cheap
           Android boxes) still says so in its features: Leanback is what Google Play
           itself uses to tell a TV, and Fire TV has its own. */
        mode == Configuration.UI_MODE_TYPE_TELEVISION ||
            has("android.software.leanback") || has("android.hardware.type.television") ||
            has("amazon.hardware.fire_tv") ||
            (try { !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) } catch (e: Exception) { false })
    }

    /** A phone keeps its two fixed positions (upright pages, sideways video). A TV is
     *  never turned, and on a big screen (tablet, foldable, desktop window - 600 dp and
     *  up) Android 16 ignores such requests anyway: the layout has to cope, so it is
     *  left to the person and the device there. */
    private val holdsOrientation: Boolean by lazy {
        !isTv && resources.configuration.smallestScreenWidthDp < 600
    }

    /** Android 9 and 10: the only cutout mode that exists there */
    @Suppress("DEPRECATION")
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun cutoutOnShortEdges() {
        window.attributes = window.attributes.also {
            it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        /* Let the picture run into the notch in landscape. ALWAYS (Android 11+) is what
           the deprecated SHORT_EDGES became; Android 15 treats the old values as ALWAYS
           anyway. Android 9 and 10 only have SHORT_EDGES. */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.also {
                it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cutoutOnShortEdges()
        }

        webView = findViewById(R.id.webView)
        EmbedSubs.attach(this)
        playerLayer = findViewById(R.id.playerLayer)
        /* the page kept awake under the player (wakePage) takes no touch while the player is open */
        webFocusable = webView.isFocusable
        webFocusableTouch = webView.isFocusableInTouchMode
        webDescFocus = webView.descendantFocusability
        webView.setOnTouchListener { _, _ -> playerLayer.visibility == View.VISIBLE }
        playerView = findViewById(R.id.playerView)
        loading = findViewById(R.id.loading)
        errorBox = findViewById(R.id.errorBox)
        txtError = findViewById(R.id.txtError)
        txtTitle = findViewById(R.id.txtTitle)
        topBar = findViewById(R.id.topBar)

        txtError.text = getString(R.string.player_error)
        findViewById<TextView>(R.id.btnRetry).apply {
            text = getString(R.string.retry)
            setOnClickListener {
                val i = try { player?.currentMediaItemIndex ?: 0 } catch (e: Exception) { 0 }
                if (urls.isNotEmpty()) {
                    try { buildAndStart(i) } catch (e: Exception) { showError("RETRY_FAILED") }
                }
            }
        }
        findViewById<TextView>(R.id.btnClose).setOnClickListener { hideNativePlayer() }
        findViewById<TextView>(R.id.liveBadge).text = getString(R.string.live)
        buildAspectAndLockUi()
        buildChansUi()
        setupEdgeInsets()
        focusRing(findViewById(R.id.btnClose), round = true)
        focusRing(findViewById(R.id.btnRetry), round = false, radiusDp = 14)

        playerView.controllerShowTimeoutMs = AUTO_HIDE_MS.toInt()
        playerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> loading.post { placeSpinner() } }
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                topBar.visibility = visibility
                bottomBar.visibility = visibility
                if (visibility == View.VISIBLE) armAutoHide()
                playerView.post { placeSpinner() }
            }
        )

        /* Some panels set a session cookie on the first request and reject
           every segment that comes back without it. VLC keeps cookies; the
           player does not, unless we give the JVM somewhere to put them. */
        if (CookieHandler.getDefault() == null) {
            CookieHandler.setDefault(
                CookieManager().apply { setCookiePolicy(CookiePolicy.ACCEPT_ORIGINAL_SERVER) }
            )
        }

        net = StreamNet(this)
        configureWebView()
        webView.loadUrl("file:///android_asset/index.html")
        webView.requestFocus()                /* a TV remote's keys go to the page */

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    playerLayer.visibility == View.VISIBLE && chansOn() -> closeChans()
                    playerLayer.visibility == View.VISIBLE && panelOn() -> closePanel()
                    playerLayer.visibility == View.VISIBLE && locked -> flashUnlock()
                    playerLayer.visibility == View.VISIBLE -> hideNativePlayer()
                    webView.canGoBack() -> webView.goBack()
                    else -> finish()
                }
            }
        })
    }

    // ---------------- webview + native download proxy ----------------

    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.setBackgroundColor(0xFF070A0E.toInt())
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        WebView.setWebContentsDebuggingEnabled(false)
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(AndroidBridge(this), "AndroidPlayer")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                if (request.url.host != PROXY_HOST) return null
                val target = request.url.getQueryParameter("u") ?: return null
                /* a MAC Portal wants its own headers (its MAC cookie, its token) */
                val extra = request.url.getQueryParameter("h")?.let { h ->
                    try {
                        val o = JSONObject(h)
                        val m = HashMap<String, String>()
                        o.keys().forEach { k -> m[k] = o.optString(k) }
                        m
                    } catch (e: Exception) { null }
                }
                val cors = hashMapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Headers" to "*",
                    "Access-Control-Allow-Methods" to "GET,OPTIONS",
                    "Cache-Control" to "no-store"
                )
                if (request.method.equals("OPTIONS", true)) {
                    return WebResourceResponse(
                        "text/plain", "utf-8", 200, "OK", cors, ByteArrayInputStream(ByteArray(0))
                    )
                }
                return try {
                    val conn = if (extra != null) openFollowingRedirects(target, extra["User-Agent"] ?: UA, extra)
                               else fetchAllowingCloudflare(target)
                    val code = conn.responseCode
                    val body = if (code in 200..299) conn.inputStream else conn.errorStream
                    WebResourceResponse(
                        "text/plain", "utf-8", code, if (code in 200..299) "OK" else "ERR",
                        cors, body ?: ByteArrayInputStream(ByteArray(0))
                    )
                } catch (e: Exception) {
                    WebResourceResponse(
                        "text/plain", "utf-8", 599, "ERR", cors,
                        ByteArrayInputStream(("PROXY_ERROR " + e.javaClass.simpleName + ": " + e.message)
                            .toByteArray(Charsets.UTF_8))
                    )
                }
            }
        }
    }

    /**
     * Some panels only answer to VLC, others sit behind Cloudflare which blocks it.
     * Try VLC first and retry as a browser when the first answer is a refusal.
     */
    private fun fetchAllowingCloudflare(target: String): HttpURLConnection {
        val first = openFollowingRedirects(target, UA)
        val code = first.responseCode
        if (code != 403 && code != 406 && code != 503) return first
        first.disconnect()
        return openFollowingRedirects(target, BROWSER_UA)
    }

    /** HttpURLConnection will not follow http -> https redirects, so do it by hand. */
    private fun openFollowingRedirects(startUrl: String, ua: String,
                                       extra: Map<String, String>? = null): HttpURLConnection {
        var url = startUrl
        var hops = 0
        while (true) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30000
            c.readTimeout = 40000
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            extra?.forEach { (k, v) -> if (k != "User-Agent") c.setRequestProperty(k, v) }
            val code = c.responseCode
            if (code in 300..399 && hops < 5) {
                val next = c.getHeaderField("Location")
                c.disconnect()
                if (next.isNullOrBlank()) return URL(url).openConnection() as HttpURLConnection
                url = URL(URL(url), next).toString()
                hops++
                continue
            }
            return c
        }
    }

    /* the web player of Movies Online, when this build has it */
    private fun embedIntent(): Intent? {
        val i = Intent().setClassName(packageName, "com.kurdistan.iptv.EmbedActivity")
        return try { if (packageManager.resolveActivity(i, 0) != null) i else null } catch (e: Exception) { null }
    }

    inner class AndroidBridge(private val context: Context) {
        @android.webkit.JavascriptInterface
        fun playNative(url: String, title: String) {
            runOnUiThread {
                vodSet = emptySet()
                subsByUrl = emptyMap()
                openQueue(listOf(url), listOf(title), listOf(null), listOf(null), 0, 0L)
            }
        }

        /** the page asks this to show where the remote's focus is from the start */
        @android.webkit.JavascriptInterface
        fun isTv(): Boolean = this@MainActivity.isTv

        /**
         * Movies Online plays in VidAPI's web player, a screen only the GitHub
         * build has (app/src/direct). The page offers it only when it is here.
         */
        @android.webkit.JavascriptInterface
        fun embedOk(): Boolean = embedIntent() != null

        /** {"title":..,"urls":[server 1, server 2..],"labels":[..],"close":..} */
        @android.webkit.JavascriptInterface
        fun openEmbed(spec: String) {
            runOnUiThread {
                val i = embedIntent() ?: return@runOnUiThread
                try {
                    player?.playWhenReady = false            /* never two pictures with sound */
                    startActivity(i.putExtra("spec", spec))
                } catch (e: Exception) { }
            }
        }

        /**
         * "1.0|105" - the name a person reads, and the number that only ever
         * goes up. The page compares that number with the newest release to
         * decide whether there is anything to tell the user about.
         */
        @android.webkit.JavascriptInterface
        fun version(): String = try {
            val p = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
            (p.versionName ?: "") + "|" + code
        } catch (e: Exception) { "" }

        /**
         * Hands a plain web address to whatever the phone opens links with.
         * Only http and https, so the page can never start something else,
         * and the download and the install stay where the user can see them.
         */
        @android.webkit.JavascriptInterface
        fun openUrl(url: String) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) { /* nothing on the phone opens links */ }
            }
        }

        /**
         * In-app update.
         * Google Play build: Play's own full-screen update, inside the app.
         * GitHub / Uptodown build: the apk is downloaded into the app's own
         * cache (progress goes back to the page as window.kiptvUpd(state,
         * done, total)), then Android's installer opens on it. Either way the
         * person never leaves the app to fetch a file.
         */
        /** true in the Amazon build: the page then shows no update row at all */
        @android.webkit.JavascriptInterface
        fun storeUpdatesOnly(): Boolean = StoreUpdate.STORE_ONLY

        @android.webkit.JavascriptInterface
        fun installUpdate(url: String) {
            if (!canSelfInstall()) { runOnUiThread { playUpdate() }; return }
            if (!url.startsWith("https://") && !url.startsWith("http://")) return
            Thread {
                fun say(st: String, a: Long, b: Long) = updToPage(st, a, b)
                try {
                    val dir = java.io.File(cacheDir, "updates").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    val f = java.io.File(dir, "update.apk")
                    val c = openFollowingRedirects(url, UA)
                    val total = c.contentLengthLong
                    var done = 0L
                    var lastTick = 0L
                    c.inputStream.use { inp ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = SystemClock.uptimeMillis()
                                if (now - lastTick > 150) { lastTick = now; say("run", done, total) }
                            }
                        }
                    }
                    c.disconnect()
                    say("run", done, done)
                    runOnUiThread {
                        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                            // one-time switch in Android's settings; the download is kept
                            say("perm", 0, 0)
                            try {
                                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName")))
                            } catch (e: Exception) { }
                        } else launchInstaller()
                    }
                } catch (e: Exception) { say("fail", 0, 0) }
            }.start()
        }

        /** after the user allowed installs, the page asks to carry on with the saved file */
        @android.webkit.JavascriptInterface
        fun continueInstall() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls())
                    updToPage("perm", 0, 0)              /* still not allowed: say so again */
                else launchInstaller()
            }
        }

        private fun launchInstaller() {
            val f = java.io.File(java.io.File(cacheDir, "updates"), "update.apk")
            if (!f.exists()) return
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@MainActivity, "$packageName.fileprovider", f)
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                /* the file is kept: if the installer is closed, the button
                   opens it again without downloading anything */
                updToPage("ready", 0, 0)
            } catch (e: Exception) { updToPage("fail", 0, 0) }
        }

        /**
         * Opens a stream the way the player would - every way it knows, the
         * redirects followed by hand - reads its first bytes and lets go at
         * once. The answer goes back as window.kiptvProbe(id, json). A way
         * that works is remembered, so the player starts with it later.
         */
        @android.webkit.JavascriptInterface
        fun probeStream(id: String, url: String, ua: String, ref: String) {
            Thread {
                val t0 = SystemClock.elapsedRealtime()
                val o = JSONObject()
                try {
                    val sr = net.search(url, ua.ifBlank { null }, ref.ifBlank { null }, isVod(url), 16)
                    val found = sr.found
                    val code = sr.code
                    o.put("trail", sr.trail)
                    o.put("ok", found != null)
                    o.put("ms", found?.ms ?: (SystemClock.elapsedRealtime() - t0))
                    o.put("kind", found?.kind ?: "")
                    if (code > 0) o.put("code", code)
                } catch (e: Exception) {
                    try { o.put("ok", false); o.put("err", e.javaClass.simpleName) } catch (e2: Exception) { }
                }
                val js = "window.kiptvProbe&&kiptvProbe(" + JSONObject.quote(id) + "," +
                    JSONObject.quote(o.toString()) + ")"
                runOnUiThread { try { webView.evaluateJavascript(js, null) } catch (e: Exception) { } }
            }.start()
        }

        /**
         * A request the page cannot make itself - a POST, or headers of its
         * own (OpenSubtitles, Claude for Kurdish subtitles). The answer goes
         * back as window.kiptvHttp(id, status, body).
         */
        @android.webkit.JavascriptInterface
        fun http(id: String, method: String, url: String, headers: String, body: String) {
            Thread {
                var code = 0
                var text = ""
                try {
                    if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) throw IllegalArgumentException("url")
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 20000
                    c.readTimeout = 180000
                    c.instanceFollowRedirects = true
                    c.requestMethod = if (method.equals("POST", true)) "POST" else "GET"
                    try {
                        val h = JSONObject(headers.ifBlank { "{}" })
                        for (k in h.keys()) c.setRequestProperty(k, h.optString(k))
                    } catch (e: Exception) { }
                    if (c.requestMethod == "POST") {
                        c.doOutput = true
                        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                    code = c.responseCode
                    val st = if (code >= 400) c.errorStream else c.inputStream
                    text = st?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                    c.disconnect()
                } catch (e: Exception) { text = e.javaClass.simpleName + ": " + (e.message ?: "") }
                val js = "window.kiptvHttp&&kiptvHttp(" + JSONObject.quote(id) + "," + code + "," +
                    JSONObject.quote(text) + ")"
                runOnUiThread { try { webView.evaluateJavascript(js, null) } catch (e: Exception) { } }
            }.start()
        }

        /** keeps a finished subtitle file; answers the path the player reads it from */
        @android.webkit.JavascriptInterface
        fun subSave(name: String, text: String): String = try {
            val dir = File(filesDir, "subs").apply { mkdirs() }
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
            val f = File(dir, safe)
            f.writeText(text, Charsets.UTF_8)
            /* the oldest go once there are many */
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(400)?.forEach { it.delete() }
            f.absolutePath
        } catch (e: Exception) { "" }

        /** what this device decodes: {"hevc":..,"hevc4k":..,"av1":..,"ac3":..} */
        @android.webkit.JavascriptInterface
        fun codecs(): String {
            val o = JSONObject()
            try {
                var hevc = false; var hevc4k = false; var av1 = false; var ac3hw = false
                for (ci in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                    if (ci.isEncoder) continue
                    for (type in ci.supportedTypes) {
                        when (type.lowercase(Locale.ROOT)) {
                            "video/hevc" -> {
                                hevc = true
                                try {
                                    if (ci.getCapabilitiesForType(type).videoCapabilities
                                            ?.isSizeSupported(3840, 2160) == true) hevc4k = true
                                } catch (e: Exception) { }
                            }
                            "video/av01" -> av1 = true
                            "audio/ac3", "audio/eac3" -> ac3hw = true
                        }
                    }
                }
                o.put("hevc", hevc); o.put("hevc4k", hevc4k); o.put("av1", av1)
                o.put("ac3", true)          /* FFmpeg decodes it when the phone cannot */
                o.put("ac3hw", ac3hw)
            } catch (e: Exception) { }
            return o.toString()
        }

        /** the page's language, so the player's own menu speaks it too */
        @android.webkit.JavascriptInterface
        fun setLang(l: String) {
            runOnUiThread { uiLang = if (l == "ku" || l == "ar") l else "en" }
        }

        /** which subtitle languages the page can offer for a stream, and in what state:
         *  json: {"langs":[{"l":"en","s":"avail"},...]} */
        @android.webkit.JavascriptInterface
        fun subInfo(url: String, json: String) {
            try {
                val root = JSONObject(json)
                val a = root.optJSONArray("langs") ?: return
                val why = root.optString("why")
                val out = ArrayList<SubLang>()
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    out.add(SubLang(o.optString("l"), o.optString("s")))
                }
                runOnUiThread {
                    subInfoByUrl[url] = out
                    subWhy[url] = why
                    subInfoAt[url] = System.currentTimeMillis()
                    pageDone("info:$url")
                    if (panelOn()) fillPanel()
                }
            } catch (e: Exception) { /* ignore malformed input */ }
        }

        @android.webkit.JavascriptInterface
        fun subProgress(url: String, lang: String, pct: Int) {
            runOnUiThread {
                subBusy["$url|$lang"] = pct
                wakePage("sub:$url|$lang", SUB_JOB_MS)
                if (panelOn()) fillPanel()
            }
        }

        /* Movies Online's player asked for the Kurdish subtitle (EmbedSubs): the page's answers */
        @android.webkit.JavascriptInterface
        fun embedSubProgress(id: String, pct: Int) = EmbedSubs.emit(id, "p", pct.toString())

        @android.webkit.JavascriptInterface
        fun embedSubReady(id: String, path: String) = EmbedSubs.emit(id, "r", path)

        @android.webkit.JavascriptInterface
        fun embedSubFail(id: String, message: String) = EmbedSubs.emit(id, "f", message)

        /** a subtitle file is ready: lang is the page's name for it (ku-ai, en ...), code its language code */
        @android.webkit.JavascriptInterface
        fun subReady(url: String, lang: String, code: String, label: String, path: String) {
            runOnUiThread { onSubReady(url, lang, code, label, path) }
        }

        @android.webkit.JavascriptInterface
        fun subFail(url: String, lang: String, message: String) {
            runOnUiThread {
                subBusy.remove("$url|$lang")
                pageDone("sub:$url|$lang")
                subErr["$url|$lang"] = message.take(140)
                showHint(message.take(90))
                if (panelOn()) fillPanel()
            }
        }

        /** the page asks for the stream's OpenSubtitles hash; the answer comes back to kiptvHash(id, hash) */
        @android.webkit.JavascriptInterface
        fun movieHash(id: String, url: String) {
            Thread {
                val i = urls.indexOf(url)
                val h = OsHash.compute(url, uas.getOrNull(i) ?: UA, refs.getOrNull(i)) ?: ""
                runOnUiThread { js("window.kiptvHash&&kiptvHash(" + JSONObject.quote(id) + "," + JSONObject.quote(h) + ")") }
            }.start()
        }

        /** The whole live list, so the list inside the player can show every
         *  group - not only the one the page happens to be showing.
         *  json: [{"c":..,"n":..,"u":..,"l":..,"ua"?:..,"rf"?:..}, ...] */
        @android.webkit.JavascriptInterface
        fun setChannels(json: String) {
            try {
                val arr = JSONArray(json)
                val out = ArrayList<Chan>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("u")
                    if (u.isBlank()) continue
                    out.add(Chan(
                        o.optString("c").ifBlank { "Other" },
                        o.optString("n"),
                        u,
                        o.optString("l"),
                        o.optString("ua").ifBlank { null },
                        o.optString("rf").ifBlank { null }
                    ))
                }
                runOnUiThread {
                    chanAll = out
                    chanCats = out.map { it.c }.distinct()
                    if (::btnChans.isInitialized && playerLayer.visibility == View.VISIBLE)
                        applyItemChrome(lastIndex)
                }
            } catch (e: Exception) { /* ignore malformed input */ }
        }

        /** json: [{"n":..,"u":..,"ua"?:..,"rf"?:..}, ...] - lets next / previous work */
        @android.webkit.JavascriptInterface
        fun playList(json: String, index: Int) { playList(json, index, 0) }

        @android.webkit.JavascriptInterface
        fun playList(json: String, index: Int, startMs: Int) {
            try {
                val arr = JSONArray(json)
                val u = ArrayList<String>(arr.length())
                val n = ArrayList<String>(arr.length())
                val a = ArrayList<String?>(arr.length())
                val r = ArrayList<String?>(arr.length())
                val v = HashSet<String>()
                val sb = HashMap<String, List<SubF>>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    u.add(o.optString("u"))
                    if (o.optInt("v", 0) == 1) v.add(o.optString("u"))
                    o.optJSONArray("subs")?.let { sa ->
                        val l = ArrayList<SubF>()
                        for (k in 0 until sa.length()) {
                            val so = sa.optJSONObject(k) ?: continue
                            val f = so.optString("f").removePrefix("file://")
                            if (f.isNotBlank() && File(f).isFile)
                                l.add(SubF(f, so.optString("lang"), so.optString("label"), so.optInt("def", 0) == 1))
                        }
                        if (l.isNotEmpty()) sb[o.optString("u")] = l
                    }
                    n.add(o.optString("n"))
                    a.add(o.optString("ua").ifBlank { null })
                    r.add(o.optString("rf").ifBlank { null })
                }
                if (u.isEmpty()) return
                val start = if (index in u.indices) index else 0
                runOnUiThread { vodSet = v; subsByUrl = sb; openQueue(u, n, a, r, start, startMs.toLong()) }
            } catch (e: Exception) { /* ignore malformed input */ }
        }
    }

    /** the queue's item [i] at [uri], with the subtitle files made ready for its stream */
    private fun mediaItem(i: Int, uri: String, mime: String?): MediaItem {
        val b = MediaItem.Builder().setUri(uri)
        mime?.let { b.setMimeType(it) }
        val subs = urls.getOrNull(i)?.let { subsByUrl[it] }
        if (!subs.isNullOrEmpty()) {
            val shift = subShift(urls.getOrNull(i))
            /* Media3 takes an item with the same address as the same item and
               only updates it in place (canUpdateMediaItem looks at the address,
               not at the subtitle files), so a subtitle fetched during playback
               never reached the picture until the film was opened again. This
               key changes whenever the files or their timing change, so the
               player builds the item anew with them; nothing here is cached. */
            b.setCustomCacheKey("subs:" + shift + ":" + subs.joinToString("|") { it.path + "#" + it.lang + (if (it.def) "*" else "") }.hashCode())
            b.setSubtitleConfigurations(subs.map { s ->
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(File(shiftedSrt(s.path, shift))))
                    .setMimeType(if (s.path.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage(s.lang)
                    .setLabel(s.label)
                    .setSelectionFlags(if (s.def) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            })
        }
        return b.build()
    }

    /**
     * Put [item] at [i] in place of what is there. Media3 keeps an item's
     * MediaSource when only the container changes (canUpdateMediaItem looks at
     * the address, not at the MIME type), so the same address asked for as
     * HLS after it failed as a plain file was played as a plain file again,
     * and the fallback never really tried another container: a playlist named
     * ".txt" never played. A different container for the same address gets a
     * fresh queue - every other item stays exactly as it was - so a new
     * MediaSource is built for it.
     *
     * The same holds for subtitle files: an HLS or DASH item takes new subtitle
     * files in place too (only a plain file looks at the cache key), so a
     * subtitle made while an HLS film played was on the item but never shown
     * until the film was opened again. Changed subtitle files get a fresh
     * entry as well. Anything else is replaced as before.
     */
    private fun putItem(p: ExoPlayer, i: Int, item: MediaItem) {
        val cur = try { p.getMediaItemAt(i).localConfiguration } catch (e: Exception) { null }
        val next = item.localConfiguration
        val sameSubs = cur != null && next != null && cur.subtitleConfigurations == next.subtitleConfigurations &&
            cur.customCacheKey == next.customCacheKey
        if (cur == null || next == null || cur.uri != next.uri || (cur.mimeType == next.mimeType && sameSubs)) {
            p.replaceMediaItem(i, item)
            return
        }
        if (p.currentMediaItemIndex != i) {
            /* a later episode: taken out and put back, so what is playing now is not touched */
            p.removeMediaItem(i)
            p.addMediaItem(i, item)
            return
        }
        val list = (0 until p.mediaItemCount).map { if (it == i) item else p.getMediaItemAt(it) }
        /* the film keeps its place */
        p.setMediaItems(list, i, p.currentPosition.coerceAtLeast(0L))
    }

    /** the player's current item, rebuilt with the subtitle files it now has, from the same place */
    private fun reloadItem(i: Int, selectCode: String?) {
        val p = player ?: return
        val cur = try { p.getMediaItemAt(i).localConfiguration } catch (e: Exception) { null } ?: return
        val pos = p.currentPosition
        val play = p.playWhenReady
        try {
            if (selectCode != null) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setPreferredTextLanguage(selectCode)
                    .build()
                prefs().edit().putString("textLang", selectCode).apply()
            }
            qualityPinned = false           /* a rebuilt item forgets a pinned quality */
            putItem(p, i, mediaItem(i, cur.uri.toString(), cur.mimeType))
            p.seekTo(i, pos)
            p.prepare()
            p.playWhenReady = play
        } catch (e: Exception) { }
    }

    /** a subtitle file the page has made or found: it joins the stream's list and is shown */
    private fun onSubReady(url: String, lang: String, code: String, label: String, path: String) {
        subBusy.remove("$url|$lang")
        pageDone("sub:$url|$lang")
        if (!File(path).isFile) { if (panelOn()) fillPanel(); return }
        val old = subsByUrl[url] ?: emptyList()
        val i = urls.indexOf(url)
        if (old.any { it.path == path && it.lang == code }) {
            /* it is already on the item: only make sure it is the one shown */
            if (i >= 0 && i == player?.currentMediaItemIndex && !selectedIs(code)) selectCode(code)
            if (panelOn()) fillPanel()
            return
        }
        val list = old.filter { it.lang != code }.map { it.copy(def = false) } + SubF(path, code, label, true)
        subsByUrl = subsByUrl + (url to list)
        val p = player
        if (p != null && i >= 0) {
            if (i == p.currentMediaItemIndex) reloadItem(i, code)
            else try {
                /* a later episode: its item is rebuilt now, so the file is there when it starts */
                val cur = p.getMediaItemAt(i).localConfiguration
                if (cur != null) putItem(p, i, mediaItem(i, cur.uri.toString(), cur.mimeType))
            } catch (e: Exception) { }
        }
        if (panelOn()) playerView.post { if (panelOn()) fillPanel() }
    }

    private fun selectedIs(code: String): Boolean {
        val gs = try { player?.currentTracks?.groups } catch (e: Exception) { null } ?: return false
        for (g in gs) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (k in 0 until g.length) if (g.isTrackSelected(k) && g.getTrackFormat(k).language == code) return true
        }
        return false
    }

    private fun selectCode(code: String) {
        val p = player ?: return
        try {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setPreferredTextLanguage(code)
                .build()
        } catch (e: Exception) { }
    }

    /* ---- talking to the page ---- */
    private fun js(code: String) {
        try { webView.evaluateJavascript(code, null) } catch (e: Exception) { }
    }

    /** for Movies Online's player (EmbedSubs): the page is asked, awake */
    fun runPageJs(code: String) {
        try { webView.resumeTimers() } catch (e: Exception) { }
        js(code)
    }

    private fun askSubInfo(u: String) {
        if (u.isBlank()) return
        wakePage("info:$u", 30000L)
        js("window.kiptvSubInfo&&kiptvSubInfo(" + JSONObject.quote(u) + ")")
    }

    private fun askSub(u: String, lang: String) {
        val key = "$u|$lang"
        subBusy[key] = 0
        subErr.remove(key)
        wakePage("sub:$key", SUB_JOB_MS)
        /* if the page never answers (it is asleep, or it failed before it could say so), the row says so
           and can be tried again - a tap must never look like nothing happened */
        pageTimer.postDelayed({
            if (subBusy[key] == 0) {
                subBusy.remove(key)
                pageDone("sub:$key")
                subErr[key] = tx("subSilent")
                if (panelOn()) fillPanel()
            }
        }, 25000L)
        try { webView.resumeTimers() } catch (e: Exception) { }
        js("window.kiptvSubReq&&kiptvSubReq(" + JSONObject.quote(u) + "," + JSONObject.quote(lang) + ")")
    }

    /** a film or an episode has started: the page gets the language last chosen, if it is not on it yet */
    private fun askSubAuto(u: String?) {
        if (u.isNullOrBlank() || !isVod(u)) return
        /* the page may start a subtitle now; its first progress keeps it awake for as long as it takes */
        wakePage("auto:$u", 30000L)
        js("window.kiptvSubAuto&&kiptvSubAuto(" + JSONObject.quote(u) + ")")
    }

    /** the choice made here is the choice for the next film and episode too */
    private fun tellSubPref(lang: String) {
        js("window.kiptvSubPref&&kiptvSubPref(" + JSONObject.quote(lang) + ")")
    }

    /* ---- subtitle timing ----
       A subtitle file made for another release of the same film (a longer
       intro, another cut) runs early or late by the same amount all the way
       through. The viewer moves it in steps, or says "this line is being spoken
       now" and the whole file is placed from that; it is remembered for that
       film, and the player reads a copy of the file with every time moved. */
    private fun subShiftKey(u: String?) = "subShift:" + (u ?: "").hashCode()
    private fun subShift(u: String?): Long = prefs().getLong(subShiftKey(u), 0L)

    private fun shiftedSrt(path: String, ms: Long): String {
        if (ms == 0L || path.endsWith(".vtt", true)) return path
        return try {
            val dir = File(cacheDir, "subshift").apply { mkdirs() }
            val f = File(dir, File(path).nameWithoutExtension + "_" + ms + ".srt")
            if (!f.isFile) {
                val rx = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")
                val out = File(path).readText(Charsets.UTF_8).lines().joinToString("\n") { line ->
                    if (!line.contains("-->")) line else rx.replace(line) { m ->
                        val (h, mi, se, fr) = m.destructured
                        var t = h.toLong() * 3600000 + mi.toLong() * 60000 + se.toLong() * 1000 +
                            fr.padEnd(3, '0').toLong() + ms
                        if (t < 0) t = 0
                        String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", t / 3600000, t / 60000 % 60, t / 1000 % 60, t % 1000)
                    }
                }
                f.writeText(out, Charsets.UTF_8)
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(60)?.forEach { it.delete() }
            }
            f.absolutePath
        } catch (e: Exception) { path }
    }

    /** the file of the subtitles being shown, when they are ours (a stream's own cannot be moved) */
    private fun shownSide(u: String): SubF? {
        val gs = try { player?.currentTracks?.groups } catch (e: Exception) { null } ?: return null
        val side = subsByUrl[u] ?: return null
        for (g in gs) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (k in 0 until g.length) {
                if (!g.isTrackSelected(k)) continue
                val f = g.getTrackFormat(k)
                side.firstOrNull { it.lang == f.language && it.label == f.label }?.let { return it }
            }
        }
        return null
    }

    /** sets the timing of what is playing to [ms] and carries on from the same place */
    private fun setSubShift(ms: Long) {
        val p = player ?: return
        val i = p.currentMediaItemIndex
        val u = urls.getOrNull(i) ?: return
        val code = shownSide(u)?.lang
        prefs().edit().putLong(subShiftKey(u), ms.coerceIn(-600000L, 600000L)).apply()
        reloadItem(i, code)
        showHint(String.format(Locale.ROOT, "%+.1f s", subShift(u) / 1000.0))
        fillPanel()
    }

    /** moves the subtitles of what is playing by [delta] ms (0 puts them back) */
    private fun moveSubs(delta: Long) {
        val u = urls.getOrNull(player?.currentMediaItemIndex ?: -1) ?: return
        setSubShift(if (delta == 0L) 0L else subShift(u) + delta)
    }

    /** "this line is being spoken now": the line nearest to this moment starts exactly now */
    private fun syncToNow() {
        val p = player ?: return
        val u = urls.getOrNull(p.currentMediaItemIndex) ?: return
        val side = shownSide(u) ?: return
        val starts = try { SubSync.cueStarts(File(side.path).readText(Charsets.UTF_8)) } catch (e: Exception) { LongArray(0) }
        val ms = SubSync.shiftToNow(starts, subShift(u), p.currentPosition)
        if (ms == null) { showHint(tx("syncNone")); return }
        setSubShift(ms)
    }

    private fun timingBlock(box: LinearLayout, u: String) {
        box.addView(noteRow(tx("subSync")))
        val cur = subShift(u)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        fun btn(label: String, tagName: String, on: Boolean, act: () -> Unit) = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(if (on) 0xFFFFD277.toInt() else Color.WHITE)
            textSize = 12f
            if (on) setTypeface(typeface, Typeface.BOLD)
            background = panelBg(on)
            setPadding(dp(2), dp(10), dp(2), dp(10))
            isClickable = true
            focusRing(this, round = false)
            tag = tagName
            setOnClickListener { act() }
        }
        val secs = String.format(Locale.ROOT, "%+.1f s", cur / 1000.0)
        val items = listOf(
            btn("−1", "subE1", false) { moveSubs(-1000) },
            btn("−0.1", "subE", false) { moveSubs(-100) },
            btn(if (cur == 0L) "0.0 s" else secs, "subZ", cur != 0L) { if (cur != 0L) moveSubs(0) },
            btn("+0.1", "subL", false) { moveSubs(100) },
            btn("+1", "subL1", false) { moveSubs(1000) })
        for ((k, v) in items.withIndex())
            row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (k > 0) marginStart = dp(5)
            })
        box.addView(row)
        box.addView(subRow(tx("syncNow"), null, null, 0, false, true, "subNow") { syncToNow() })
        box.addView(noteRow(tx("syncNote")))
    }

    /** one line of the subtitle list: the language, a small note, and on the end what state it is in
     *  badge kind: 0 plain, 1 ready (green), 2 can be had (gold), 3 unavailable (grey) */
    private fun subRow(name: String, note: String?, badge: String?, kind: Int, on: Boolean,
                       enabled: Boolean, key: String, progress: Int = -1, warn: Boolean = false,
                       action: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBg(on)
            setPadding(dp(14), dp(11), dp(12), dp(if (progress >= 0) 8 else 11))
            isClickable = true
            focusRing(this, round = false)
            tag = key
            isSelected = on
            alpha = if (enabled) 1f else 0.55f
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = (if (on) "✓   " else "") + name
                setTextColor(if (on) 0xFFFFD277.toInt() else Color.WHITE)
                textSize = 14f
                if (on) setTypeface(typeface, Typeface.BOLD)
            })
            if (!note.isNullOrBlank()) col.addView(TextView(context).apply {
                text = note
                setTextColor(if (warn) 0xFFFF8A80.toInt() else 0xFF7F8B99.toInt())
                textSize = 11f
                setPadding(0, dp(2), 0, 0)
            })
            line.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (progress >= 0) line.addView(ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(0xFFFFD277.toInt())
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(8) })
            if (!badge.isNullOrBlank()) line.addView(TextView(context).apply {
                text = badge
                textSize = 11.5f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(when (kind) { 1 -> 0xFF6FE3A0.toInt(); 2 -> 0xFFFFD277.toInt(); 3 -> 0xFF7F8B99.toInt(); else -> Color.WHITE })
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(when (kind) { 1 -> 0x1F2FBF71; 2 -> 0x26E8B33C; else -> 0x14FFFFFF })
                }
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            /* a thin bar along the foot of the row while a subtitle is being made */
            if (progress >= 0) addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                this.progress = progress.coerceIn(2, 100)
                progressTintList = android.content.res.ColorStateList.valueOf(0xFFFFD277.toInt())
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x22FFFFFF)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(8) })
        }

    /** a track's language as a two-letter code, whatever form the stream writes it in */
    private fun iso2(code: String?): String {
        val c = (code ?: "").lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        return when (c) {
            "eng" -> "en"; "ara" -> "ar"; "fas", "per" -> "fa"; "tur" -> "tr"; "fra", "fre" -> "fr"
            "deu", "ger" -> "de"; "spa" -> "es"; "kur" -> "ku"; "rus" -> "ru"; "ita" -> "it"
            else -> c
        }
    }

    /** the subtitle list: Off, every language with its state, the stream's own others, size, timing */
    private fun fillSubtitles(box: LinearLayout, groups: List<Tracks.Group>) {
        val u = urls.getOrNull(player?.currentMediaItemIndex ?: -1) ?: ""
        val vod = isVod(u)
        val side = subsByUrl[u] ?: emptyList()
        class Tr(val g: Tracks.Group, val i: Int, val f: Format, val sel: Boolean, val side: SubF?)
        val tracks = ArrayList<Tr>()
        for (g in groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                tracks.add(Tr(g, i, f, g.isTrackSelected(i), side.firstOrNull { it.lang == f.language && it.label == f.label }))
            }
        }
        if (!vod && tracks.isEmpty()) { box.addView(noteRow(tx("noSubs"))); return }
        val anySel = tracks.any { it.sel }
        box.addView(subRow(tx("off"), null, null, 0, !anySel, true, "subOff") { subsOff(); if (vod) tellSubPref("") })

        val used = HashSet<Tr>()
        if (vod) {
            val info = subInfoByUrl[u]
            for (l in SUB_ROWS) {
                val code = if (l == "ku-ai") "ckb" else l
                val tr = tracks.firstOrNull { it.side != null && it.f.language == code }
                    ?: (if (l == "ku-ai") null else tracks.firstOrNull { it.side == null && iso2(it.f.language) == l })
                if (tr != null) used.add(tr)
                val state = info?.firstOrNull { it.l == l }?.s
                val pct = subBusy["$u|$l"]
                val name = if (l == "ku-ai") (langName("ckb") ?: "Kurdish") + "  ·  AI" else (langName(l) ?: l)
                val note = if (l == "ku-ai") tx("subKuNote") else null
                when {
                    tr != null -> box.addView(subRow(name, note, if (tr.sel) null else tx("subReadyB"), 1, tr.sel, true, "sub$l") {
                        if (useTrack(tr.g, tr.i)) {
                            prefs().edit().putString("textLang", tr.f.language ?: C.LANGUAGE_UNDETERMINED).apply()
                            if (tr.side != null) tellSubPref(l)       /* our own file: the next episode follows it */
                            closePanel(); showHint(name)
                        }
                    })
                    pct != null -> box.addView(subRow(name, tx("subWorking"), if (pct > 0) "$pct%" else null, 2, false, true, "sub$l", progress = pct) { showHint(tx("subWorking")) })
                    state == "none" -> box.addView(subRow(name, note, tx("subNA"), 3, false, false, "sub$l") { showHint(tx("subNA")) })
                    state == "nokey" -> box.addView(subRow(name, note, tx("subNoKey"), 3, false, false, "sub$l") { showHint(tx("subNoKey")) })
                    else -> {
                        val err = subErr["$u|$l"]
                        box.addView(subRow(name, err ?: note, tx("subGet"), 2, false, true, "sub$l", warn = err != null) { askSub(u, l); fillPanel() })
                    }
                }
            }
            if (subWhy[u] == "id") box.addView(noteRow(tx("subNoId")))
            /* the page is asked once for what it can get; again when it is old */
            val at = subInfoAt[u] ?: 0L
            if (System.currentTimeMillis() - at > 90000L) { subInfoAt[u] = System.currentTimeMillis(); askSubInfo(u) }
        }

        /* the stream's own tracks that no language row above stands for */
        val rest = tracks.filter { it !in used }
        if (rest.isNotEmpty()) {
            if (vod) box.addView(noteRow(tx("subHere")))
            var m = 0
            for (t in rest) {
                m++
                box.addView(subRow(textLabel(t.f, m), null, null, 0, t.sel, true, "trk$m") { chooseText(t.g, t.i) })
            }
        }

        if (anySel || vod) {
            box.addView(noteRow(tx("size")))
            box.addView(sizeRow())
        }
        if (vod && shownSide(u) != null) timingBlock(box, u)
    }

    // ---------------- format plan ----------------

    /** What this address looks like. null means "let the extractors decide",
     *  which is what an ordinary .ts or .mkv wants. */
    private fun guessFor(url: String): String? {
        val full = url.lowercase()
        val path = full.substringBefore('?')
        /* a MAC Portal item: the page says what its stream usually is */
        if (Stalker.isLink(url)) return if (full.contains("kiptv_ext=m3u8")) MimeTypes.APPLICATION_M3U8 else null
        return when {
            path.contains(".mpd") -> MimeTypes.APPLICATION_MPD
            path.contains(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            /* a playlist served as text (".../master.txt"): a .txt is never a
               video, and as a stream it is HLS - as VLC reads it */
            path.endsWith(".txt") -> MimeTypes.APPLICATION_M3U8
            /* .ts, .mkv, .mp4, .avi ... the extractors read these themselves */
            path.endsWith(".ts") || full.contains("extension=ts") -> null
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".avi") ||
            path.endsWith(".webm") || path.endsWith(".flv") || path.endsWith(".mov") -> null
            /* no extension: usually a short link that redirects to a playlist */
            path.matches(Regex(".*\\.[a-z0-9]{2,5}$")) -> null
            else -> MimeTypes.APPLICATION_M3U8
        }
    }

    /** Best guess first, then EVERY other container - so a stream that is not
     *  what its address claims still ends up playing. */
    private fun planFor(url: String): List<String?> {
        val best = guessFor(url)
        return listOf(best) + ORDER.filter { it != best }
    }

    // ---------------- player ----------------

    private fun buildPlayer(): ExoPlayer {
        /* A channel that brings its own agent uses it; everything else keeps
           the VLC agent exactly as before. The player is rebuilt whenever the
           agent or referrer changes, so nothing sits between the stream and
           the data source for an ordinary channel. */
        builtUa = curUa
        builtRef = curRef

        /* the data source reads net.way each time it opens a connection, so a
           different way of asking needs no new player - only a new prepare */
        net.referer = curRef
        val data = DefaultDataSource.Factory(this, net.dataSourceFactory())

        /* a live .ts often starts on a picture that is not a clean keyframe,
           and many encoders leave out the markers between frames */
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
            .setConstantBitrateSeekingEnabled(true)

        /* FFmpeg audio decoders (AC3, EAC3, DTS, TrueHD ...) as a fallback:
           the phone's own decoder is tried first, FFmpeg only takes over when
           the phone cannot play that audio format. */
        val renderers = NextRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        /* Start sooner (1.5 s of picture is enough to begin), and after a stop
           wait for 4 s before going on, so it does not stop again at once.
           Time comes before size: a 1080p channel fills the default byte
           budget before the seconds asked for, and then reads no further. */
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(25000, 60000, 1500, 4000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(data, extractors))
            .setLoadControl(loadControl)
            .build()
    }

    /** Last resort: the address lied, or every way the player knows failed.
     *  Go and find where the stream really is, and what it really is, trying
     *  every way of asking - then play exactly that. */
    private fun resolveAndRetry(index: Int, fallbackCode: String, tries: Int = 10) {
        val link = urls.getOrNull(index)
        if (link == null) { showError(fallbackCode); return }
        val ua = curUa
        val ref = curRef
        loading.visibility = View.VISIBLE
        errorBox.visibility = View.GONE

        Thread {
            val found = try { net.find(link, ua, ref, isVod(link), tries + 4).first } catch (e: Exception) { null }
            runOnUiThread {
                if (dead || playerLayer.visibility != View.VISIBLE) return@runOnUiThread
                if (found == null) { showError(fallbackCode); return@runOnUiThread }

                /* the address found already carries the way's change of
                   address, so from here on the way only sets agent and DNS */
                val w = found.way.copy(swap = 0)
                ways = listOf(w) + ways.filter { it.key() != w.key() }
                wayIdx = 0
                net.way = w
                resolvedUrl = found.url
                step = 0
                reconnects = 0
                plan = listOf(found.mime) + ORDER.filter { it != found.mime }
                try {
                    val p = player ?: return@runOnUiThread
                    putItem(p, index, mediaItem(index, found.url, found.mime))
                    p.prepare()
                    p.playWhenReady = true
                } catch (e: Exception) { showError(fallbackCode) }
            }
        }.start()
    }

    /** the ways to ask for this item, best first; the player starts on the first */
    private fun startWays(link: String) {
        itemStartAt = SystemClock.elapsedRealtime()
        waysTrail.clear()
        ways = net.waysFor(link, curUa, isVod(link))
        wayIdx = 0
        waysTried.clear()
        net.way = ways.firstOrNull() ?: Way(curUa ?: UA)
    }

    /** the next way that can help with this kind of failure, if one is left */
    private fun nextWay(why: Why): Boolean {
        ways.getOrNull(wayIdx)?.let { waysTried.add(it.key()) }
        val n = ways.indexOfFirst { it.key() !in waysTried && net.helps(it, why) }
        if (n < 0) return false
        wayIdx = n
        return true
    }

    /** the address the current way asks for */
    private fun linkNow(i: Int): String {
        val raw = resolvedUrl ?: urls.getOrNull(i) ?: ""
        return ways.getOrNull(wayIdx)?.let { net.linkFor(raw, it) } ?: raw
    }

    /** ask for the same item again, the new way */
    private fun switchWay(p: ExoPlayer, i: Int) {
        val w = ways.getOrNull(wayIdx) ?: return
        net.way = w
        val link = linkNow(i)
        if (w.swap == StreamNet.SWAP_EXT) { plan = planFor(link); step = 0 }
        val item = mediaItem(i, link, plan.getOrNull(step))
        loading.visibility = View.VISIBLE
        playerView.post {
            if (dead) return@post
            try {
                putItem(p, i, item)
                p.prepare()
                p.playWhenReady = true
            } catch (e: Exception) { showError("RETRY_FAILED") }
        }
    }

    private fun isVod(url: String): Boolean {
        if (url in vodSet) return true
        val u = url.lowercase()
        return u.contains("/movie/") || u.contains("/series/")
    }

    /** Open a queue of streams; the next / previous buttons walk through it. */
    private fun openQueue(
        u: List<String>, n: List<String>,
        a: List<String?>, r: List<String?>,
        index: Int, startMs: Long
    ) {
        handler.removeCallbacksAndMessages(null)
        urls = u
        titles = n
        uas = a
        refs = r
        reconnects = 0
        startAtMs = startMs
        curUa = a.getOrNull(index)
        curRef = r.getOrNull(index)

        playerLayer.visibility = View.VISIBLE
        /* hidden, unless it is still making a subtitle (it is then kept awake under the player) */
        if (pageJobs.isEmpty()) webView.visibility = View.GONE
        else {
            webView.isFocusable = false
            webView.isFocusableInTouchMode = false
            webView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        errorBox.visibility = View.GONE
        loading.visibility = View.VISIBLE
        /* a phone turns sideways for the picture; a TV or a big screen is left alone */
        requestedOrientation = if (holdsOrientation) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                               else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setFullscreen(true)
        if (playerBrightness >= 0f) setWindowBrightness(playerBrightness)
        setPipAuto(!radioOn())        /* radio mode takes Home for the sound instead */

        buildAndStart(index)
        handler.postDelayed(posTicker, 5000)
        askSubAuto(u.getOrNull(index))      /* a film opened from the history has no subtitles made yet */
    }

    private fun buildAndStart(index: Int) {
        releaseSession()                     /* always before the new one is made */
        player?.release()
        errorBox.visibility = View.GONE
        loading.visibility = View.VISIBLE

        step = 0
        hasPlayed = false
        probed = false
        resolvedUrl = null
        dead = false
        lastIndex = index
        currentUrl = urls.getOrNull(index)
        currentTitle = titles.getOrNull(index)
        curUa = uas.getOrNull(index)
        curRef = refs.getOrNull(index)
        startWays(currentUrl ?: "")
        plan = planFor(linkNow(index))
        applyItemChrome(index)

        val items = urls.mapIndexed { i, link ->
            if (i == index) mediaItem(i, linkNow(index), plan.getOrNull(0))
            else mediaItem(i, link, planFor(link).getOrNull(0))
        }

        player = buildPlayer().also { p ->
            playerView.player = p
            p.addListener(uiListener)
            applyTrackPrefs(p)

            p.addListener(object : Player.Listener {
                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    val i = p.currentMediaItemIndex
                    /* swapping the container of the item we are already on also
                       reports a transition - that must not restart the fallback */
                    if (i == lastIndex) return
                    /* A live channel whose server closed the stream "ends", and the
                       player then plays the next item of the queue by itself - the
                       next channel. Nobody chose that. Go back to the channel that
                       was on and reconnect it, as a dropped channel is reconnected.
                       (A film or an episode that ends still goes on to the next.) */
                    val prev = lastIndex
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && prev != i &&
                        prev in urls.indices && !isVod(urls[prev])) {
                        playerView.post {
                            if (dead || playerLayer.visibility != View.VISIBLE) return@post
                            try { p.seekToDefaultPosition(prev) } catch (e: Exception) { }
                            if (reconnects < MAX_RECONNECTS) reconnect() else { p.pause(); showError("ENDED") }
                        }
                        return
                    }
                    lastIndex = i
                    probed = false
                    resolvedUrl = null
                    dead = false
                    reportPosition()
                    step = 0
                    hasPlayed = false
                    reconnects = 0
                    currentUrl = urls.getOrNull(i)
                    currentTitle = titles.getOrNull(i)
                    curUa = uas.getOrNull(i)
                    curRef = refs.getOrNull(i)
                    startWays(currentUrl ?: "")
                    plan = planFor(linkNow(i))
                    applyItemChrome(i)
                    askSubAuto(currentUrl)      /* the next episode follows the language chosen */
                    applySpeed()        /* a film keeps the chosen speed, live is always 1× */
                    /* this channel wants a different agent - the data source
                       carries it, so start it over with one that matches */
                    if (curUa != builtUa || curRef != builtRef) {
                        playerView.post {
                            if (playerLayer.visibility == View.VISIBLE && urls.isNotEmpty())
                                buildAndStart(i)
                        }
                    } else if ((ways.firstOrNull()?.swap ?: 0) != 0) {
                        /* this server only works at its other address - ask there */
                        switchWay(p, i)
                    }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    when (state) {
                        Player.STATE_BUFFERING -> { loading.visibility = View.VISIBLE; loading.post { placeSpinner() } }
                        Player.STATE_READY -> {
                            loading.visibility = View.GONE
                            if (!hasPlayed) {
                                /* the way that worked is the first one tried on
                                   this server next time */
                                val w = ways.getOrNull(wayIdx)
                                val raw = urls.getOrNull(p.currentMediaItemIndex)
                                if (w != null && raw != null) net.remember(raw, w, w == Way(curUa ?: UA))
                            }
                            hasPlayed = true
                            reconnects = 0
                        }
                        Player.STATE_ENDED -> {
                            if (dead) return
                            val live = !isVod(currentUrl ?: "")
                            /* a live channel is never swapped for the next one behind
                               the viewer's back: reconnect it, or say it has stopped */
                            if (live) { if (reconnects < MAX_RECONNECTS) reconnect() else showError("ENDED") }
                            else if (p.hasNextMediaItem()) p.seekToNextMediaItem()
                            else showError("ENDED")
                        }
                        else -> {}
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    net.redirects.clear()            /* every retry asks the panel again, as before */
                    if (dead) return
                    val i = p.currentMediaItemIndex
                    /* a live HLS stream the player fell behind: back to the live edge */
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        playerView.post {
                            if (dead) return@post
                            try {
                                p.seekToDefaultPosition(i)
                                p.prepare()
                                p.playWhenReady = true
                            } catch (e: Exception) { reconnect() }
                        }
                        return
                    }
                    /* 2xxx: the server would not hand the stream over. Another
                       container cannot fix that - another way of asking can. */
                    val netErr = error.errorCode in 2000..2999
                    val late = SystemClock.elapsedRealtime() - itemStartAt > WAYS_BUDGET_MS
                    if (!hasPlayed) ways.getOrNull(wayIdx)?.let { w ->
                        val what = when {
                            lastHttp > 0 -> lastHttp.toString()
                            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "conn"
                            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "timeout"
                            netErr -> "io"
                            else -> "format"
                        }
                        if (waysTrail.size < 24) waysTrail.add(w.label() + ":" + what)
                    }
                    when {
                        netErr && !hasPlayed && !late && nextWay(net.why(error)) -> switchWay(p, i)
                        // the container guess was wrong - try the next one for this item
                        !netErr && !hasPlayed && step < plan.size - 1 -> {
                            step++
                            val link = linkNow(i)
                            val item = mediaItem(i, link, plan.getOrNull(step))
                            playerView.post {
                                if (dead) return@post
                                try {
                                    putItem(p, i, item)
                                    p.prepare()
                                    p.playWhenReady = true
                                } catch (e: Exception) { showError(error.errorCodeName) }
                            }
                        }
                        // every container failed: the address is not what it says
                        !hasPlayed && !probed && !late -> {
                            probed = true
                            /* after the ways ran out on a network failure, a short
                               look is enough; a stream that lied about what it
                               is gets the full search */
                            resolveAndRetry(i, error.errorCodeName, if (netErr) 3 else 10)
                        }
                        hasPlayed && reconnects < MAX_RECONNECTS -> reconnect()
                        !hasPlayed && !late && reconnects < 2 -> reconnect()
                        else -> showError(error.errorCodeName)
                    }
                }
            })

            p.setMediaItems(items, index, if (startAtMs > 0) startAtMs else 0L)
            startAtMs = 0L
            p.prepare()
            p.playWhenReady = true
            applyWake()
            applySpeed()
            openSession(p)
        }
        if (!locked) topBar.visibility = View.VISIBLE
        playerView.showController()          /* does nothing while locked */
        if (isTv || remoteSeen) focusPlayerForRemote()
    }

    /**
     * With a remote nothing is tapped first, so the highlight must start somewhere that
     * is safe: on Play / Pause, not on the close button (one press of OK would then
     * leave the player). Nothing else about the player's keys is changed.
     */
    private fun focusPlayerForRemote() {
        playerView.isFocusable = true
        playerView.post {
            if (playerLayer.visibility != View.VISIBLE || locked) return@post
            val id = resources.getIdentifier("exo_play_pause", "id", packageName)
            val target = if (id != 0) playerView.findViewById<View>(id) else null
            if (target != null && target.isShown) target.requestFocus() else playerView.requestFocus()
        }
    }

    /**
     * Every button of the player's own controls (Play/Pause, previous, next, rewind, forward,
     * subtitles, settings, full screen ...) has the system ripple as its background. A ripple
     * started by a remote's focus is drawn from a hotspot, not from the middle, so the gold
     * highlight lands to one side of the button and cuts through it. Each of those ripples is
     * replaced by a still ring that is drawn exactly inside the same view: centred on the
     * icon, the same on every device. Icons are never touched (rewind and forward keep their
     * picture as their own background; the ring goes on the frame around them, which shows
     * its child's focus). Only a remote focuses these, so a phone is unchanged.
     */
    private fun styleTvControls() {
        val root: View = ctrlView ?: playerView
        fun ring(v: View) {
            val r = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(200).toFloat()        /* a circle on a square button, a pill otherwise */
                setColor(0x33E8B33C)
                setStroke(dp(3), 0xFFE8B33C.toInt())
            }
            v.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), InsetDrawable(r, dp(2)))
                addState(IntArray(0), ColorDrawable(Color.TRANSPARENT))
            }
            if (Build.VERSION.SDK_INT >= 26) v.defaultFocusHighlightEnabled = false
            v.stateListAnimator = null
        }
        fun walk(v: View) {
            if (v is ViewGroup) {
                v.clipChildren = false
                v.clipToPadding = false
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            if (v !== root && v.background is RippleDrawable) ring(v)
        }
        walk(root)
    }

    /** Title and LIVE badge for whichever item is on screen. */
    private fun applyItemChrome(index: Int) {
        /* what Last / Recall goes back to: the channel on before this one */
        urls.getOrNull(index)?.let { u ->
            if (u != lastChanUrl) {
                lastChanUrl?.let { if (!isVod(it)) prevChanUrl = it }
                lastChanUrl = u
            }
        }
        txtTitle.text = titles.getOrNull(index) ?: ""
        nowTitle = titles.getOrNull(index) ?: ""
        val live = !isVod(urls.getOrNull(index) ?: "")
        findViewById<TextView>(R.id.liveBadge).visibility =
            if (live) View.VISIBLE else View.GONE
        if (::btnChans.isInitialized)
            btnChans.visibility = if (live && chanAll.isNotEmpty()) View.VISIBLE else View.GONE
    }

    // ---------------- playing speed ----------------

    private fun speedPref(): Float = prefs().getFloat("speed", 1f)

    private fun setSpeed(s: Float) {
        prefs().edit().putFloat("speed", s).apply()
        applySpeed()
        fillPanel()
    }

    /** films and series follow the chosen speed; a live channel always runs at 1× */
    private fun applySpeed() {
        val p = player ?: return
        val wanted = if (isVod(currentUrl ?: "")) speedPref() else 1f
        try { if (p.playbackParameters.speed != wanted) p.setPlaybackSpeed(wanted) } catch (e: Exception) {}
    }

    // ---------------- radio mode: the sound stays on ----------------

    private fun radioOn(): Boolean = prefs().getBoolean("radio", false)

    private fun setRadio(on: Boolean) {
        prefs().edit().putBoolean("radio", on).apply()
        if (on) askNotify()
        applyWake()
        /* radio mode and the small floating window ask for the same gesture:
           with the sound carrying on, Home no longer opens the small window */
        if (playerLayer.visibility == View.VISIBLE) setPipAuto(!on)
        if (!on) stopRadio()
        fillPanel()
    }

    /** keeps the network awake while the screen sleeps; off again when radio mode is */
    private fun applyWake() {
        try { player?.setWakeMode(if (radioOn()) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE) } catch (e: Exception) {}
    }

    /** the system's own play / pause, on the lock screen and on headsets */
    private fun openSession(p: ExoPlayer) {
        try {
            val s = MediaSession.Builder(this, p).build()
            session = s
            liveSession = s
        } catch (e: Exception) { session = null; liveSession = null }
    }

    private fun releaseSession() {
        try { session?.release() } catch (e: Exception) {}
        session = null
        liveSession = null
    }

    // ---------------- letting go of the line ----------------

    /**
     * A panel counts one connection for as long as the stream is held open, and
     * a paused picture still holds it. So an account that allows one or two at a
     * time stays locked on the other device long after this one was put down.
     *
     * Leaving the screen therefore closes the line and remembers where it was;
     * coming back opens it again at the same place. Radio mode and the small
     * floating window are the two cases that asked to go on, and are left alone.
     */
    private var sleptAt = -1L

    private fun sleepPlayer() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_IDLE) return
        sleptAt = if (isVod(currentUrl ?: "")) p.currentPosition else -1L
        try { p.stop() } catch (e: Exception) { }
    }

    private fun wakePlayer() {
        val p = player ?: return
        if (p.playbackState != Player.STATE_IDLE || dead) return
        try {
            if (sleptAt > 0) p.seekTo(sleptAt)
            sleptAt = -1L
            p.prepare()
            p.playWhenReady = true
        } catch (e: Exception) { }
    }

    /** true while the sound should carry on after the app leaves the screen */
    private fun keepPlaying(): Boolean =
        radioOn() && !dead && ::playerLayer.isInitialized &&
        playerLayer.visibility == View.VISIBLE && player?.playWhenReady == true

    private fun startRadio() {
        if (!keepPlaying()) return
        try {
            val i = Intent(this, RadioService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        } catch (e: Exception) { /* the system said no: the sound simply stops, as before */ }
    }

    private fun stopRadio() {
        try { stopService(Intent(this, RadioService::class.java)) } catch (e: Exception) {}
    }

    /** Android 13 and up hide the notification unless the user allows it; asked
     *  once, the first time radio mode is switched on, never at startup */
    private fun askNotify() {
        if (Build.VERSION.SDK_INT < 33) return                 /* TIRAMISU */
        try {
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(perm), 91)
        } catch (e: Exception) { /* no dialog: the sound still plays */ }
    }

    private fun reconnect() {
        if (dead || playerLayer.visibility != View.VISIBLE) return
        reconnects++
        loading.visibility = View.VISIBLE
        /* a film keeps its place across a hiccup; a live stream goes back to the edge */
        val i0 = try { player?.currentMediaItemIndex ?: 0 } catch (e: Exception) { 0 }
        val keep = try {
            if (isVod(urls.getOrNull(i0) ?: "")) (player?.currentPosition ?: 0L) else 0L
        } catch (e: Exception) { 0L }

        val wait = minOf(RECONNECT_DELAY_MS + 600L * (reconnects - 1), 6000L)

        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            if (dead || playerLayer.visibility != View.VISIBLE) return@postDelayed
            try {
                val p = player
                if (p == null) {
                    startAtMs = keep
                    buildAndStart(i0)
                } else {
                    /* a film goes back to where it was; live goes to the live edge */
                    if (keep > 0) p.seekTo(p.currentMediaItemIndex, keep)
                    else p.seekToDefaultPosition(p.currentMediaItemIndex)
                    p.prepare()
                    p.playWhenReady = true
                }
            } catch (e: Exception) {
                try {
                    startAtMs = keep
                    buildAndStart(i0)
                } catch (e2: Exception) { showError("RETRY_FAILED") }
            }
            handler.removeCallbacks(posTicker)
            handler.postDelayed(posTicker, 5000)
        }, wait)
    }

    private fun showError(code: String) {
        if (locked) setLocked(false)      /* Retry and close must be reachable */
        setPipAuto(false)                 /* no small window for an error screen */
        dead = true                       /* no more retries until the user asks */
        handler.removeCallbacks(posTicker)
        try { player?.playWhenReady = false } catch (e: Exception) {}
        loading.visibility = View.GONE
        val why = when {
            /* a film's own server (not the panel) turning this phone away is
               most often its network: a VPN, or a country it does not serve */
            isVod(currentUrl ?: "") && lastHttp in listOf(400, 403, 451) -> tx("errVpn")
            lastHttp in listOf(401, 403, 407, 458, 509) || code.contains("NO_PERMISSION") -> tx("errRefused")
            lastHttp == 404 || code.contains("FILE_NOT_FOUND") -> tx("errGone")
            code.contains("TIMEOUT") -> tx("errSlow")
            code.contains("IO_") -> tx("errNet")
            code.contains("DECOD") || code.contains("AUDIO_TRACK") -> tx("errCodec")
            code.contains("PARSING") -> tx("errFormat")
            else -> ""
        }
        txtError.text = tx("errMain") + (if (why.isNotEmpty()) "\n$why" else "") + "\n\n" + code +
            (if (lastHttp > 0) "  (HTTP $lastHttp)" else "") +
            /* what each way got, so a screenshot says exactly what the server did */
            (if (waysTrail.isNotEmpty()) "\n\n" + waysTrail.joinToString("  ·  ") else "")
        findViewById<TextView>(R.id.btnRetry).text = tx("retry")
        errorBox.visibility = View.VISIBLE
    }

    private fun reportPosition() {
        if (playerLayer.visibility != View.VISIBLE) return
        val p = player ?: return
        val i = p.currentMediaItemIndex
        val link = urls.getOrNull(i) ?: return
        if (!isVod(link)) return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos < 5000 || dur <= 0) return
        val js = "window.savePos&&savePos(" + JSONObject.quote(link) + "," + pos + "," + dur + ")"
        webView.evaluateJavascript(js, null)
    }

    private fun hideNativePlayer() {
        reportPosition()
        webView.evaluateJavascript("window.refreshHome&&refreshHome()", null)
        handler.removeCallbacksAndMessages(null)
        numBuf = ""
        stopRadio()
        releaseSession()
        player?.release()
        player = null
        nowTitle = ""
        playerView.player = null

        playerLayer.visibility = View.GONE
        errorBox.visibility = View.GONE
        loading.visibility = View.GONE
        topBar.visibility = View.VISIBLE
        pageFocusBack()
        webView.visibility = View.VISIBLE
        webView.requestFocus()                /* the remote works in the page again */

        /* a phone goes back upright; a TV stays as it is (portrait would turn its picture),
           and so does a tablet or any big window */
        requestedOrientation = if (holdsOrientation) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                               else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setFullscreen(false)
        resetLock()
    }

    // ---------------- window insets: edge-to-edge, notches, TV safe area ----------------

    /** a view the insets move with its margins; the margins it was built with are kept */
    private class EdgeMargins(val v: View, val start: Int, val top: Int, val end: Int, val bottom: Int,
                              val useStart: Boolean, val useEnd: Boolean, val useTop: Boolean, val useBottom: Boolean)
    private val edgeViews = ArrayList<EdgeMargins>()
    private var topBarBase = IntArray(4)
    private var ctrlBase = IntArray(4)
    private var ctrlView: View? = null
    /** system bars + cutout, as the window last reported them: left, top, right, bottom */
    private var sysInset = IntArray(4)

    private fun trackEdges(v: View?, start: Boolean = false, end: Boolean = false, top: Boolean = false, bottom: Boolean = false) {
        val lp = v?.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        edgeViews.add(EdgeMargins(v, lp.marginStart, lp.topMargin, lp.marginEnd, lp.bottomMargin, start, end, top, bottom))
    }

    /**
     * Android 15 draws every app edge to edge, and a notch can sit in a landscape
     * picture's corner. Nothing may then sit under the status bar, the navigation bar or
     * the notch - so the page is moved inside them, and the player's own buttons are
     * kept clear of them while the picture itself still fills the screen.
     * A TV adds a safe area of its own (overscan: many screens cut off their edges).
     * Before Android 15 the system already keeps the page clear of the bars, and the
     * numbers arrive here as zero - nothing changes there.
     */
    private fun setupEdgeInsets() {
        topBarBase = intArrayOf(topBar.paddingLeft, topBar.paddingTop, topBar.paddingRight, topBar.paddingBottom)
        trackEdges(bottomBar, end = true, bottom = true)
        trackEdges(btnUnlock, start = true)
        trackEdges(panel, end = true, top = true, bottom = true)
        trackEdges(catCol, start = true, top = true, bottom = true)
        trackEdges(btnCols, start = true)
        trackEdges(chanCol, start = true, top = true, bottom = true)
        val ctl = resources.getIdentifier("exo_controller", "id", packageName)
        ctrlView = if (ctl != 0) playerView.findViewById(ctl) else null
        ctrlView?.let { ctrlBase = intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom) }

        if (isTv) {
            /* sofa distance: bigger title, bigger close button, bigger badge */
            txtTitle.textSize = 22f
            findViewById<TextView>(R.id.liveBadge).textSize = 14f
            findViewById<TextView>(R.id.btnClose).layoutParams.let { it.width = dp(52); it.height = dp(52) }
            findViewById<TextView>(R.id.btnClose).textSize = 22f
            styleTvControls()
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            /* The keyboard too: once the window is edge to edge (Android 15) it no longer
               pushes the page up by itself, and the search box would sit behind it. */
            val kb = insets.getInsets(WindowInsetsCompat.Type.ime())
            sysInset = intArrayOf(bars.left, bars.top, bars.right, maxOf(bars.bottom, kb.bottom))
            applyEdgeInsets()
            WindowInsetsCompat.CONSUMED
        }
        applyEdgeInsets()
    }

    /**
     * The gold spinner goes exactly round Play / Pause while the controls show,
     * and sits in the middle when they are hidden. The controls keep clear of a
     * notch and the system bars, so on a phone held sideways that button is not
     * at the middle of the screen, and a spinner left there circled beside it.
     */
    private fun placeSpinner() {
        val id = resources.getIdentifier("exo_play_pause", "id", packageName)
        val btn = if (id != 0) playerView.findViewById<View>(id) else null
        val lp = loading.layoutParams ?: return
        if (btn != null && btn.isShown && btn.width > 0 && playerLayer.width > 0) {
            val size = maxOf(btn.width, btn.height) + dp(16)
            if (lp.width != size) { lp.width = size; lp.height = size; loading.layoutParams = lp }
            val b = IntArray(2); btn.getLocationInWindow(b)
            val l = IntArray(2); playerLayer.getLocationInWindow(l)
            loading.translationX = (b[0] - l[0] + btn.width / 2f) - playerLayer.width / 2f
            loading.translationY = (b[1] - l[1] + btn.height / 2f) - playerLayer.height / 2f
        } else {
            val size = dp(52)
            if (lp.width != size) { lp.width = size; lp.height = size; loading.layoutParams = lp }
            loading.translationX = 0f
            loading.translationY = 0f
        }
    }

    private fun applyEdgeInsets() {
        val dm = resources.displayMetrics
        val tvX = if (isTv) (dm.widthPixels * 0.045f).toInt() else 0
        val tvY = if (isTv) (dm.heightPixels * 0.04f).toInt() else 0
        val l = sysInset[0] + tvX; val t = sysInset[1] + tvY; val r = sysInset[2] + tvX; val b = sysInset[3] + tvY
        val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val st = if (rtl) r else l; val en = if (rtl) l else r

        /* the page: inside the bars (a TV's own safe area is in the page's style sheet) */
        (webView.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.setMargins(sysInset[0], sysInset[1], sysInset[2], sysInset[3])
            webView.layoutParams = it
        }
        /* the player: the picture fills the screen, the controls keep clear of the edges */
        topBar.setPadding(topBarBase[0] + l, topBarBase[1] + t, topBarBase[2] + r, topBarBase[3])
        ctrlView?.setPadding(ctrlBase[0] + l, ctrlBase[1], ctrlBase[2] + r, ctrlBase[3] + b)
        for (e in edgeViews) {
            val lp = e.v.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            lp.marginStart = e.start + (if (e.useStart) st else 0)
            lp.marginEnd = e.end + (if (e.useEnd) en else 0)
            lp.topMargin = e.top + (if (e.useTop) t else 0)
            lp.bottomMargin = e.bottom + (if (e.useBottom) b else 0)
            e.v.layoutParams = lp
        }
        loading.post { placeSpinner() }
    }

    private fun setFullscreen(on: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !on)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        /* the numbers change with it: ask for them again */
        ViewCompat.requestApplyInsets(findViewById(R.id.root))
    }

    // ---------------- picture shape + screen lock ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun chipBg(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(0xA6000000.toInt())
        setStroke(dp(1), 0x33FFFFFF)
    }

    private fun roundBg(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xA6000000.toInt())
        setStroke(dp(1), 0x33FFFFFF)
    }

    /** A white ring that shows only where a TV remote's focus is.
     *  A finger never focuses these buttons, so a phone looks exactly as before. */
    private fun focusRing(v: View?, round: Boolean, radiusDp: Int = 12) {
        if (v == null) return
        val ring = GradientDrawable().apply {
            if (round) shape = GradientDrawable.OVAL else cornerRadius = dp(radiusDp).toFloat()
            setColor(0x33FFFFFF)
            setStroke(dp(2), Color.WHITE)
        }
        v.foreground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ring)
            addState(IntArray(0), ColorDrawable(Color.TRANSPARENT))
        }
        v.isFocusable = true
    }

    /** Fit / ⚙ / 🔒 sit in a row of our own at the bottom right, in the same
     *  line as the time, under the seek bar. It is not part of the player's own
     *  controls (those stay exactly as they were); it shows and hides with them,
     *  the same way the top bar does. */
    private fun buildAspectAndLockUi() {
        val layer = findViewById<FrameLayout>(R.id.playerLayer)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR      /* same order in every language */
        }
        bottomBar = bar
        /* 60dp = the height of the player's bottom line (the one with the time) */
        layer.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(60), Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(4) })

        /* the channel list. Only live television has one, so it comes and goes
           with whatever is playing - see applyItemChrome. */
        btnChans = TextView(this).apply {
            background = roundBg()
            text = "\u2630"
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        focusRing(btnChans, round = true)
        bar.addView(btnChans, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
        btnChans.setOnClickListener { openChans() }

        btnAspect = TextView(this).apply {
            background = chipBg()
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(52)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
        }
        focusRing(btnAspect, round = false)
        bar.addView(btnAspect, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(10) })

        btnTracks = TextView(this).apply {
            background = roundBg()
            text = "\u2699\uFE0E"
            setTextColor(Color.WHITE)
            textSize = 19f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }
        focusRing(btnTracks, round = true)
        bar.addView(btnTracks, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        btnLock = TextView(this).apply {
            background = roundBg()
            text = "\uD83D\uDD12"
            textSize = 16f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            if (isTv) visibility = View.GONE       /* a TV has no touch screen to lock */
        }
        focusRing(btnLock, round = true)
        bar.addView(btnLock, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        /* the player's own gear (speed + audio) sat in this spot; our ⚙ has audio,
           subtitles and quality, so it is hidden - only its visibility changes */
        try {
            val id = resources.getIdentifier("exo_settings", "id", packageName)
            if (id != 0) playerView.findViewById<View>(id)?.visibility = View.GONE
        } catch (e: Exception) { /* keep it, then */ }

        /* takes every touch while locked, so nothing underneath reacts */
        lockOverlay = View(this).apply {
            isClickable = true
            isFocusable = false
            visibility = View.GONE
        }
        layer.addView(lockOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        btnUnlock = TextView(this).apply {
            background = roundBg()
            text = "\uD83D\uDD13"
            textSize = 22f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        focusRing(btnUnlock, round = true)
        layer.addView(btnUnlock, FrameLayout.LayoutParams(
            dp(56), dp(56), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(28) })

        txtHint = TextView(this).apply {
            background = chipBg()
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            visibility = View.GONE
        }
        layer.addView(txtHint, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        panelScrim = View(this).apply {
            setBackgroundColor(0x66000000)
            isClickable = true
            isFocusable = false
            visibility = View.GONE
            setOnClickListener { closePanel() }
        }
        layer.addView(panelScrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panelBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
        }
        panel = ScrollView(this).apply {
            setBackgroundColor(0xF20B0F16.toInt())
            isClickable = true
            visibility = View.GONE
            addView(panelBox)
        }
        layer.addView(panel, FrameLayout.LayoutParams(
            dp(340), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))

        btnTracks.setOnClickListener { openPanel() }
        applySubScale()

        swipe = SwipeGesture(ViewConfiguration.get(this).scaledTouchSlop.toFloat(), dp(48).toFloat())

        aspectIdx = prefs().getInt("aspect", 0).coerceIn(0, ASPECT_NAMES.size - 1)
        applyAspect(false)

        btnAspect.setOnClickListener {
            aspectIdx = (aspectIdx + 1) % ASPECT_NAMES.size
            prefs().edit().putInt("aspect", aspectIdx).apply()
            applyAspect(true)
            playerView.showController()     /* stays up while you press through the shapes */
        }
        btnLock.setOnClickListener { setLocked(true) }
        btnUnlock.setOnClickListener { setLocked(false) }
        lockOverlay.setOnClickListener { flashUnlock() }
    }

    private fun prefs() = getSharedPreferences("kiptv_player", Context.MODE_PRIVATE)

    /** 16:9 and 4:3 force that shape (stretching the picture) - for channels
     *  with black bars. Fit / Fill / Zoom are the player's own modes. */
    private fun forcedRatio(): Float = when (aspectIdx) {
        3 -> 16f / 9f
        4 -> 4f / 3f
        else -> 0f
    }

    private fun applyAspect(announce: Boolean) {
        playerView.resizeMode = when (aspectIdx) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        applyRatio()
        btnAspect.text = ASPECT_NAMES[aspectIdx]
        if (announce) showHint(ASPECT_NAMES[aspectIdx])
    }

    /** the frame the picture sits in (a direct child of PlayerView) */
    private fun contentFrame(): AspectRatioFrameLayout? {
        for (i in 0 until playerView.childCount) {
            val v = playerView.getChildAt(i)
            if (v is AspectRatioFrameLayout) return v
        }
        return null
    }

    private fun applyRatio() {
        val frame = contentFrame() ?: return
        val forced = forcedRatio()
        if (forced > 0f) {
            frame.setAspectRatio(forced)
            return
        }
        /* back to the picture's own shape */
        val vs = try { player?.videoSize } catch (e: Exception) { null }
        if (vs != null && vs.width > 0 && vs.height > 0)
            frame.setAspectRatio(vs.width * vs.pixelWidthHeightRatio / vs.height)
    }

    /** Only looks, never steers playback:
     *  - PlayerView sets the frame to the video's own shape on every new video
     *    size; a forced 16:9 / 4:3 is put back right after it
     *  - an open ⚙ panel is redrawn when the stream's tracks change
     *  - a quality picked for one stream is dropped when the next one starts */
    private val uiListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (forcedRatio() > 0f) playerView.post { applyRatio() }
            playerView.post { if (playerLayer.visibility == View.VISIBLE && !dead) setPipAuto(true) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                lastHttp = 0
                playerView.post { if (playerLayer.visibility == View.VISIBLE && !dead) setPipAuto(true) }
            }
        }

        /* only notes the server's answer for the error text - the fallback
           steps that follow are exactly as before */
        override fun onPlayerError(error: PlaybackException) {
            lastHttp = try {
                var c: Throwable? = error.cause
                var code = 0
                var n = 0
                while (c != null && n < 6) {
                    if (c is HttpDataSource.InvalidResponseCodeException) { code = c.responseCode; break }
                    c = c.cause
                    n++
                }
                code
            } catch (e: Exception) { 0 }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (panelOn()) playerView.post { if (panelOn()) fillPanel() }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (!qualityPinned) return
            qualityPinned = false
            val p = player ?: return
            try {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
            } catch (e: Exception) { /* never let a menu choice stop playback */ }
        }
    }

    private fun setLocked(on: Boolean) {
        locked = on
        lockOverlay.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            closePanel()
            closeChans()
            playerView.hideController()
            playerView.useController = false
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            showHint("\uD83D\uDD12")
            flashUnlock()
        } else {
            btnUnlock.removeCallbacks(hideUnlock)
            btnUnlock.visibility = View.GONE
            playerView.useController = true
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            playerView.showController()
        }
    }

    /** a touch (or Back) while locked shows the unlock button for a moment */
    private fun flashUnlock() {
        btnUnlock.visibility = View.VISIBLE
        btnUnlock.removeCallbacks(hideUnlock)
        btnUnlock.postDelayed(hideUnlock, 2500)
    }

    private fun showHint(text: String) {
        txtHint.text = text
        txtHint.visibility = View.VISIBLE
        txtHint.bringToFront()          /* above the panel and its dimmed backdrop */
        txtHint.removeCallbacks(hideHint)
        txtHint.postDelayed(hideHint, if (text.length > 24) 2600L else 1200L)
    }

    /** the player closed: leave everything unlocked for next time */
    private fun resetLock() {
        setPipAuto(false)
        setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        closePanel()
        closeChans()
        locked = false
        lockOverlay.visibility = View.GONE
        btnUnlock.removeCallbacks(hideUnlock)
        btnUnlock.visibility = View.GONE
        txtHint.removeCallbacks(hideHint)
        txtHint.visibility = View.GONE
        playerView.useController = true
    }

    // ---------------- audio / subtitles / quality (⚙) ----------------

    private val TX_EN = mapOf(
        "allCats" to "All",
        "errMain" to "This channel could not be opened.",
        "errNet" to "The server did not answer, even after trying other ways to connect. It may be down right now.",
        "errSlow" to "The server is too slow to answer right now.",
        "errRefused" to "The server refused the stream. The account may be in use on another device, or it has ended.",
        "errGone" to "This stream is no longer on the server.",
        "errCodec" to "This device cannot decode the picture or sound of this stream.",
        "errFormat" to "What the server sent is not a video.",
        "retry" to "Try again",
        "errVpn" to "The film's server refused this connection. If a VPN is on, turn it off and try again.",
        "audio" to "Audio", "subs" to "Subtitles", "quality" to "Quality",
        "off" to "Off", "auto" to "Auto", "size" to "Text size",
        "subSync" to "Subtitle timing", "subSyncNote" to "Earlier if the words come late, later if they come early",
        "subGet" to "Get", "subReadyB" to "Ready", "subNA" to "Not available", "subNoKey" to "Needs a key",
        "subKuNote" to "Kurdish (Sorani), made by AI from the English",
        "subHere" to "Inside this video", "subWorking" to "Preparing the subtitles…",
        "subSilent" to "No answer - tap to try again", "subNoId" to "This title is not known to TMDB, so subtitles may not be found",
        "syncNow" to "Sync to the line I hear now",
        "syncNote" to "Tap just as someone starts to speak: the subtitles line up with the voice",
        "syncNone" to "No subtitle line near this moment",
        "s1" to "Small", "s2" to "Normal", "s3" to "Large", "s4" to "Extra large",
        "noSubs" to "No subtitles in this video", "oneAudio" to "Only one audio track",
        "oneVideo" to "Only one quality", "track" to "Track",
        "speed" to "Speed", "normalSpeed" to "Normal",
        "speedLive" to "Speed is for films and series",
        "radio" to "Background", "radioOn" to "Keep the sound playing",
        "radioNote" to "Leave the app and the sound goes on, like a radio. No small window then.")
    private val TX_KU = mapOf(
        "allCats" to "هەموو",
        "errMain" to "نەتوانرا ئەم کەناڵە بکرێتەوە.",
        "errNet" to "سێرڤەرەکە وەڵامی نەدایەوە، تەنانەت دوای تاقیکردنەوەی چەند ڕێگایەکی تری پەیوەندی. لەوانەیە ئێستا لەکارکەوتبێت.",
        "errSlow" to "سێرڤەرەکە ئێستا زۆر خاوە لە وەڵامدانەوە.",
        "errRefused" to "سێرڤەرەکە پەخشەکەی ڕەتکردەوە. لەوانەیە ئەکاونتەکە لە ئامێرێکی تر بەکاربێت یان کۆتایی هاتبێت.",
        "errGone" to "ئەم پەخشە چیتر لەسەر سێرڤەرەکە نییە.",
        "errCodec" to "ئەم ئامێرە ناتوانێت وێنە یان دەنگی ئەم پەخشە بخوێنێتەوە.",
        "errFormat" to "ئەوەی سێرڤەرەکە ناردی ڤیدیۆ نییە.",
        "retry" to "هەوڵدانەوە",
        "errVpn" to "سێرڤەری فیلمەکە ئەم پەیوەندییەی ڕەتکردەوە. ئەگەر VPN هەڵکراوە، بیکوژێنەوە و دووبارە هەوڵ بدەرەوە.",
        "audio" to "دەنگ", "subs" to "ژێرنووس", "quality" to "کوالیتی",
        "off" to "بێ ژێرنووس", "auto" to "خۆکار", "size" to "قەبارەی نووسین",
        "subSync" to "کاتی ژێرنووس", "subSyncNote" to "ئەگەر نووسینەکە دوادەکەوێت زووتری بکە، ئەگەر پێشدەکەوێت درەنگتری بکە",
        "subGet" to "وەرگرتن", "subReadyB" to "ئامادەیە", "subNA" to "بەردەست نییە", "subNoKey" to "کلیل پێویستە",
        "subKuNote" to "کوردی (سۆرانی)، بە زیرەکی دەستکرد لە ئینگلیزییەوە دروستکراوە",
        "subHere" to "ناو خودی ڤیدیۆکە", "subWorking" to "ژێرنووس ئامادە دەکرێت…",
        "subSilent" to "وەڵام نەهات - دووبارە کلیک بکە", "subNoId" to "ئەم ناونیشانە لە TMDB نەناسراوە، بۆیە ڕەنگە ژێرنووس نەدۆزرێتەوە",
        "syncNow" to "لەگەڵ ئەو دێڕەی ئێستا دەیبیستم ڕێکی بخە",
        "syncNote" to "کاتێک کەسێک دەست دەکات بە قسەکردن بیدە: ژێرنووس لەگەڵ دەنگەکە ڕێک دەکەوێت",
        "syncNone" to "لەم کاتەدا هیچ دێڕێکی ژێرنووس نییە",
        "s1" to "بچووک", "s2" to "ئاسایی", "s3" to "گەورە", "s4" to "زۆر گەورە",
        "noSubs" to "ئەم ڤیدیۆیە ژێرنووسی نییە", "oneAudio" to "تەنها یەک دەنگ هەیە",
        "oneVideo" to "تەنها یەک کوالیتی هەیە", "track" to "تراک",
        "speed" to "خێرایی پەخش", "normalSpeed" to "ئاسایی",
        "speedLive" to "خێرایی تەنها بۆ فیلم و زنجیرەیە",
        "radio" to "لە پشتەوە", "radioOn" to "دەنگ بەردەوام بێت",
        "radioNote" to "لە ئەپەکە دەردەچیت و دەنگەکە بەردەوام دەبێت، وەک ڕادیۆ. ئەوکات پەنجەرە بچووکەکە ناکرێتەوە.")
    private val TX_AR = mapOf(
        "allCats" to "الكل",
        "errMain" to "تعذّر فتح هذه القناة.",
        "errNet" to "لم يستجب الخادم حتى بعد تجربة طرق اتصال أخرى. قد يكون متوقفاً الآن.",
        "errSlow" to "الخادم بطيء جداً في الرد الآن.",
        "errRefused" to "رفض الخادم البث. قد يكون الحساب مستخدماً على جهاز آخر أو منتهياً.",
        "errGone" to "هذا البث لم يعد موجوداً على الخادم.",
        "errCodec" to "هذا الجهاز لا يستطيع فك ترميز صورة أو صوت هذا البث.",
        "errFormat" to "ما أرسله الخادم ليس فيديو.",
        "retry" to "إعادة المحاولة",
        "errVpn" to "رفض خادم الفيلم هذا الاتصال. إذا كان VPN مفعّلاً فأوقفه وحاول مجدداً.",
        "audio" to "الصوت", "subs" to "الترجمة", "quality" to "الجودة",
        "off" to "بدون ترجمة", "auto" to "تلقائي", "size" to "حجم الخط",
        "subSync" to "توقيت الترجمة", "subSyncNote" to "أبكر إن تأخر النص، أو أخّره إن سبق الكلام",
        "subGet" to "تحميل", "subReadyB" to "جاهزة", "subNA" to "غير متاحة", "subNoKey" to "تحتاج مفتاحاً",
        "subKuNote" to "الكردية (السورانية)، مترجمة بالذكاء الاصطناعي من الإنجليزية",
        "subHere" to "داخل الفيديو", "subWorking" to "جارٍ تجهيز الترجمة…",
        "subSilent" to "لا إجابة - اضغط للمحاولة مجدداً", "subNoId" to "هذا العنوان غير معروف في TMDB، وقد لا توجد ترجمة له",
        "syncNow" to "مزامنة مع السطر الذي أسمعه الآن",
        "syncNote" to "اضغط لحظة يبدأ أحدهم بالكلام: تتطابق الترجمة مع الصوت",
        "syncNone" to "لا يوجد سطر ترجمة قريب من هذه اللحظة",
        "s1" to "صغير", "s2" to "عادي", "s3" to "كبير", "s4" to "كبير جداً",
        "noSubs" to "لا توجد ترجمة في هذا الفيديو", "oneAudio" to "يوجد صوت واحد فقط",
        "oneVideo" to "توجد جودة واحدة فقط", "track" to "مسار",
        "speed" to "سرعة العرض", "normalSpeed" to "عادية",
        "speedLive" to "السرعة للأفلام والمسلسلات فقط",
        "radio" to "في الخلفية", "radioOn" to "استمرار الصوت",
        "radioNote" to "تخرج من التطبيق ويستمر الصوت كالراديو، ولا تُفتح النافذة الصغيرة حينها.")

    private fun tx(key: String): String =
        (when (uiLang) { "ku" -> TX_KU; "ar" -> TX_AR; else -> TX_EN })[key] ?: TX_EN[key] ?: key

    private val LANG_EN = mapOf("ku" to "Kurdish", "ckb" to "Kurdish (Sorani)", "kmr" to "Kurdish (Kurmanji)",
        "sdh" to "Kurdish (Southern)", "ar" to "Arabic", "en" to "English", "tr" to "Turkish", "fa" to "Persian",
        "fr" to "French", "de" to "German", "es" to "Spanish", "ru" to "Russian", "it" to "Italian",
        "hi" to "Hindi", "ur" to "Urdu")
    private val LANG_KU = mapOf("ku" to "کوردی", "ckb" to "کوردی (سۆرانی)", "kmr" to "کوردی (کرمانجی)",
        "sdh" to "کوردی (باشووری)", "ar" to "عەرەبی", "en" to "ئینگلیزی", "tr" to "تورکی", "fa" to "فارسی",
        "fr" to "فەرەنسی", "de" to "ئەڵمانی", "es" to "ئیسپانی", "ru" to "ڕووسی", "it" to "ئیتاڵی",
        "hi" to "هیندی", "ur" to "ئوردو")
    private val LANG_AR = mapOf("ku" to "الكردية", "ckb" to "الكردية (السورانية)", "kmr" to "الكردية (الكرمانجية)",
        "sdh" to "الكردية (الجنوبية)", "ar" to "العربية", "en" to "الإنجليزية", "tr" to "التركية", "fa" to "الفارسية",
        "fr" to "الفرنسية", "de" to "الألمانية", "es" to "الإسبانية", "ru" to "الروسية", "it" to "الإيطالية",
        "hi" to "الهندية", "ur" to "الأردية")

    /** a track's language in the app's language, or null when it has none */
    private fun langName(code: String?): String? {
        if (code.isNullOrBlank() || code == C.LANGUAGE_UNDETERMINED) return null
        val c = code.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val names = when (uiLang) { "ku" -> LANG_KU; "ar" -> LANG_AR; else -> LANG_EN }
        names[c]?.let { return it }
        val d = try { Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH) } catch (e: Exception) { "" }
        return if (d.isNotBlank() && d.lowercase(Locale.ROOT) != c) d else code
    }

    private fun codecName(mime: String?): String? = when (mime) {
        MimeTypes.AUDIO_AC3 -> "AC3"
        MimeTypes.AUDIO_E_AC3 -> "E-AC3"
        MimeTypes.AUDIO_AC4 -> "AC4"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_MPEG_L2 -> "MP2"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_OPUS -> "Opus"
        else -> null
    }

    private fun audioLabel(f: Format, n: Int): String {
        val parts = ArrayList<String>()
        val lang = langName(f.language)
        val label = f.label
        parts.add(label ?: lang ?: (tx("track") + " " + n))
        if (label != null && lang != null && lang != label) parts.add(lang)
        when (f.channelCount) {
            1 -> parts.add("Mono")
            2 -> parts.add("Stereo")
            6 -> parts.add("5.1")
            8 -> parts.add("7.1")
        }
        codecName(f.sampleMimeType)?.let { parts.add(it) }
        return parts.joinToString("  ·  ")
    }

    private fun textLabel(f: Format, n: Int): String {
        val lang = langName(f.language)
        val label = f.label
        val main = label ?: lang ?: (tx("track") + " " + n)
        return if (label != null && lang != null && lang != label) "$main  ·  $lang" else main
    }

    private fun qualityLabel(f: Format): String {
        val mbps = if (f.bitrate > 0) String.format(Locale.US, "  ·  %.1f Mbps", f.bitrate / 1_000_000f) else ""
        return "${f.height}p$mbps"
    }

    private fun panelBg(on: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(if (on) 0x33E8B33C else 0x14FFFFFF)
        setStroke(dp(1), if (on) 0xFFE8B33C.toInt() else 0x1FFFFFFF)
    }

    private fun sectionTitle(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(0xFF8B97A6.toInt())
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(18), dp(4), dp(8))
    }

    private fun noteRow(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(0xFF5E6977.toInt())
        textSize = 12f
        setPadding(dp(6), dp(2), dp(6), dp(8))
    }

    private fun optionRow(label: String, on: Boolean, action: () -> Unit): TextView = TextView(this).apply {
        text = (if (on) "✓   " else "") + label
        setTextColor(if (on) 0xFFFFD277.toInt() else Color.WHITE)
        textSize = 14f
        if (on) setTypeface(typeface, Typeface.BOLD)
        background = panelBg(on)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        isClickable = true
        focusRing(this, round = false)
        tag = label                      /* lets the remote's focus come back to it */
        isSelected = on
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
    }

    private fun sizeRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val cur = prefs().getFloat("subScale", 1f)
        for ((k, s) in SUB_SCALES.withIndex()) {
            val on = abs(cur - s) < 0.01f
            val b = TextView(this).apply {
                text = tx("s" + (k + 1))
                gravity = Gravity.CENTER
                setTextColor(if (on) 0xFFFFD277.toInt() else Color.WHITE)
                textSize = 12f
                if (on) setTypeface(typeface, Typeface.BOLD)
                background = panelBg(on)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                isClickable = true
                focusRing(this, round = false)
                tag = "size$k"
                isSelected = on
                setOnClickListener {
                    prefs().edit().putFloat("subScale", s).apply()
                    applySubScale()
                    fillPanel()
                }
            }
            row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (k > 0) marginStart = dp(6)
            })
        }
        return row
    }

    /** 0.5× … 2×, in two rows so every one of them stays readable */
    private fun speedRows(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val cur = speedPref()
        var row: LinearLayout? = null
        for ((k, s) in SPEEDS.withIndex()) {
            if (k % 3 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                box.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (k > 0) topMargin = dp(6)
                    })
            }
            val on = abs(cur - s) < 0.01f
            val b = TextView(this).apply {
                text = (if (abs(s - 1f) < 0.01f) tx("normalSpeed") else speedLabel(s))
                gravity = Gravity.CENTER
                setTextColor(if (on) 0xFFFFD277.toInt() else Color.WHITE)
                textSize = 12.5f
                if (on) setTypeface(typeface, Typeface.BOLD)
                background = panelBg(on)
                setPadding(dp(4), dp(11), dp(4), dp(11))
                isClickable = true
                focusRing(this, round = false)
                tag = "spd$k"
                isSelected = on
                setOnClickListener { setSpeed(s) }
            }
            row?.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (k % 3 > 0) marginStart = dp(6)
            })
        }
        return box
    }

    private fun speedLabel(s: Float): String =
        (if (s == s.toInt().toFloat()) s.toInt().toString()
         else String.format(Locale.US, "%.2f", s).trimEnd('0').trimEnd('.')) + "×"

    private fun applySubScale() {
        val s = prefs().getFloat("subScale", 0f)
        if (s > 0f) playerView.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * s)
    }


    // ---------------- the channel list, over the picture ----------------

    /*
     * Two columns of names laid straight over the channel that is playing:
     * the groups on the left, the channels beside them. No box, no border,
     * no line - only the picture dimmed enough to read them by. The channel
     * never stops while the list is up, and picking a name switches at once.
     *
     * The page hands over the whole live list (setChannels); the player's
     * own next / previous buttons keep walking the group you chose from.
     */

    private class Chan(
        val c: String, val n: String, val u: String,
        val l: String, val ua: String?, val rf: String?
    )

    /** the group chip that means "no group at all" */
    private val ALL_CATS = "\u0000all"

    private var chanAll: List<Chan> = emptyList()
    private var chanCats: List<String> = emptyList()
    private var chanCat: String = ALL_CATS
    /** what the right column is showing: positions inside chanAll */
    private var chanShown: List<Int> = emptyList()
    private var chanDrawn = 0

    private lateinit var btnChans: TextView
    private lateinit var chanLayer: FrameLayout
    private lateinit var catCol: LinearLayout
    private lateinit var catBox: LinearLayout
    private lateinit var chanCol: LinearLayout
    private lateinit var chanBox: LinearLayout
    private lateinit var chanScroll: ScrollView
    private lateinit var btnCols: TextView
    private var colsOpen = true

    private val hideChans = Runnable { if (chansOn()) closeChans() }

    /** every touch puts the eight seconds back */
    private fun armChanHide() {
        handler.removeCallbacks(hideChans)
        handler.postDelayed(hideChans, 8000)
    }

    private fun chansOn(): Boolean =
        ::chanLayer.isInitialized && chanLayer.visibility == View.VISIBLE

    private fun buildChansUi() {
        val layer = findViewById<FrameLayout>(R.id.playerLayer)

        chanLayer = FrameLayout(this).apply {
            visibility = View.GONE
            /* a name, its logo and its number read the same way in every
               language, so this one layer stays left to right */
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        layer.addView(chanLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        /* the picture keeps playing underneath; it only dims */
        val scrim = View(this).apply {
            setBackgroundColor(0x85000000.toInt())
            isClickable = true
            setOnClickListener { closeChans() }
        }
        chanLayer.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        catCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        catCol.addView(colHeader("CATEGORIES"))
        catBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val catScroll = ScrollView(this).apply {
            isFillViewport = false
            addView(catBox)
        }
        /* scrolling the groups counts as being there, the same as the channels do */
        catScroll.setOnScrollChangeListener { _, _, _, _, _ -> armChanHide() }
        catCol.addView(catScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        chanLayer.addView(catCol, FrameLayout.LayoutParams(
            dp(198), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP))

        btnCols = TextView(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x73909090)
            }
            text = "‹"
            setTextColor(Color.WHITE)
            textSize = 21f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "categories"
        }
        focusRing(btnCols, round = true)
        chanLayer.addView(btnCols, FrameLayout.LayoutParams(
            dp(42), dp(42), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(204) })
        btnCols.setOnClickListener { toggleCols() }

        chanCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chanCol.addView(colHeader("TV CHANNELS"))
        chanBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chanScroll = ScrollView(this).apply {
            isFillViewport = false
            addView(chanBox)
        }
        chanCol.addView(chanScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        chanLayer.addView(chanCol, FrameLayout.LayoutParams(
            dp(272), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.TOP).apply {
            marginStart = dp(254)
        })

        /* five hundred names are not built at once: the next forty arrive as
           the list is scrolled, so opening it is instant on a cheap box */
        chanScroll.setOnScrollChangeListener { _, _, y, _, _ ->
            armChanHide()
            val bottom = chanBox.height - chanScroll.height
            if (bottom - y < dp(400)) drawMoreChans()
        }
    }

    private fun colHeader(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(0xEBFFFFFF.toInt())
        textSize = 12f
        letterSpacing = 0.15f
        gravity = Gravity.CENTER
        setPadding(0, dp(16), 0, dp(8))
        setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0xE6000000.toInt())
    }

    /** the soft grey slab under whichever name is chosen - no border, no line */
    private fun pickedBg(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(13).toFloat()
        setColor(0x6BA8A8A8)
    }

    private fun toggleCols() {
        colsOpen = !colsOpen
        catCol.visibility = if (colsOpen) View.VISIBLE else View.GONE
        btnCols.text = if (colsOpen) "‹" else "›"
        (btnCols.layoutParams as FrameLayout.LayoutParams).marginStart =
            if (colsOpen) dp(204) else dp(8)
        (chanCol.layoutParams as FrameLayout.LayoutParams).marginStart =
            if (colsOpen) dp(254) else dp(58)
        btnCols.requestLayout()
        chanCol.requestLayout()
        armChanHide()
    }

    private fun openChans() {
        if (locked || chanAll.isEmpty()) return
        closePanel()
        /* open on the group the channel now playing belongs to */
        val here = chanAll.indexOfFirst { it.u == currentUrl }
        chanCat = if (here >= 0) chanAll[here].c else ALL_CATS
        colsOpen = true
        catCol.visibility = View.VISIBLE
        btnCols.text = "‹"
        (btnCols.layoutParams as FrameLayout.LayoutParams).marginStart = dp(204)
        (chanCol.layoutParams as FrameLayout.LayoutParams).marginStart = dp(254)
        fillCats()
        fillChans()
        chanLayer.visibility = View.VISIBLE
        playerView.hideController()
        armChanHide()
        if (!chanLayer.isInTouchMode) chanBox.postDelayed({ focusPlaying() }, 60)
    }

    private fun closeChans() {
        if (!::chanLayer.isInitialized) return
        val was = chansOn()
        chanLayer.visibility = View.GONE
        handler.removeCallbacks(hideChans)
        /* TV remote only: back to the ☰, so the next press has somewhere to go */
        if (was && !chanLayer.isInTouchMode && !locked && !inPip &&
            playerLayer.visibility == View.VISIBLE) {
            playerView.showController()
            btnChans.requestFocus()
        }
    }

    private fun fillCats() {
        catBox.removeAllViews()
        val all = ArrayList<Pair<String, String>>()
        all.add(Pair(ALL_CATS, tx("allCats")))
        for (c in chanCats) all.add(Pair(c, c))
        for ((key, label) in all) {
            val row = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(13), 0, dp(13), 0)
                setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0xE6000000.toInt())
                isClickable = true
                isFocusable = true
                background = if (key == chanCat) pickedBg() else null
                tag = key
            }
            focusRing(row, round = false, radiusDp = 13)
            row.setOnClickListener {
                chanCat = key
                armChanHide()
                fillCats()
                fillChans()
            }
            catBox.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
                topMargin = dp(2); leftMargin = dp(8); rightMargin = dp(8)
            })
        }
    }

    private fun fillChans() {
        chanBox.removeAllViews()
        chanDrawn = 0
        chanShown = chanAll.indices.filter { chanCat == ALL_CATS || chanAll[it].c == chanCat }
        drawMoreChans()
        chanScroll.scrollTo(0, 0)
    }

    private fun drawMoreChans() {
        var added = 0
        while (chanDrawn < chanShown.size && added < 40) {
            chanBox.addView(chanRow(chanDrawn), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
                topMargin = dp(2); leftMargin = dp(6); rightMargin = dp(6)
            })
            chanDrawn++
            added++
        }
    }

    /** one line: the channel's own logo, its name, its number */
    private fun chanRow(pos: Int): View {
        val ch = chanAll[chanShown[pos]]
        val playing = ch.u == currentUrl

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), 0, dp(9), 0)
            isClickable = true
            isFocusable = true
            background = if (playing) pickedBg() else null
            tag = ch.u
        }
        focusRing(row, round = false, radiusDp = 13)

        val badge = TextView(this).apply {
            text = initials(ch.n)
            setTextColor(Color.WHITE)
            textSize = 10f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(7).toFloat()
                setColor(0x29FFFFFF)
            }
        }
        val logo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        val stack = FrameLayout(this)
        stack.addView(badge, FrameLayout.LayoutParams(dp(38), dp(38)))
        stack.addView(logo, FrameLayout.LayoutParams(dp(38), dp(38)))
        row.addView(stack, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) })

        val name = TextView(this).apply {
            text = ch.n
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0xE6000000.toInt())
        }
        row.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val no = TextView(this).apply {
            text = (chanShown[pos] + 1).toString()
            setTextColor(0xE0FFFFFF.toInt())
            textSize = 14f
            setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0xE6000000.toInt())
        }
        row.addView(no, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(10)
        })

        row.setOnClickListener { pickChan(pos) }
        loadLogo(logo, badge, ch.l)
        return row
    }

    /** what stands in for a logo until the real one arrives, or if none does */
    private fun initials(n: String): String {
        val w = n.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (w.isEmpty()) return "?"
        val first = w[0]
        return if (first.length >= 3) first.take(3).uppercase()
               else w.take(3).joinToString("") { it.take(1) }.uppercase()
    }

    private fun pickChan(pos: Int) {
        if (pos !in chanShown.indices) return
        closeChans()
        vodSet = emptySet()                  /* the list over the picture holds channels only */
        /* the next / previous buttons walk the group this came from */
        val from = maxOf(0, pos - 150)
        val to = minOf(chanShown.size, pos + 150)
        val win = chanShown.subList(from, to).map { chanAll[it] }
        openQueue(win.map { it.u }, win.map { it.n },
                  win.map { it.ua }, win.map { it.rf }, pos - from, 0L)
    }

    /** the remote opens on the channel that is playing */
    private fun focusPlaying() {
        var target: View? = null
        for (i in 0 until chanBox.childCount) {
            val v = chanBox.getChildAt(i)
            if (v.tag == currentUrl) { target = v; break }
        }
        (target ?: chanBox.getChildAt(0))?.requestFocus()
    }

    // ---------------- logos ----------------

    /* Kept in memory for as long as the app is up: a panel's logos are small,
       and asking for the same one twice while scrolling is what makes a list
       feel slow. A logo that will not come is remembered too, so it is not
       asked for again and again. */
    private val logoCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val logoBad = java.util.Collections.synchronizedSet(HashSet<String>())
    private val logoPool = java.util.concurrent.Executors.newFixedThreadPool(3)

    private fun loadLogo(img: ImageView, badge: TextView, url: String) {
        img.tag = url
        if (url.isBlank() || !url.startsWith("http", true) || logoBad.contains(url)) return
        val hit = logoCache.get(url)
        if (hit != null) {
            img.setImageBitmap(hit)
            img.visibility = View.VISIBLE
            badge.visibility = View.GONE
            return
        }
        logoPool.execute {
            var bm: Bitmap? = null
            try {
                val c = fetchAllowingCloudflare(url)
                val bytes = c.inputStream.use { it.readBytes() }
                try { c.disconnect() } catch (e: Exception) { }
                if (bytes.size in 1..(2 * 1024 * 1024)) {
                    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
                    var step = 1
                    while (probe.outWidth / step > 160 || probe.outHeight / step > 160) step *= 2
                    bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = step })
                }
            } catch (e: Exception) { /* a logo is never worth a crash */ }
            if (bm == null) { logoBad.add(url); return@execute }
            logoCache.put(url, bm)
            val ready = bm
            runOnUiThread {
                if (img.tag == url) {
                    img.setImageBitmap(ready)
                    img.visibility = View.VISIBLE
                    badge.visibility = View.GONE
                }
            }
        }
    }

    private fun panelOn(): Boolean = panel.visibility == View.VISIBLE

    private fun openPanel() {
        if (locked) return
        closeChans()
        val w = resources.displayMetrics.widthPixels
        panel.layoutParams = (panel.layoutParams as FrameLayout.LayoutParams).apply {
            width = minOf(dp(360), (w * 0.62f).toInt())
        }
        fillPanel()
        panel.scrollTo(0, 0)
        panelScrim.visibility = View.VISIBLE
        panel.visibility = View.VISIBLE
        playerView.hideController()
        if (!panel.isInTouchMode) focusPanel(null)      /* TV remote: start on the chosen row */
    }

    private fun closePanel() {
        val wasOpen = panelOn()
        panel.visibility = View.GONE
        panelScrim.visibility = View.GONE
        /* TV remote only: back to the ⚙ button, so the next press has somewhere to go */
        if (wasOpen && !panel.isInTouchMode && !locked && !inPip &&
            playerLayer.visibility == View.VISIBLE) {
            playerView.showController()
            btnTracks.requestFocus()
        }
    }

    /** the remote's focus goes to the row it was on, else the chosen one, else the first */
    private fun focusPanel(key: Any?) {
        val rows = ArrayList<View>()
        collectRows(panelBox, rows)
        val target = rows.firstOrNull { key != null && it.tag == key }
            ?: rows.firstOrNull { it.isSelected }
            ?: rows.firstOrNull()
        target?.requestFocus()
    }

    private fun collectRows(g: ViewGroup, out: MutableList<View>) {
        for (i in 0 until g.childCount) {
            val v = g.getChildAt(i)
            if (v.isFocusable) out.add(v) else if (v is ViewGroup) collectRows(v, out)
        }
    }

    /** the settings list drawn again - later, when the finger lifts, if one is on the screen now */
    private fun fillPanel() {
        if (fingerDown && panelOn()) { panelStale = true; return }
        fillPanelNow()
    }

    /** what the stream offers right now, in three short lists */
    private fun fillPanelNow() {
        panelStale = false
        val box = panelBox
        val focusKey = panelBox.findFocus()?.tag
        box.removeAllViews()
        box.layoutDirection = if (uiLang == "en") View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        val p = player
        val groups: List<Tracks.Group> = try { p?.currentTracks?.groups } catch (e: Exception) { null } ?: emptyList()

        /* audio */
        box.addView(sectionTitle("🔊  " + tx("audio")))
        var n = 0
        for (g in groups) {
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                n++
                val f = g.getTrackFormat(i)
                box.addView(optionRow(audioLabel(f, n), g.isTrackSelected(i)) { chooseAudio(g, i) })
            }
        }
        if (n == 0) box.addView(noteRow("–"))
        else if (n == 1) box.addView(noteRow(tx("oneAudio")))

        /* subtitles */
        box.addView(sectionTitle("💬  " + tx("subs")))
        fillSubtitles(box, groups)

        /* quality */
        box.addView(sectionTitle("🎬  " + tx("quality")))
        val video = ArrayList<Pair<Tracks.Group, Int>>()
        for (g in groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length)
                if (g.isTrackSupported(i) && g.getTrackFormat(i).height > 0) video.add(Pair(g, i))
        }
        video.sortByDescending { (g, i) -> g.getTrackFormat(i).height * 100000L + maxOf(0, g.getTrackFormat(i).bitrate) / 1000 }
        val nowH = try { p?.videoFormat?.height ?: 0 } catch (e: Exception) { 0 }
        box.addView(optionRow(tx("auto") + (if (!qualityPinned && nowH > 0) "  ·  ${nowH}p" else ""), !qualityPinned) { qualityAuto() })
        if (video.size <= 1) box.addView(noteRow(tx("oneVideo")))
        else {
            val seen = HashSet<String>()
            for ((g, i) in video) {
                val lbl = qualityLabel(g.getTrackFormat(i))
                if (!seen.add(lbl)) continue
                box.addView(optionRow(lbl, qualityPinned && g.isTrackSelected(i)) { chooseQuality(g, i, lbl) })
            }
        }

        /* how fast it plays - films and series only */
        box.addView(sectionTitle("⏩  " + tx("speed")))
        if (isVod(currentUrl ?: "")) box.addView(speedRows())
        else box.addView(noteRow(tx("speedLive")))

        /* the sound carries on with the app away */
        box.addView(sectionTitle("🎧  " + tx("radio")))
        box.addView(optionRow(tx("radioOn"), radioOn()) { setRadio(!radioOn()) })
        box.addView(noteRow(tx("radioNote")))

        if (panelOn() && !panel.isInTouchMode) focusPanel(focusKey)
    }

    /** play exactly this track of its kind */
    private fun useTrack(g: Tracks.Group, i: Int): Boolean {
        val p = player ?: return false
        return try {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(g.type, false)
                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                .build()
            true
        } catch (e: Exception) { false }
    }

    private fun chooseAudio(g: Tracks.Group, i: Int) {
        if (!useTrack(g, i)) return
        val f = g.getTrackFormat(i)
        val lang = f.language
        val e = prefs().edit()
        if (lang.isNullOrBlank() || lang == C.LANGUAGE_UNDETERMINED) e.remove("audioLang") else e.putString("audioLang", lang)
        e.apply()
        closePanel()
        showHint(audioLabel(f, 1))
    }

    private fun chooseText(g: Tracks.Group, i: Int) {
        if (!useTrack(g, i)) return
        val f = g.getTrackFormat(i)
        val lang = f.language
        prefs().edit().putString("textLang",
            if (lang.isNullOrBlank() || lang == C.LANGUAGE_UNDETERMINED) C.LANGUAGE_UNDETERMINED else lang).apply()
        closePanel()
        showHint(textLabel(f, 1))
    }

    private fun subsOff() {
        val p = player ?: return
        try {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        } catch (e: Exception) { return }
        prefs().edit().putString("textLang", "off").apply()
        closePanel()
        showHint(tx("off"))
    }

    private fun chooseQuality(g: Tracks.Group, i: Int, label: String) {
        if (!useTrack(g, i)) return
        qualityPinned = true
        closePanel()
        showHint(label)
    }

    private fun qualityAuto() {
        val p = player ?: return
        try {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
        } catch (e: Exception) { return }
        qualityPinned = false
        closePanel()
        showHint(tx("auto"))
    }

    /** A new player starts with the language choices made before. With no
     *  choice made yet nothing is touched - exactly the old behaviour. */
    private fun applyTrackPrefs(p: ExoPlayer) {
        qualityPinned = false
        val pr = prefs()
        val audio = pr.getString("audioLang", null)
        val text = pr.getString("textLang", null)
        /* a subtitle the person chose on the film's page is shown, whatever was set before */
        val chosen = subsByUrl.values.flatten().firstOrNull { it.def }
        if (chosen != null) {
            try {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(chosen.lang)
                    .apply { if (audio != null) setPreferredAudioLanguage(audio) }
                    .build()
            } catch (e: Exception) { }
            return
        }
        if (audio == null && text == null) return
        try {
            val b = p.trackSelectionParameters.buildUpon()
            if (audio != null) b.setPreferredAudioLanguage(audio)
            when (text) {
                null -> {}
                "off" -> b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                C.LANGUAGE_UNDETERMINED -> {
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    b.setSelectUndeterminedTextLanguage(true)
                }
                else -> {
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    b.setPreferredTextLanguage(text)
                }
            }
            p.trackSelectionParameters = b.build()
        } catch (e: Exception) { /* keep the player's defaults */ }
    }

    // ---------------- swipe: brightness (left) / volume (right) ----------------

    /** Only while the player is on screen, unlocked, with the ⚙ panel and the
     *  channel list both closed - a list is there to be scrolled, and a finger
     *  moving up it must not be read as brightness or sound.
     *  Taps, the seek bar and the buttons get every touch exactly as before;
     *  only once a finger clearly moves up or down does the swipe take over. */
    private fun swipeAllowed(): Boolean =
        ::swipe.isInitialized && ::playerLayer.isInitialized && ::panel.isInitialized &&
            playerLayer.visibility == View.VISIBLE && !locked && !panelOn() &&
            !chansOn() && !inPip

    /* ---------- the controls hide by themselves ----------
       The player's own timer (controllerShowTimeoutMs) does not always
       restart: shown while a channel was still opening, or brought back by a
       button of ours, the controls could stay up until tapped away. This one
       is ours: AUTO_HIDE_MS after the last touch or key, while the picture
       plays, the controls and both bars go. While paused, with a panel or the
       channel list open, or with an error showing, they stay. */
    private val autoHide = Runnable { autoHideNow() }

    private fun armAutoHide() {
        handler.removeCallbacks(autoHide)
        if (::playerLayer.isInitialized && playerLayer.visibility == View.VISIBLE)
            handler.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    private fun autoHideNow() {
        if (playerLayer.visibility != View.VISIBLE || locked || inPip) return
        val p = player ?: return
        val playing = p.playWhenReady &&
            p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
        val busy = (::panel.isInitialized && panelOn()) || chansOn() || errorBox.visibility == View.VISIBLE
        if (!playing || busy) { armAutoHide(); return }      /* look again a little later */
        playerView.hideController()
        topBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (::playerLayer.isInitialized && playerLayer.visibility == View.VISIBLE) {
            armAutoHide()
            if (remoteKey(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------- the TV remote inside the player ----------------
    /*
     * A remote is a remote, not a mouse: every key does what it says on it, the way
     * a TV's own channels do. With nothing on screen over the picture:
     *   CH+ / CH-, Page up / down, ▲ / ▼     next / previous channel (or episode)
     *   0-9                                  type a channel's number, it opens by itself
     *   Last / Recall                        the channel before this one
     *   OK                                   live: the channel list; a film: the controls
     *   ◀ / ▶ (films)                        10 s back / 10 s forward
     *   Guide, Menu, ☰                       the channel list; Menu on a film: the ⚙ panel
     *   Info                                 show / hide the controls
     *   Subtitles (captions)                 the ⚙ panel
     *   Stop                                 close the player
     * With the controls showing, the arrows and OK move between their buttons as before,
     * and CH+ / CH- and the numbers still change the channel. The channel list and the
     * ⚙ panel keep their own arrows and OK. Media keys (Play/Pause, ⏪ ⏩) stay with the
     * player itself.
     */
    private var numBuf = ""
    private var prevChanUrl: String? = null
    private var lastChanUrl: String? = null
    private val numGo = Runnable {
        val n = numBuf; numBuf = ""
        if (playerLayer.visibility == View.VISIBLE) n.toIntOrNull()?.let { jumpToNumber(it) }
    }
    /** a key whose press was taken here: its release is taken too, so nothing under it reacts */
    private val keysTaken = HashSet<Int>()

    /** a box that does not say it is a TV, driven by a remote all the same (some projectors) */
    private var remoteSeen = false

    private fun remoteKey(e: android.view.KeyEvent): Boolean {
        val k = e.keyCode
        if (k in android.view.KeyEvent.KEYCODE_DPAD_UP..android.view.KeyEvent.KEYCODE_DPAD_CENTER) remoteSeen = true
        if (e.action == android.view.KeyEvent.ACTION_UP) return keysTaken.remove(k)
        if (e.action != android.view.KeyEvent.ACTION_DOWN) return false
        if (locked || inPip) return false
        val took = remoteDown(e)
        if (took) keysTaken.add(k)
        return took
    }

    private fun remoteDown(e: android.view.KeyEvent): Boolean {
        val k = e.keyCode
        val p = player ?: return false
        val live = !isVod(currentUrl ?: "")
        val shown = playerView.isControllerFullyVisible
        val overlay = chansOn() || panelOn()
        fun done(act: () -> Unit): Boolean { act(); return true }

        val digit = when (k) {
            in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> k - android.view.KeyEvent.KEYCODE_0
            in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> k - android.view.KeyEvent.KEYCODE_NUMPAD_0
            else -> -1
        }
        if (digit >= 0 && !panelOn()) return done { typeDigit(digit) }

        return when (k) {
            android.view.KeyEvent.KEYCODE_CHANNEL_UP, android.view.KeyEvent.KEYCODE_PAGE_UP ->
                if (overlay) false else done { zap(+1) }
            android.view.KeyEvent.KEYCODE_CHANNEL_DOWN, android.view.KeyEvent.KEYCODE_PAGE_DOWN ->
                if (overlay) false else done { zap(-1) }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> if (overlay) false else done { zap(+1) }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (overlay) false else done { zap(-1) }
            android.view.KeyEvent.KEYCODE_LAST_CHANNEL -> done { lastChannel() }
            android.view.KeyEvent.KEYCODE_MEDIA_STOP -> done { hideNativePlayer() }
            android.view.KeyEvent.KEYCODE_INFO -> if (overlay) false else done {
                if (playerView.isControllerFullyVisible) playerView.hideController() else showControls()
            }
            android.view.KeyEvent.KEYCODE_GUIDE, android.view.KeyEvent.KEYCODE_TV_CONTENTS_MENU ->
                done { if (chansOn()) closeChans() else openChans() }
            android.view.KeyEvent.KEYCODE_MENU ->
                done {
                    when {
                        chansOn() -> closeChans()
                        panelOn() -> closePanel()
                        live && chanAll.isNotEmpty() -> openChans()
                        else -> openPanel()
                    }
                }
            android.view.KeyEvent.KEYCODE_CAPTIONS -> done { if (panelOn()) closePanel() else openPanel() }
            /* only while nothing is over the picture: then the arrows and OK are the
               channel keys; with the controls up they move between the buttons */
            android.view.KeyEvent.KEYCODE_DPAD_UP -> if (overlay || shown || !live) false else done { zap(-1) }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (overlay || shown || !live) false else done { zap(+1) }
            android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (overlay || shown || e.repeatCount > 0) false
                else if (live && chanAll.isNotEmpty()) done { openChans() }
                else false                             /* a film: the player shows its controls */
            android.view.KeyEvent.KEYCODE_DPAD_LEFT ->
                if (overlay || shown || live) false else done { seekBy(p, -10_000) }
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT ->
                if (overlay || shown || live) false else done { seekBy(p, 10_000) }
            else -> false
        }
    }

    private fun showControls() {
        playerView.showController()
        focusPlayerForRemote()
    }

    private fun seekBy(p: ExoPlayer, ms: Long) {
        try {
            val dur = p.duration
            var to = p.currentPosition + ms
            if (to < 0) to = 0
            if (dur > 0 && to > dur - 1000) to = dur - 1000
            p.seekTo(to)
            showHint((if (ms < 0) "⏪ " else "⏩ ") + fmtTime(to) + (if (dur > 0) " / " + fmtTime(dur) else ""))
        } catch (e: Exception) { }
    }

    private fun fmtTime(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
               else String.format(java.util.Locale.US, "%d:%02d", m, sec)
    }

    /** one step along the list that is playing; a channel list goes round, a series stops at its ends */
    private fun zap(d: Int) {
        val p = player ?: return
        val n = urls.size
        if (n < 2) { showControls(); return }
        val i = p.currentMediaItemIndex
        val live = !isVod(currentUrl ?: "")
        var to = i + d
        if (to !in 0 until n) {
            if (!live) { showHint(titles.getOrNull(i) ?: ""); return }
            to = (to + n) % n
        }
        try { p.seekToDefaultPosition(to); p.playWhenReady = true } catch (e: Exception) { return }
        playerView.hideController()
        showHint(chanLabel(urls.getOrNull(to), titles.getOrNull(to)))
    }

    /** "12  Kurdistan 24": the number is the one the channel list shows */
    private fun chanLabel(u: String?, name: String?): String {
        val no = if (u == null) -1 else chanAll.indexOfFirst { it.u == u }
        return (if (no >= 0) (no + 1).toString() + "   " else "") + (name ?: "")
    }

    private fun typeDigit(d: Int) {
        if (numBuf.length >= 4) numBuf = ""
        numBuf += d.toString()
        handler.removeCallbacks(numGo)
        val n = numBuf.toIntOrNull() ?: 0
        val name = chanAll.getOrNull(n - 1)?.n
        showHint(numBuf + " _" + (if (name != null) "   $name" else ""))
        /* as many digits as the list has: the last one opens it at once */
        val enough = numBuf.length >= chanAll.size.toString().length && chanAll.isNotEmpty()
        handler.postDelayed(numGo, if (enough) 300L else 1500L)
    }

    /** the channel with this number in the channel list; with no list, this place in what is playing */
    private fun jumpToNumber(no: Int) {
        if (chanAll.isNotEmpty()) {
            val k = no - 1
            if (k !in chanAll.indices) { showHint("✕  $no"); return }
            openChannelAt(k)
            return
        }
        val p = player ?: return
        val k = no - 1
        if (k !in urls.indices) { showHint("✕  $no"); return }
        try { p.seekToDefaultPosition(k); p.playWhenReady = true } catch (e: Exception) { }
        showHint(chanLabel(urls[k], titles.getOrNull(k)))
    }

    /** chanAll[k], with next / previous walking the channels around it, as the list does */
    private fun openChannelAt(k: Int) {
        val ch = chanAll.getOrNull(k) ?: return
        val here = urls.indexOf(ch.u)
        closeChans()
        if (here >= 0) {
            try { player?.seekToDefaultPosition(here); player?.playWhenReady = true } catch (e: Exception) { }
        } else {
            vodSet = emptySet()
            val from = maxOf(0, k - 150)
            val to = minOf(chanAll.size, k + 150)
            val win = chanAll.subList(from, to)
            openQueue(win.map { it.u }, win.map { it.n },
                      win.map { it.ua }, win.map { it.rf }, k - from, 0L)
        }
        playerView.hideController()
        showHint(chanLabel(ch.u, ch.n))
    }

    /** Last / Recall: back to the channel watched before this one */
    private fun lastChannel() {
        val u = prevChanUrl ?: return
        val k = chanAll.indexOfFirst { it.u == u }
        if (k >= 0) { openChannelAt(k); return }
        val i = urls.indexOf(u)
        if (i >= 0) {
            try { player?.seekToDefaultPosition(i); player?.playWhenReady = true } catch (e: Exception) { }
            showHint(chanLabel(u, titles.getOrNull(i)))
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> fingerDown = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fingerDown = false
                /* after the tap itself has run (it is posted on lift), the list catches up */
                if (panelStale) pageTimer.postDelayed({ if (panelStale && !fingerDown && panelOn()) fillPanelNow() }, 60L)
            }
        }
        if (::playerLayer.isInitialized && playerLayer.visibility == View.VISIBLE) armAutoHide()
        if (!swipeAllowed()) {
            if (::swipe.isInitialized && ev.actionMasked == MotionEvent.ACTION_DOWN) swipe.end()
            return super.dispatchTouchEvent(ev)
        }
        val act = ev.actionMasked
        if (act == MotionEvent.ACTION_DOWN) {
            val d = window.decorView
            swipe.down(ev.x, ev.y, d.width.toFloat(), d.height.toFloat())
            return super.dispatchTouchEvent(ev)
        }
        if (swipe.kind == SwipeGesture.NONE) {
            if (act == MotionEvent.ACTION_MOVE && swipe.move(ev.x, ev.y, ev.pointerCount)) {
                startSwipe()
                /* the player underneath must not also take this as a tap */
                val c = MotionEvent.obtain(ev)
                c.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(c)
                c.recycle()
                return true
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) swipe.end()
            return super.dispatchTouchEvent(ev)
        }
        /* a swipe is running: it keeps the rest of this touch to itself */
        when (act) {
            MotionEvent.ACTION_MOVE -> updateSwipe(ev.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipe.end()
        }
        return true
    }

    private fun audio(): AudioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun systemBrightness(): Float =
        (try { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f }
         catch (e: Exception) { 0.5f }).coerceIn(0.01f, 1f)

    private fun setWindowBrightness(v: Float) {
        try {
            val lp = window.attributes
            lp.screenBrightness = v
            window.attributes = lp
        } catch (e: Exception) { /* brightness is a nicety, never a crash */ }
    }

    private fun startSwipe() {
        if (swipe.kind == SwipeGesture.BRIGHTNESS) {
            val cur = try { window.attributes.screenBrightness } catch (e: Exception) { -1f }
            swipeStartBright = if (cur >= 0f) cur else systemBrightness()
        } else {
            swipeStartVol = try { audio().getStreamVolume(AudioManager.STREAM_MUSIC) } catch (e: Exception) { 0 }
        }
    }

    private fun updateSwipe(y: Float) {
        val p = swipe.progress(y)
        if (swipe.kind == SwipeGesture.BRIGHTNESS) {
            val v = (swipeStartBright + p).coerceIn(0.01f, 1f)
            playerBrightness = v
            setWindowBrightness(v)
            showHint("☀︎  " + (v * 100).roundToInt() + "%")
        } else {
            try {
                val am = audio()
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (max <= 0) return
                val v = (swipeStartVol + p * max).roundToInt().coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                showHint((if (v == 0) "🔇" else "🔊") + "  " + (v * 100 / max) + "%")
            } catch (e: Exception) { /* volume is a nicety, never a crash */ }
        }
    }

    // ---------------- picture-in-picture (Android 8+) ----------------

    private fun inPipNow(): Boolean =
        inPip || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)

    /** the small window takes the picture's shape (Android allows 1:2.39 .. 2.39:1) */
    private fun pipRatio(): Rational {
        val vs = try { player?.videoSize } catch (e: Exception) { null }
        if (vs != null && vs.width > 0 && vs.height > 0) {
            val r = vs.width * vs.pixelWidthHeightRatio / vs.height
            if (r in 0.42f..2.38f) return Rational((r * 1000).roundToInt(), 1000)
        }
        return Rational(16, 9)
    }

    private fun pipParams(auto: Boolean): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val b = PictureInPictureParams.Builder().setAspectRatio(pipRatio())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setAutoEnterEnabled(auto)
        return b.build()
    }

    /** Android 12+: go small by itself on Home, but only while a video is open */
    private fun setPipAuto(on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try { pipParams(on)?.let { setPictureInPictureParams(it) } } catch (e: Exception) { /* no PiP here */ }
    }

    /** Android 8 - 11: Home while watching */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return     /* 12+ does it by itself */
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (radioOn()) return                                          /* sound only, no small window */
        if (!::playerLayer.isInitialized || playerLayer.visibility != View.VISIBLE || dead) return
        try {
            if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
            pipParams(false)?.let { enterPictureInPictureMode(it) }
        } catch (e: Exception) { /* no PiP here: it simply pauses, as before */ }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) { enterPipUi(); return }
        /* the small window was closed, or opened back to full screen */
        pipEndedAt = SystemClock.uptimeMillis()
        if (stopped) closeFromPip() else exitPipUi()
    }

    /** nothing to press in the small window: no bars, no buttons */
    private fun enterPipUi() {
        closePanel()
        if (locked) setLocked(false)
        playerView.hideController()
        playerView.useController = false
        topBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
        btnUnlock.visibility = View.GONE
        txtHint.visibility = View.GONE
    }

    private fun exitPipUi() {
        playerView.useController = true
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        playerView.showController()
    }

    /** the small window was closed: stop and go back to the app's pages */
    private fun closeFromPip() {
        inPip = false
        if (::playerLayer.isInitialized && playerLayer.visibility == View.VISIBLE) hideNativePlayer()
    }

    override fun onStart() {
        super.onStart()
        stopped = false
    }

    /**
     * The page keeps the posters it has already fetched so that moving between
     * Live TV, Films and Series does not fetch them all over again - this
     * panel's picture server forbids them being kept any other way. On a box
     * with little room to spare that is the first thing that should go, so the
     * system's own warning is passed straight through to it.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_RUNNING_LOW) return
        try { webView.evaluateJavascript("window.imgForget&&imgForget()", null) } catch (e: Exception) { }
    }

    override fun onStop() {
        super.onStop()
        stopped = true
        /* the small window was closed (Android may report its end just before this) */
        if (inPip || SystemClock.uptimeMillis() - pipEndedAt < 2000) { closeFromPip(); return }
        /* never keep playing unseen - onPause normally did this already.
           Radio mode is the one thing the user asked to go on hearing. */
        if (::playerLayer.isInitialized && playerLayer.visibility == View.VISIBLE) {
            reportPosition()
            if (!radioOn()) {
                player?.playWhenReady = false
                sleepPlayer()          /* and give the connection back to the account */
            }
        }
    }

    // ---------------- lifecycle ----------------

    override fun onPause() {
        super.onPause()
        reportPosition()
        if (inPipNow()) return                           /* the small window keeps playing */
        if (keepPlaying()) { startRadio(); return }       /* ...and so does radio mode */
        player?.playWhenReady = false
    }

    override fun onResume() {
        super.onResume()
        stopRadio()                                      /* back on screen: no notification */
        /* a Google Play update that was under way when the app went away
           carries on where it was */
        if (!canSelfInstall()) try { playUpdate(resumeOnly = true) } catch (e: Exception) { }
        if (playerLayer.visibility == View.VISIBLE) {
            wakePlayer()                                 /* opens the line again where it was */
            player?.playWhenReady = true
            setFullscreen(true)
            handler.removeCallbacks(posTicker)      /* never stack two tickers */
            handler.postDelayed(posTicker, 5000)
        }
    }

    override fun onDestroy() {
        EmbedSubs.detach(this)
        handler.removeCallbacksAndMessages(null)
        stopRadio()
        releaseSession()
        player?.release()
        player = null
        nowTitle = ""
        webView.destroy()
        super.onDestroy()
    }
}

/**
 * Decides whether a touch is an up / down swipe, and on which half of the
 * screen. No Android types in here, so it can be checked on its own.
 *  - a touch that starts in the top or bottom edge strip is left alone
 *    (that is where the phone's own swipes live)
 *  - a clear sideways move first (the seek bar) is left alone
 *  - two fingers are left alone
 */
class SwipeGesture(private val slopPx: Float, private val edgePx: Float) {
    companion object {
        const val NONE = 0
        const val BRIGHTNESS = 1
        const val VOLUME = 2
    }

    var kind = NONE
        private set
    private var side = NONE
    private var x0 = 0f
    private var y0 = 0f
    private var h = 1f
    private var tracking = false

    fun down(x: Float, y: Float, width: Float, height: Float) {
        kind = NONE
        x0 = x
        y0 = y
        h = if (height > 0f) height else 1f
        side = if (x < width / 2f) BRIGHTNESS else VOLUME
        tracking = height > 0f && y > edgePx && y < height - edgePx
    }

    /** true at the moment the swipe starts */
    fun move(x: Float, y: Float, pointers: Int): Boolean {
        if (!tracking || kind != NONE) return false
        if (pointers > 1) { tracking = false; return false }
        val dx = x - x0
        val dy = y - y0
        if (abs(dy) > slopPx && abs(dy) > abs(dx) * 1.5f) {
            kind = side
            y0 = y                       /* measure from here, so nothing jumps */
            return true
        }
        if (abs(dx) > slopPx * 2f) tracking = false
        return false
    }

    /** distance travelled since the swipe started, as a share of 3/4 of the
     *  screen height; up is positive */
    fun progress(y: Float): Float = (y0 - y) / (h * 0.75f)

    fun end() {
        kind = NONE
        tracking = false
    }
}
