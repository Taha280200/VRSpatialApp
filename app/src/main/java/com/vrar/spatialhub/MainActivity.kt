package com.vrar.spatialhub

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.os.*
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: FrameLayout
    private lateinit var offscreenContainer: FrameLayout
    private lateinit var mainWebView: WebView
    private lateinit var liveLeftContainer: FrameLayout
    private lateinit var liveRightMirror: MirrorOverlayView

    private val winMap = ConcurrentHashMap<String, OffscreenWin>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jpegExecutor = Executors.newSingleThreadExecutor()
    private var isVrSplitActive = false
    private var liveOverlayWinId: String? = null

    // يمنع كيبورد الأندرويد من تغطية الشاشات؛ الكتابة من كيبورد التطبيق
    class QuietWebView(context: Context) : WebView(context) {
        var allowIme = false
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
            if (allowIme) super.onCreateInputConnection(outAttrs) else null
        override fun onCheckIsTextEditor(): Boolean = allowIme && super.onCheckIsTextEditor()
    }

    data class OffscreenWin(
        val id: String,
        val webView: WebView,
        val width: Int,
        val height: Int,
        val bitmap: Bitmap,
        val canvas: Canvas = Canvas(bitmap),
        @Volatile var jpegBytes: ByteArray? = null,
        @Volatile var compressing: Boolean = false
    )

    private val captureRunnable = object : Runnable {
        override fun run() {
            winMap.values.forEach { win ->
                if (!win.compressing && win.id != liveOverlayWinId) {
                    val c = win.canvas
                    c.save()
                    c.drawColor(Color.WHITE)
                    c.scale(win.bitmap.width.toFloat() / win.width, win.bitmap.height.toFloat() / win.height)
                    // بدون هذا السطر تبقى الصورة على أعلى الصفحة بعد التمرير
                    c.translate(-win.webView.scrollX.toFloat(), -win.webView.scrollY.toFloat())
                    win.webView.draw(c)
                    c.restore()
                    win.compressing = true
                    val copy = win.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    jpegExecutor.execute {
                        try {
                            val out = ByteArrayOutputStream()
                            copy.compress(Bitmap.CompressFormat.JPEG, 85, out)
                            win.jpegBytes = out.toByteArray()
                        } finally {
                            copy.recycle()
                            win.compressing = false
                        }
                    }
                }
            }
            mainHandler.postDelayed(this, 66)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            rootLayout = FrameLayout(this)
            setContentView(rootLayout)

            requestMissingPermissions()
            rootLayout.post { enableImmersiveFullscreen() }

            offscreenContainer = FrameLayout(this)
            rootLayout.addView(offscreenContainer, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))

            mainWebView = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = true
                setBackgroundColor(Color.BLACK)
            }

            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
                .build()

            mainWebView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val path = request.url.path ?: ""
                    if (path.startsWith("/livewin/")) {
                        val id = path.removePrefix("/livewin/").substringBefore("?")
                        val bytes = winMap[id]?.jpegBytes ?: return null
                        return WebResourceResponse(
                            "image/jpeg", null, 200, "OK",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(bytes)
                        )
                    }
                    return assetLoader.shouldInterceptRequest(request.url)
                }
            }

            mainWebView.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { request.grant(request.resources) }
                }
            }

            mainWebView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            rootLayout.addView(mainWebView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))

            liveLeftContainer = FrameLayout(this).apply { visibility = View.GONE }
            rootLayout.addView(liveLeftContainer)

            liveRightMirror = MirrorOverlayView(this, liveLeftContainer).apply { visibility = View.GONE }
            rootLayout.addView(liveRightMirror)

            mainWebView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
            mainHandler.post(captureRunnable)
        } catch (t: Throwable) {
            val tv = TextView(this).apply {
                setTextColor(Color.RED)
                setBackgroundColor(Color.BLACK)
                setPadding(32, 32, 32, 32)
                text = "Error:\n${t.stackTraceToString()}"
            }
            setContentView(ScrollView(this).apply { addView(tv) })
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun setVrMode(enabled: Boolean) {
            runOnUiThread {
                isVrSplitActive = enabled
                updateLiveOverlayLayout()
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        @JavascriptInterface
        fun openWebWindow(id: String, url: String, portrait: Boolean) {
            runOnUiThread {
                closeWebWindowInternal(id)
                // حجم الصفحة بوحدة dp حتى يظهر الموقع مثل هاتف حقيقي
                val d = resources.displayMetrics.density
                val w = ((if (portrait) 430 else 800) * d).toInt()
                val h = if (portrait) w * 16 / 9 else w * 9 / 16
                val wv = QuietWebView(this@MainActivity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    webViewClient = object : WebViewClient() {
                        // تجاهل روابط intent:// وما شابه التي تحاول فتح تطبيقات خارجية
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val scheme = request.url.scheme
                            return scheme != "http" && scheme != "https"
                        }
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    loadUrl(url)
                }
                offscreenContainer.addView(wv, FrameLayout.LayoutParams(w, h))
                val bmp = Bitmap.createBitmap(
                    if (portrait) 900 else 1280, if (portrait) 1600 else 720, Bitmap.Config.ARGB_8888
                )
                winMap[id] = OffscreenWin(id, wv, w, h, bmp)
            }
        }

        // عند تغيير حجم الشاشة يعيد الموقع ترتيب نفسه على المقاس الجديد
        @JavascriptInterface
        fun resizeWebWindow(id: String, aspect: Float) {
            runOnUiThread {
                val old = winMap[id] ?: return@runOnUiThread
                if (liveOverlayWinId == id) return@runOnUiThread
                val a = aspect.coerceIn(0.4f, 2.6f)
                val d = resources.displayMetrics.density
                val w = if (a < 1f) (430 * d).toInt() else (500 * d * a).toInt()
                val h = if (a < 1f) (w / a).toInt() else (500 * d).toInt()
                val bw = if (a < 1f) (1600 * a).toInt() else 1280
                val bh = if (a < 1f) 1600 else (1280 / a).toInt()
                old.webView.layoutParams = FrameLayout.LayoutParams(w, h)
                winMap[id] = OffscreenWin(id, old.webView, w, h, Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888))
                old.bitmap.recycle()
            }
        }

        @JavascriptInterface
        fun closeWebWindow(id: String) {
            runOnUiThread { closeWebWindowInternal(id) }
        }

        @JavascriptInterface
        fun tapWebWindow(id: String, u: Float, v: Float) {
            runOnUiThread {
                val win = winMap[id] ?: return@runOnUiThread
                val x = u * win.width
                val y = (1f - v) * win.height
                val now = SystemClock.uptimeMillis()
                sendTouch(win.webView, now, MotionEvent.ACTION_DOWN, x, y)
                mainHandler.postDelayed({
                    if (winMap[id] === win) sendTouch(win.webView, now, MotionEvent.ACTION_UP, x, y)
                }, 60)
                mainHandler.postDelayed({
                    if (winMap[id] === win) showKeyboardIfTyping(win, id)
                }, 400)
            }
        }

        @JavascriptInterface
        fun scrollWebWindow(id: String, dy: Int) {
            runOnUiThread {
                val win = winMap[id] ?: return@runOnUiThread
                // سحبة إصبع حقيقية، تشتغل حتى داخل القوائم والمحادثات
                val limit = win.height * 0.6f
                val dist = (dy * resources.displayMetrics.density * 0.8f).coerceIn(-limit, limit)
                val x = win.width / 2f
                val startY = win.height / 2f + dist / 2f
                val now = SystemClock.uptimeMillis()
                sendTouch(win.webView, now, MotionEvent.ACTION_DOWN, x, startY)
                for (i in 1..10) {
                    mainHandler.postDelayed({
                        if (winMap[id] === win) sendTouch(win.webView, now, MotionEvent.ACTION_MOVE, x, startY - dist * i / 10f)
                    }, i * 16L)
                }
                mainHandler.postDelayed({
                    if (winMap[id] === win) sendTouch(win.webView, now, MotionEvent.ACTION_UP, x, startY - dist)
                }, 260L)
            }
        }

        @JavascriptInterface
        fun navWebWindow(id: String, action: String) {
            runOnUiThread {
                val wv = winMap[id]?.webView ?: return@runOnUiThread
                when (action) {
                    "back" -> if (wv.canGoBack()) wv.goBack()
                    "forward" -> if (wv.canGoForward()) wv.goForward()
                    "reload" -> wv.reload()
                }
            }
        }

        @JavascriptInterface
        fun loadUrlInWindow(id: String, url: String) {
            runOnUiThread { winMap[id]?.webView?.loadUrl(url) }
        }

        @JavascriptInterface
        fun typeInWindow(id: String, text: String) {
            runOnUiThread {
                val wv = winMap[id]?.webView ?: return@runOnUiThread
                if (text == "__ENTER__") {
                    wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                } else {
                    // execCommand يشتغل مع المواقع الحديثة (React) ومع حقول المحادثة
                    val js = if (text == "__BACKSPACE__") "document.execCommand('delete')"
                        else "document.execCommand('insertText', false, ${org.json.JSONObject.quote(text)})"
                    wv.evaluateJavascript(js, null)
                }
            }
        }

        @JavascriptInterface
        fun toggleLiveVideoOverlay(id: String) {
            runOnUiThread {
                val win = winMap[id] ?: return@runOnUiThread
                if (liveOverlayWinId == id) {
                    liveLeftContainer.removeAllViews()
                    liveLeftContainer.visibility = View.GONE
                    liveRightMirror.visibility = View.GONE
                    (win.webView.parent as? ViewGroup)?.removeView(win.webView)
                    offscreenContainer.addView(win.webView, FrameLayout.LayoutParams(win.width, win.height))
                    (win.webView as? QuietWebView)?.allowIme = false
                    liveOverlayWinId = null
                } else {
                    (win.webView as? QuietWebView)?.allowIme = true
                    liveOverlayWinId = id
                    liveLeftContainer.removeAllViews()
                    (win.webView.parent as? ViewGroup)?.removeView(win.webView)
                    val card = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(Color.parseColor("#E60F172A"))
                        setPadding(8, 8, 8, 8)
                    }
                    val closeBtn = Button(this@MainActivity).apply {
                        text = "العودة للشاشة المنحنية 3D ✖"
                        setOnClickListener { toggleLiveVideoOverlay(id) }
                    }
                    card.addView(closeBtn)
                    card.addView(win.webView, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
                    ))
                    liveLeftContainer.addView(card, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                    ))
                    liveLeftContainer.visibility = View.VISIBLE
                    updateLiveOverlayLayout()
                }
            }
        }
    }

    private fun showKeyboardIfTyping(win: OffscreenWin, id: String) {
        win.webView.evaluateJavascript(
            "(function(){var e=document.activeElement;return !!e&&(e.tagName==='INPUT'||e.tagName==='TEXTAREA'||e.isContentEditable)})()"
        ) { result ->
            if (result == "true") {
                mainWebView.evaluateJavascript("window.onInputFocus&&onInputFocus(${org.json.JSONObject.quote(id)})", null)
            }
        }
    }

    private fun sendTouch(view: View, downTime: Long, action: Int, x: Float, y: Float) {
        val e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        view.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun updateLiveOverlayLayout() {
        if (liveOverlayWinId == null) return
        val totalW = rootLayout.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = (rootLayout.height * 0.78).toInt()
        val topM = (rootLayout.height - h) / 2
        if (isVrSplitActive) {
            val half = totalW / 2
            liveLeftContainer.layoutParams = FrameLayout.LayoutParams(half - 24, h).apply {
                leftMargin = 12; topMargin = topM
            }
            liveRightMirror.layoutParams = FrameLayout.LayoutParams(half - 24, h).apply {
                leftMargin = half + 12; topMargin = topM
            }
            liveRightMirror.visibility = View.VISIBLE
        } else {
            val w = (totalW * 0.72).toInt()
            liveLeftContainer.layoutParams = FrameLayout.LayoutParams(w, h).apply {
                leftMargin = (totalW - w) / 2; topMargin = topM
            }
            liveRightMirror.visibility = View.GONE
        }
    }

    private fun closeWebWindowInternal(id: String) {
        if (liveOverlayWinId == id) {
            liveLeftContainer.removeAllViews()
            liveLeftContainer.visibility = View.GONE
            liveRightMirror.visibility = View.GONE
            liveOverlayWinId = null
        }
        winMap.remove(id)?.let { win ->
            (win.webView.parent as? ViewGroup)?.removeView(win.webView)
            win.webView.destroy()
            win.bitmap.recycle()
        }
    }

    class MirrorOverlayView(context: Context, private val source: View) : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (visibility == VISIBLE) {
                source.draw(canvas)
                postInvalidateOnAnimation()
            }
        }
    }

    private fun requestMissingPermissions() {
        val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(captureRunnable)
        winMap.keys.toList().forEach { closeWebWindowInternal(it) }
        super.onDestroy()
    }
}
