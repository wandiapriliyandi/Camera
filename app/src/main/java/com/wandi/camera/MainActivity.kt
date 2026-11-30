package com.wandi.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.view.View
import android.view.MotionEvent
import android.view.Gravity
import android.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import android.view.ViewGroup
import android.graphics.drawable.GradientDrawable
import android.widget.*
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*

data class Adjust(var brightness: Int = 0, var contrast: Int = 0, var saturation: Int = 0,
                  var warmth: Int = 0, var tint: Int = 0, var fade: Int = 0) {
    fun copyFrom(o: Adjust) { brightness = o.brightness; contrast = o.contrast; saturation = o.saturation; warmth = o.warmth; tint = o.tint; fade = o.fade }
    fun toCsv() = "$brightness,$contrast,$saturation,$warmth,$tint,$fade"
    companion object { fun fromCsv(s: String): Adjust { val p = s.split(",").map { it.toInt() }; return Adjust(p[0], p[1], p[2], p[3], p[4], p[5]) } }
}

class MainActivity : Activity() {
    private lateinit var imageView: ImageView
    private lateinit var watermarkSwitch: Switch
    private lateinit var watermarkText: EditText
    private lateinit var presetSpinner: Spinner
    private lateinit var sdSwitch: Switch
    private lateinit var sdLabel: TextView
    private var original: Bitmap? = null
    private var adj = Adjust()
    private val sliders = mutableMapOf<String, SeekBar>()
    private lateinit var maskSpinner: Spinner
    private var maskChoice = "None"
    private var brushBitmap: Bitmap? = null
    private var painting = false
    private lateinit var infoCol: LinearLayout
    private var currentPhotoUri: Uri? = null
    private var hasTransparency = false
    private lateinit var removeBgBtn: Button
    private var presetNames: List<String> = listOf()
    private var applyingPreset = false

