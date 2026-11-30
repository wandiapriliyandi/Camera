package com.wandi.camera

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.view.Gravity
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
    private lateinit var customRow: LinearLayout
    private var original: Bitmap? = null
    private var adj = Adjust()
    private val sliders = mutableMapOf<String, SeekBar>()
    private var lastSavedUri: Uri? = null
    private lateinit var sdSwitch: Switch
    private lateinit var sdLabel: TextView

    private val presets: List<Pair<String, Adjust>> = listOf(
        "Normal" to Adjust(),
        "Vivid" to Adjust(5, 25, 45, 0, 0, 0),
        "Warm" to Adjust(5, 5, 10, 55, 0, 0),
        "Cool" to Adjust(0, 5, 5, -55, 0, 0),
        "B&W" to Adjust(0, 15, -100, 0, 0, 0),
        "Vintage" to Adjust(5, -10, -25, 35, 0, 35),
        "Fade" to Adjust(10, -25, -15, 0, 0, 55),
        "Drama" to Adjust(-5, 45, -10, 0, 0, 0),
        "Soft" to Adjust(15, -15, 5, 10, 0, 20),
        "Sunset" to Adjust(5, 10, 25, 70, 10, 0),
        "Forest" to Adjust(0, 10, 20, -15, 25, 0),
        "Food" to Adjust(10, 15, 35, 25, 0, 0),
        "Portrait" to Adjust(10, 0, -5, 15, 5, 10),
        "Night" to Adjust(25, 10, 10, -20, 0, 0),
        "Mono Fade" to Adjust(10, 0, -100, 0, 0, 40),
        "Golden" to Adjust(10, 5, 15, 85, 0, 5)
    )

    private fun buildMatrix(a: Adjust): ColorMatrix {
        val m = ColorMatrix()
        m.setSaturation(1f + a.saturation / 100f)
        val c = 1f + a.contrast / 100f
        val off = (-0.5f * c + 0.5f) * 255f + a.brightness * 2.55f + a.fade * 0.55f
        val fadeScale = 1f - a.fade / 100f * 0.25f
        val contrastM = ColorMatrix(floatArrayOf(
            c * fadeScale, 0f, 0f, 0f, off,
            0f, c * fadeScale, 0f, 0f, off,
            0f, 0f, c * fadeScale, 0f, off,
            0f, 0f, 0f, 1f, 0f))
        m.postConcat(contrastM)
        val w = a.warmth / 200f
        val t = a.tint / 200f
        val tempM = ColorMatrix(floatArrayOf(
            1f + w - t / 2, 0f, 0f, 0f, 0f,
            0f, 1f + t, 0f, 0f, 0f,
            0f, 0f, 1f - w - t / 2, 0f, 0f,
            0f, 0f, 0f, 1f, 0f))
        m.postConcat(tempM)
        return m
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(14)) }
        val scroll = ScrollView(this); scroll.addView(root)
        root.addView(TextView(this).apply { text = "Camera"; textSize = 22f; setTypeface(null, Typeface.BOLD) })
        imageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(360)); scaleType = ImageView.ScaleType.CENTER_INSIDE
            setBackgroundColor(Color.DKGRAY); setImageResource(android.R.drawable.ic_menu_gallery)
        }
        root.addView(imageView)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(Button(this).apply { text = "Pick Photo"; setOnClickListener { pickPhoto() } })
        btnRow.addView(Button(this).apply { text = "Save"; setOnClickListener { savePhoto(false) } })
        btnRow.addView(Button(this).apply { text = "Share"; setOnClickListener { savePhoto(true) } })
        root.addView(btnRow)

        root.addView(TextView(this).apply { text = "Presets"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        val presetScroll = HorizontalScrollView(this)
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((name, p) in presets) {
            presetRow.addView(Button(this).apply { text = name; setOnClickListener { adj.copyFrom(p); syncSliders(); applyPreview() } })
        }
        presetScroll.addView(presetRow); root.addView(presetScroll)

        root.addView(TextView(this).apply { text = "Adjust"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        addSlider(root, "Brightness") { adj.brightness = it }
        addSlider(root, "Contrast") { adj.contrast = it }
        addSlider(root, "Saturation") { adj.saturation = it }
        addSlider(root, "Warmth") { adj.warmth = it }
        addSlider(root, "Tint") { adj.tint = it }
        addSlider(root, "Fade") { adj.fade = it }
        root.addView(Button(this).apply { text = "Reset"; setOnClickListener { adj.copyFrom(Adjust()); syncSliders(); applyPreview() } })

        watermarkSwitch = Switch(this).apply { text = "Watermark (date + time)"; isChecked = true }
        root.addView(watermarkSwitch)
        watermarkText = EditText(this).apply { hint = "Extra watermark text (optional)" }
        root.addView(watermarkText)

        sdLabel = TextView(this).apply { text = sdStatusText() }
        root.addView(Button(this).apply { text = "Choose SD Card Folder"; setOnClickListener { chooseSdFolder() } })
        root.addView(sdLabel)
        sdSwitch = Switch(this).apply { text = "Save to SD card"; isChecked = getSdTree() != null }
        root.addView(sdSwitch)

        root.addView(TextView(this).apply { text = "My Presets"; textSize = 16f; setTypeface(null, Typeface.BOLD) })
        root.addView(Button(this).apply { text = "Save as My Preset"; setOnClickListener { saveCustomPreset() } })
        customRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cs = HorizontalScrollView(this); cs.addView(customRow); root.addView(cs)
        refreshCustomPresets()
        setContentView(scroll)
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

    private fun applyPreview() { imageView.colorFilter = ColorMatrixColorFilter(buildMatrix(adj)) }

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

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
        startActivityForResult(intent, 42)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 43 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (e: Exception) {}
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("sdtree", uri.toString()).apply()
            sdLabel.text = sdStatusText(); sdSwitch.isChecked = true
            Toast.makeText(this, "SD folder saved", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            contentResolver.openInputStream(uri)?.use { input ->
                original = BitmapFactory.decodeStream(input)
                imageView.setImageBitmap(original); applyPreview(); lastSavedUri = null
            }
        }
    }

    private fun renderFinal(): Bitmap? {
        val src = original ?: return null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(buildMatrix(adj)) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        if (watermarkSwitch.isChecked) {
            val stamp = SimpleDateFormat("dd MMM yyyy  HH:mm", Locale.getDefault()).format(Date())
            val extra = watermarkText.text.toString().trim()
            val text = if (extra.isEmpty()) stamp else "$extra  •  $stamp"
            val tp = Paint().apply {
                color = Color.WHITE; textSize = src.width / 22f; isAntiAlias = true
                setShadowLayer(6f, 2f, 2f, Color.BLACK); typeface = Typeface.DEFAULT_BOLD
            }
            val tw = tp.measureText(text)
            canvas.drawText(text, src.width - tw - src.width * 0.03f, src.height - src.height * 0.03f, tp)
        }
        return out
    }

    private fun savePhoto(share: Boolean) {
        val bmp = renderFinal()
        if (bmp == null) { Toast.makeText(this, "Pick a photo first", Toast.LENGTH_SHORT).show(); return }
        try {
            val name = "Camera_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            val uri: Uri
            val sdTree = getSdTree()
            if (sdSwitch.isChecked && sdTree != null) {
                val treeDoc = DocumentsContract.buildDocumentUriUsingTree(sdTree, DocumentsContract.getTreeDocumentId(sdTree))
                val doc = DocumentsContract.createDocument(contentResolver, treeDoc, "image/jpeg", name)
                    ?: throw Exception("Cannot create file on SD card")
                contentResolver.openOutputStream(doc)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                uri = doc
            } else if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Camera")
                }
                uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Camera")
                dir.mkdirs(); val f = File(dir, name)
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                uri = Uri.fromFile(f)
            }
            lastSavedUri = uri
            Toast.makeText(this, "Saved to Pictures/Camera", Toast.LENGTH_SHORT).show()
            if (share) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
                    refreshCustomPresets()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun refreshCustomPresets() {
        customRow.removeAllViews()
        val prefs = getSharedPreferences("mypresets", MODE_PRIVATE)
        for ((name, csv) in prefs.all) {
            if (csv !is String) continue
            customRow.addView(Button(this).apply {
                text = name
                setOnClickListener { adj.copyFrom(Adjust.fromCsv(csv)); syncSliders(); applyPreview() }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("Delete preset $name?")
                        .setPositiveButton("Delete") { _, _ -> prefs.edit().remove(name).apply(); refreshCustomPresets() }
                        .setNegativeButton("Cancel", null).show(); true
                }
            })
        }
        if (prefs.all.isEmpty()) customRow.addView(TextView(this).apply { text = "No custom presets yet"; gravity = Gravity.CENTER })
    }
}
