package com.oldcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One way of getting a lens on screen.
 *  - zoomRatio on the main (logical) camera: the phone's own camera service switches to the
 *    physical ultrawide / telephoto module (the official Android 11+ way).
 *  - a standalone camera id: open that sensor directly.
 *  - a physical id inside the logical camera: stream straight from that module.
 */
data class Route(
    val cameraId: String,
    val physicalId: String? = null,
    val zoomRatio: Float? = null,
    val digital: Float = 1f,
    /** Physical module the phone switches to at this zoom ratio (for its ISO / shutter limits). */
    val sensorHint: String? = null,
) {
    fun describe(): String = buildString {
        append("camera $cameraId")
        physicalId?.let { append(" → physical $it") }
        zoomRatio?.let { append(String.format(Locale.US, " @ zoom %.2f", it)) }
        if (digital != 1f) append(String.format(Locale.US, " (digital ×%.1f)", digital))
    }
}

class Lens(val label: String, val factor: Float, val routes: List<Route>)

class CameraController(ctx: Context, private val renderer: Renderer, private val listener: Listener) {

    interface Listener {
        /** Index 0 = ultrawide (may be null), 1 = main, 2 = tele. Main thread is NOT guaranteed; post yourself. */
        fun onLenses(lenses: List<Lens?>)
        fun onLensOpened(index: Int, route: Route)
        fun onCameraError(message: String)
    }

    companion object {
        private const val TAG = "OldCamCam"
        // Shutter policy: as short as the sensor's highest ISO allows, never longer than 1/60 s.
        // Shorter than 1/4000 s freezes nothing more (hand motion is already under a pixel) and only adds noise.
        private const val T_FLOOR_NS = 250_000L       // 1/4000 s
        private const val T_CAP_NS = 16_666_667L      // 1/60 s
        private const val MAX_DIGITAL_GAIN = 4.0      // extra brightening in the shader when the sensor is maxed out
        private const val FRAME_NS = 33_333_333L      // 30 fps
        private const val TARGET_LUMA = 0.40          // mean brightness of the camera image (the VHS grade lifts it a bit)
        private const val CLIP_OK = 0.04              // share of blown-out meter cells tolerated before exposing for highlights
        private const val HOLD = 0.35                 // once settled, ignore errors below ~half a stop (ln units, no hunting)
        private const val DONE = 0.10                 // close enough: settle
    }

    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("oldcam-cam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var lenses: List<Lens?>? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var gen = 0
    private var currentIndex = 1
    private var openingIndex = -1 // lens that is open or being opened; -1 = none
    private var currentRoute: Route? = null

    private val chCache = HashMap<String, CameraCharacteristics?>()

    // manual exposure loop (camera thread only)
    private var builder: CaptureRequest.Builder? = null
    private var canManual = false
    private var manual = false
    private var settled = false
    private var expoTotal = 0.0            // exposure time (ns) × ISO × digital gain
    private val frameExpo = LinkedHashMap<Long, Double>() // sensor timestamp -> exposure time × ISO of that frame
    private var latestExpo = 0.0
    private var lastMeterSeq = 0
    private val waiting = ArrayDeque<MeterSample>()   // meter readings whose frame result hasn't arrived yet
    private var unresolved = 0
    private var expRange: Range<Long>? = null
    private var isoRange: Range<Int>? = null
    private var isoCeil = Int.MAX_VALUE   // learned: highest ISO the module really applies
    private var tCeil = Long.MAX_VALUE    // learned: longest shutter it really applies
    private var clampedFrames = 0

    // NORMAL mode: plain photos through the phone's own still pipeline (camera thread only)
    private var normal = false
    private var pinch = 1f
    private var jpegReader: ImageReader? = null
    private val photoCallbacks = ArrayDeque<(ByteArray?) -> Unit>()

    // ------------------------------------------------------------------ public (any thread)

    fun open(index: Int) = handler.post { openInternal(index) }

    private fun openInternal(index: Int) {
        val ls = lenses ?: (try { discover() } catch (e: Exception) {
            Log.e(TAG, "discover", e); emptyList()
        }).also { if (it.isNotEmpty()) lenses = it; listener.onLenses(it.ifEmpty { listOf(null, null, null) }) }
        if (ls.isEmpty() || ls[1] == null) { listener.onCameraError("No camera found"); return }
        var i = index
        if (i !in ls.indices || ls[i] == null) i = 1
        if (i == openingIndex) return // already open / opening (e.g. permission result + onResume)
        currentIndex = i
        if (switchZoom(i, ls[i]!!.routes[0])) return
        closeInternal()
        pinch = 1f
        openingIndex = i
        val myGen = ++gen
        tryRoute(ls[i]!!, i, 0, myGen, 0)
    }

    /**
     * Lenses reached by zoom ratio on the same camera: just change the ratio in the running session
     * (the phone switches modules itself), no camera reopen. Much faster than closing and opening.
     */
    private fun switchZoom(index: Int, r: Route): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val cur = currentRoute ?: return false
        val s = session ?: return false
        val b = builder ?: return false
        if (cur.cameraId != r.cameraId || cur.physicalId != null || r.physicalId != null ||
            cur.zoomRatio == null || r.zoomRatio == null) return false
        return try {
            pinch = 1f
            applyZoom(b, r)
            ch(r.cameraId)?.let { loadSensorLimits(r, it) }
            s.setRepeatingRequest(b.build(), if (canManual) expoCallback else null, handler)
            renderer.digitalZoomBase = r.digital
            currentRoute = r
            openingIndex = index
            settled = false // other module, other aperture: re-check the exposure
            listener.onLensOpened(index, r)
            true
        } catch (e: Exception) {
            Log.w(TAG, "zoom switch", e)
            false
        }
    }