    companion object { var autoOpened = false }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(6), dp(14), dp(14)) }
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setBackgroundColor(0xFF111111.toInt())
            setImageResource(android.R.drawable.ic_menu_gallery)
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(Button(this).apply { text = "Camera"; setOnClickListener { openCamera() } })
        btnRow.addView(Button(this).apply { text = "Pick Photo"; setOnClickListener { pickPhoto() } })
        btnRow.addView(Button(this).apply { text = "Save"; setOnClickListener { savePhoto(false) } })
        btnRow.addView(Button(this).apply { text = "Share"; setOnClickListener { savePhoto(true) } })
        root.addView(btnRow)
        removeBgBtn = Button(this).apply {
            text = "Remove Background (AI)"
            setOnClickListener { removeBackground() }
        }
        root.addView(removeBgBtn)
        for (i in 0 until btnRow.childCount) {
            btnRow.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(3), dp(2), dp(3), dp(2))
            }
        }

        root.addView(TextView(this).apply { text = "Preset"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        presetSpinner = Spinner(this)
        modernSpinner(presetSpinner)
        root.addView(spinnerWithArrow(presetSpinner))
        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (applyingPreset) return
                applyPresetByName(presetNames.getOrNull(pos) ?: return)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshPresetSpinner()

        root.addView(TextView(this).apply { text = "Mask (where the preset works)"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        maskSpinner = Spinner(this)
        maskSpinner.adapter = ModernSpinnerAdapter(this,
            listOf("None", "Linear Top", "Linear Bottom", "Radial Center", "Radial Edges", "Brush"))
        modernSpinner(maskSpinner)
        maskSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                maskChoice = listOf("None", "Linear Top", "Linear Bottom", "Radial Center", "Radial Edges", "Brush")[pos]
                if (maskChoice == "Brush") ensureBrush()
                applyPreview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        root.addView(spinnerWithArrow(maskSpinner))
        val maskRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val paintBtn = Button(this).apply { text = "Paint Mask" }
        paintBtn.setOnClickListener {
            if (maskChoice == "Brush") {
                ensureBrush(); painting = !painting
                paintBtn.text = if (painting) "Painting: ON" else "Paint Mask"
            } else Toast.makeText(this, "Choose Brush mask first", Toast.LENGTH_SHORT).show()
        }
        maskRow.addView(paintBtn)
        maskRow.addView(Button(this).apply { text = "Clear Mask"; setOnClickListener { brushBitmap?.eraseColor(Color.TRANSPARENT); applyPreview() } })
        root.addView(maskRow)
        for (i in 0 until maskRow.childCount) {
            maskRow.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(3), dp(2), dp(3), dp(2))
            }
        }
        imageView.setOnTouchListener { v, ev -> onPaintTouch(v, ev) }

        root.addView(TextView(this).apply { text = "Adjust"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        addSlider(root, "Brightness") { adj.brightness = it }
        addSlider(root, "Contrast") { adj.contrast = it }
        addSlider(root, "Saturation") { adj.saturation = it }
        addSlider(root, "Warmth") { adj.warmth = it }
        addSlider(root, "Tint") { adj.tint = it }
        addSlider(root, "Fade") { adj.fade = it }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(Button(this).apply { text = "Reset"; setOnClickListener { adj.copyFrom(Adjust()); syncSliders(); applyPreview() } })
        row2.addView(Button(this).apply { text = "Save as My Preset"; setOnClickListener { saveCustomPreset() } })
        row2.addView(Button(this).apply { text = "Delete My Preset"; setOnClickListener { deleteCustomPreset() } })
        root.addView(row2)
        for (i in 0 until row2.childCount) {
            row2.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(3), dp(2), dp(3), dp(2))
            }
        }

        watermarkSwitch = Switch(this).apply { text = "Watermark (date + time)"; isChecked = true }
        root.addView(watermarkSwitch)
        watermarkText = EditText(this).apply { hint = "Extra watermark text (optional)" }
        root.addView(watermarkText)

        sdLabel = TextView(this).apply { text = sdStatusText() }
        root.addView(Button(this).apply { text = "Choose SD Card Folder"; setOnClickListener { chooseSdFolder() } })
        root.addView(sdLabel)
        sdSwitch = Switch(this).apply {
            text = "Save to SD card"; isChecked = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("useSd", false)
            setOnCheckedChangeListener { _, on -> getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("useSd", on).apply() }
        }
        root.addView(sdSwitch)
        // ----- Bottom panel: two tabs, Edit (all controls) and
        // Informasi (photo info). Stacked under the photo.
        val editScroll = ScrollView(this); editScroll.addView(root)
        infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(18)) }
        val infoScroll = ScrollView(this); infoScroll.addView(infoCol)
        infoScroll.visibility = View.GONE
        // Stacked layout (Wandi's fix): photo on TOP, panel BELOW it.
        // No full-screen photo, no drag - the drag was hard to use.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(44f, 44f, 44f, 44f, 0f, 0f, 0f, 0f)
                setColor(0xFF1C1C1E.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1.45f)
            elevation = 24f
        }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), dp(2), dp(14), dp(8)) }
        val editTabBtn = Button(this).apply { text = "Edit"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        val infoTabBtn = Button(this).apply { text = "Informasi"; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tabRow.addView(editTabBtn); tabRow.addView(infoTabBtn)
        panel.addView(tabRow)
        val contentFrame = FrameLayout(this)
        contentFrame.addView(editScroll, FrameLayout.LayoutParams(-1, -1))
        contentFrame.addView(infoScroll, FrameLayout.LayoutParams(-1, -1))
        panel.addView(contentFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        fun showTab(info: Boolean) {
            editScroll.visibility = if (info) View.GONE else View.VISIBLE
            infoScroll.visibility = if (info) View.VISIBLE else View.GONE
            editTabBtn.setTextColor(if (info) 0xFF9A9AA0.toInt() else Color.WHITE)
            infoTabBtn.setTextColor(if (info) Color.WHITE else 0xFF9A9AA0.toInt())
            editTabBtn.setTypeface(null, if (info) Typeface.NORMAL else Typeface.BOLD)
            infoTabBtn.setTypeface(null, if (info) Typeface.BOLD else Typeface.NORMAL)
            if (info) updateInfo()
        }
        editTabBtn.setOnClickListener { showTab(false) }
        infoTabBtn.setOnClickListener { showTab(true) }
        showTab(false)
        val screenRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF111111.toInt())
        }
        imageView.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        screenRoot.addView(imageView)
        screenRoot.addView(panel)
        styleModern(screenRoot)
        setContentView(screenRoot)
        updateInfo()

        val editUri = intent?.getStringExtra("edit_uri")
        if (editUri != null) {
            // Came from the camera's left button: edit the last photo taken.
            autoOpened = true
            try {
                original = decodeSampled(Uri.parse(editUri))
                currentPhotoUri = Uri.parse(editUri); hasTransparency = false
                brushBitmap = null; painting = false
                imageView.setImageBitmap(original); applyPreview(); updateInfo()
            } catch (e: Exception) {
                Toast.makeText(this, "Cannot open photo", Toast.LENGTH_SHORT).show()
            }
        } else if (!autoOpened) {
            autoOpened = true
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
            else requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) openCamera()
    }

    private fun openCamera() { startActivity(Intent(this, CameraActivity::class.java)); finish() }

    fun allPresetNames(): List<String> {
        val custom = getSharedPreferences("mypresets", MODE_PRIVATE).all.keys.sorted()
        return FilterEngine.presets.map { it.first } + custom.map { "My: $it" }
    }

    private fun refreshPresetSpinner() {
        applyingPreset = true
        presetNames = allPresetNames()
        presetSpinner.adapter = ModernSpinnerAdapter(this, presetNames)
        applyingPreset = false
    }

    private fun applyPresetByName(name: String) {
        if (name.startsWith("My: ")) {
            val csv = getSharedPreferences("mypresets", MODE_PRIVATE).getString(name.removePrefix("My: "), null) ?: return
            adj.copyFrom(Adjust.fromCsv(csv))
        } else {
            val p = FilterEngine.presets.firstOrNull { it.first == name } ?: return
            adj.copyFrom(p.second)
        }
        syncSliders(); applyPreview()
    }

    private fun addSlider(parent: LinearLayout, label: String, setter: (Int) -> Unit) {
        parent.addView(TextView(this).apply { text = label })
        val sb = SeekBar(this).apply {
            max = 200; progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { setter(p - 100); applyPreview() } }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        sliders[label] = sb; parent.addView(sb)
    }

    private fun syncSliders() {
        sliders["Brightness"]?.progress = adj.brightness + 100
        sliders["Contrast"]?.progress = adj.contrast + 100
        sliders["Saturation"]?.progress = adj.saturation + 100
        sliders["Warmth"]?.progress = adj.warmth + 100
        sliders["Tint"]?.progress = adj.tint + 100
        sliders["Fade"]?.progress = adj.fade + 100
    }

    private fun removeBackground() {
        val src = original
        if (src == null) { Toast.makeText(this, "Pick a photo first", Toast.LENGTH_SHORT).show(); return }
        removeBgBtn.isEnabled = false
        Toast.makeText(this, "Removing background...", Toast.LENGTH_SHORT).show()
        // Segment a downscaled copy (fast); the mask is then applied at
        // full resolution so the saved photo keeps its size.
        val scale = minOf(1f, 1600f / maxOf(src.width, src.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(src,
            maxOf(1, (src.width * scale).toInt()), maxOf(1, (src.height * scale).toInt()), true) else src
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build()
        val segmenter = Segmentation.getClient(options)
        segmenter.process(InputImage.fromBitmap(small, 0))
            .addOnSuccessListener { mask ->
                Thread {
                    try {
                        val mw = mask.width; val mh = mask.height
                        val buf = mask.buffer; buf.rewind()
                        val conf = FloatArray(mw * mh)
                        buf.asFloatBuffer().get(conf)
                        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                        val pixels = IntArray(src.width * src.height)
                        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
                        for (y in 0 until src.height) {
                            val my = y * mh / src.height
                            for (x in 0 until src.width) {
                                val mx = x * mw / src.width
                                val a = (conf[my * mw + mx] * 255).toInt().coerceIn(0, 255)
                                val i = y * src.width + x
                                pixels[i] = (pixels[i] and 0x00FFFFFF) or (a shl 24)
                            }
                        }
                        out.setPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
                        runOnUiThread {
                            original = out; hasTransparency = true; brushBitmap = null
                            imageView.setImageBitmap(out); applyPreview(); updateInfo()
                            removeBgBtn.isEnabled = true
                            Toast.makeText(this, "Background removed - Save gives a PNG", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            removeBgBtn.isEnabled = true
                            Toast.makeText(this, "Remove BG failed: " + e.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
            .addOnFailureListener { e ->
                removeBgBtn.isEnabled = true
                Toast.makeText(this, "Remove BG failed: " + e.message, Toast.LENGTH_LONG).show()
            }
    }

    private fun updateInfo() {
        if (!::infoCol.isInitialized) return
        infoCol.removeAllViews()
        fun row(label: String, value: String) {
            infoCol.addView(TextView(this).apply { text = label; textSize = 12f; setTextColor(0xFF9A9AA0.toInt()) })
            infoCol.addView(TextView(this).apply {
                text = value; textSize = 16f; setTextColor(Color.WHITE); setPadding(0, 0, 0, dp(12))
            })
        }
        val bmp = original
        if (bmp == null) { row("Foto", "Belum ada foto dipilih"); return }
        row("Dimensi", bmp.width.toString() + " x " + bmp.height + " px (" +
            String.format("%.1f", bmp.width * bmp.height / 1000000.0) + " MP)")
        val uri = currentPhotoUri ?: return
        try {
            val proj = if (Build.VERSION.SDK_INT >= 29)
                arrayOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE,
                    MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.RELATIVE_PATH)
            else arrayOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.DATE_ADDED)
            contentResolver.query(uri, proj, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    row("Nama file", c.getString(0) ?: "-")
                    val sz = c.getLong(1)
                    row("Ukuran file", if (sz > 1048576) String.format("%.2f MB", sz / 1048576.0) else (sz / 1024).toString() + " KB")
                    row("Tanggal", SimpleDateFormat("dd MMM yyyy  HH:mm", Locale.getDefault()).format(Date(c.getLong(2) * 1000)))
                    if (c.columnCount > 3) row("Folder", c.getString(3) ?: "-")
                }
            }
        } catch (e: Exception) { }
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val exif = ExifInterface(input)
                val cam = listOfNotNull(exif.getAttribute(ExifInterface.TAG_MAKE),
                    exif.getAttribute(ExifInterface.TAG_MODEL)).joinToString(" ").trim()
                if (cam.isNotEmpty()) row("Kamera", cam)
                exif.getAttribute(ExifInterface.TAG_DATETIME)?.let { row("Waktu ambil", it) }
                exif.getAttribute("ISOSpeedRatings")?.let { row("ISO", it) }
                exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { row("Bukaan (f)", it) }
                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let { row("Shutter", it + " dtk") }
                exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)?.let { row("Focal length", it) }
            }
        } catch (e: Exception) { }
    }

    private fun decodeSampled(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun ensureBrush() {
        if (brushBitmap != null) return
        val o = original ?: return
        val scale = 800f / maxOf(o.width, o.height)
        val w = maxOf(1, (o.width * scale).toInt()); val h = maxOf(1, (o.height * scale).toInt())
        brushBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }
    }

    private fun buildMask(w: Int, h: Int): Bitmap? = when (maskChoice) {
        "Linear Top" -> FilterEngine.linearMask(w, h, true)
        "Linear Bottom" -> FilterEngine.linearMask(w, h, false)
        "Radial Center" -> FilterEngine.radialMask(w, h, false)
        "Radial Edges" -> FilterEngine.radialMask(w, h, true)
        "Brush" -> brushBitmap?.let { Bitmap.createScaledBitmap(it, w, h, true) }
        else -> null
    }

    private fun onPaintTouch(v: View, ev: MotionEvent): Boolean {
        if (!painting || maskChoice != "Brush") return false
        val o = original ?: return false
        ensureBrush(); val bb = brushBitmap ?: return false
        if (ev.action == MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true)
        val vw = v.width.toFloat(); val vh = v.height.toFloat()
        val scale = minOf(vw / o.width, vh / o.height)
        val dw = o.width * scale; val dh = o.height * scale
        val dx = (vw - dw) / 2; val dy = (vh - dh) / 2
        val bx = (ev.x - dx) / dw * bb.width; val by = (ev.y - dy) / dh * bb.height
        if (bx >= 0f && by >= 0f && bx <= bb.width && by <= bb.height) {
            Canvas(bb).drawCircle(bx, by, bb.width * 0.055f,
                Paint().apply { color = Color.WHITE; isAntiAlias = true; alpha = 200 })
            applyPreview()
        }
        return true
    }

    private fun applyPreview() {
        val src = original
        if (maskChoice == "None" || src == null) {
            if (src != null) imageView.setImageBitmap(src)
            imageView.colorFilter = ColorMatrixColorFilter(FilterEngine.buildMatrix(adj))
            return
        }
        val scale = 900f / maxOf(src.width, src.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(src,
            maxOf(1, (src.width * scale).toInt()), maxOf(1, (src.height * scale).toInt()), true) else src
        imageView.colorFilter = null
        imageView.setImageBitmap(FilterEngine.render(small, adj, null, buildMask(small.width, small.height)))
    }

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
        startActivityForResult(intent, 42)
    }

    private fun getSdTree(): Uri? {
        val v = getSharedPreferences("settings", MODE_PRIVATE).getString("sdtree", null)
        return if (v == null) null else Uri.parse(v)
    }
    private fun sdStatusText() = if (getSdTree() == null) "SD folder: not chosen" else "SD folder: chosen"
    private fun chooseSdFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, 43)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 43 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: Exception) {}
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("sdtree", uri.toString()).putBoolean("useSd", true).apply()
            sdLabel.text = sdStatusText(); sdSwitch.isChecked = true
            Toast.makeText(this, "SD folder saved", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            original = decodeSampled(uri)
            currentPhotoUri = uri; hasTransparency = false
            brushBitmap = null; painting = false
            imageView.setImageBitmap(original); applyPreview(); updateInfo()
        }
    }

    private fun watermarkString(): String? {
        if (!watermarkSwitch.isChecked) return null
        val stamp = SimpleDateFormat("dd MMM yyyy  HH:mm", Locale.getDefault()).format(Date())
        val extra = watermarkText.text.toString().trim()
        return if (extra.isEmpty()) stamp else "$extra  •  $stamp"
    }

    private fun savePhoto(share: Boolean) {
        val src = original
        if (src == null) { Toast.makeText(this, "Pick a photo first", Toast.LENGTH_SHORT).show(); return }
        val bmp = try { FilterEngine.render(src, adj, watermarkString(), buildMask(src.width, src.height)) }
            catch (e: OutOfMemoryError) {
                Toast.makeText(this, "Photo too big to process", Toast.LENGTH_LONG).show(); return
            }
        try {
            val uri = if (hasTransparency) savePng(this, bmp) else SaveHelper.saveJpeg(this, bmp)
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            if (share) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = if (hasTransparency) "image/png" else "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "Share photo"))
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveCustomPreset() {
        val input = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this).setTitle("Save preset").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    getSharedPreferences("mypresets", MODE_PRIVATE).edit().putString(name, adj.toCsv()).apply()
                    refreshPresetSpinner()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun deleteCustomPreset() {
        val name = presetNames.getOrNull(presetSpinner.selectedItemPosition) ?: return
        if (!name.startsWith("My: ")) { Toast.makeText(this, "Pick a My preset first", Toast.LENGTH_SHORT).show(); return }
        val real = name.removePrefix("My: ")
        AlertDialog.Builder(this).setTitle("Delete preset $real?")
            .setPositiveButton("Delete") { _, _ ->
                getSharedPreferences("mypresets", MODE_PRIVATE).edit().remove(real).apply(); refreshPresetSpinner()
            }.setNegativeButton("Cancel", null).show()
    }
}


// Modern dropdown: dark rounded popup list, white text, roomy rows,
// plus a visible arrow on the closed spinner.
class ModernSpinnerAdapter(ctx: android.content.Context, items: List<String>) :
    ArrayAdapter<String>(ctx, 0, items) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val tv = (convertView as? TextView) ?: TextView(context)
        tv.text = getItem(position); tv.setTextColor(Color.WHITE); tv.textSize = 16f
        tv.setPadding(40, 26, 70, 26)
        return tv
    }
    override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
        val tv = (convertView as? TextView) ?: TextView(context)
        tv.text = getItem(position); tv.setTextColor(Color.WHITE); tv.textSize = 16f
        tv.setPadding(40, 32, 40, 32)
        tv.background = GradientDrawable().apply { setColor(0xFF2B2B2E.toInt()) }
        return tv
    }
}

