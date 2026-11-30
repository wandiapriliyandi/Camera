package com.wandi.camera

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.graphics.drawable.GradientDrawable
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.ImageReader
import android.provider.MediaStore
import android.widget.ImageView
import android.view.Surface
import android.view.View
import android.widget.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.*
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class CameraActivity : Activity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: FilterRenderer
    private lateinit var greenDot: View
    private lateinit var galleryBtn: ImageButton
    private var lastPhotoUri: android.net.Uri? = null
    private lateinit var watermarkSwitch: Switch
    private var adj = Adjust()
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var sensorOrientation = 90
    private var previewW = 1280
    private var previewH = 720
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    @Volatile private var capturing = false
    private var zoomFactor = 1f
    private var activeArray: Rect? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private lateinit var zoomLabel: android.widget.TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        renderer = FilterRenderer(this) { tex, w, h -> startCamera(tex, w, h) }
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        renderer.glView = glView
        // Viewfinder is a 3:4 portrait frame (like a classic camera), NOT
        // full-screen 9:16 - Wandi's rule. Black bars hold the controls.
        val screenW = resources.displayMetrics.widthPixels
        val glParams = FrameLayout.LayoutParams(screenW, screenW * 4 / 3, Gravity.CENTER)
        root.addView(glView, glParams)

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 18, 24, 12); gravity = Gravity.CENTER_VERTICAL
        }
        val spinner = Spinner(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = 60f
                setColor(0xB3202020.toInt()); setStroke(2, 0x88FFFFFF.toInt())
            }
            setPadding(28, 6, 12, 6)
        }
        val names = FilterEngine.presets.map { it.first } +
            getSharedPreferences("mypresets", MODE_PRIVATE).all.keys.sorted().map { "My: $it" }
        spinner.adapter = ModernSpinnerAdapter(this, names)
        modernSpinner(spinner)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val name = names.getOrNull(pos) ?: return
                if (name.startsWith("My: ")) {
                    val csv = getSharedPreferences("mypresets", MODE_PRIVATE).getString(name.removePrefix("My: "), null) ?: return
                    adj.copyFrom(Adjust.fromCsv(csv))
                } else {
                    adj.copyFrom(FilterEngine.presets.first { it.first == name }.second)
                }
                renderer.setAdjust(adj)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        top.addView(TextView(this).apply { text = ""; })
        top.addView(spinner)
        val topParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        root.addView(top, topParams)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(28, 12, 28, 30); gravity = Gravity.CENTER_VERTICAL
        }
        val density = resources.displayMetrics.density
        fun dpv(v: Int) = (v * density).toInt()
        galleryBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_gallery)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xB3202020.toInt()); setStroke(2, 0x88FFFFFF.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dpv(54), dpv(54))
            // Opens the LAST photo taken (stock-camera behaviour), not the editor.
            setOnClickListener { openLastPhoto() }
        }
        bottom.addView(galleryBtn)
        val spacer1 = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        bottom.addView(spacer1)
        val shutter = ShutterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpv(78), dpv(78))
            setOnClickListener { takePhoto() }
        }
        bottom.addView(shutter)
        val spacer2 = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        bottom.addView(spacer2)
        watermarkSwitch = Switch(this).apply {
            text = "Time"; setTextColor(Color.WHITE); isChecked = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = 60f
                setColor(0xB3202020.toInt()); setStroke(2, 0x88FFFFFF.toInt())
            }
            setPadding(20, 6, 12, 6)
        }
        bottom.addView(watermarkSwitch)
        // Zoom rail (Wandi's layout order): a VERTICAL slider on the
        // RIGHT side of the screen, running top-to-bottom. Slide up =
        // zoom in. (Android SeekBar is horizontal, so it is rotated -90.)
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }
        zoomLabel = android.widget.TextView(this).apply {
            text = "1.0x"; setTextColor(Color.WHITE); textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(14, 7, 14, 7)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = 40f
                setColor(0xB3202020.toInt()); setStroke(2, 0x88FFFFFF.toInt())
            }
        }
        rail.addView(zoomLabel)
        val railBox = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpv(48), dpv(300)).apply { topMargin = 12 }
        }
        val zoomSeek = android.widget.SeekBar(this).apply {
            max = 700
            progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            layoutParams = android.widget.FrameLayout.LayoutParams(dpv(300), dpv(48), Gravity.CENTER)
            rotation = -90f
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    zoomFactor = 1f + progress / 100f
                    if (::zoomLabel.isInitialized) zoomLabel.text = String.format("%.1fx", zoomFactor)
                    refreshZoom()
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        }
        railBox.addView(zoomSeek)
        rail.addView(railBox)
        root.addView(rail, FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT or Gravity.CENTER_VERTICAL).apply { rightMargin = 4 })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        // Capture sign (Wandi's choice): a green dot at the TOP of the screen
        // that lights up when the shutter is pressed, then disappears.
        // No freeze, no flash.
        greenDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xFF2ECC71.toInt())
            }
            alpha = 0f
            val sz = (16 * resources.displayMetrics.density).toInt()
            layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = (14 * resources.displayMetrics.density).toInt()
            }
        }
        root.addView(greenDot)
        setContentView(root)
    }

    private fun onCaptured(raw: Bitmap) {
        var bmp = raw
        if (watermarkSwitch.isChecked) {
            bmp = raw.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(bmp)
            val stamp = SimpleDateFormat("dd MMM yyyy  HH:mm", Locale.getDefault()).format(Date())
            val tp = Paint().apply {
                color = Color.WHITE; textSize = bmp.width / 22f; isAntiAlias = true
                setShadowLayer(6f, 2f, 2f, Color.BLACK); typeface = Typeface.DEFAULT_BOLD
            }
            val tw = tp.measureText(stamp)
            canvas.drawText(stamp, bmp.width - tw - bmp.width * 0.03f, bmp.height - bmp.height * 0.03f, tp)
        }
        try {
            SaveHelper.saveJpeg(this, bmp)
            Toast.makeText(this, "Photo saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    // Digital zoom: crop the center of the sensor's active area. The same
    // crop is set on the preview and the capture request, so what Wandi
    // sees (and what focus/metering sees) is what gets saved.
    private fun applyZoom(builder: CaptureRequest.Builder) {
        val aa = activeArray ?: return
        if (zoomFactor <= 1.01f) { builder.set(CaptureRequest.SCALER_CROP_REGION, aa); return }
        val cw = (aa.width() / zoomFactor).toInt(); val ch = (aa.height() / zoomFactor).toInt()
        val left = aa.left + (aa.width() - cw) / 2; val top = aa.top + (aa.height() - ch) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cw, top + ch))
    }

    private fun refreshZoom() {
        val b = previewBuilder ?: return; val s = session ?: return
        applyZoom(b)
        try { s.setRepeatingRequest(b.build(), null, camHandler) } catch (e: Exception) {}
    }

    private fun takePhoto() {
        // Freeze the preview for a moment as the "photo taken" sign,
        // like a real camera app.
        // No freeze feature anymore (removed in v1.2.3 at Wandi's order -
        // the screen kept freezing after each photo).
        greenDot.animate().cancel()
        greenDot.animate().alpha(1f).setDuration(60).withEndAction {
            greenDot.animate().alpha(0f).setDuration(500).setStartDelay(250).start()
        }.start()
        val s = session ?: return
        val device = cameraDevice ?: return
        if (capturing) return
        capturing = true
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            previewSurface?.let { builder.addTarget(it) }
            imageReader?.surface?.let { builder.addTarget(it) }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            builder.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            applyZoom(builder)
            s.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {}, camHandler)
        } catch (e: Exception) { capturing = false }
    }

    private fun onJpeg(bytes: ByteArray) {
        capturing = false
        var src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        // Portrait output: if the JPEG pixels are landscape but EXIF says the
        // shot was rotated (90/270), rotate the bitmap so the file is portrait.
        try {
            val exif = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            val orient = exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
            val deg = when (orient) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (deg != 0f) {
                val m = android.graphics.Matrix().apply { postRotate(deg) }
                src = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            }
        } catch (e: Throwable) { }
        val wm = if (watermarkSwitch.isChecked)
            SimpleDateFormat("dd MMM yyyy  HH:mm", Locale.getDefault()).format(Date()) else null
        val out = FilterEngine.render(src, adj, wm)
        // Save HERE on the camera thread, NOT on the UI thread: compressing a
        // huge JPEG on the main thread blocked it for seconds, so the 1-second
        // unfreeze timer could not run and the screen stayed frozen (v1.2.0 bug).
        try {
            lastPhotoUri = SaveHelper.saveJpeg(this, out)
            runOnUiThread {
                Toast.makeText(this, "Photo saved (" + out.width + "x" + out.height + ")", Toast.LENGTH_SHORT).show()
                setGalleryThumb(out)
            }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "Save failed: " + e.message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun startCamera(textureId: Int, texW: Int, texH: Int) {
        // called on GL thread; texture size is view size, camera started below with its own size
        runOnUiThread { openCamera() }
    }

    private fun openCamera() {
        if (cameraDevice != null) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            // The phone has several back cameras (48MP main + ultrawide +
            // macro + depth). Pick the back camera with the LARGEST JPEG
            // size - that is the 48 MP main camera. Picking the first back
            // camera gave a small size (Wandi: saved size stayed under
            // 6000x8000).
            var camId: String? = null
            var bestArea = -1L
            for (id in manager.cameraIdList) {
                val ch = manager.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val m = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val js = m?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf()
                var area = 0L
                for (sz in js) { val a = sz.width.toLong() * sz.height; if (a > area) area = a }
                if (area > bestArea) { bestArea = area; camId = id }
            }
            if (camId == null) camId = manager.cameraIdList.firstOrNull() ?: return
            val chars = manager.getCameraCharacteristics(camId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf()
            var best = sizes.firstOrNull { kotlin.math.abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f && it.width <= 1920 }
            for (s in sizes) { if (kotlin.math.abs(s.width.toFloat() / s.height - 4f / 3f) < 0.02f && s.width <= 1920 && best != null && s.width * s.height > best.width * best.height) best = s }
            if (best == null) {
                best = sizes.firstOrNull()
                for (s in sizes) { if (s.width <= 1920 && s.height <= 1920 && best != null && s.width * s.height > best.width * best.height) best = s }
            }
            if (best != null) { previewW = best.width; previewH = best.height }
            renderer.texWidth = previewW; renderer.texHeight = previewH
            renderer.sensorOrientation = sensorOrientation
            renderer.displayRotationDeg = when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
            }
            camThread = HandlerThread("cam").apply { start() }
            camHandler = Handler(camThread!!.looper)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf()
            // Take the LARGEST JPEG size in the phone's list, any shape.
            // (The old 4:3 preference could skip a bigger size hiding in
            // another ratio. The list is the phone's hard limit - on the
            // Redmi 9T it topped at 2448x3264 for outside apps.)
            var big = jpegSizes.firstOrNull()
            for (sz in jpegSizes) { if (big != null && sz.width.toLong() * sz.height > big.width.toLong() * big.height) big = sz }
            if (big != null) {
                imageReader = ImageReader.newInstance(big.width, big.height, ImageFormat.JPEG, 2)
                imageReader?.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage()
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
                    image.close()
                    onJpeg(bytes)
                }, camHandler)
            }
            if (checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    val st = renderer.surfaceTexture ?: return
                    st.setDefaultBufferSize(previewW, previewH)
                    val surface = Surface(st)
                    previewSurface = surface
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    builder.addTarget(surface)
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    applyZoom(builder)
                    previewBuilder = builder
                    device.createCaptureSession(if (imageReader != null) listOf(surface, imageReader!!.surface) else listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try { s.setRepeatingRequest(builder.build(), null, camHandler) } catch (e: Exception) {}
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) {}
                    }, camHandler)
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); if (cameraDevice == device) cameraDevice = null }
                override fun onError(device: CameraDevice, error: Int) { device.close(); if (cameraDevice == device) cameraDevice = null }
            }, camHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun queryLatestPhotoUri(): android.net.Uri? {
        return try {
            val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            contentResolver.query(uri, arrayOf(MediaStore.Images.Media._ID), null, null,
                MediaStore.Images.Media.DATE_ADDED + " DESC")?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(uri, c.getLong(0)) else null
            }
        } catch (e: Exception) { null }
    }

    private fun openLastPhoto() {
        // Wandi's rule: the left button opens the EDITOR with the last
        // photo taken loaded, ready to edit - not a photo viewer.
        val uri = lastPhotoUri ?: queryLatestPhotoUri()
        if (uri == null) { finish(); return }
        try {
            startActivity(android.content.Intent(this, MainActivity::class.java).apply {
                putExtra("edit_uri", uri.toString())
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) { finish() }
    }

    private fun setGalleryThumb(bmp: Bitmap) {
        try {
            val sz = 240
            val scaled = Bitmap.createScaledBitmap(bmp, sz, sz, true)
            galleryBtn.setImageBitmap(scaled)
            galleryBtn.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            galleryBtn.clipToOutline = true
        } catch (e: Exception) { }
    }

    private fun refreshGalleryThumb() {
        if (lastPhotoUri == null) lastPhotoUri = queryLatestPhotoUri()
        val uri = lastPhotoUri ?: return
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val bmp = contentResolver.loadThumbnail(uri, android.util.Size(240, 240), null)
                setGalleryThumb(bmp)
            } catch (e: Exception) { }
        }
    }

    override fun onResume() {
        super.onResume(); glView.onResume()
        refreshGalleryThumb()
        // Camera reopens via onSurfaceCreated with the NEW SurfaceTexture.
        // (Reopening here used the stale pre-pause texture -> black screen
        // after switching apps.)
    }

    override fun onPause() {
        try { session?.close(); cameraDevice?.close() } catch (e: Exception) {}
        session = null; cameraDevice = null
        camThread?.quitSafely(); camThread = null
        glView.onPause(); super.onPause()
    }
}

