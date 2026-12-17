package com.vrar.spatialhub

import android.Manifest
import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.CopyOnWriteArrayList
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// المرحلة 3: قائمة تطبيقات + عدة شاشات حية + تحريك + تكبير حر + إغلاق
private const val RADIUS = 2.4f
private const val FOV = 70f
private const val DEG = 57.29578f
private const val DPI = 240

private const val K_SCREEN = 0
private const val K_HANDLE = 1
private const val K_CLOSE = 2
private const val K_CORNER = 3
private const val K_TOOLBAR = 4
private const val K_APP = 5
private const val K_DOCK = 6

class App(val name: String, val url: String, val color: Int, val glyph: String, val portrait: Boolean)

val APPS = listOf(
    App("YouTube", "https://m.youtube.com", Color.rgb(255, 0, 0), "▶", false),
    App("Google", "https://www.google.com", Color.rgb(66, 133, 244), "G", false),
    App("ChatGPT", "https://chatgpt.com", Color.rgb(16, 163, 127), "AI", true),
    App("WhatsApp", "https://web.whatsapp.com", Color.rgb(37, 211, 102), "W", true),
    App("TikTok", "https://www.tiktok.com", Color.rgb(20, 20, 20), "♪", true),
    App("Instagram", "https://www.instagram.com", Color.rgb(225, 48, 108), "◎", true),
    App("Claude", "https://claude.ai", Color.rgb(217, 119, 87), "✳", true),
    App("Gemini", "https://gemini.google.com", Color.rgb(90, 100, 240), "✦", true),
    App("Roblox", "https://www.roblox.com", Color.rgb(60, 60, 70), "▣", false),
    App("CrazyGames", "https://www.crazygames.com", Color.rgb(104, 66, 255), "CG", false)
)

class Win(val id: Int, val url: String, portrait: Boolean) {
    var tex = 0
    var st: SurfaceTexture? = null
    var surface: Surface? = null
    var vd: VirtualDisplay? = null
    var pres: Presentation? = null
    var web: WebView? = null
    @Volatile var ready = false
    @Volatile var pxW = if (portrait) 720 else 1280
    @Volatile var pxH = if (portrait) 1280 else 720
    @Volatile var w = if (portrait) 1.07f else 2.4f
    @Volatile var h = if (portrait) 1.9f else 1.35f
    @Volatile var yaw = 0f
    @Volatile var pitch = 0f
    @Volatile var meshDirty = true
    var meshPos: FloatBuffer? = null
    var meshUv: FloatBuffer? = null
    var meshCount = 0
    val texMatrix = FloatArray(16)
}

class Sprite(val bmp: Bitmap, val w: Float, val h: Float) {
    var tex = 0
}

class Ctl(val kind: Int, val sprite: Sprite, val model: FloatArray)

class Hit(val kind: Int, val win: Win?, val index: Int, val u: Float, val v: Float, val t: Float)