fun modernSpinner(sp: Spinner) {
    sp.setPopupBackgroundDrawable(GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; cornerRadius = 36f
        setColor(0xFF242426.toInt()); setStroke(2, 0x33FFFFFF)
    })
}

fun spinnerWithArrow(sp: Spinner): android.widget.FrameLayout {
    val wrap = android.widget.FrameLayout(sp.context)
    wrap.addView(sp, android.widget.FrameLayout.LayoutParams(-1, -2))
    val arrow = TextView(sp.context).apply {
        text = "\u25BE"; setTextColor(Color.WHITE); textSize = 18f
        isClickable = false; isFocusable = false
        layoutParams = android.widget.FrameLayout.LayoutParams(-2, -2,
            android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL).apply {
            rightMargin = (30 * sp.context.resources.displayMetrics.density).toInt()
        }
    }
    wrap.addView(arrow)
    return wrap
}

object SaveHelper {
    fun saveJpeg(activity: Activity, bmp: Bitmap): Uri {
        val name = "Camera_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val prefs = activity.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val useSd = prefs.getBoolean("useSd", false)
        val sdStr = prefs.getString("sdtree", null)
        if (useSd && sdStr != null) {
            val sdTree = Uri.parse(sdStr)
            val treeDoc = DocumentsContract.buildDocumentUriUsingTree(sdTree, DocumentsContract.getTreeDocumentId(sdTree))
            val doc = DocumentsContract.createDocument(activity.contentResolver, treeDoc, "image/jpeg", name)
                ?: throw Exception("Cannot create file on SD card")
            activity.contentResolver.openOutputStream(doc)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            return doc
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Camera")
            }
            val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            activity.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            return uri
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Camera")
        dir.mkdirs(); val f = File(dir, name)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        return Uri.fromFile(f)
    }
}