    /**
     * VHS (false): the effect shader + short-shutter exposure. NORMAL (true): plain preview and
     * full-resolution JPEGs from the phone's own still pipeline with its own auto exposure.
     * The two need different session outputs, so a running camera is reopened.
     */
    fun setMode(normalMode: Boolean) = handler.post {
        if (normalMode == normal) return@post
        normal = normalMode
        renderer.plain = normalMode
        val i = openingIndex
        if (i < 0) return@post
        gen++
        openingIndex = -1
        closeInternal()
        openInternal(i)
    }

    /** Pinch zoom. In NORMAL mode the camera itself crops (so the saved photo matches); VHS crops in the shader. */
    fun setPinch(p: Float) = handler.post {
        pinch = p
        val b = builder ?: return@post
        val s = session ?: return@post
        val r = currentRoute ?: return@post
        if (!normal) return@post
        try {
            applyZoom(b, r)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "pinch", e)
        }
    }

    /**
     * NORMAL mode shot: a single still request on the running session, no focus/exposure sequence
     * (continuous AF and AE are already settled), zero-shutter-lag allowed. [cb] gets the finished
     * JPEG (orientation + GPS already in its metadata) or null, on the camera thread.
     */
    fun takePicture(loc: Location?, deviceO: Int, cb: (ByteArray?) -> Unit) = handler.post {
        val d = device
        val s = session
        val reader = jpegReader
        val r = currentRoute
        val b0 = builder
        if (!normal || d == null || s == null || reader == null || r == null || b0 == null) { cb(null); return@post }
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(reader.surface)
            b.addTarget(renderer.cameraSurface!!)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b0.get(CaptureRequest.CONTROL_AF_MODE)?.let { b.set(CaptureRequest.CONTROL_AF_MODE, it) }
            b0.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)?.let { b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, it) }
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            applyZoom(b, r)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(r, deviceO))
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            loc?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
            if (Build.VERSION.SDK_INT >= 26) b.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
            photoCallbacks.addLast(cb)
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    photoCallbacks.removeFirstOrNull()?.invoke(null)
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "still capture", e)
            photoCallbacks.remove(cb)
            cb(null)
        }
    }

    private fun onJpeg(reader: ImageReader) {
        val img = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        val bytes = try {
            val buf = img.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            img.close()
        }
        photoCallbacks.removeFirstOrNull()?.invoke(bytes)
    }

    /** Clockwise rotation that makes the JPEG upright for device rotation [o] (standard Camera2 formula). */
    private fun jpegOrientation(r: Route, o: Int): Int {
        val c = (r.physicalId?.let { ch(it) }) ?: ch(r.cameraId)
        val so = c?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = c?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        return ((so + if (front) -o else o) % 360 + 360) % 360
    }

    /** Lens zoom ratio, plus (NORMAL mode) pinch and digital crop done by the camera itself. */
    private fun applyZoom(b: CaptureRequest.Builder, r: Route) {
        val c = ch(r.cameraId)
        if (Build.VERSION.SDK_INT >= 30 && r.zoomRatio != null) {
            var z: Float = r.zoomRatio
            if (normal) {
                z *= r.digital * pinch
                val range = c?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) z = z.coerceIn(range.lower, range.upper)
            }
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else if (normal && r.physicalId == null) {
            val aa = c?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val maxZ = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            val f = (r.digital * pinch).coerceIn(1f, maxOf(1f, maxZ))
            val w = (aa.width() / f).toInt()
            val h = (aa.height() / f).toInt()
            val x = (aa.width() - w) / 2
            val y = (aa.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
        }
    }

    fun close() = handler.post {
        gen++
        openingIndex = -1
        closeInternal()
    }

    fun release() = handler.post {
        gen++
        openingIndex = -1
        closeInternal()
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ lens discovery

    /** Cached: every lookup is a call into the camera service, and discovery needs dozens of them. */
    private fun ch(id: String): CameraCharacteristics? =
        if (chCache.containsKey(id)) chCache[id]
        else (try { manager.getCameraCharacteristics(id) } catch (e: Exception) { null }).also { chCache[id] = it }

    /** Proportional to 35mm-equivalent focal length (focal length / sensor diagonal of the active area). */
    private fun eq(c: CameraCharacteristics?): Float {
        if (c == null) return 0f
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return 0f
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        var w = phys.width
        var h = phys.height
        val pa = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val aa = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (pa != null && aa != null && pa.width > 0 && pa.height > 0) {
            w *= aa.width().toFloat() / pa.width
            h *= aa.height().toFloat() / pa.height
        }
        val d = sqrt(w * w + h * h)
        return if (d > 0f) f / d else 0f
    }

    private fun fmt(f: Float): String {
        val s = String.format(Locale.US, "%.1f", f)
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }

    private data class Cand(val id: String, val physical: Boolean, val factor: Float)

    private fun discover(): List<Lens?> {
        val sb = StringBuilder()
        val ids = try { manager.cameraIdList.toList() } catch (e: Exception) { emptyList() }
        val backs = ids.filter { ch(it)?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK }
        sb.append("Camera ids: ${ids.joinToString()}\nBack: ${backs.joinToString()}\n")
        if (backs.isEmpty()) {
            // tablets / Chromebooks with only a front or USB camera: use that one camera
            Log.i(TAG, sb.toString())
            val any = ids.firstOrNull() ?: return emptyList()
            return listOf(null, Lens("1", 1f, listOf(Route(any))), null)
        }
        val mainId = backs.first()
        val mainCh = ch(mainId)!!
        // zoom ratio (Android 11+) and physical cameras (Android 9+) don't exist on older phones;
        // those expose extra lenses as separate camera ids instead, which the candidates below cover.
        val zoomRange: Range<Float>? =
            if (Build.VERSION.SDK_INT >= 30) mainCh.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        val physIds = if (Build.VERSION.SDK_INT >= 28) mainCh.physicalCameraIds.toList() else emptyList()
        sb.append("Main: $mainId  zoom range: ${zoomRange ?: "n/a"}\nPhysical in main: ${physIds.joinToString().ifEmpty { "none" }}\n")

        // reference = the physical module that matches the logical camera's default view
        val logicalEq = eq(mainCh)
        var refEq = logicalEq
        val logicalFocals = mainCh.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.size ?: 0
        if (physIds.isNotEmpty()) {
            val best = if (logicalFocals == 1 && logicalEq > 0f) {
                // the module whose view matches the logical camera's single focal length
                physIds.map { eq(ch(it)) }.filter { it > 0f }.minByOrNull { abs(ln(it / logicalEq)) }
            } else {
                // logical camera lists several focal lengths: the main module is the one with the biggest sensor
                physIds.mapNotNull { id ->
                    val c = ch(id)
                    val ps = c?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    if (ps == null) null else (ps.width * ps.width + ps.height * ps.height) to eq(c)
                }.filter { it.second > 0f }.maxByOrNull { it.first }?.second
            }
            if (best != null) refEq = best
        }

        val cands = ArrayList<Cand>()
        if (refEq > 0f) {
            for (id in backs) if (id != mainId) {
                val e = eq(ch(id)); if (e > 0f) cands.add(Cand(id, false, e / refEq))
            }
            for (id in physIds) {
                val e = eq(ch(id)); if (e > 0f) cands.add(Cand(id, true, e / refEq))
            }
        }
        for (c in cands) sb.append(String.format(Locale.US, "  %s %s  ×%.2f\n", if (c.physical) "phys" else "id", c.id, c.factor))

        // ---- ultrawide
        val uwC = cands.filter { it.factor in 0.2f..0.85f }.sortedBy { it.factor }
        val uwRoutes = ArrayList<Route>()
        if (zoomRange != null && zoomRange.lower < 0.9f) {
            uwRoutes.add(Route(mainId, zoomRatio = zoomRange.lower, sensorHint = uwC.firstOrNull { it.physical }?.id))
        }
        uwC.filter { !it.physical }.forEach { uwRoutes.add(Route(it.id)) }
        uwC.filter { it.physical }.forEach { uwRoutes.add(Route(mainId, physicalId = it.id)) }
        val uwFactor = when {
            zoomRange != null && zoomRange.lower < 0.9f -> zoomRange.lower
            uwC.isNotEmpty() -> uwC.first().factor
            else -> 0f
        }
        val uw = if (uwRoutes.isEmpty()) null else Lens(fmt(uwFactor), uwFactor, uwRoutes.distinct())

        // ---- main
        val mainPhys = cands.filter { it.physical && it.factor in 0.85f..1.2f }.minByOrNull { abs(ln(it.factor)) }?.id
        val main = Lens("1", 1f, listOf(Route(mainId, zoomRatio = if (zoomRange != null) 1f else null, sensorHint = mainPhys)))

        // ---- telephoto
        val teleC = cands.filter { it.factor in 1.8f..12f }.sortedByDescending { it.factor }
        val teleRoutes = ArrayList<Route>()
        val teleFactor = teleC.firstOrNull()?.factor
        val teleLabel = if (teleFactor != null) (teleFactor * 2f).roundToInt() / 2f else 3.5f
        val want = max(teleLabel, teleFactor ?: 0f)
        // zoom ratio at or past the tele module's factor: the phone switches to it, and it's the fastest route
        // (same session as the other lenses), so it goes first when the phone has a real tele module
        val zoomTele = if (zoomRange != null && zoomRange.upper >= 1.5f) {
            val r = minOf(want, zoomRange.upper)
            Route(mainId, zoomRatio = r, digital = if (r < want) want / r else 1f,
                sensorHint = if (r >= (teleFactor ?: Float.MAX_VALUE)) teleC.firstOrNull { it.physical }?.id else null)
        } else null
        if (zoomTele != null && zoomTele.digital == 1f && teleFactor != null) teleRoutes.add(zoomTele)
        teleC.filter { !it.physical }.take(1).forEach { teleRoutes.add(Route(it.id)) }
        teleC.filter { it.physical }.take(1).forEach { teleRoutes.add(Route(mainId, physicalId = it.id)) }
        teleRoutes.add(zoomTele ?: Route(mainId, digital = teleLabel))
        val tele = Lens(fmt(teleLabel), teleFactor ?: teleLabel, teleRoutes.distinct())

        sb.append("\nUltrawide routes:\n").append(uw?.routes?.joinToString("\n") { "  " + it.describe() } ?: "  none")
        sb.append("\nTele routes:\n").append(tele.routes.joinToString("\n") { "  " + it.describe() })
        Log.i(TAG, sb.toString())
        return listOf(uw, main, tele)
    }

    // ------------------------------------------------------------------ opening

    private fun pickSize(r: Route): Size {
        val c = (r.physicalId?.let { ch(it) }?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
            ?: ch(r.cameraId)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = c?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1440, 1080)
        // NORMAL runs a full-size JPEG stream next to it: keep the preview at 1080p-class so every
        // phone supports the pair
        val maxW = if (normal) 1440 else 2048
        val maxH = if (normal) 1080 else 1536
        val fourThree = sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f && it.width <= maxW && it.height <= maxH }
        fourThree.maxByOrNull { it.width * it.height }?.let { return it }
        sizes.filter { it.width <= 1920 && it.height <= 1440 }.maxByOrNull { it.width * it.height }?.let { return it }
        return sizes.minByOrNull { it.width * it.height }!!
    }

    /** Biggest 4:3 JPEG (same framing as the preview), else the biggest one. */
    private fun jpegSize(r: Route): Size? {
        val c = (r.physicalId?.let { ch(it) }?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
            ?: ch(r.cameraId)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = c?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        return sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        currentRoute = null
        builder = null
        renderer.digitalGain = 1f
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        while (photoCallbacks.isNotEmpty()) photoCallbacks.removeFirst().invoke(null)
    }

    private fun next(lens: Lens, index: Int, i: Int, myGen: Int, why: String) {
        Log.w(TAG, "route failed: ${lens.routes[i].describe()} — $why")
        closeInternal()
        if (myGen != gen) return
        if (i + 1 < lens.routes.size) tryRoute(lens, index, i + 1, myGen, 0)
        else { openingIndex = -1; listener.onCameraError("Couldn't open the ${lens.label}× lens ($why)") }
    }

    @SuppressLint("MissingPermission") // only called after the CAMERA permission was granted
    private fun tryRoute(lens: Lens, index: Int, i: Int, myGen: Int, retry: Int) {
        if (myGen != gen) return
        val r = lens.routes[i]
        val size = pickSize(r)
        val logical = ch(r.cameraId)
        renderer.sensorOrientation = (r.physicalId?.let { ch(it) } ?: logical)
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        try {
            // open the camera first; the GL side starts up in parallel and is only needed for the session
            manager.openCamera(r.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (myGen != gen) { d.close(); return }
                    device = d
                    renderer.setStreamSize(size.width, size.height) // waits for GL init if still running
                    val surface = renderer.cameraSurface ?: run {
                        next(lens, index, i, myGen, "renderer not ready"); return
                    }
                    val reader = if (normal) jpegSize(r)?.let { js ->
                        ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 3)
                            .also { it.setOnImageAvailableListener({ rd -> onJpeg(rd) }, handler) }
                    } else null
                    jpegReader = reader
                    try {
                        val cb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (myGen != gen) { s.close(); return }
                                session = s
                                try {
                                    startRepeating(d, r)
                                } catch (e: Exception) {
                                    next(lens, index, i, myGen, "request: ${e.message}"); return
                                }
                                currentRoute = r
                                listener.onLensOpened(index, r)
                                watchdog(lens, index, i, myGen, renderer.frameCount)
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                next(lens, index, i, myGen, "session config failed")
                            }
                        }
                        val surfaces = listOfNotNull(surface, reader?.surface)
                        if (Build.VERSION.SDK_INT >= 28) {
                            val ocs = surfaces.map { sf -> OutputConfiguration(sf).also { oc -> r.physicalId?.let { oc.setPhysicalCameraId(it) } } }
                            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, ocs, executor, cb))
                        } else {
                            @Suppress("DEPRECATION")
                            d.createCaptureSession(surfaces, cb, handler)
                        }
                    } catch (e: Exception) {
                        next(lens, index, i, myGen, "session: ${e.message}")
                    }
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device == d) { device = null; session = null; currentRoute = null; openingIndex = -1 }
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device == d) { device = null; session = null }
                    if (myGen != gen) return
                    if ((error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) && retry < 4) {
                        handler.postDelayed({ tryRoute(lens, index, i, myGen, retry + 1) }, 350)
                    } else if (error == ERROR_CAMERA_DISABLED) {
                        openingIndex = -1
                        listener.onCameraError("Camera is disabled by the system")
                    } else {
                        next(lens, index, i, myGen, "device error $error")
                    }
                }
            }, handler)
        } catch (e: CameraAccessException) {
            if (retry < 4 && (e.reason == CameraAccessException.CAMERA_IN_USE || e.reason == CameraAccessException.MAX_CAMERAS_IN_USE)) {
                handler.postDelayed({ tryRoute(lens, index, i, myGen, retry + 1) }, 350)
            } else next(lens, index, i, myGen, "open: ${e.message}")
        } catch (e: Exception) {
            next(lens, index, i, myGen, "open: ${e.message}")
        }
    }

    /** Some phones accept a physical stream but never deliver frames. Fall through to the next route then. */
    private fun watchdog(lens: Lens, index: Int, i: Int, myGen: Int, startFrames: Long) {
        handler.postDelayed({
            if (myGen == gen && currentRoute == lens.routes[i] && renderer.frameCount == startFrames) {
                if (i + 1 < lens.routes.size) next(lens, index, i, myGen, "no frames")
            }
        }, 3000)
    }

    private fun startRepeating(d: CameraDevice, r: Route) {
        val s = session ?: return
        val c = ch(r.cameraId) ?: return
        val b = d.createCaptureRequest(if (normal) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_RECORD)
        b.addTarget(renderer.cameraSurface!!)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        when {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in af -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }

        if (normal) {
            // NORMAL: the phone's own auto exposure, white balance and processing, untouched
            val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()
            if (CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            applyZoom(b, r)
            renderer.digitalZoomBase = r.digital
            canManual = false
            manual = false
            renderer.digitalGain = 1f
            builder = b
            s.setRepeatingRequest(b.build(), null, handler)
            return
        }

        // Prefer a steady 30 fps (highest minimum with max 30).
        c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.upper == 30 }?.maxByOrNull { it.lower }
            ?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

        // Keep the phone's own processing light: no extra sharpening, fast (not HQ) noise reduction,
        // no electronic stabilisation crop. The look comes only from our shader.
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
        if (CaptureRequest.EDGE_MODE_OFF in edge) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
        if (CaptureRequest.NOISE_REDUCTION_MODE_FAST in nr) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()
        if (CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)

        applyZoom(b, r)
        renderer.digitalZoomBase = r.digital

        // Short shutter needs manual exposure. The phone's AE gives the first frames, then this class
        // takes over from the first meter reading: same brightness, shutter as short as possible.
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        loadSensorLimits(r, c)
        canManual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
            expRange != null && isoRange != null
        manual = false
        settled = false
        frameExpo.clear()
        latestExpo = 0.0
        waiting.clear()
        lastMeterSeq = renderer.meter?.seq ?: 0
        renderer.digitalGain = 1f
        builder = b
        Log.i(TAG, "manual exposure: $canManual  exp=$expRange iso=$isoRange")
        s.setRepeatingRequest(b.build(), if (canManual) expoCallback else null, handler)
    }

    /**
     * ISO / shutter limits of the module that actually delivers the picture. With zoom-ratio lenses
     * that's a physical module inside the logical camera, often with a lower top ISO than the logical
     * camera reports; using the wrong limits left the ultrawide stuck too dark.
     */
    private fun loadSensorLimits(r: Route, c: CameraCharacteristics) {
        val sensorCh = (r.physicalId ?: r.sensorHint)?.let { ch(it) } ?: c
        expRange = sensorCh.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        isoRange = sensorCh.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        isoCeil = Int.MAX_VALUE
        tCeil = Long.MAX_VALUE
        clampedFrames = 0
    }

    private val expoCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (s != session) return
            val t = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (manual && t != null && iso != null) {
                // The phone quietly clamps values its module can't do. Learn the real ceiling, so the
                // rest of the brightness goes to shutter time / shader gain instead of being lost.
                val reqIso = request.get(CaptureRequest.SENSOR_SENSITIVITY)
                val reqT = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME)
                val isoClamped = reqIso != null && iso < reqIso * 0.9
                val tClamped = reqT != null && t < reqT * 0.9
                // several frames in a row, so a single odd frame during a module switch doesn't count
                clampedFrames = if (isoClamped || tClamped) clampedFrames + 1 else 0
                if (clampedFrames >= 3) {
                    if (isoClamped && iso < isoCeil) { isoCeil = iso; settled = false }
                    if (tClamped && t < tCeil) { tCeil = t; settled = false }
                }
            }
            if (t != null && iso != null && ts != null && t > 0 && iso > 0) {
                latestExpo = t.toDouble() * iso
                frameExpo[ts] = latestExpo
                while (frameExpo.size > 60) frameExpo.remove(frameExpo.keys.first())
            }
            val m = renderer.meter
            if (m != null && m.seq != lastMeterSeq) {
                lastMeterSeq = m.seq
                waiting.addLast(m)
                while (waiting.size > 8) waiting.removeFirst()
            }
            if (waiting.isEmpty()) return
            // Pair each reading with the exposure of the exact frame it measured. Corrections then
            // start from what the sensor really did, not from what was last asked for, so requests
            // still in the pipeline can't make it overshoot and pump up and down.
            val hit = waiting.lastOrNull { frameExpo.containsKey(it.ts) }
            if (hit != null) {
                while (waiting.isNotEmpty() && waiting.first().seq <= hit.seq) waiting.removeFirst()
                unresolved = 0
                correct(s, hit, frameExpo[hit.ts]!! * hit.gain)
                return
            }
            // timestamps never line up on this phone: fall back to the newest frame's exposure
            if (++unresolved >= 15 && latestExpo > 0.0) {
                val last = waiting.last()
                waiting.clear()
                unresolved = 0
                correct(s, last, latestExpo * last.gain)
            }
        }
    }

    private fun correct(s: CameraCaptureSession, m: MeterSample, frameTotal: Double) {
        // brightness error as a log ratio of linear light (the image is gamma encoded, ~2.2)
        var err = 2.2 * ln(TARGET_LUMA / m.luma.toDouble().coerceIn(0.005, 0.995))
        // too much blown out: expose for the highlights instead
        if (m.clipped > CLIP_OK) err = minOf(err, 0.7 * ln(CLIP_OK / m.clipped))
        if (!manual) {
            manual = true
            expoTotal = frameTotal * exp(err.coerceIn(-2.8, 2.8))
            applyExposure(s)
            return
        }
        if (settled && abs(err) < HOLD) return
        if (abs(err) < DONE) { settled = true; return }
        settled = false
        expoTotal = frameTotal * exp((err * 0.8).coerceIn(-2.1, 2.1))
        applyExposure(s)
    }

    /** Splits [expoTotal] into the shortest shutter time the sensor allows, then ISO, then shader gain. */
    private fun applyExposure(s: CameraCaptureSession) {
        val b = builder ?: return
        val er = expRange ?: return
        val ir = isoRange ?: return
        val isoMin = ir.lower.toDouble()
        val isoMax = minOf(ir.upper, isoCeil).coerceAtLeast(ir.lower).toDouble()
        val tMin = max(er.lower, 1L).toDouble()
        val tCap = minOf(T_CAP_NS, er.upper, tCeil).coerceAtLeast(max(er.lower, 1L)).toDouble()
        val tFloor = max(T_FLOOR_NS.toDouble(), tMin).coerceAtMost(tCap)
        expoTotal = expoTotal.coerceIn(tMin * isoMin, tCap * isoMax * MAX_DIGITAL_GAIN)

        var t = max(expoTotal / isoMax, tFloor)
        var iso = expoTotal / t
        if (iso < isoMin) { iso = isoMin; t = max(expoTotal / isoMin, tMin) }
        var gain = 1.0
        if (t > tCap) { t = tCap; iso = isoMax; gain = expoTotal / (tCap * isoMax) }

        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t.toLong())
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.roundToInt().coerceIn(ir.lower, ir.upper))
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, FRAME_NS)
        try {
            s.setRepeatingRequest(b.build(), expoCallback, handler)
            renderer.digitalGain = gain.toFloat()
        } catch (e: Exception) {
            Log.w(TAG, "exposure request", e)
        }
    }
}