class Hold(val win: Win, val kind: Int, val touch: Boolean) {
    var dYaw = 0f
    var dPitch = 0f
    var ax0 = 0.1f
    var ay0 = 0.1f
    var w0 = 0f
    var h0 = 0f
    var still = 0f
    var moved = false
    var lastYaw = 0f
    var lastPitch = 0f
    var age = 0f
}

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var glView: GLSurfaceView
    private val renderer = SpatialRenderer()
    private val ui = Handler(Looper.getMainLooper())

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var cameraTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var opening = false
    private var resumed = false

    private var nextId = 1
    @Volatile var handOn = false
    @Volatile private var handBusy = false
    private var landmarker: HandLandmarker? = null
    private val handExec = Executors.newSingleThreadExecutor()
    private var pinching = false
    private var lostCount = 0
    private var curX = 0f
    private var curY = 0f
    private var curInit = false
    private var active: Win? = null
    private var touchWin: Win? = null
    private var touchingWeb = false
    private var touchDown = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            setOnTouchListener { _, e -> onScreenTouch(e); true }
        }

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun add(label: String, action: () -> Unit) {
            bar.addView(Button(this).apply {
                text = label
                isAllCaps = false
                isFocusable = false
                setOnClickListener { action() }
            })
        }
        add("VR") { renderer.vr = !renderer.vr }
        add("رتب قدامي") { renderer.recenter() }
        add("القائمة") { renderer.toggleLauncher() }
        add("رجوع") { active?.web?.let { if (it.canGoBack()) it.goBack() } }
        add("اليد") { toggleHands() }

        val root = FrameLayout(this)
        root.addView(glView)
        root.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ))
        setContentView(root)
        root.post { hideSystemBars() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        glView.onResume()
        hideSystemBars()
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensor != null) sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        renderer.wins.forEach { it.web?.onResume() }
        openCamera()
    }

    override fun onPause() {
        resumed = false
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        closeCamera()
        renderer.wins.forEach { it.web?.onPause() }
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        renderer.wins.forEach { w ->
            w.pres?.dismiss()
            w.vd?.release()
            w.web?.destroy()
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        openCamera()
    }

    // ---------- تتبع الرأس ----------
    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

    override fun onSensorChanged(event: SensorEvent) {
        val raw = FloatArray(16)
        val out = FloatArray(16)
        SensorManager.getRotationMatrixFromVector(raw, event.values)
        val rotation = displayRotation()
        renderer.rotation = rotation
        val axes = when (rotation) {
            Surface.ROTATION_90 -> Pair(SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X)
            Surface.ROTATION_180 -> Pair(SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y)
            Surface.ROTATION_270 -> Pair(SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X)
            else -> Pair(SensorManager.AXIS_X, SensorManager.AXIS_Y)
        }
        SensorManager.remapCoordinateSystem(raw, axes.first, axes.second, out)
        Matrix.rotateM(out, 0, 90f, 1f, 0f, 0f)
        renderer.setHead(out)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- الكاميرا ----------
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun openCamera() {
        val texture = cameraTexture ?: return
        if (!resumed || opening || camera != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: return
            texture.setDefaultBufferSize(1280, 720)
            val surface = Surface(texture)
            cameraSurface = surface
            opening = true
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    opening = false
                    if (!resumed) { device.close(); return }
                    camera = device
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        request.addTarget(surface)
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (camera !== device) return
                                session = s
                                try { s.setRepeatingRequest(request.build(), null, ui) } catch (_: Exception) {}
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        }, ui)
                    } catch (_: Exception) {}
                }
                override fun onDisconnected(device: CameraDevice) { opening = false; device.close(); camera = null }
                override fun onError(device: CameraDevice, error: Int) { opening = false; device.close(); camera = null }
            }, ui)
        } catch (_: Exception) {
            opening = false
        }
    }

    private fun closeCamera() {
        session?.close(); session = null
        camera?.close(); camera = null
        cameraSurface?.release(); cameraSurface = null
    }

    // ---------- الشاشات ----------
    fun openApp(index: Int) {
        val app = APPS.getOrNull(index) ?: return
        renderer.launcherVisible = false
        val win = Win(nextId++, app.url, app.portrait)
        win.yaw = renderer.freeYaw()
        active = win
        glView.queueEvent {
            win.tex = renderer.externalTexture()
            val st = SurfaceTexture(win.tex)
            st.setDefaultBufferSize(win.pxW, win.pxH)
            win.st = st
            ui.post { attachWin(win) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWin(win: Win) {
        val st = win.st ?: return
        val surface = Surface(st)
        win.surface = surface
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay("spatial-web-" + win.id, win.pxW, win.pxH, DPI, surface, 0) ?: return
        win.vd = vd
        val p = Presentation(this, vd.display)
        val page = WebView(p.context).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val scheme = request.url.scheme
                    return scheme != "http" && scheme != "https"
                }
            }
            loadUrl(win.url)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(page, true)
        p.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        p.setContentView(page)
        p.show()
        win.pres = p
        win.web = page
        win.ready = true
        renderer.wins.add(win)
    }

    fun closeWin(win: Win) {
        renderer.wins.remove(win)
        if (active === win) active = null
        win.ready = false
        win.pres?.dismiss()
        win.vd?.release()
        win.web?.destroy()
        win.surface?.release()
        val st = win.st
        val tex = win.tex
        glView.queueEvent {
            st?.release()
            if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    // عند تغيير الحجم يعيد الموقع ترتيب نفسه على المقاس الجديد
    fun resizeWeb(win: Win) {
        ui.post {
            val a = (win.w / win.h).coerceIn(0.45f, 2.6f)
            var pw: Int
            var ph: Int
            if (a >= 1f) { ph = 720; pw = (720 * a).toInt() } else { pw = 720; ph = (720 / a).toInt() }
            pw = min(pw, 1800) and 1.inv()
            ph = min(ph, 1800) and 1.inv()
            win.pxW = pw
            win.pxH = ph
            win.st?.setDefaultBufferSize(pw, ph)
            win.vd?.resize(pw, ph, DPI)
        }
    }

    // ---------- اللمس واليدة ----------
    private fun sendWeb(win: Win, action: Int, x: Float, y: Float) {
        val target = win.web ?: return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDown = now
        val e = MotionEvent.obtain(touchDown, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        target.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun swipeWin(win: Win, dy: Float) {
        val x = win.pxW / 2f
        val start = win.pxH / 2f + dy / 2f
        sendWeb(win, MotionEvent.ACTION_DOWN, x, start)
        for (i in 1..10) ui.postDelayed({ sendWeb(win, MotionEvent.ACTION_MOVE, x, start - dy * i / 10f) }, i * 16L)
        ui.postDelayed({ sendWeb(win, MotionEvent.ACTION_UP, x, start - dy) }, 260L)
    }

    fun act(h: Hit, touch: Boolean) {
        val win = h.win
        when (h.kind) {
            K_CLOSE -> if (win != null) closeWin(win)
            K_TOOLBAR -> if (win != null) {
                active = win
                when (h.index) {
                    0 -> win.web?.let { if (it.canGoBack()) it.goBack() }
                    1 -> swipeWin(win, win.pxH * 0.45f)
                    2 -> swipeWin(win, -win.pxH * 0.45f)
                    else -> win.web?.reload()
                }
            }
            K_APP -> openApp(h.index)
            K_DOCK -> renderer.launcherVisible = true
            K_HANDLE, K_CORNER -> if (win != null) {
                if (renderer.hold != null) renderer.endHold() else renderer.startHold(win, h.kind, touch)
            }
            K_SCREEN -> if (win != null) {
                active = win
                val x = h.u * win.pxW
                val y = (1f - h.v) * win.pxH
                sendWeb(win, MotionEvent.ACTION_DOWN, x, y)
                ui.postDelayed({ sendWeb(win, MotionEvent.ACTION_UP, x, y) }, 60L)
            }
        }
    }

    private fun tapAtGaze() {
        val h = renderer.pick(0f, 0f)
        if (h == null) {
            if (renderer.hold != null) renderer.endHold()
            return
        }
        act(h, false)
    }

    private fun onScreenTouch(e: MotionEvent) {
        // داخل النظارة: أي لمسة (زر النظارة) تضغط على مكان النظر
        if (renderer.vr) {
            if (e.actionMasked == MotionEvent.ACTION_UP) tapAtGaze()
            return
        }
        val nx = e.x / glView.width * 2f - 1f
        val ny = 1f - e.y / glView.height * 2f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> pointerDown(nx, ny)
            MotionEvent.ACTION_MOVE -> pointerMove(nx, ny)
            MotionEvent.ACTION_UP -> pointerUp(nx, ny, false)
            MotionEvent.ACTION_CANCEL -> pointerUp(nx, ny, true)
        }
    }

    // المؤشر قد يكون إصبعاً أو قرصة يد
    private fun pointerDown(nx: Float, ny: Float) {
        renderer.fingerX = nx
        renderer.fingerY = ny
        val h = renderer.pick(nx, ny) ?: return
        when (h.kind) {
            K_SCREEN -> {
                val win = h.win ?: return
                active = win
                touchWin = win
                touchingWeb = true
                sendWeb(win, MotionEvent.ACTION_DOWN, h.u * win.pxW, (1f - h.v) * win.pxH)
            }
            K_HANDLE, K_CORNER -> h.win?.let { renderer.startHold(it, h.kind, true) }
            else -> act(h, true)
        }
    }

    private fun pointerMove(nx: Float, ny: Float) {
        renderer.fingerX = nx
        renderer.fingerY = ny
        val win = touchWin
        if (touchingWeb && win != null) {
            val h = renderer.pick(nx, ny)
            if (h != null && h.kind == K_SCREEN && h.win === win) {
                sendWeb(win, MotionEvent.ACTION_MOVE, h.u * win.pxW, (1f - h.v) * win.pxH)
            }
        }
    }

    private fun pointerUp(nx: Float, ny: Float, cancel: Boolean) {
        renderer.fingerX = nx
        renderer.fingerY = ny
        val win = touchWin
        if (touchingWeb && win != null) {
            val h = renderer.pick(nx, ny)
            if (!cancel && h != null && h.kind == K_SCREEN && h.win === win) {
                sendWeb(win, MotionEvent.ACTION_UP, h.u * win.pxW, (1f - h.v) * win.pxH)
            } else {
                sendWeb(win, MotionEvent.ACTION_CANCEL, 0f, 0f)
            }
        }
        touchingWeb = false
        touchWin = null
        val hold = renderer.hold
        if (hold != null && hold.touch) renderer.endHold()
    }

    // ---------- تتبع اليد ----------
    private fun toggleHands() {
        handOn = !handOn
        if (!handOn) {
            renderer.handDots = null
            if (pinching) { pinching = false; pointerUp(curX, curY, true) }
        } else {
            Toast.makeText(this, "تتبع اليد: اقرص بالإبهام والسبابة للضغط", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadLandmarker(): HandLandmarker? {
        landmarker?.let { return it }
        return try {
            val bytes = assets.open("hand_landmarker.task").use { it.readBytes() }
            val buf = ByteBuffer.allocateDirect(bytes.size)
            buf.put(bytes)
            buf.rewind()
            val base = BaseOptions.builder().setModelAssetBuffer(buf).build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(1)
                .build()
            HandLandmarker.createFromOptions(this, options).also { landmarker = it }
        } catch (e: Throwable) {
            handOn = false
            ui.post { Toast.makeText(this, "تعذر تحميل تتبع اليد: " + e.message, Toast.LENGTH_LONG).show() }
            null
        }
    }

    // تستدعى من خيط الرسم بصورة صغيرة من الكاميرا (320x180، RGBA، مقلوبة عمودياً)
    fun onHandFrame(raw: ByteArray) {
        handBusy = true
        handExec.execute {
            try {
                val lm = loadLandmarker() ?: return@execute
                val w = 320
                val h = 180
                val flipped = ByteArray(raw.size)
                for (r in 0 until h) System.arraycopy(raw, r * w * 4, flipped, (h - 1 - r) * w * 4, w * 4)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(flipped))
                handleResult(lm.detect(BitmapImageBuilder(bmp).build()))
            } catch (_: Throwable) {
            } finally {
                handBusy = false
            }
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val hands = result.landmarks()
        if (hands.isEmpty()) {
            lostCount++
            if (lostCount > 3) {
                renderer.handDots = null
                if (pinching) {
                    pinching = false
                    val px = curX
                    val py = curY
                    ui.post { pointerUp(px, py, true) }
                }
            }
            return
        }
        lostCount = 0
        val lm = hands[0]
        val aspect = renderer.viewAspect
        val image = 16f / 9f
        val kx = min(1f, aspect / image) * 0.5f
        val ky = min(1f, image / aspect) * 0.5f
        val dots = FloatArray(42)
        for (i in 0 until 21) {
            dots[i * 2] = (lm[i].x() - 0.5f) / kx
            dots[i * 2 + 1] = -(lm[i].y() - 0.5f) / ky
        }
        renderer.handDots = dots

        fun d(a: Int, b: Int): Float = hypot((lm[a].x() - lm[b].x()) * 16f, (lm[a].y() - lm[b].y()) * 9f)
        val ratio = d(4, 8) / max(d(0, 9), 0.01f)
        val tx = (dots[8] + dots[16]) / 2f
        val ty = (dots[9] + dots[17]) / 2f
        if (!curInit) { curX = tx; curY = ty; curInit = true }
        curX += (tx - curX) * 0.5f
        curY += (ty - curY) * 0.5f
        val px = curX
        val py = curY
        val now = if (pinching) ratio < 0.5f else ratio < 0.3f
        if (now && !pinching) {
            pinching = true
            ui.post { pointerDown(px, py) }
        } else if (!now && pinching) {
            pinching = false
            ui.post { pointerUp(px, py, false) }
        } else if (pinching) {
            ui.post { pointerMove(px, py) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        val handled = k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_Y ||
            k == KeyEvent.KEYCODE_BUTTON_X || k == KeyEvent.KEYCODE_BUTTON_L1 || k == KeyEvent.KEYCODE_BUTTON_R1
        if (!handled) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (k) {
                KeyEvent.KEYCODE_BUTTON_A -> tapAtGaze()
                KeyEvent.KEYCODE_BUTTON_Y -> renderer.recenter()
                KeyEvent.KEYCODE_BUTTON_X -> renderer.toggleLauncher()
                else -> {
                    val under = renderer.pick(0f, 0f)
                    val win = (if (under != null && under.kind == K_SCREEN) under.win else null) ?: active
                    if (win != null) swipeWin(win, (if (k == KeyEvent.KEYCODE_BUTTON_L1) -1f else 1f) * win.pxH * 0.45f)
                }
            }
        }
        return true
    }

    // ---------- الرسم ----------
    inner class SpatialRenderer : GLSurfaceView.Renderer {
        @Volatile var vr = false
        @Volatile var rotation = Surface.ROTATION_90
        @Volatile var launcherVisible = true
        @Volatile var launcherYaw = 0f
        @Volatile var dockYaw = 0f
        @Volatile var fingerX = 0f
        @Volatile var fingerY = 0f
        @Volatile var hold: Hold? = null
        @Volatile var viewAspect = 1.6f
        @Volatile var handDots: FloatArray? = null
        @Volatile private var hasHead = false
        @Volatile private var needCenter = true
        @Volatile private var width = 1
        @Volatile private var height = 1
        val wins = CopyOnWriteArrayList<Win>()

        private val head = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private val view = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        private var texProgram = 0
        private var spriteProgram = 0
        private var colorProgram = 0
        private var cameraTex = 0
        private var camSt: SurfaceTexture? = null
        private val camMatrix = FloatArray(16)
        private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        private val camPos = buffer(floatArrayOf(-1f, -1f, 0f, 1f, -1f, 0f, -1f, 1f, 0f, 1f, 1f, 0f))
        private val camUv = buffer(FloatArray(8))
        private val dot = buffer(FloatArray(12))
        private val quadPos = buffer(floatArrayOf(-0.5f, -0.5f, 0f, 0.5f, -0.5f, 0f, -0.5f, 0.5f, 0f, 0.5f, 0.5f, 0f))
        private val quadUv = buffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

        private var launcherSprite: Sprite? = null
        private var dockSprite: Sprite? = null
        private var toolbarSprite: Sprite? = null
        private var handleSprite: Sprite? = null
        private var closeSprite: Sprite? = null
        private var cornerSprite: Sprite? = null

        private var lastNs = 0L
        private var fbo = 0
        private var fboTex = 0
        private var lastCapture = 0L
        private val readBuf = ByteBuffer.allocateDirect(320 * 180 * 4).order(ByteOrder.nativeOrder())
        private val handBuf = buffer(FloatArray(21 * 6 * 3))
        private var dwellKey: String? = null
        private var dwellT = 0f
        private var dwellDone = false

        fun setHead(m: FloatArray) {
            synchronized(head) { System.arraycopy(m, 0, head, 0, 16) }
            hasHead = true
        }

        private fun buffer(data: FloatArray): FloatBuffer {
            val b = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            b.put(data)
            b.position(0)
            return b
        }

        private fun headCopy(): FloatArray {
            val m = FloatArray(16)
            synchronized(head) { System.arraycopy(head, 0, m, 0, 16) }
            return m
        }

        private fun headYaw(m: FloatArray): Float = atan2(m[2], m[10]) * DEG
        private fun headPitch(m: FloatArray): Float = asin((-m[6]).coerceIn(-1f, 1f)) * DEG

        fun freeYaw(): Float {
            val base = headYaw(headCopy())
            for (off in floatArrayOf(0f, 38f, -38f, 76f, -76f, 114f, -114f)) {
                val y = base + off
                if (wins.none { abs(angleDiff(it.yaw, y)) < 24f }) return y
            }
            return base
        }

        private fun angleDiff(a: Float, b: Float): Float {
            var d = (a - b) % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }

        fun recenter() {
            val y = headYaw(headCopy())
            launcherYaw = y
            dockYaw = y
            wins.forEachIndexed { i, w ->
                val order = floatArrayOf(0f, 38f, -38f, 76f, -76f, 114f, -114f)
                w.yaw = y + order[i % order.size]
                w.pitch = 0f
            }
        }

        fun toggleLauncher() {
            launcherVisible = !launcherVisible
            if (launcherVisible) launcherYaw = headYaw(headCopy())
        }

        // ---- نماذج الأجسام ----
        private fun parentOf(win: Win): FloatArray {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            Matrix.rotateM(m, 0, win.yaw, 0f, 1f, 0f)
            Matrix.rotateM(m, 0, win.pitch, 1f, 0f, 0f)
            return m
        }

        private fun place(parent: FloatArray, xArc: Float, y: Float): FloatArray {
            val th = xArc / RADIUS
            val r = RADIUS - 0.04f
            val m = parent.copyOf()
            Matrix.translateM(m, 0, r * sin(th), y, -r * cos(th))
            Matrix.rotateM(m, 0, -th * DEG, 0f, 1f, 0f)
            return m
        }

        private fun launcherModel(): FloatArray {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            Matrix.rotateM(m, 0, launcherYaw, 0f, 1f, 0f)
            Matrix.rotateM(m, 0, 4f, 1f, 0f, 0f)
            Matrix.translateM(m, 0, 0f, 0f, -2.1f)
            return m
        }

        private fun dockModel(): FloatArray {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            Matrix.rotateM(m, 0, dockYaw, 0f, 1f, 0f)
            Matrix.rotateM(m, 0, -50f, 1f, 0f, 0f)
            Matrix.translateM(m, 0, 0f, 0f, -1.8f)
            return m
        }

        private fun controls(win: Win): List<Ctl> {
            val ts = toolbarSprite ?: return emptyList()
            val hs = handleSprite ?: return emptyList()
            val cs = closeSprite ?: return emptyList()
            val ks = cornerSprite ?: return emptyList()
            val p = parentOf(win)
            val bottom = -win.h / 2f
            return listOf(
                Ctl(K_TOOLBAR, ts, place(p, 0f, bottom - 0.14f)),
                Ctl(K_HANDLE, hs, place(p, 0.06f, bottom - 0.31f)),
                Ctl(K_CLOSE, cs, place(p, -0.38f, bottom - 0.31f)),
                Ctl(K_CORNER, ks, place(p, win.w / 2f + 0.03f, bottom - 0.03f))
            )
        }

        // ---- الشعاع والتقاطع ----
        private fun rayWorld(nx: Float, ny: Float): FloatArray {
            val m = headCopy()
            val t = tan(FOV / 2f / DEG)
            val aspect = width.toFloat() / height
            val ex = nx * t * aspect
            val ey = ny * t
            val ez = -1f
            val dx = m[0] * ex + m[1] * ey + m[2] * ez
            val dy = m[4] * ex + m[5] * ey + m[6] * ez
            val dz = m[8] * ex + m[9] * ey + m[10] * ez
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            return floatArrayOf(dx / len, dy / len, dz / len)
        }

        // يعيد [t, u, v] أو null
        private fun spriteHit(model: FloatArray, w: Float, h: Float, d: FloatArray): FloatArray? {
            val inv = FloatArray(16)
            if (!Matrix.invertM(inv, 0, model, 0)) return null
            val dx = inv[0] * d[0] + inv[4] * d[1] + inv[8] * d[2]
            val dy = inv[1] * d[0] + inv[5] * d[1] + inv[9] * d[2]
            val dz = inv[2] * d[0] + inv[6] * d[1] + inv[10] * d[2]
            if (abs(dz) < 1e-5f) return null
            val t = -inv[14] / dz
            if (t <= 0f) return null
            val x = inv[12] + dx * t
            val y = inv[13] + dy * t
            if (abs(x) > w / 2f || abs(y) > h / 2f) return null
            return floatArrayOf(t, x / w + 0.5f, y / h + 0.5f)
        }

        private fun localDir(win: Win, d: FloatArray): FloatArray {
            val inv = FloatArray(16)
            Matrix.invertM(inv, 0, parentOf(win), 0)
            return floatArrayOf(
                inv[0] * d[0] + inv[4] * d[1] + inv[8] * d[2],
                inv[1] * d[0] + inv[5] * d[1] + inv[9] * d[2],
                inv[2] * d[0] + inv[6] * d[1] + inv[10] * d[2]
            )
        }

        fun pick(nx: Float, ny: Float): Hit? {
            val d = rayWorld(nx, ny)
            var best: Hit? = null
            var bestT = Float.MAX_VALUE
            fun consider(h: Hit) { if (h.t < bestT) { best = h; bestT = h.t } }

            if (launcherVisible) {
                val ls = launcherSprite
                if (ls != null) {
                    val r = spriteHit(launcherModel(), ls.w, ls.h, d)
                    if (r != null) {
                        val col = (r[1] * 5f).toInt().coerceIn(0, 4)
                        val row = ((1f - r[2]) * 2f).toInt().coerceIn(0, 1)
                        val idx = row * 5 + col
                        if (idx < APPS.size) consider(Hit(K_APP, null, idx, r[1], r[2], r[0] - 0.5f))
                    }
                }
            } else {
                val ds = dockSprite
                if (ds != null) {
                    val r = spriteHit(dockModel(), ds.w, ds.h, d)
                    if (r != null) consider(Hit(K_DOCK, null, 0, r[1], r[2], r[0]))
                }
            }

            for (win in wins) {
                if (!win.ready) continue
                for (c in controls(win)) {
                    val r = spriteHit(c.model, c.sprite.w, c.sprite.h, d) ?: continue
                    val idx = if (c.kind == K_TOOLBAR) (r[1] * 4f).toInt().coerceIn(0, 3) else 0
                    consider(Hit(c.kind, win, idx, r[1], r[2], r[0] - 0.05f))
                }
                val l = localDir(win, d)
                val flat = sqrt(l[0] * l[0] + l[2] * l[2])
                if (flat < 1e-4f || l[2] >= 0f) continue
                val arc = RADIUS * atan2(l[0], -l[2])
                val u = arc / win.w + 0.5f
                val v = l[1] * (RADIUS / flat) / win.h + 0.5f
                if (u in 0f..1f && v in 0f..1f) consider(Hit(K_SCREEN, win, 0, u, v, RADIUS / flat))
            }
            return best
        }

        // ---- التحريك والتكبير ----
        private fun angles(d: FloatArray): Pair<Float, Float> =
            Pair(atan2(-d[0], -d[2]) * DEG, asin(d[1].coerceIn(-1f, 1f)) * DEG)

        private fun localAngles(win: Win, d: FloatArray): Pair<Float, Float> {
            val l = localDir(win, d)
            val len = sqrt(l[0] * l[0] + l[1] * l[1] + l[2] * l[2])
            return Pair(abs(atan2(l[0], -l[2])), abs(asin((l[1] / len).coerceIn(-1f, 1f))))
        }

        private fun pointer(touch: Boolean): FloatArray =
            if (touch) rayWorld(fingerX, fingerY) else rayWorld(0f, 0f)

        fun startHold(win: Win, kind: Int, touch: Boolean) {
            val d = pointer(touch)
            val (yaw, pitch) = angles(d)
            val h = Hold(win, kind, touch)
            h.dYaw = angleDiff(win.yaw, yaw)
            h.dPitch = win.pitch - pitch
            h.lastYaw = yaw
            h.lastPitch = pitch
            h.w0 = win.w
            h.h0 = win.h
            val (ax, ay) = localAngles(win, d)
            h.ax0 = max(ax, 0.08f)
            h.ay0 = max(ay, 0.08f)
            hold = h
        }

        fun endHold() {
            val h = hold ?: return
            hold = null
            if (h.kind == K_CORNER) resizeWeb(h.win)
        }

        private fun updateHold(dt: Float) {
            val h = hold ?: return
            h.age += dt
            val d = pointer(h.touch)
            val (yaw, pitch) = angles(d)
            if (h.kind == K_HANDLE) {
                h.win.yaw = yaw + h.dYaw
                h.win.pitch = (pitch + h.dPitch).coerceIn(-40f, 50f)
            } else {
                val (ax, ay) = localAngles(h.win, d)
                h.win.w = (h.w0 * ax / h.ax0).coerceIn(0.7f, 4.5f)
                h.win.h = (h.h0 * ay / h.ay0).coerceIn(0.6f, 2.6f)
                h.win.meshDirty = true
            }
            if (!h.touch) {
                val speed = sqrt(angleDiff(yaw, h.lastYaw).let { it * it } + (pitch - h.lastPitch).let { it * it }) / max(dt, 0.001f)
                if (speed > 8f) { h.moved = true; h.still = 0f } else if (h.moved) h.still += dt
                if (h.still > 1.5f || (!h.moved && h.age > 6f)) endHold()
            }
            h.lastYaw = yaw
            h.lastPitch = pitch
        }

        // ---- الرسم ----
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val vertex = "attribute vec3 aPos; attribute vec2 aUv; uniform mat4 uMvp; uniform mat4 uTex; varying vec2 vUv;" +
                "void main(){ gl_Position = uMvp * vec4(aPos,1.0); vUv = (uTex * vec4(aUv,0.0,1.0)).xy; }"
            texProgram = program(vertex,
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float; uniform samplerExternalOES sTex; varying vec2 vUv;" +
                "void main(){ gl_FragColor = texture2D(sTex, vUv); }")
            spriteProgram = program(
                "attribute vec3 aPos; attribute vec2 aUv; uniform mat4 uMvp; varying vec2 vUv;" +
                    "void main(){ gl_Position = uMvp * vec4(aPos,1.0); vUv = aUv; }",
                "precision mediump float; uniform sampler2D sTex; varying vec2 vUv;" +
                    "void main(){ gl_FragColor = texture2D(sTex, vUv); }")
            colorProgram = program("attribute vec3 aPos; void main(){ gl_Position = vec4(aPos,1.0); }",
                "precision mediump float; void main(){ gl_FragColor = vec4(1.0); }")

            cameraTex = externalTexture()
            val cam = SurfaceTexture(cameraTex)
            camSt = cam

            launcherSprite = makeLauncher()
            dockSprite = makeDock()
            toolbarSprite = makeToolbar()
            handleSprite = makeHandle()
            closeSprite = makeClose()
            cornerSprite = makeCorner()

            ui.post {
                closeCamera()
                cameraTexture = cam
                openCamera()
            }
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            width = w
            height = h
        }

        override fun onDrawFrame(gl: GL10?) {
            val cam = camSt ?: return
            try {
                cam.updateTexImage()
                cam.getTransformMatrix(camMatrix)
                for (w in wins) {
                    if (!w.ready) continue
                    val st = w.st ?: continue
                    st.updateTexImage()
                    st.getTransformMatrix(w.texMatrix)
                }
            } catch (_: Exception) {
                return
            }

            val now = System.nanoTime()
            val dt = if (lastNs == 0L) 0.016f else ((now - lastNs) / 1e9f).coerceIn(0.001f, 0.1f)
            lastNs = now

            synchronized(head) { System.arraycopy(head, 0, view, 0, 16) }
            if (needCenter && hasHead) {
                val y = headYaw(view)
                launcherYaw = y
                dockYaw = y
                needCenter = false
            }

            viewAspect = if (vr) width / 2f / height else width.toFloat() / height
            if (handOn) captureHand()
            updateHold(dt)
            dwell(dt)

            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            if (vr) {
                val half = width / 2
                drawEye(0, half, -0.032f)
                drawEye(half, half, 0.032f)
            } else {
                drawEye(0, width, 0f)
            }
        }

        // يرسم الكاميرا كاملة بصورة صغيرة ويقرأ بكسلاتها لتتبع اليد
        private fun captureHand() {
            val nowMs = SystemClock.uptimeMillis()
            if (handBusy || nowMs - lastCapture < 70) return
            lastCapture = nowMs
            if (fbo == 0) {
                val t = IntArray(1)
                GLES20.glGenTextures(1, t, 0)
                fboTex = t[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 320, 180, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                val f = IntArray(1)
                GLES20.glGenFramebuffers(1, f, 0)
                fbo = f[0]
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glViewport(0, 0, 320, 180)
            GLES20.glDisable(GLES20.GL_BLEND)
            updateCameraUv(16f / 9f)
            drawOes(cameraTex, camPos, camUv, 4, identity, camMatrix)
            readBuf.clear()
            GLES20.glReadPixels(0, 0, 320, 180, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val raw = ByteArray(320 * 180 * 4)
            readBuf.rewind()
            readBuf.get(raw)
            onHandFrame(raw)
        }

        // ضغط بالنظر على الأزرار داخل النظارة
        private fun dwell(dt: Float) {
            if (!vr || hold != null) { dwellKey = null; return }
            val h = pick(0f, 0f)
            val key = if (h == null || h.kind == K_SCREEN) null else "" + h.kind + ":" + (h.win?.id ?: 0) + ":" + h.index
            if (key != dwellKey) {
                dwellKey = key
                dwellT = 0f
                dwellDone = false
            } else if (key != null && !dwellDone) {
                dwellT += dt
                if (dwellT >= 1f && h != null) {
                    dwellDone = true
                    ui.post { act(h, false) }
                }
            }
        }

        private fun drawEye(left: Int, w: Int, eye: Float) {
            GLES20.glViewport(left, 0, w, height)
            val aspect = w.toFloat() / height

            GLES20.glDisable(GLES20.GL_BLEND)
            updateCameraUv(aspect)
            drawOes(cameraTex, camPos, camUv, 4, identity, camMatrix)

            val projection = FloatArray(16)
            Matrix.perspectiveM(projection, 0, FOV, aspect, 0.05f, 50f)
            val shift = FloatArray(16)
            Matrix.setIdentityM(shift, 0)
            Matrix.translateM(shift, 0, -eye, 0f, 0f)
            val eyeView = FloatArray(16)
            Matrix.multiplyMM(eyeView, 0, shift, 0, view, 0)
            val base = FloatArray(16)
            Matrix.multiplyMM(base, 0, projection, 0, eyeView, 0)

            for (win in wins) {
                if (!win.ready) continue
                if (win.meshDirty || win.meshPos == null) buildMesh(win)
                val mvp = FloatArray(16)
                Matrix.multiplyMM(mvp, 0, base, 0, parentOf(win), 0)
                drawOes(win.tex, win.meshPos!!, win.meshUv!!, win.meshCount, mvp, win.texMatrix)
            }

            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            for (win in wins) {
                if (!win.ready) continue
                for (c in controls(win)) drawSprite(c.sprite, c.model, base)
            }
            if (launcherVisible) launcherSprite?.let { drawSprite(it, launcherModel(), base) }
            else dockSprite?.let { drawSprite(it, dockModel(), base) }
            GLES20.glDisable(GLES20.GL_BLEND)

            // نقاط اليد (إحداثياتها جاهزة لكل عين)
            val dots = handDots
            if (dots != null) {
                handBuf.position(0)
                for (i in 0 until 21) {
                    val r = if (i == 4 || i == 8) 0.022f else 0.012f
                    val x = dots[i * 2]
                    val y = dots[i * 2 + 1]
                    val rx = r / aspect
                    handBuf.put(floatArrayOf(x - rx, y - r, 0f, x + rx, y - r, 0f, x - rx, y + r, 0f,
                        x + rx, y - r, 0f, x + rx, y + r, 0f, x - rx, y + r, 0f))
                }
                handBuf.position(0)
                GLES20.glUseProgram(colorProgram)
                val ha = GLES20.glGetAttribLocation(colorProgram, "aPos")
                GLES20.glEnableVertexAttribArray(ha)
                GLES20.glVertexAttribPointer(ha, 3, GLES20.GL_FLOAT, false, 0, handBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 21 * 6)
                GLES20.glDisableVertexAttribArray(ha)
            }

            // مؤشر النظر
            val s = 0.008f
            val sx = s / aspect
            dot.position(0)
            dot.put(floatArrayOf(-sx, -s, 0f, sx, -s, 0f, -sx, s, 0f, sx, s, 0f))
            dot.position(0)
            GLES20.glUseProgram(colorProgram)
            val a = GLES20.glGetAttribLocation(colorProgram, "aPos")
            GLES20.glEnableVertexAttribArray(a)
            GLES20.glVertexAttribPointer(a, 3, GLES20.GL_FLOAT, false, 0, dot)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(a)
        }

        private fun updateCameraUv(viewAspect: Float) {
            val image = 16f / 9f
            val kx = min(1f, viewAspect / image) * 0.5f
            val ky = min(1f, image / max(viewAspect, 0.01f)) * 0.5f
            val corners = floatArrayOf(-kx, -ky, kx, -ky, -kx, ky, kx, ky)
            camUv.position(0)
            for (i in 0 until 4) {
                val sx = corners[i * 2]
                val sy = corners[i * 2 + 1]
                var nx = sx
                var ny = sy
                when (rotation) {
                    Surface.ROTATION_90 -> { nx = sy; ny = -sx }
                    Surface.ROTATION_180 -> { nx = -sx; ny = -sy }
                    Surface.ROTATION_270 -> { nx = -sy; ny = sx }
                }
                camUv.put(nx + 0.5f)
                camUv.put(ny + 0.5f)
            }
            camUv.position(0)
        }

        private fun drawOes(texture: Int, pos: FloatBuffer, uv: FloatBuffer, count: Int,
                            mvp: FloatArray, texMatrix: FloatArray) {
            GLES20.glUseProgram(texProgram)
            val aPos = GLES20.glGetAttribLocation(texProgram, "aPos")
            val aUv = GLES20.glGetAttribLocation(texProgram, "aUv")
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(texProgram, "sTex"), 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(texProgram, "uMvp"), 1, false, mvp, 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(texProgram, "uTex"), 1, false, texMatrix, 0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glEnableVertexAttribArray(aUv)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, pos)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uv)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, count)
            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aUv)
        }

        private fun drawSprite(sprite: Sprite, model: FloatArray, base: FloatArray) {
            if (sprite.tex == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                sprite.tex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sprite.tex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, sprite.bmp, 0)
            }
            val m = model.copyOf()
            Matrix.scaleM(m, 0, sprite.w, sprite.h, 1f)
            val mvp = FloatArray(16)
            Matrix.multiplyMM(mvp, 0, base, 0, m, 0)
            GLES20.glUseProgram(spriteProgram)
            val aPos = GLES20.glGetAttribLocation(spriteProgram, "aPos")
            val aUv = GLES20.glGetAttribLocation(spriteProgram, "aUv")
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sprite.tex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(spriteProgram, "sTex"), 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(spriteProgram, "uMvp"), 1, false, mvp, 0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glEnableVertexAttribArray(aUv)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, quadPos)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, quadUv)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aUv)
        }

        // شاشة منحنية مدورة الزوايا، مركز انحنائها عند المشاهد
        private fun buildMesh(win: Win) {
            win.meshDirty = false
            val ww = win.w
            val hh = win.h
            val corner = min(0.07f, min(ww, hh) / 4f)
            val xs = ArrayList<Float>()
            for (i in 0..10) {
                val d = corner * (1f - cos(i / 10f * (Math.PI.toFloat() / 2f)))
                xs.add(-ww / 2f + d)
                xs.add(ww / 2f - d)
            }
            val steps = max(12, (ww * 16f).toInt())
            for (i in 1 until steps) xs.add(-ww / 2f + corner + (ww - 2f * corner) * i / steps)
            xs.sort()
            val pos = FloatArray(xs.size * 6)
            val uv = FloatArray(xs.size * 4)
            for (i in xs.indices) {
                val x = xs[i]
                val dx = max(0f, abs(x) - (ww / 2f - corner))
                val half = hh / 2f - corner + sqrt(max(0f, corner * corner - dx * dx))
                val px = RADIUS * sin(x / RADIUS)
                val pz = -RADIUS * cos(x / RADIUS)
                val u = (x + ww / 2f) / ww
                floatArrayOf(px, -half, pz, px, half, pz).copyInto(pos, i * 6)
                floatArrayOf(u, (hh / 2f - half) / hh, u, (hh / 2f + half) / hh).copyInto(uv, i * 4)
            }
            win.meshPos = buffer(pos)
            win.meshUv = buffer(uv)
            win.meshCount = xs.size * 2
        }

        fun externalTexture(): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
            GLES20.glBindTexture(target, ids[0])
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            return ids[0]
        }

        private fun shader(type: Int, source: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, source)
            GLES20.glCompileShader(s)
            return s
        }

        private fun program(vertex: String, fragment: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(p)
            return p
        }

        // ---- رسم الأيقونات والقائمة بالـ Canvas ----
        private fun paint(color: Int, stroke: Float = 0f): Paint {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = color
            if (stroke > 0f) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = stroke
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
            }
            return p
        }

        private fun makeLauncher(): Sprite {
            val bmp = Bitmap.createBitmap(1500, 700, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawRoundRect(RectF(0f, 0f, 1500f, 700f), 70f, 70f, paint(Color.argb(215, 40, 40, 48)))
            val glyph = paint(Color.WHITE)
            glyph.textAlign = Paint.Align.CENTER
            glyph.textSize = 84f
            glyph.typeface = Typeface.DEFAULT_BOLD
            val label = paint(Color.WHITE)
            label.textAlign = Paint.Align.CENTER
            label.textSize = 40f
            APPS.forEachIndexed { i, a ->
                val cx = (i % 5) * 300f + 150f
                val cy = (i / 5) * 350f + 150f
                c.drawCircle(cx, cy, 90f, paint(a.color))
                glyph.color = if (a.name == "Google" || a.name == "Roblox") Color.WHITE else Color.WHITE
                val fm = glyph.fontMetrics
                c.drawText(a.glyph, cx, cy - (fm.ascent + fm.descent) / 2f, glyph)
                c.drawText(a.name, cx, cy + 150f, label)
            }
            return Sprite(bmp, 2.6f, 1.213f)
        }

        private fun makeDock(): Sprite {
            val bmp = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawCircle(80f, 80f, 74f, paint(Color.argb(225, 62, 62, 70)))
            val p = paint(Color.WHITE, 8f)
            for (x in 0..1) for (y in 0..1) {
                val l = 46f + x * 36f
                val t = 46f + y * 36f
                c.drawRoundRect(RectF(l, t, l + 28f, t + 28f), 7f, 7f, p)
            }
            return Sprite(bmp, 0.22f, 0.22f)
        }

        private fun makeToolbar(): Sprite {
            val bmp = Bitmap.createBitmap(640, 130, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawRoundRect(RectF(2f, 2f, 638f, 128f), 64f, 64f, paint(Color.argb(225, 62, 62, 70)))
            val p = paint(Color.WHITE, 9f)
            val cy = 65f
            // رجوع
            var cx = 80f
            c.drawLine(cx + 10f, cy - 24f, cx - 14f, cy, p); c.drawLine(cx - 14f, cy, cx + 10f, cy + 24f, p)
            // نزول
            cx = 240f
            c.drawLine(cx - 24f, cy - 10f, cx, cy + 14f, p); c.drawLine(cx, cy + 14f, cx + 24f, cy - 10f, p)
            // صعود
            cx = 400f
            c.drawLine(cx - 24f, cy + 10f, cx, cy - 14f, p); c.drawLine(cx, cy - 14f, cx + 24f, cy + 10f, p)
            // تحديث
            cx = 560f
            val oval = RectF(cx - 22f, cy - 22f, cx + 22f, cy + 22f)
            c.drawArc(oval, 40f, 280f, false, p)
            val path = Path()
            path.moveTo(cx + 30f, cy - 26f); path.lineTo(cx + 24f, cy - 6f); path.lineTo(cx + 6f, cy - 16f)
            c.drawPath(path, p)
            return Sprite(bmp, 0.64f, 0.13f)
        }

        private fun makeHandle(): Sprite {
            val bmp = Bitmap.createBitmap(500, 100, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawRoundRect(RectF(60f, 36f, 440f, 64f), 14f, 14f, paint(Color.argb(235, 255, 255, 255)))
            return Sprite(bmp, 0.5f, 0.1f)
        }

        private fun makeClose(): Sprite {
            val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawCircle(64f, 64f, 60f, paint(Color.argb(230, 70, 70, 78)))
            val p = paint(Color.WHITE, 9f)
            c.drawLine(40f, 40f, 88f, 88f, p)
            c.drawLine(88f, 40f, 40f, 88f, p)
            return Sprite(bmp, 0.12f, 0.12f)
        }

        private fun makeCorner(): Sprite {
            val bmp = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = paint(Color.WHITE, 16f)
            val path = Path()
            path.moveTo(124f, 24f)
            path.quadTo(124f, 124f, 24f, 124f)
            c.drawPath(path, p)
            return Sprite(bmp, 0.18f, 0.18f)
        }
    }
}