fun savePng(activity: Activity, bmp: Bitmap): Uri {
        val name = "Camera_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        val prefs = activity.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val useSd = prefs.getBoolean("useSd", false)
        val sdStr = prefs.getString("sdtree", null)
        if (useSd && sdStr != null) {
            val sdTree = Uri.parse(sdStr)
            val treeDoc = DocumentsContract.buildDocumentUriUsingTree(sdTree, DocumentsContract.getTreeDocumentId(sdTree))
            val doc = DocumentsContract.createDocument(activity.contentResolver, treeDoc, "image/png", name)
                ?: throw Exception("Cannot create file on SD card")
            activity.contentResolver.openOutputStream(doc)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return doc
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Camera")
            }
            val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            activity.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return uri
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Camera")
        dir.mkdirs(); val f = File(dir, name)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Uri.fromFile(f)
    }
}

fun styleModern(v: View) {
    if (v is Button) {
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; cornerRadius = 44f
            setColor(0xFF2B2B2E.toInt())
        }
        v.setTextColor(Color.WHITE)
        v.isAllCaps = false
        // Compact + tidy (Wandi: the buttons were too big and messy)
        v.textSize = 13.5f
        v.minHeight = 0; v.minimumHeight = 0
        val d = v.resources.displayMetrics.density
        v.setPadding((14 * d).toInt(), (9 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
    }
    if (v is Spinner) {
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; cornerRadius = 44f
            setColor(0xFF2B2B2E.toInt())
        }
        v.setPadding(28, 10, 12, 10)
    }
    if (v is ViewGroup) for (i in 0 until v.childCount) styleModern(v.getChildAt(i))
}
