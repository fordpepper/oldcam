package com.oldcam

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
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
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ExifInterface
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Photo-only VHS camera. The screen shows just the picture (exactly what gets saved), the three
 * lens buttons, the shutter and a small settings button. Photos go to DCIM/OldCam and are only
 * viewable in the gallery app.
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

    private var normalMode = false // false = VHS look, true = plain photo through the phone's still pipeline

    // stamp settings
    private var showTime = true
    private var showDate = true
    private var showCoords = false

    // location (for the photo's metadata and the optional coordinates line)
    private var locationManager: LocationManager? = null
    @Volatile private var lastLocation: Location? = null

    // views
    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var flash: View
    private lateinit var lensButtons: List<TextView>
    private lateinit var modeVhs: TextView
    private lateinit var modeNormal: TextView
    private lateinit var shutter: ShutterView
    private lateinit var settingsButton: SettingsIconView
    private lateinit var settingsPanel: FrameLayout
    private lateinit var settingRows: List<TextView>
    private lateinit var permText: TextView
    private val previewRect = Rect()

    private val mono: Typeface by lazy { Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("oldcam", MODE_PRIVATE)
        lensIdx = prefs.getInt("lens", 1).coerceIn(0, 2)
        showTime = prefs.getBoolean("showTime", true)
        showDate = prefs.getBoolean("showDate", true)
        showCoords = prefs.getBoolean("showCoords", false)
        normalMode = prefs.getBoolean("normal", false)
        locationManager = getSystemService(LocationManager::class.java)

        renderer = Renderer()
        updateStamp()
        camera = CameraController(this, renderer, this)
        camera.setMode(normalMode) // queued before the first open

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

        // GL and the camera start in parallel; the camera waits for GL only when it builds its session
        renderer.start {
            main.post {
                glReady = true
                pushWindow()
            }
        }

        val missing = perms().filter { !hasPerm(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    /** Camera + location, plus storage on Android 6 to 9 (newer versions save through MediaStore without it). */
    private fun perms(): List<String> {
        val l = arrayListOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT < 29) l.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return l
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        permText.visibility = if (hasPerm(Manifest.permission.CAMERA)) View.GONE else View.VISIBLE
        maybeOpenCamera()
        startLocation()
        updateStamp()
    }

    override fun onPause() {
        resumed = false
        camera.close()
        orientation.disable()
        stopLocation()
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
        if (resumed) startLocation()
    }

    private fun maybeOpenCamera() {
        if (resumed && hasPerm(Manifest.permission.CAMERA)) camera.open(lensIdx)
    }

    // ------------------------------------------------------------------ location

    private fun hasLocationPerm() =
        hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)

    // All four methods implemented: older Android versions have no defaults for them.
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = offerLocation(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    @SuppressLint("MissingPermission") // checked by hasLocationPerm()
    private fun startLocation() {
        val lm = locationManager ?: return
        if (!hasLocationPerm()) return
        stopLocation()
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (!lm.isProviderEnabled(p)) continue
                lm.getLastKnownLocation(p)?.let { offerLocation(it) }
                lm.requestLocationUpdates(p, 5000L, 0f, locationListener, Looper.getMainLooper())
            } catch (e: Exception) { /* provider missing or permission revoked */ }
        }
    }

    private fun stopLocation() {
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
    }

    private fun ageMs(l: Location) = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000

    private fun offerLocation(l: Location) {
        val cur = lastLocation
        val better = cur == null || ageMs(l) < ageMs(cur) - 60_000 ||
            (ageMs(l) <= ageMs(cur) && (l.accuracy <= cur.accuracy * 1.5f || l.provider == cur.provider))
        if (!better) return
        lastLocation = l
        updateStamp()
    }

    /** The last fix, if it's less than 15 minutes old. */
    private fun freshLocation(): Location? = lastLocation?.takeIf { ageMs(it) < 15 * 60_000 }

    private fun updateStamp() {
        val coords = if (showCoords) freshLocation()?.let { Stamp.coords(it.latitude, it.longitude) } else null
        renderer.stampOpts = StampOpts(DateFormat.is24HourFormat(this), showTime, showDate, coords)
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

        // bottom controls: lenses, then settings + shutter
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

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun modeTab(label: String, normal: Boolean) = TextView(this).apply {
            text = label; typeface = mono; letterSpacing = 0.15f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { setMode(normal) }
            modeRow.addView(this, LinearLayout.LayoutParams(-2, dp(MODE_DP)))
        }
        modeVhs = modeTab("VHS", false)
        modeNormal = modeTab("NORMAL", true)
        bottom.addView(modeRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })

        val shutterRow = FrameLayout(this)
        shutter = ShutterView(this).apply { setOnClickListener { onShutter() } }
        shutterRow.addView(shutter, FrameLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP), Gravity.CENTER))
        settingsButton = SettingsIconView(this).apply {
            contentDescription = "Settings"
            setOnClickListener { showSettings(true) }
        }
        shutterRow.addView(settingsButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.START)
            .apply { marginStart = dp(36) })
        bottom.addView(shutterRow, LinearLayout.LayoutParams(-1, dp(SHUTTER_DP)).apply { topMargin = dp(10) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        buildSettingsPanel()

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
                camera.setPinch(pinch)
                return true
            }
        })
        surfaceView.setOnTouchListener { _, e: MotionEvent -> scaler.onTouchEvent(e); true }

        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutPreview() }
        setContentView(root)

        updateLensButtons()
        updateModeTabs()
        applyRotation()
    }

    private fun setMode(normal: Boolean) {
        if (normal == normalMode) return
        normalMode = normal
        prefs.edit().putBoolean("normal", normal).apply()
        pinch = 1f
        renderer.pinchZoom = 1f
        camera.setPinch(1f)
        camera.setMode(normal)
        updateModeTabs()
    }

    private fun updateModeTabs() {
        for ((tv, on) in listOf(modeVhs to !normalMode, modeNormal to normalMode)) {
            tv.setTextColor(if (on) Color.WHITE else Color.argb(110, 255, 255, 255))
            tv.paintFlags = if (on) tv.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                else tv.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        }
    }

    /** Small overlay: which lines the burned-in stamp shows. Tap outside to close. */
    private fun buildSettingsPanel() {
        settingsPanel = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { showSettings(false) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.rgb(24, 24, 24)) }
            isClickable = true // keep taps on the card from closing it
        }
        card.addView(TextView(this).apply {
            text = "ON THE VHS PICTURE"
            typeface = mono; letterSpacing = 0.12f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.argb(150, 255, 255, 255))
            setPadding(0, 0, 0, dp(8))
        })
        settingRows = listOf("TIME", "DATE", "COORDINATES").mapIndexed { i, label ->
            TextView(this).apply {
                typeface = mono
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_VERTICAL
                tag = label
                setOnClickListener { toggleSetting(i) }
                card.addView(this, LinearLayout.LayoutParams(-1, dp(52)))
            }
        }
        card.addView(TextView(this).apply {
            text = "Where a photo was taken is always saved in the file\n(if location access is allowed)."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.argb(130, 255, 255, 255))
            setPadding(0, dp(8), 0, 0)
        })
        settingsPanel.addView(card, FrameLayout.LayoutParams(dp(300), -2, Gravity.CENTER))
        root.addView(settingsPanel, FrameLayout.LayoutParams(-1, -1))
        updateSettingRows()
    }

    private fun showSettings(show: Boolean) {
        settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun toggleSetting(i: Int) {
        when (i) {
            0 -> showTime = !showTime
            1 -> showDate = !showDate
            2 -> {
                showCoords = !showCoords
                if (showCoords && !hasLocationPerm()) {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
                }
            }
        }
        prefs.edit().putBoolean("showTime", showTime).putBoolean("showDate", showDate).putBoolean("showCoords", showCoords).apply()
        updateSettingRows()
        updateStamp()
    }

    private fun updateSettingRows() {
        val on = listOf(showTime, showDate, showCoords)
        settingRows.forEachIndexed { i, tv ->
            val label = tv.tag as String
            tv.text = label.padEnd(14) + if (on[i]) "[ ON]" else "[OFF]"
            tv.alpha = if (on[i]) 1f else 0.55f
        }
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

    /** Rotate the small buttons so they stay upright when the phone is turned. */
    private fun applyRotation() {
        val target = -currentO.toFloat()
        for (v in lensButtons + settingsButton) {
            var diff = (target - v.rotation) % 360f
            if (diff > 180f) diff -= 360f
            if (diff < -180f) diff += 360f
            v.animate().rotation(v.rotation + diff).setDuration(220).start()
        }
    }

    // ------------------------------------------------------------------ controls

    private fun selectLens(i: Int) {
        if (lenses.getOrNull(1) != null && lenses.getOrNull(i) == null) return
        if (i == lensIdx && activeRoute != null) {
            // tapping the active lens resets pinch zoom
            pinch = 1f; renderer.pinchZoom = 1f; camera.setPinch(1f); return
        }
        lensIdx = i
        prefs.edit().putInt("lens", i).apply()
        pinch = 1f
        renderer.pinchZoom = 1f
        activeRoute = null
        updateLensButtons()
        if (resumed && hasPerm(Manifest.permission.CAMERA)) camera.open(i)
    }

    private fun onShutter() {
        if (settingsPanel.visibility == View.VISIBLE) { showSettings(false); return }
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

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (settingsPanel.visibility == View.VISIBLE) showSettings(false) else super.onBackPressed()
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
        val loc = freshLocation()
        val takenAt = System.currentTimeMillis()
        main.postAtTime({ photoBusy = false }, token, SystemClock.uptimeMillis() + 5000)
        if (normalMode) {
            camera.takePicture(loc, currentO) { bytes ->
                // ready for the next shot as soon as the JPEG is here; saving runs in the background
                main.post { main.removeCallbacksAndMessages(token); photoBusy = false; if (bytes == null) toast("Photo failed") }
                if (bytes != null) io.execute {
                    val ok = try { saveJpeg(bytes, loc, takenAt) } catch (e: Exception) { false }
                    if (!ok) main.post { toast("Couldn't save photo") }
                }
            }
            return
        }
        renderer.requestPhoto { bmp, quality ->
            if (bmp == null) {
                main.post { main.removeCallbacksAndMessages(token); photoBusy = false; toast("Photo failed") }
                return@requestPhoto
            }
            io.execute {
                val ok = try { savePhoto(bmp, quality, loc, takenAt) } catch (e: Exception) { false }
                main.post {
                    main.removeCallbacksAndMessages(token)
                    photoBusy = false
                    if (!ok) toast("Couldn't save photo")
                }
            }
        }
    }

    /** Flips the GL-order bitmap upright, writes the JPEG + metadata, then saves it to DCIM/OldCam. */
    private fun savePhoto(glBmp: Bitmap, quality: Int, loc: Location?, takenAt: Long): Boolean {
        val m = android.graphics.Matrix().apply { preScale(1f, -1f) }
        val up = Bitmap.createBitmap(glBmp, 0, 0, glBmp.width, glBmp.height, m, false)
        if (up != glBmp) glBmp.recycle()
        val name = "OLDCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(takenAt)) + ".jpg"

        if (Build.VERSION.SDK_INT < 29 && !hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            up.recycle()
            main.post { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2) }
            return false
        }
        // JPEG into a temp file first: the metadata is written into a file, then copied to the gallery
        val tmp = File(cacheDir, "pending.jpg")
        try {
            FileOutputStream(tmp).use { out ->
                if (!up.compress(Bitmap.CompressFormat.JPEG, quality, out)) return false
            }
        } finally {
            up.recycle()
        }
        try { writeExif(tmp, loc, takenAt) } catch (e: Exception) { /* photo is still fine without metadata */ }
        return try {
            if (Build.VERSION.SDK_INT < 29) saveLegacy(tmp, name, takenAt) else saveMediaStore(tmp, name, takenAt)
        } finally {
            tmp.delete()
        }
    }

    /**
     * NORMAL mode: the phone's JPEG is saved as it is. Its metadata (orientation, time, GPS) comes
     * from the camera; GPS is only added here if this phone's camera left it out.
     */
    private fun saveJpeg(bytes: ByteArray, loc: Location?, takenAt: Long): Boolean {
        if (Build.VERSION.SDK_INT < 29 && !hasPerm(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            main.post { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2) }
            return false
        }
        val name = "OLDCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(takenAt)) + ".jpg"
        val tmp = File(cacheDir, "pending.jpg")
        FileOutputStream(tmp).use { it.write(bytes) }
        if (loc != null) {
            try {
                if (!ExifInterface(tmp.absolutePath).getLatLong(FloatArray(2))) writeExif(tmp, loc, takenAt)
            } catch (e: Exception) { /* photo is still fine without metadata */ }
        }
        return try {
            if (Build.VERSION.SDK_INT < 29) saveLegacy(tmp, name, takenAt) else saveMediaStore(tmp, name, takenAt)
        } finally {
            tmp.delete()
        }
    }

    private fun writeExif(f: File, loc: Location?, takenAt: Long) {
        val exif = ExifInterface(f.absolutePath)
        val local = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(takenAt))
        exif.setAttribute(ExifInterface.TAG_DATETIME, local)
        exif.setAttribute("DateTimeOriginal", local)
        exif.setAttribute("Software", "OldCam")
        if (loc != null) {
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(loc.latitude))
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (loc.latitude >= 0) "N" else "S")
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(loc.longitude))
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (loc.longitude >= 0) "E" else "W")
            if (loc.hasAltitude()) {
                exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "${(abs(loc.altitude) * 100).roundToInt()}/100")
                exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (loc.altitude >= 0) "0" else "1")
            }
            val utc = TimeZone.getTimeZone("UTC")
            exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP,
                SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = utc }.format(Date(loc.time)))
            exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP,
                SimpleDateFormat("HH/1,mm/1,ss/1", Locale.US).apply { timeZone = utc }.format(Date(loc.time)))
        }
        exif.saveAttributes()
    }

    /** Degrees as EXIF rational "d/1,m/1,s/1000". */
    private fun dms(v: Double): String {
        val a = abs(v)
        val d = a.toInt()
        val mFull = (a - d) * 60
        val mm = mFull.toInt()
        val s = ((mFull - mm) * 60 * 1000).roundToInt()
        return "$d/1,$mm/1,$s/1000"
    }

    @TargetApi(29) // only called on Android 10+
    private fun saveMediaStore(src: File, name: String, takenAt: Long): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/OldCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: return false
        return try {
            contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(src).use { it.copyTo(out) } }
                ?: throw IllegalStateException("no stream")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    /** Android 6 to 9: copy the file into DCIM/OldCam directly and tell the gallery about it. */
    private fun saveLegacy(src: File, name: String, takenAt: Long): Boolean {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "OldCam")
        val file = File(dir, name)
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("mkdirs")
            FileInputStream(src).use { input -> FileOutputStream(file).use { input.copyTo(it) } }
            file.setLastModified(takenAt)
            MediaScannerConnection.scanFile(applicationContext, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            true
        } catch (e: Exception) {
            file.delete()
            false
        }
    }

    companion object {
        private const val SHUTTER_DP = 112
        private const val MODE_DP = 36
        private const val CONTROLS_DP = 12 + 50 + 10 + MODE_DP + 10 + SHUTTER_DP + 28 + 8
    }
}
