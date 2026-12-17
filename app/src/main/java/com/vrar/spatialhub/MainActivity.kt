package com.vrar.spatialhub

import android.Manifest
import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// المرحلة 1 و 2 من النسخة النيتف: كاميرا + VR + تتبع رأس + شاشة منحنية بموقع حي
private const val RADIUS = 2.4f
private const val SCREEN_W = 2.4f
private const val SCREEN_H = 1.35f
private const val WEB_W = 1280
private const val WEB_H = 720
private const val WEB_DPI = 240
private const val FOV = 70f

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

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var web: WebView? = null
    private var webSurface: Surface? = null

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
        add("رتب قدامي") { renderer.recenter = true }
        add("رجوع") { web?.let { if (it.canGoBack()) it.goBack() } }
        add("YouTube") { web?.loadUrl("https://m.youtube.com") }
        add("Google") { web?.loadUrl("https://www.google.com") }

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
        web?.onResume()
        openCamera()
    }

    override fun onPause() {
        resumed = false
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        closeCamera()
        web?.onPause()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        presentation?.dismiss()
        virtualDisplay?.release()
        web?.destroy()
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
        // عالم أندرويد محوره العلوي Z، وعالم الرسم محوره العلوي Y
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

    // ---------- الموقع الحي: WebView يرسم مباشرة على texture ----------
    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWeb(texture: SurfaceTexture) {
        texture.setDefaultBufferSize(WEB_W, WEB_H)
        val surface = Surface(texture)
        val existing = virtualDisplay
        if (existing != null) {
            existing.surface = surface
            webSurface?.release()
            webSurface = surface
            return
        }
        webSurface = surface
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay("spatial-web", WEB_W, WEB_H, WEB_DPI, surface, 0) ?: return
        virtualDisplay = vd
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
            loadUrl("https://m.youtube.com")
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(page, true)
        p.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        p.setContentView(page)
        p.show()
        presentation = p
        web = page
    }

    // ---------- اللمس واليدة ----------
    private fun sendWeb(action: Int, x: Float, y: Float) {
        val target = web ?: return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDown = now
        val e = MotionEvent.obtain(touchDown, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        target.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun tapAtGaze() {
        val p = renderer.hit(0f, 0f) ?: return
        sendWeb(MotionEvent.ACTION_DOWN, p.first, p.second)
        ui.postDelayed({ sendWeb(MotionEvent.ACTION_UP, p.first, p.second) }, 60)
    }

    private fun swipeAtGaze(dy: Float) {
        val x = WEB_W / 2f
        val start = WEB_H / 2f + dy / 2f
        sendWeb(MotionEvent.ACTION_DOWN, x, start)
        for (i in 1..10) ui.postDelayed({ sendWeb(MotionEvent.ACTION_MOVE, x, start - dy * i / 10f) }, i * 16L)
        ui.postDelayed({ sendWeb(MotionEvent.ACTION_UP, x, start - dy) }, 260L)
    }

    private fun onScreenTouch(e: MotionEvent) {
        // داخل النظارة: أي لمسة (زر النظارة) تضغط على مكان النظر
        if (renderer.vr) {
            if (e.actionMasked == MotionEvent.ACTION_UP) tapAtGaze()
            return
        }
        // خارج النظارة: الإصبع يلمس ويمرر داخل الشاشة المنحنية
        val nx = e.x / glView.width * 2f - 1f
        val ny = 1f - e.y / glView.height * 2f
        val p = renderer.hit(nx, ny)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (p != null) {
                touchingWeb = true
                sendWeb(MotionEvent.ACTION_DOWN, p.first, p.second)
            }
            MotionEvent.ACTION_MOVE -> if (touchingWeb && p != null) {
                sendWeb(MotionEvent.ACTION_MOVE, p.first, p.second)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (touchingWeb) {
                touchingWeb = false
                if (p != null) sendWeb(e.actionMasked, p.first, p.second)
                else sendWeb(MotionEvent.ACTION_CANCEL, 0f, 0f)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = event.keyCode == KeyEvent.KEYCODE_BUTTON_A || event.keyCode == KeyEvent.KEYCODE_BUTTON_Y ||
            event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1
        if (!handled) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_A -> tapAtGaze()
                KeyEvent.KEYCODE_BUTTON_Y -> renderer.recenter = true
                KeyEvent.KEYCODE_BUTTON_L1 -> swipeAtGaze(-350f)
                KeyEvent.KEYCODE_BUTTON_R1 -> swipeAtGaze(350f)
            }
        }
        return true
    }

    // ---------- الرسم ----------
    inner class SpatialRenderer : GLSurfaceView.Renderer {
        @Volatile var vr = false
        @Volatile var recenter = true
        @Volatile var rotation = Surface.ROTATION_90
        @Volatile private var hasHead = false

        private val head = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private val view = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        @Volatile private var screenYaw = 0f
        @Volatile private var width = 1
        @Volatile private var height = 1

        private var texProgram = 0
        private var colorProgram = 0
        private var cameraTex = 0
        private var webTex = 0
        private var camSt: SurfaceTexture? = null
        private var webSt: SurfaceTexture? = null

        private val camMatrix = FloatArray(16)
        private val webMatrix = FloatArray(16)
        private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        private val camPos = buffer(floatArrayOf(-1f, -1f, 0f, 1f, -1f, 0f, -1f, 1f, 0f, 1f, 1f, 0f))
        private val camUv = buffer(FloatArray(8))
        private val dot = buffer(FloatArray(12))
        private var meshPos = buffer(FloatArray(3))
        private var meshUv = buffer(FloatArray(2))
        private var meshCount = 0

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

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val vertex = "attribute vec3 aPos; attribute vec2 aUv; uniform mat4 uMvp; uniform mat4 uTex; varying vec2 vUv;" +
                "void main(){ gl_Position = uMvp * vec4(aPos,1.0); vUv = (uTex * vec4(aUv,0.0,1.0)).xy; }"
            texProgram = program(vertex,
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float; uniform samplerExternalOES sTex; varying vec2 vUv;" +
                "void main(){ gl_FragColor = texture2D(sTex, vUv); }")
            colorProgram = program("attribute vec3 aPos; void main(){ gl_Position = vec4(aPos,1.0); }",
                "precision mediump float; void main(){ gl_FragColor = vec4(1.0); }")

            cameraTex = externalTexture()
            webTex = externalTexture()
            val cam = SurfaceTexture(cameraTex)
            val page = SurfaceTexture(webTex)
            camSt = cam
            webSt = page
            buildMesh()

            ui.post {
                closeCamera()
                cameraTexture = cam
                openCamera()
                attachWeb(page)
            }
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            width = w
            height = h
        }

        override fun onDrawFrame(gl: GL10?) {
            val cam = camSt ?: return
            val page = webSt ?: return
            try {
                cam.updateTexImage()
                cam.getTransformMatrix(camMatrix)
                page.updateTexImage()
                page.getTransformMatrix(webMatrix)
            } catch (_: Exception) {
                return
            }

            synchronized(head) { System.arraycopy(head, 0, view, 0, 16) }
            if (recenter && hasHead) {
                // اتجاه النظر الحالي هو الصف الثالث من مصفوفة الرؤية بإشارة سالبة
                screenYaw = atan2(view[2], view[10]) * (180f / Math.PI.toFloat())
                recenter = false
            }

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

        private fun drawEye(left: Int, w: Int, eye: Float) {
            GLES20.glViewport(left, 0, w, height)
            val aspect = w.toFloat() / height

            updateCameraUv(aspect)
            drawTextured(cameraTex, camPos, camUv, 4, identity, camMatrix)

            val projection = FloatArray(16)
            Matrix.perspectiveM(projection, 0, FOV, aspect, 0.05f, 50f)
            val shift = FloatArray(16)
            Matrix.setIdentityM(shift, 0)
            Matrix.translateM(shift, 0, -eye, 0f, 0f)
            val eyeView = FloatArray(16)
            Matrix.multiplyMM(eyeView, 0, shift, 0, view, 0)
            Matrix.rotateM(eyeView, 0, screenYaw, 0f, 1f, 0f)
            val mvp = FloatArray(16)
            Matrix.multiplyMM(mvp, 0, projection, 0, eyeView, 0)
            drawTextured(webTex, meshPos, meshUv, meshCount, mvp, webMatrix)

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
                // تحويل إحداثيات الشاشة إلى الاتجاه الطبيعي للجهاز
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

        private fun drawTextured(texture: Int, pos: FloatBuffer, uv: FloatBuffer, count: Int,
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

        // شاشة منحنية مدورة الزوايا، مركز انحنائها عند المشاهد
        private fun buildMesh() {
            val corner = 0.07f
            val xs = ArrayList<Float>()
            for (i in 0..10) {
                val d = corner * (1f - cos(i / 10f * (Math.PI.toFloat() / 2f)))
                xs.add(-SCREEN_W / 2f + d)
                xs.add(SCREEN_W / 2f - d)
            }
            for (i in 1 until 40) xs.add(-SCREEN_W / 2f + corner + (SCREEN_W - 2f * corner) * i / 40f)
            xs.sort()
            val pos = FloatArray(xs.size * 6)
            val uv = FloatArray(xs.size * 4)
            for (i in xs.indices) {
                val x = xs[i]
                val dx = max(0f, kotlin.math.abs(x) - (SCREEN_W / 2f - corner))
                val half = SCREEN_H / 2f - corner + sqrt(max(0f, corner * corner - dx * dx))
                val px = RADIUS * sin(x / RADIUS)
                val pz = -RADIUS * cos(x / RADIUS)
                val u = (x + SCREEN_W / 2f) / SCREEN_W
                floatArrayOf(px, -half, pz, px, half, pz).copyInto(pos, i * 6)
                floatArrayOf(u, (SCREEN_H / 2f - half) / SCREEN_H, u, (SCREEN_H / 2f + half) / SCREEN_H)
                    .copyInto(uv, i * 4)
            }
            meshPos = buffer(pos)
            meshUv = buffer(uv)
            meshCount = xs.size * 2
        }

        // تقاطع شعاع من نقطة على الشاشة مع الشاشة المنحنية، والنتيجة بكسل داخل الموقع
        fun hit(nx: Float, ny: Float): Pair<Float, Float>? {
            val m = FloatArray(16)
            synchronized(head) { System.arraycopy(head, 0, m, 0, 16) }
            Matrix.rotateM(m, 0, screenYaw, 0f, 1f, 0f)
            val t = tan(FOV / 2f * (Math.PI.toFloat() / 180f))
            val aspect = width.toFloat() / height
            val ex = nx * t * aspect
            val ey = ny * t
            val ez = -1f
            // معكوس مصفوفة الدوران هو منقولها
            val dx = m[0] * ex + m[1] * ey + m[2] * ez
            val dy = m[4] * ex + m[5] * ey + m[6] * ez
            val dz = m[8] * ex + m[9] * ey + m[10] * ez
            val flat = sqrt(dx * dx + dz * dz)
            if (flat < 0.0001f) return null
            val scale = RADIUS / flat
            val arc = RADIUS * atan2(dx, -dz)
            val u = arc / SCREEN_W + 0.5f
            val v = dy * scale / SCREEN_H + 0.5f
            if (u < 0f || u > 1f || v < 0f || v > 1f) return null
            return Pair(u * WEB_W, (1f - v) * WEB_H)
        }

        private fun externalTexture(): Int {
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
    }
}
