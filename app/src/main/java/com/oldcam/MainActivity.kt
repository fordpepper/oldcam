package com.oldcam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaActionSound
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Photo-only VHS camera. The screen shows just the picture (exactly what gets saved), the three
 * lens buttons and the shutter. Photos go to DCIM/OldCam and are only viewable in the gallery app.
 */
class MainActivity : Activity(), CameraController.Listener, SurfaceHolder.Callback {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: SharedPreferences
    private lateinit var renderer: Renderer
    private lateinit var camera: CameraController
    private lateinit var orientation: OrientationEventListener
    private val sound = MediaActionSound()

    // state
    private var lensIdx = 1
    private var lenses: List<Lens?> = listOf(null, null, null)
    private var activeRoute: Route? = null
    private var glReady = false
    private var resumed = false
    private var surfaceHolder: SurfaceHolder? = null
    private var surfaceW = 0
    private var surfaceH = 0
    private var currentO = 0
    private var photoBusy = false
    private var pinch = 1f

    // views
    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var flash: View
    private lateinit var lensButtons: List<TextView>
    private lateinit var shutter: ShutterView
    private lateinit var permText: TextView
    private val previewRect = Rect()

    private val mono: Typeface by lazy { Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("oldcam", MODE_PRIVATE)
        lensIdx = prefs.getInt("lens", 1).coerceIn(0, 2)

        renderer = Renderer()
        renderer.is24h = DateFormat.is24HourFormat(this)
        camera = CameraController(this, renderer, this)

        buildUi()
        sound.load(MediaActionSound.SHUTTER_CLICK)

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) return
                val q = ((deg + 45) / 90 * 90) % 360
                if (q == currentO) return
                var diff = abs(deg - q)
                if (diff > 180) diff = 360 - diff
                if (diff > 30) return // hysteresis so it doesn't flicker at 45°
                currentO = q
                renderer.deviceOrientation = q
                applyRotation()
            }
        }

        renderer.start {
            main.post {
                glReady = true
                pushWindow()
                maybeOpenCamera()
            }
        }

        val missing = perms().filter { !hasPerm(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    /** Camera, plus storage on Android 6 to 9 (newer versions save through MediaStore without it). */
    private fun perms(): List<String> =
        if (Build.VERSION.SDK_INT < 29) listOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else listOf(Manifest.permission.CAMERA)

    override fun onResume() {
        super.onResume()
        resumed = true
        renderer.is24h = DateFormat.is24HourFormat(this)
        orientation.enable()
        permText.visibility = if (hasPerm(Manifest.permission.CAMERA)) View.GONE else View.VISIBLE
        maybeOpenCamera()
    }

    override fun onPause() {
        resumed = false
        camera.close()
        orientation.disable()
        super.onPause()
    }

    override fun onDestroy() {
        camera.release()
        renderer.release()
        io.shutdown()
        sound.release()
        super.onDestroy()
    }

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val camOk = hasPerm(Manifest.permission.CAMERA)
        permText.visibility = if (camOk) View.GONE else View.VISIBLE
        if (camOk) maybeOpenCamera()
    }

    private fun maybeOpenCamera() {
        if (resumed && glReady && hasPerm(Manifest.permission.CAMERA)) camera.open(lensIdx)
    }

    // ------------------------------------------------------------------ surface

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceHolder = holder
        surfaceW = width
        surfaceH = height
        pushWindow()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceHolder = null
        renderer.setWindow(null, 0, 0)
    }

    private fun pushWindow() {
        val h = surfaceHolder ?: return
        if (glReady) renderer.setWindow(h.surface, surfaceW, surfaceH)
    }

    // ------------------------------------------------------------------ camera callbacks (camera thread)

    override fun onLenses(lenses: List<Lens?>) {
        main.post {
            this.lenses = lenses
            for (i in 0..2) {
                lensButtons[i].visibility = if (lenses.getOrNull(i) == null) View.GONE else View.VISIBLE
            }
            updateLensButtons()
        }
    }

    override fun onLensOpened(index: Int, route: Route) {
        main.post {
            lensIdx = index
            activeRoute = route
            updateLensButtons()
        }
    }

    override fun onCameraError(message: String) {
        main.post { toast(message) }
    }

    // ------------------------------------------------------------------ UI build

    private fun dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).roundToInt()

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))

        flash = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f; isClickable = false }
        root.addView(flash, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))

        // bottom controls: lenses + shutter
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, dp(28))
        }
        val lensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        lensButtons = (0..2).map { i ->
            TextView(this).apply {
                typeface = mono
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                text = listOf(".6", "1×", "3.5")[i]
                setOnClickListener { selectLens(i) }
                lensRow.addView(this, LinearLayout.LayoutParams(dp(50), dp(50)).apply { setMargins(dp(10), 0, dp(10), 0) })
            }
        }
        bottom.addView(lensRow, LinearLayout.LayoutParams(-2, -2))

        shutter = ShutterView(this).apply { setOnClickListener { onShutter() } }
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP)).apply { topMargin = dp(24) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        permText = TextView(this).apply {
            text = "OldCam needs camera access.\nTap to grant."
            setTextColor(Color.WHITE); typeface = mono; gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setOnClickListener {
                if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) || !prefs.getBoolean("asked", false)) {
                    prefs.edit().putBoolean("asked", true).apply()
                    requestPermissions(perms().toTypedArray(), 1)
                } else {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            }
            visibility = View.GONE
        }
        root.addView(permText, FrameLayout.LayoutParams(-1, -1))

        // pinch to zoom on the viewfinder
        val scaler = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                pinch = (pinch * d.scaleFactor).coerceIn(1f, 4f)
                renderer.pinchZoom = pinch
                return true
            }
        })
        surfaceView.setOnTouchListener { _, e: MotionEvent -> scaler.onTouchEvent(e); true }

        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutPreview() }
        setContentView(root)

        updateLensButtons()
        applyRotation()
    }

    // ------------------------------------------------------------------ layout

    /** 3:4 picture centred in the space above the controls. */
    private fun layoutPreview() {
        val w = root.width
        val h = root.height
        if (w == 0 || h == 0) return
        val lk = Looks.VHS
        val aspect = lk.photoH.toFloat() / lk.photoW // on-screen width / height with the phone upright
        val avail = h - dp(CONTROLS_DP)
        var pw = w
        var ph = (w / aspect).roundToInt()
        if (ph > avail) { ph = avail; pw = (ph * aspect).roundToInt() }
        val left = (w - pw) / 2
        val top = ((avail - ph) / 2).coerceAtLeast(0)
        val r = Rect(left, top, left + pw, top + ph)
        if (r == previewRect) return
        previewRect.set(r)
        renderer.previewRect = Rect(r)
        (flash.layoutParams as FrameLayout.LayoutParams).apply { width = pw; height = ph; leftMargin = left; topMargin = top }
        flash.requestLayout()
    }

    /** Rotate the lens buttons so their text stays upright when the phone is turned. */
    private fun applyRotation() {
        val target = -currentO.toFloat()
        for (v in lensButtons) {
            var diff = (target - v.rotation) % 360f
            if (diff > 180f) diff -= 360f
            if (diff < -180f) diff += 360f
            v.animate().rotation(v.rotation + diff).setDuration(220).start()
        }
    }

    // ------------------------------------------------------------------ controls

    private fun selectLens(i: Int) {
        if (lenses.getOrNull(i) == null && glReady) return
        if (i == lensIdx && activeRoute != null) {
            // tapping the active lens resets pinch zoom
            pinch = 1f; renderer.pinchZoom = 1f; return
        }
        lensIdx = i
        prefs.edit().putInt("lens", i).apply()
        pinch = 1f
        renderer.pinchZoom = 1f
        activeRoute = null
        updateLensButtons()
        if (glReady && resumed && hasPerm(Manifest.permission.CAMERA)) camera.open(i)
    }

    private fun onShutter() {
        if (hasPerm(Manifest.permission.CAMERA)) takePhoto()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun updateLensButtons() {
        for (i in 0..2) {
            val tv = lensButtons[i]
            val l = lenses.getOrNull(i)
            val label = l?.label ?: listOf("0.6", "1", "3.5")[i]
            val sel = i == lensIdx
            tv.text = if (sel) "$label×" else label.removePrefix("0")
            tv.setTextColor(if (sel) Color.BLACK else Color.WHITE)
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (sel) Color.WHITE else Color.argb(140, 30, 30, 30))
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ photo

    private fun takePhoto() {
        if (photoBusy) return
        photoBusy = true
        sound.play(MediaActionSound.SHUTTER_CLICK)
        flash.alpha = 0.85f
        flash.animate().alpha(0f).setDuration(260).start()
        val token = Any()
        main.postAtTime({ photoBusy = false }, token, SystemClock.uptimeMillis() + 5000)
        renderer.requestPhoto { bmp, quality ->
            if (bmp == null) {
                main.post { main.removeCallbacksAndMessages(token); photoBusy = false; toast("Photo failed") }
                return@requestPhoto
            }
            io.execute {
                val ok = try { savePhoto(bmp, quality) } catch (e: Exception) { false }
                main.post {
                    main.removeCallbacksAndMessages(token)
                    photoBusy = false
                    if (!ok) toast("Couldn't save photo")
                }
            }
        }
    }

    /** Flips the GL-order bitmap upright and writes a JPEG to DCIM/OldCam. */
    private fun savePhoto(glBmp: Bitmap, quality: Int): Boolean {
        val m = android.graphics.Matrix().apply { preScale(1f, -1f) }
        val up = Bitmap.createBitmap(glBmp, 0, 0, glBmp.width, glBmp.height, m, false)
        if (up != glBmp) glBmp.recycle()
        val name = "OLDCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
        if (Build.VERSION.SDK_INT < 29) return saveLegacy(up, quality, name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/OldCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        if (uri == null) { up.recycle(); return false }
        return try {
            contentResolver.openOutputStream(uri)?.use { out ->
                if (!up.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IllegalStateException("compress")
            } ?: throw IllegalStateException("no stream")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        } finally {
            up.recycle()
        }
    }

    /** Android 6 to 9: write the file into DCIM/OldCam directly and tell the gallery about it. */
    private fun saveLegacy(up: Bitmap, quality: Int, name: String): Boolean {
        if (!hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            up.recycle()
            main.post { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2) }
            return false
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "OldCam")
        val file = File(dir, name)
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("mkdirs")
            FileOutputStream(file).use { out ->
                if (!up.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IllegalStateException("compress")
            }
            MediaScannerConnection.scanFile(applicationContext, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            true
        } catch (e: Exception) {
            file.delete()
            false
        } finally {
            up.recycle()
        }
    }

    companion object {
        private const val SHUTTER_DP = 112
        private const val CONTROLS_DP = 12 + 50 + 24 + SHUTTER_DP + 28 + 8
    }
}
