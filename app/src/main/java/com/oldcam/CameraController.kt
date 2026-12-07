package com.oldcam

import android.annotation.SuppressLint
import android.content.Context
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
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
        private const val TARGET_LUMA = 0.45          // ≈ what the phone's own auto exposure aims for (mid grey)
        private const val AUTO_PHASE_MS = 700L        // let the phone's AE settle first, then take over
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
    private var currentRoute: Route? = null

    // manual exposure loop (camera thread only)
    private var builder: CaptureRequest.Builder? = null
    private var manual = false
    private var autoUntil = 0L
    private var expoTotal = 0.0            // exposure time (ns) × ISO × digital gain
    private var seedTotal = 0.0
    private var lastApply = 0L
    private var lastMeterSeq = -1
    private var expRange: Range<Long>? = null
    private var isoRange: Range<Int>? = null

    // ------------------------------------------------------------------ public (any thread)

    fun open(index: Int) = handler.post {
        val ls = lenses ?: (try { discover() } catch (e: Exception) {
            Log.e(TAG, "discover", e); emptyList()
        }).also { if (it.isNotEmpty()) lenses = it; listener.onLenses(it.ifEmpty { listOf(null, null, null) }) }
        if (ls.isEmpty() || ls[1] == null) { listener.onCameraError("No camera found"); return@post }
        var i = index
        if (i !in ls.indices || ls[i] == null) i = 1
        currentIndex = i
        closeInternal()
        val myGen = ++gen
        tryRoute(ls[i]!!, i, 0, myGen, 0)
    }

    fun close() = handler.post {
        gen++
        closeInternal()
    }

    fun release() = handler.post {
        gen++
        closeInternal()
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ lens discovery

    private fun ch(id: String): CameraCharacteristics? =
        try { manager.getCameraCharacteristics(id) } catch (e: Exception) { null }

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
        if (zoomRange != null && zoomRange.lower < 0.9f) uwRoutes.add(Route(mainId, zoomRatio = zoomRange.lower))
        uwC.filter { !it.physical }.forEach { uwRoutes.add(Route(it.id)) }
        uwC.filter { it.physical }.forEach { uwRoutes.add(Route(mainId, physicalId = it.id)) }
        val uwFactor = when {
            zoomRange != null && zoomRange.lower < 0.9f -> zoomRange.lower
            uwC.isNotEmpty() -> uwC.first().factor
            else -> 0f
        }
        val uw = if (uwRoutes.isEmpty()) null else Lens(fmt(uwFactor), uwFactor, uwRoutes.distinct())

        // ---- main
        val main = Lens("1", 1f, listOf(Route(mainId, zoomRatio = if (zoomRange != null) 1f else null)))

        // ---- telephoto
        val teleC = cands.filter { it.factor in 1.8f..12f }.sortedByDescending { it.factor }
        val teleRoutes = ArrayList<Route>()
        val teleFactor = teleC.firstOrNull()?.factor
        val teleLabel = if (teleFactor != null) (teleFactor * 2f).roundToInt() / 2f else 3.5f
        teleC.filter { !it.physical }.take(1).forEach { teleRoutes.add(Route(it.id)) }
        teleC.filter { it.physical }.take(1).forEach { teleRoutes.add(Route(mainId, physicalId = it.id)) }
        if (zoomRange != null && zoomRange.upper >= 1.5f) {
            val want = max(teleLabel, teleFactor ?: 0f)
            val r = minOf(want, zoomRange.upper)
            teleRoutes.add(Route(mainId, zoomRatio = r, digital = if (r < want) want / r else 1f))
        } else {
            teleRoutes.add(Route(mainId, digital = teleLabel))
        }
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
        val fourThree = sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f && it.width <= 2048 && it.height <= 1536 }
        fourThree.maxByOrNull { it.width * it.height }?.let { return it }
        sizes.filter { it.width <= 1920 && it.height <= 1440 }.maxByOrNull { it.width * it.height }?.let { return it }
        return sizes.minByOrNull { it.width * it.height }!!
    }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        currentRoute = null
        builder = null
        renderer.digitalGain = 1f
    }

    private fun next(lens: Lens, index: Int, i: Int, myGen: Int, why: String) {
        Log.w(TAG, "route failed: ${lens.routes[i].describe()} — $why")
        closeInternal()
        if (myGen != gen) return
        if (i + 1 < lens.routes.size) tryRoute(lens, index, i + 1, myGen, 0)
        else listener.onCameraError("Couldn't open the ${lens.label}× lens ($why)")
    }

    @SuppressLint("MissingPermission") // only called after the CAMERA permission was granted
    private fun tryRoute(lens: Lens, index: Int, i: Int, myGen: Int, retry: Int) {
        if (myGen != gen) return
        val r = lens.routes[i]
        val size = pickSize(r)
        val logical = ch(r.cameraId)
        renderer.sensorOrientation = (r.physicalId?.let { ch(it) } ?: logical)
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        renderer.setStreamSize(size.width, size.height)
        val surface = renderer.cameraSurface ?: run { listener.onCameraError("Renderer not ready"); return }
        try {
            manager.openCamera(r.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (myGen != gen) { d.close(); return }
                    device = d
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
                        if (Build.VERSION.SDK_INT >= 28) {
                            val oc = OutputConfiguration(surface)
                            r.physicalId?.let { oc.setPhysicalCameraId(it) }
                            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(oc), executor, cb))
                        } else {
                            @Suppress("DEPRECATION")
                            d.createCaptureSession(listOf(surface), cb, handler)
                        }
                    } catch (e: Exception) {
                        next(lens, index, i, myGen, "session: ${e.message}")
                    }
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device == d) { device = null; session = null }
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device == d) { device = null; session = null }
                    if (myGen != gen) return
                    if ((error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) && retry < 4) {
                        handler.postDelayed({ tryRoute(lens, index, i, myGen, retry + 1) }, 350)
                    } else if (error == ERROR_CAMERA_DISABLED) {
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
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(renderer.cameraSurface!!)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        when {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in af -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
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

        if (Build.VERSION.SDK_INT >= 30) r.zoomRatio?.let { b.set(CaptureRequest.CONTROL_ZOOM_RATIO, it) }
        renderer.digitalZoomBase = r.digital

        // Short shutter needs manual exposure. The phone's AE runs for a moment to find the scene
        // brightness, then this class takes over: same brightness, shutter as short as possible.
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        val sensorCh = r.physicalId?.let { ch(it) } ?: c
        expRange = sensorCh.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        isoRange = sensorCh.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val canManual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
            expRange != null && isoRange != null
        manual = false
        seedTotal = 0.0
        lastMeterSeq = -1
        renderer.digitalGain = 1f
        autoUntil = SystemClock.elapsedRealtime() + AUTO_PHASE_MS
        builder = b
        Log.i(TAG, "manual exposure: $canManual  exp=$expRange iso=$isoRange")
        s.setRepeatingRequest(b.build(), if (canManual) expoCallback else null, handler)
    }

    private val expoCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (s != session) return
            val now = SystemClock.elapsedRealtime()
            if (!manual) {
                // remember what the phone's AE settled on
                val t = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                if (t != null && iso != null && t > 0 && iso > 0) seedTotal = t.toDouble() * iso
                if (now >= autoUntil) {
                    expoTotal = if (seedTotal > 0) seedTotal else 10_000_000.0 * 400 // 1/100 s at ISO 400
                    manual = true
                    applyExposure(s, now)
                }
                return
            }
            // wait for the last change to reach the sensor (a few frames), then correct from the meter
            if (now - lastApply < 200) return
            val seq = renderer.meterSeq
            if (seq == lastMeterSeq) return
            lastMeterSeq = seq
            val m = renderer.meterLuma.toDouble()
            if (m < 0) return
            // the meter is gamma encoded; convert the brightness error to linear light
            val ratio = (TARGET_LUMA / m.coerceIn(0.01, 0.99)).pow(2.2)
            val step = ln(ratio)
            if (abs(step) < 0.1) return
            expoTotal *= exp((step * 0.6).coerceIn(-1.4, 1.4)) // damped, at most 4x per step
            applyExposure(s, now)
        }
    }

    /** Splits [expoTotal] into the shortest shutter time the sensor allows, then ISO, then shader gain. */
    private fun applyExposure(s: CameraCaptureSession, now: Long) {
        val b = builder ?: return
        val er = expRange ?: return
        val ir = isoRange ?: return
        val isoMin = ir.lower.toDouble()
        val isoMax = ir.upper.toDouble()
        val tMin = max(er.lower, 1L).toDouble()
        val tCap = minOf(T_CAP_NS, er.upper).toDouble()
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
            lastApply = now
        } catch (e: Exception) {
            Log.w(TAG, "exposure request", e)
        }
    }
}
