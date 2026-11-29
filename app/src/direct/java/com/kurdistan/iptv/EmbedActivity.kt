package com.kurdistan.iptv

import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Movies Online: VidAPI's web player, full screen, inside the app.
 *
 * Only the GitHub build has this screen (app/src/direct); the page offers
 * Movies Online only when Android says it is there. The player stays on its
 * own pages: a pop-up or a new tab is refused, the main page is never sent to
 * another site, and nothing is downloaded. A thin bar at the top (title,
 * servers, close) shows on a touch or the Menu key and fades by itself.
 */
class EmbedActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var bar: LinearLayout
    private var srvBtn: TextView? = null
    private var closeBtn: TextView? = null

    private var spec = JSONObject()
    private var urls = listOf<String>()
    private var labels = listOf<String>()
    private var at = 0
    /* the sites this player may show as its main page */
    private val allowed = mutableSetOf("vaplayer.ru", "vidapi.xyz", "vidapi.site", "vidsrc.sh", "mv.andam.uk")

    /* a file the player asks for (its own "Upload subtitle file"): the answer goes here */
    private var fileCb: ValueCallback<Array<Uri>>? = null

    /* ---- the Kurdish subtitle: one small button beside the servers ----
       Tapped, the app's page finds the film's subtitles by the TMDB number in the player's
       address and makes the Kurdish one (as for a panel's film); it is then put into the
       player's own "Upload subtitle file". Nothing starts by itself and nothing pops up:
       the button only shows how far it is. */
    private var subBtn: TextView? = null
    private var subWhat: Array<String>? = null          /* kind, tmdb, season, episode */
    private var subId = ""
    private var subBusy = false
    private var subPath: String? = null
    private var subOnPlayer = false
    /* the player had no file box to fill: its next own "Upload subtitle file" gets this file */
    private var subArmedAt = 0L
    /* The subtitle files the web player itself has loaded on this server (address -> the page
       that asked for it), oldest first. Only looked at, never changed: when OpenSubtitles has
       no English yet for a new film or episode, the player's own English is what the Kurdish
       is made from. Filled on the WebView's own threads. */
    private val subSeen = java.util.Collections.synchronizedMap(LinkedHashMap<String, String>())

    private var custom: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private val ui = Handler(Looper.getMainLooper())
    private val fade = Runnable { hideBar() }

    private val isTv: Boolean by lazy {
        val m = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        m?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        spec = try { JSONObject(intent.getStringExtra(SPEC) ?: "{}") } catch (e: Exception) { JSONObject() }
        urls = spec.optJSONArray("urls")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?.filter { it.startsWith("https://") || it.startsWith("http://") } ?: emptyList()
        labels = spec.optJSONArray("labels")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        if (urls.isEmpty()) { finish(); return }
        urls.forEach { u -> Uri.parse(u).host?.let { allowed.add(it.lowercase()) } }
        subWhat = Regex("/embed/(movie|tv)/(\\d+)(?:/(\\d+)/(\\d+))?").find(urls[0])?.let { m ->
            arrayOf(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { "1" }, m.groupValues[4].ifEmpty { "1" })
        }
        EmbedSubs.listener = { id, kind, value -> ui.post { onSub(id, kind, value) } }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)          /* window.open asks us - and is refused */
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            /* the phone's own Chrome, not "a web view inside an app" */
            userAgentString = userAgentString.replace("; wv", "").replace(Regex(" Version/\\d+(\\.\\d+)*"), "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.setDownloadListener { _, _, _, _, _ -> }     /* nothing is downloaded */

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (!req.isForMainFrame) return false     /* the player's own frames */
                val u = req.url
                val s = u.scheme?.lowercase() ?: return true
                if (s != "http" && s != "https") return true    /* intent://, market://: never */
                return !hostOk(u.host)                    /* an advert taking over the page: refused */
            }

            /* only noted (see subSeen): every request goes on to the player unchanged */
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                try { seeSub(req) } catch (e: Exception) { }
                return null
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                finish()
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean = false

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (custom != null) { callback.onCustomViewHidden(); return }
                custom = view
                customCb = callback
                root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                bar.bringToFront()
                immersive()
            }

            override fun onHideCustomView() = leaveCustom()

            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            /* The player's "Upload subtitle file" is a web file input, and a WebView shows no
               file picker unless the app opens one: the button did nothing. The phone's own
               picker opens now; only the file the person picks reaches the player (read once,
               by the player, in the page - nothing is kept or sent anywhere by the app). Any
               kind of file can be picked: .srt / .vtt / .ass have no common MIME type, and the
               player itself tells a subtitle from anything else. */
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>,
                                           params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = null
                val made = subPath
                if (made != null && subArmedAt > 0 && System.currentTimeMillis() - subArmedAt < 3 * 60_000L) {
                    subArmedAt = 0
                    val u = subUri(made)
                    if (u != null) {
                        cb.onReceiveValue(arrayOf(u))
                        subOnPlayer = true
                        subDraw()
                        return true
                    }
                }
                fileCb = cb
                val pick = Intent(Intent.ACTION_GET_CONTENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                return try {
                    startActivityForResult(Intent.createChooser(pick, params.title ?: "Subtitle file"), PICK_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    /* a TV with no file picker: the player is told nothing was picked */
                    fileCb = null
                    false
                }
            }
        }

        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bar = makeBar(spec.optString("title"), spec.optString("close", "Close"))
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        setContentView(root)
        immersive()

        open(0)
        showBar()
        web.requestFocus()
    }

    private fun hostOk(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return allowed.any { h == it || h.endsWith(".$it") }
    }

    private fun open(i: Int) {
        at = i.coerceIn(0, urls.size - 1)
        subOnPlayer = false
        subArmedAt = 0
        subSeen.clear()
        subDraw()
        srvBtn?.text = labels.getOrNull(at)?.takeIf { it.isNotBlank() } ?: "Server ${at + 1}"
        web.loadUrl(urls[at])
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /* ---------------- the Kurdish subtitle ---------------- */

    private fun subDraw(pct: Int = -1) {
        val b = subBtn ?: return
        b.text = when {
            subOnPlayer -> "$SUB_LABEL  ✓"
            subBusy -> if (pct > 0) "$SUB_LABEL  $pct%" else "$SUB_LABEL  …"
            else -> SUB_LABEL
        }
    }

    private fun subTap() {
        val path = subPath
        if (path != null && File(path).isFile) { subApply(path); return }
        if (subBusy) return                                   /* it is on its way: the button shows how far */
        val w = subWhat ?: return
        val id = "e" + System.nanoTime()
        subId = id
        subBusy = true
        subDraw()
        /* the player's own English goes along: the app's page uses it when OpenSubtitles has none */
        playerEnglish { en ->
            if (id != subId || isFinishing) return@playerEnglish
            val title = JSONObject.quote(spec.optString("title"))
            val code = "window.kiptvEmbedSub&&kiptvEmbedSub(" + JSONObject.quote(id) + "," + JSONObject.quote(w[0]) + "," +
                JSONObject.quote(w[1]) + "," + JSONObject.quote(w[2]) + "," + JSONObject.quote(w[3]) + "," + title + "," +
                JSONObject.quote(en) + ")"
            if (!EmbedSubs.ask(code)) { subBusy = false; subDraw(); note(SUB_NO_PAGE) }
        }
    }

    /** a subtitle file the player is loading: kept by address, the newest last, a few dozen at most */
    private fun seeSub(req: WebResourceRequest) {
        val u = req.url ?: return
        val s = u.scheme?.lowercase()
        if (s != "http" && s != "https") return
        val all = u.toString()
        if (all.length > 2000 || !SUB_FILE.containsMatchIn(all.lowercase())) return
        val ref = req.requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value ?: ""
        synchronized(subSeen) {
            subSeen.remove(all)
            subSeen[all] = ref
            while (subSeen.size > 40) subSeen.remove(subSeen.keys.first())
        }
    }

    /** The English the web player has, as subtitle text, or "" - first from the player's own
        text tracks in the page, else by fetching the subtitle file it loaded (an English one
        first, the newest first). Answers on the main thread. */
    private fun playerEnglish(done: (String) -> Unit) {
        var answered = false
        val answer = { t: String -> if (!answered) { answered = true; done(t) } }
        /* never more than a few seconds: without it the Kurdish is still tried from OpenSubtitles */
        ui.postDelayed({ answer("") }, 12_000L)
        val fromFiles = {
            val seen = synchronized(subSeen) { subSeen.entries.map { it.key to it.value } }.reversed()
                .filterNot { Uri.decode(it.first).lowercase().let { a -> KURDISH_HINT.containsMatchIn(a) || THUMBS_HINT.containsMatchIn(a) } }
            val list = seen.sortedByDescending { if (ENGLISH_HINT.containsMatchIn(Uri.decode(it.first).lowercase())) 1 else 0 }.take(3)
            if (list.isEmpty()) answer("")
            else {
                val ua = web.settings.userAgentString
                val cookies = list.map { CookieManager.getInstance().getCookie(it.first) ?: "" }
                Thread {
                    var got = ""
                    for ((k, f) in list.withIndex()) {
                        got = fetchText(f.first, f.second, ua, cookies[k])
                        if (got.isNotEmpty()) break
                    }
                    ui.post { answer(got) }
                }.start()
            }
        }
        try {
            web.evaluateJavascript(TRACKS_JS) { r ->
                val t = try { JSONTokener(r ?: "").nextValue() as? String ?: "" } catch (e: Exception) { "" }
                if (t.contains("-->")) answer(t) else fromFiles()
            }
        } catch (e: Exception) { fromFiles() }
    }

    /** one subtitle file, asked for as the player asked for it; "" when it is not one */
    private fun fetchText(url: String, referer: String, ua: String, cookie: String): String = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", ua)
        if (referer.isNotEmpty()) c.setRequestProperty("Referer", referer)
        if (cookie.isNotEmpty()) c.setRequestProperty("Cookie", cookie)
        try {
            if (c.responseCode !in 200..299) "" else {
                val bytes = c.inputStream.use { inp ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > 3_000_000) break         /* no subtitle is this big */
                    }
                    out.toByteArray()
                }
                val t = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
                /* a seek-bar picture list (.vtt of image addresses) is not a subtitle */
                if (t.contains("-->") && !PICTURES.containsMatchIn(t)) t else ""
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { "" }

    private fun onSub(id: String, kind: String, value: String) {
        if (id != subId || isFinishing) return
        when (kind) {
            "p" -> if (subBusy) subDraw(value.toIntOrNull() ?: -1)
            "r" -> {
                subBusy = false
                if (value.isBlank() || !File(value).isFile) { subDraw(); note(SUB_FAILED); return }
                subPath = value
                subApply(value)
            }
            "f" -> { subBusy = false; subDraw(); note(value.ifBlank { SUB_FAILED }.take(120)) }
        }
    }

    /** the file into the player's own file box; when it has none to fill, its next "Upload subtitle file" gets it */
    private fun subApply(path: String) {
        val text = try { File(path).readText(Charsets.UTF_8) } catch (e: Exception) { "" }
        if (text.isBlank()) { note(SUB_FAILED); return }
        val name = (spec.optString("title").replace(Regex("[^\\p{L}\\p{N}]+"), ".").trim('.').ifEmpty { "subtitle" }).take(60) + ".Kurdish.srt"
        val js = "(function(t,n){try{var ins=document.querySelectorAll('input[type=file]');" +
            "for(var i=0;i<ins.length;i++){var a=(ins[i].accept||'').toLowerCase();" +
            /* a box for subtitles, or for any file - never one for pictures or video */
            "if(a&&!/(^|,)\\s*\\*(\\/\\*)?\\s*(,|$)|srt|vtt|\\.ass|ssa|\\.sub|text\\//.test(a))continue;" +
            "var dt=new DataTransfer();dt.items.add(new File([t],n,{type:'application/x-subrip'}));" +
            "ins[i].files=dt.files;ins[i].dispatchEvent(new Event('input',{bubbles:true}));" +
            "ins[i].dispatchEvent(new Event('change',{bubbles:true}));return 'ok'}return 'none'}catch(e){return 'none'}})(" +
            JSONObject.quote(text) + "," + JSONObject.quote(name) + ")"
        try {
            web.evaluateJavascript(js) { r ->
                if (r != null && r.contains("ok")) { subOnPlayer = true; subArmedAt = 0; subDraw(); note(SUB_ON) }
                else { subArmedAt = System.currentTimeMillis(); subDraw(); note(SUB_OPEN_CC) }
            }
        } catch (e: Exception) { subArmedAt = System.currentTimeMillis(); note(SUB_OPEN_CC) }
    }

    private fun subUri(path: String): Uri? = try {
        FileProvider.getUriForFile(this, "$packageName.fileprovider", File(path))
    } catch (e: Exception) { null }

    /** one short line at the foot of the screen, gone by itself */
    private fun note(text: String) {
        try { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() } catch (e: Exception) { }
    }

    private fun pill(text: String, strong: Boolean): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 13f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(7), dp(14), dp(7))
        isFocusable = true
        isClickable = true
        val bg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (strong) 0xFFE50914.toInt() else 0x33FFFFFF)
        }
        val on = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (strong) 0xFFFF2A35.toInt() else 0x66FFFFFF)
            setStroke(dp(2), Color.WHITE)
        }
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), on)
            addState(intArrayOf(android.R.attr.state_pressed), on)
            addState(intArrayOf(), bg)
        }
    }

    private fun makeBar(title: String, close: String): LinearLayout {
        val b = LinearLayout(this)
        b.orientation = LinearLayout.HORIZONTAL
        b.gravity = Gravity.CENTER_VERTICAL
        b.setPadding(dp(16), dp(12), dp(16), dp(18))
        b.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        val name = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        b.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (subWhat != null) {
            val k = pill(SUB_LABEL, false)
            k.setOnClickListener { subTap(); showBar() }
            subBtn = k
            b.addView(k, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        }
        if (urls.size > 1) {
            val s = pill("", false)
            s.setOnClickListener { open((at + 1) % urls.size); showBar() }
            srvBtn = s
            b.addView(s, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        }
        val c = pill(close, true)
        c.setOnClickListener { finish() }
        closeBtn = c
        b.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        return b
    }

    private fun showBar() {
        ui.removeCallbacks(fade)
        if (bar.visibility != View.VISIBLE) { bar.alpha = 0f; bar.visibility = View.VISIBLE }
        bar.animate().alpha(1f).setDuration(180).start()
        ui.postDelayed(fade, 3500)
    }

    private fun hideBar() {
        ui.removeCallbacks(fade)
        if (bar.hasFocus()) web.requestFocus()
        bar.animate().alpha(0f).setDuration(250).withEndAction { bar.visibility = View.GONE }.start()
    }

    private fun leaveCustom() {
        val v = custom ?: return
        root.removeView(v)
        custom = null
        customCb?.onCustomViewHidden()
        customCb = null
        immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::web.isInitialized) immersive()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) showBar()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        /* Menu / Info on a remote: the bar, with the focus on its first button */
        if (k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_INFO || k == KeyEvent.KEYCODE_GUIDE) {
            if (event.action == KeyEvent.ACTION_UP) {
                showBar()
                (srvBtn ?: closeBtn)?.requestFocus()
            }
            return true
        }
        if (k == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                when {
                    custom != null -> leaveCustom()
                    bar.visibility == View.VISIBLE && bar.hasFocus() -> hideBar()
                    else -> finish()
                }
            }
            return true
        }
        if (bar.visibility == View.VISIBLE && bar.hasFocus()) { ui.removeCallbacks(fade); ui.postDelayed(fade, 3500) }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Activity result of the file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == PICK_FILE) {
            /* read here rather than with FileChooserParams.parseResult, which goes through the
               WebView provider: one file, several, or none when the picker was closed */
            val got: Array<Uri>? = if (resultCode != RESULT_OK || data == null) null else {
                val list = ArrayList<Uri>()
                data.clipData?.let { c -> for (k in 0 until c.itemCount) c.getItemAt(k).uri?.let { list.add(it) } }
                if (list.isEmpty()) data.data?.let { list.add(it) }
                if (list.isEmpty()) null else list.toTypedArray()
            }
            fileCb?.onReceiveValue(got)
            fileCb = null
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onPause() {
        super.onPause()
        if (::web.isInitialized) web.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!::web.isInitialized) return              /* closed itself: nothing to play */
        web.onResume()
        immersive()
    }

    override fun onDestroy() {
        EmbedSubs.listener = null
        ui.removeCallbacksAndMessages(null)
        fileCb?.onReceiveValue(null)
        fileCb = null
        if (::web.isInitialized) {
            try {
                web.stopLoading()
                web.loadUrl("about:blank")
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
            } catch (e: Exception) { }
        }
        super.onDestroy()
    }

    companion object {
        const val SPEC = "spec"
        /* the button and its few words: Kurdish, for the Kurdish subtitle */
        private const val SUB_LABEL = "CC کوردی"
        private const val SUB_ON = "ژێرنووسی کوردی زیادکرا"
        private const val SUB_OPEN_CC = "ژێرنووسی کوردی ئامادەیە: CC ← Upload subtitle file دابگرە"
        private const val SUB_FAILED = "ژێرنووسی کوردی بۆ ئەم فیلمە دروست نەکرا"
        private const val SUB_NO_PAGE = "ئەپەکە دابخە و دووبارە بیکەرەوە، پاشان هەوڵ بدەرەوە"
        private const val PICK_FILE = 4107
        /* an address that is a subtitle file: .srt / .vtt, or one asked for in that form */
        private val SUB_FILE = Regex("\\.(srt|vtt)(\\?|#|$)|[?&](format|type|ext)=(srt|vtt)\\b")
        private val ENGLISH_HINT = Regex("(^|[^a-z])(en|eng|english)([^a-z]|$)")
        /* our own Kurdish file (once put into the player) is never taken for the English */
        private val KURDISH_HINT = Regex("ku-ai|kurdish|kurd|کورد")
        /* the .vtt files players use for the seek bar's little pictures */
        private val THUMBS_HINT = Regex("thumb|sprite|storyboard|preview")
        private val PICTURES = Regex("#xywh=|\\.(jpe?g|png|webp)(\\s|#|$)", RegexOption.IGNORE_CASE)
        /* the player's own subtitle tracks, read in the page: the English one (or the one
           showing), never our Kurdish one, as SubRip text - or "" */
        private const val TRACKS_JS = "(function(){" +
            "function p(v,n){v=String(v);while(v.length<n)v='0'+v;return v}" +
            "function f(s){var ms=Math.max(0,Math.round(s*1000));return p(Math.floor(ms/3600000),2)+':'+p(Math.floor(ms/60000)%60,2)+':'+p(Math.floor(ms/1000)%60,2)+','+p(ms%1000,3)}" +
            "try{var vs=document.querySelectorAll('video'),best='',bs=-1;" +
            "for(var i=0;i<vs.length;i++){var tt=vs[i].textTracks||[];" +
            "for(var j=0;j<tt.length;j++){var k=tt[j];" +
            "if(k.kind!='subtitles'&&k.kind!='captions')continue;" +
            "if(/ku-ai|kurd|\u06A9\u0648\u0631\u062F/i.test((k.label||'')+' '+(k.language||'')))continue;" +
            "var c=k.cues;if(!c||c.length<5)continue;" +
            "var sc=((/^en/i.test(k.language||'')||/english/i.test(k.label||''))?2:0)+(k.mode=='showing'?1:0);" +
            "if(sc<=bs)continue;var o=[];" +
            "for(var n=0;n<c.length;n++){var q=c[n],tx=q.text||'';if(!tx)continue;" +
            "o.push((o.length+1)+'\\n'+f(q.startTime)+' --> '+f(q.endTime)+'\\n'+tx)}" +
            "if(o.length>=5){bs=sc;best=o.join('\\n\\n')+'\\n'}}}" +
            "return best}catch(e){return ''}})()"
    }
}