class FilterRenderer(private val ctx: Context, private val onTextureReady: (Int, Int, Int) -> Unit) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {
    var surfaceTexture: SurfaceTexture? = null
    var glView: GLSurfaceView? = null
    var texWidth = 1280; var texHeight = 720
    var sensorOrientation = 90; var displayRotationDeg = 0
    private var texId = 0
    private var program = 0
    private var uTexLoc = 0; private var uMatLoc = 0
    private var uSat = 0; private var uCon = 0; private var uBri = 0; private var uWarm = 0; private var uTint = 0; private var uFade = 0
    @Volatile private var fSat = 1f; @Volatile private var fCon = 1f; @Volatile private var fBri = 0f
    @Volatile private var fWarm = 0f; @Volatile private var fTint = 0f; @Volatile private var fFade = 0f
    @Volatile private var captureCb: ((Bitmap) -> Unit)? = null
    private var viewW = 1; private var viewH = 1
    private val stMatrix = FloatArray(16)

    private val vertexShader = """
        attribute vec4 aPos; attribute vec2 aCoord; uniform mat4 uMat; varying vec2 vCoord;
        void main() { gl_Position = aPos; vCoord = (uMat * vec4(aCoord, 0.0, 1.0)).xy; }
    """
    private val fragmentShader = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float; varying vec2 vCoord; uniform samplerExternalOES uTex;
        uniform float uSat; uniform float uCon; uniform float uBri; uniform float uWarm; uniform float uTint; uniform float uFade;
        void main() {
            vec3 c = texture2D(uTex, vCoord).rgb;
            float l = dot(c, vec3(0.299, 0.587, 0.114));
            c = mix(vec3(l), c, uSat);
            c = (c - 0.5) * uCon * (1.0 - uFade * 0.25) + 0.5 + uBri + uFade * 0.2;
            c.r *= 1.0 + uWarm * 0.5 - uTint * 0.25;
            c.g *= 1.0 + uTint * 0.5;
            c.b *= 1.0 - uWarm * 0.5 - uTint * 0.25;
            gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
        }
    """

    fun setAdjust(a: Adjust) {
        fSat = 1f + a.saturation / 100f; fCon = 1f + a.contrast / 100f; fBri = a.brightness / 100f
        fWarm = a.warmth / 100f; fTint = a.tint / 100f; fFade = a.fade / 100f
    }

    fun requestCapture(cb: (Bitmap) -> Unit) { captureCb = cb; glView?.requestRender() }

    private fun loadShader(type: Int, code: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, code); GLES20.glCompileShader(s); return s
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val textures = IntArray(1); GLES20.glGenTextures(1, textures, 0); texId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        surfaceTexture = SurfaceTexture(texId)
        surfaceTexture?.setOnFrameAvailableListener(this)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, loadShader(GLES20.GL_VERTEX_SHADER, vertexShader))
        GLES20.glAttachShader(program, loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShader))
        GLES20.glLinkProgram(program)
        uTexLoc = GLES20.glGetUniformLocation(program, "uTex"); uMatLoc = GLES20.glGetUniformLocation(program, "uMat")
        uSat = GLES20.glGetUniformLocation(program, "uSat"); uCon = GLES20.glGetUniformLocation(program, "uCon")
        uBri = GLES20.glGetUniformLocation(program, "uBri"); uWarm = GLES20.glGetUniformLocation(program, "uWarm")
        uTint = GLES20.glGetUniformLocation(program, "uTint"); uFade = GLES20.glGetUniformLocation(program, "uFade")
        onTextureReady(texId, texWidth, texHeight)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width; viewH = height; GLES20.glViewport(0, 0, width, height)
    }

    override fun onFrameAvailable(st: SurfaceTexture?) { glView?.requestRender() }

    override fun onDrawFrame(gl: GL10?) {
        surfaceTexture?.updateTexImage()
        surfaceTexture?.getTransformMatrix(stMatrix)
        // build rotation + center-crop matrix
        val total = (sensorOrientation - displayRotationDeg + 360) % 360
        val rot = FloatArray(16); Matrix.setIdentityM(rot, 0)
        Matrix.translateM(rot, 0, 0.5f, 0.5f, 0f)
        // No extra rotation: the SurfaceTexture transform matrix from Camera2
        // already carries the sensor rotation. Rotating again turned the
        // preview 90 degrees (bug reported in v1.1.0/v1.1.1).
        // crop: after rotation, texture dims swap if 90/270
        val tw = if (total == 90 || total == 270) texHeight.toFloat() else texWidth.toFloat()
        val th = if (total == 90 || total == 270) texWidth.toFloat() else texHeight.toFloat()
        val ta = tw / th; val va = viewW.toFloat() / viewH
        var sx = 1f; var sy = 1f
        if (ta > va) sx = va / ta else sy = ta / va
        Matrix.scaleM(rot, 0, sx, sy, 1f)
        Matrix.translateM(rot, 0, -0.5f, -0.5f, 0f)
        val finalM = FloatArray(16); Matrix.multiplyMM(finalM, 0, stMatrix, 0, rot, 0)

        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val verts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val coords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        val vb = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); vb.put(verts); vb.position(0)
        val cb = ByteBuffer.allocateDirect(coords.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); cb.put(coords); cb.position(0)
        val aPos = GLES20.glGetAttribLocation(program, "aPos"); val aCoord = GLES20.glGetAttribLocation(program, "aCoord")
        GLES20.glEnableVertexAttribArray(aPos); GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vb)
        GLES20.glEnableVertexAttribArray(aCoord); GLES20.glVertexAttribPointer(aCoord, 2, GLES20.GL_FLOAT, false, 0, cb)
        GLES20.glUniformMatrix4fv(uMatLoc, 1, false, finalM, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uTexLoc, 0)
        GLES20.glUniform1f(uSat, fSat); GLES20.glUniform1f(uCon, fCon); GLES20.glUniform1f(uBri, fBri)
        GLES20.glUniform1f(uWarm, fWarm); GLES20.glUniform1f(uTint, fTint); GLES20.glUniform1f(uFade, fFade)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        val cbk = captureCb
        if (cbk != null) {
            captureCb = null
            val buf = ByteBuffer.allocateDirect(viewW * viewH * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, viewW, viewH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            val bmp = Bitmap.createBitmap(viewW, viewH, Bitmap.Config.ARGB_8888)
            buf.rewind(); bmp.copyPixelsFromBuffer(buf)
            val m = android.graphics.Matrix(); m.postScale(1f, -1f)
            val flipped = Bitmap.createBitmap(bmp, 0, 0, viewW, viewH, m, true)
            (ctx as Activity).runOnUiThread { cbk(flipped) }
        }
    }
}


class ShutterView(ctx: android.content.Context) : View(ctx) {
    private val ringPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 10f; isAntiAlias = true }
    private val innerPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL; isAntiAlias = true }
    init { isClickable = true; isFocusable = true }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f; val cy = height / 2f
        val rOuter = minOf(width, height) / 2f - 6f
        innerPaint.color = if (isPressed) 0xFFCCCCCC.toInt() else Color.WHITE
        canvas.drawCircle(cx, cy, rOuter - 12f, innerPaint)
        canvas.drawCircle(cx, cy, rOuter, ringPaint)
    }
    override fun setPressed(pressed: Boolean) { super.setPressed(pressed); invalidate() }
}
