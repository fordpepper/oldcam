package com.oldcam

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * Owns the GL thread. Camera frames arrive in a SurfaceTexture, get the look applied once into an
 * offscreen framebuffer, and that framebuffer is shown on screen. A photo renders the same frame
 * again at full size, so the viewfinder shows what gets saved.
 *
 * Orientation: "o" is the device rotation (0/90/180/270, clockwise). The output image is always
 * rendered upright relative to gravity, landscape when the phone is held sideways.
 */
class Renderer {
    companion object {
        private const val TAG = "OldCamGL"
        private const val METER_W = 32
        private const val METER_H = 24
    }

    private val thread = HandlerThread("oldcam-gl").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var winSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var winW = 0
    private var winH = 0

    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    var cameraSurface: Surface? = null
        private set

    private var effectProg = 0
    private var displayProg = 0
    private var meterProg = 0
    private var uMeterXf = 0
    private var uMeterGain = 0
    private var meterFbo = 0
    private val meterBuf = ByteBuffer.allocateDirect(METER_W * METER_H * 4).order(ByteOrder.nativeOrder())
    private val uni = HashMap<String, Int>()
    private var uDisplayM = 0
    private lateinit var quad: FloatBuffer

    private var fbo = 0
    private var fboTex = 0
    private var fboW = 0
    private var fboH = 0
    private var stampTex = 0
    private var stampKey = ""

    private val stM = FloatArray(16)
    private val tmpA = FloatArray(16)
    private val tmpB = FloatArray(16)
    private val xf = FloatArray(16)

    private val t0 = System.nanoTime()
    private var released = false
    private var ready = false

    // ---- state written from the UI / camera threads
    private val look: Look = Looks.VHS
    @Volatile var deviceOrientation = 0
    @Volatile var stampOpts = StampOpts(is24h = true, time = true, date = true, coords = null)
    /** Extra brightness gain (linear light) when the sensor is already at its limit; set by the exposure loop. */
    @Volatile var digitalGain = 1f
    /** NORMAL mode: show the camera image as it is (no effect, no stamp, zoom done by the camera). */
    @Volatile var plain = false
    @Volatile var digitalZoomBase = 1f   // set per lens route (digital fallback)
    @Volatile var pinchZoom = 1f         // user pinch
    @Volatile var previewRect = Rect()
    @Volatile var sensorOrientation = 90
    @Volatile private var streamW = 1440
    @Volatile private var streamH = 1080
    @Volatile var frameCount = 0L
        private set
    @Volatile private var quarterInSt = true
    /** Latest exposure meter reading (null until the first one). */
    @Volatile var meter: MeterSample? = null
        private set
    private var meterSeq = 0
    private var photoRequest: ((Bitmap?, Int) -> Unit)? = null

    fun start(onReady: () -> Unit) {
        handler.post {
            try {
                initGl()
                ready = true
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "GL init failed", e)
            }
        }
    }

    // ------------------------------------------------------------------ public API (any thread)

    fun setStreamSize(w: Int, h: Int) {
        runSync {
            streamW = w; streamH = h
            surfaceTexture?.setDefaultBufferSize(w, h)
        }
    }

    fun setWindow(surface: Surface?, w: Int, h: Int) {
        runSync {
            if (!ready) return@runSync
            if (winSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
                EGL14.eglDestroySurface(eglDisplay, winSurface)
                winSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                winSurface = try {
                    EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0) ?: EGL14.EGL_NO_SURFACE
                } catch (e: Exception) { Log.e(TAG, "window surface", e); EGL14.EGL_NO_SURFACE }
                winW = w; winH = h
                if (winSurface != EGL14.EGL_NO_SURFACE) {
                    makeCurrent(winSurface)
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    EGL14.eglSwapBuffers(eglDisplay, winSurface)
                }
            }
        }
    }

    /** Takes a photo from the next camera frame. Callback runs on the GL thread with an upside-down (GL order) bitmap. */
    fun requestPhoto(cb: (Bitmap?, Int) -> Unit) {
        handler.post { photoRequest = cb }
    }

    fun release() {
        handler.post {
            released = true
            try {
                surfaceTexture?.release()
                cameraSurface?.release()
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (winSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, winSurface)
                    if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (e: Exception) {
                Log.w(TAG, "release", e)
            }
            thread.quitSafely()
        }
    }

    /** Whether the output frame is landscape for device rotation [o]. */
    fun outputLandscape(o: Int): Boolean {
        val (pw, ph) = naturalDims()
        return (pw > ph) xor (o % 180 == 90)
    }

    // ------------------------------------------------------------------ GL setup

    private fun runSync(r: () -> Unit) {
        if (Looper.myLooper() == thread.looper) { r(); return }
        val latch = CountDownLatch(1)
        val ok = handler.post { try { r() } finally { latch.countDown() } }
        if (ok) latch.await(3, TimeUnit.SECONDS)
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)

        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

        effectProg = program(Shaders.VERTEX, Shaders.EFFECT_FRAG)
        displayProg = program(Shaders.VERTEX, Shaders.DISPLAY_FRAG)
        GLES20.glUseProgram(effectProg)
        for (name in listOf(
            "sTex", "sStamp", "uXf", "uRes", "uS", "uTime", "uSeed", "uLumaBlur", "uChromaBlur", "uChromaShift",
            "uSharpen", "uSat", "uContrast", "uBright", "uLift", "uFade", "uTint", "uNoise", "uChromaNoise",
            "uGrain", "uScan", "uVignette", "uJitter", "uTracking", "uWeave", "uDust", "uFlicker", "uLeak",
            "uBloom", "uFringe", "uRound", "uStampOn", "uGain",
        )) uni[name] = GLES20.glGetUniformLocation(effectProg, name)
        GLES20.glUniform1i(u("sTex"), 0)
        GLES20.glUniform1i(u("sStamp"), 1)
        GLES20.glUseProgram(displayProg)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(displayProg, "sTex"), 0)
        uDisplayM = GLES20.glGetUniformLocation(displayProg, "uM")
        meterProg = program(Shaders.VERTEX, Shaders.METER_FRAG)
        GLES20.glUseProgram(meterProg)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(meterProg, "sTex"), 0)
        uMeterXf = GLES20.glGetUniformLocation(meterProg, "uXf")
        uMeterGain = GLES20.glGetUniformLocation(meterProg, "uGain")
        meterFbo = newFbo(METER_W, METER_H)[0]

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glGenTextures(1, t, 0)
        stampTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stampTex)
        texParams(GLES20.GL_LINEAR)
        // 1x1 transparent until the first stamp is drawn
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(4))

        val st = SurfaceTexture(oesTex)
        st.setDefaultBufferSize(streamW, streamH)
        st.setOnFrameAvailableListener({ onFrame() }, handler)
        surfaceTexture = st
        cameraSurface = Surface(st)
    }

    private fun u(name: String) = uni[name] ?: -1

    private fun texParams(filter: Int) {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun makeCurrent(s: EGLSurface) {
        if (!EGL14.eglMakeCurrent(eglDisplay, s, s, eglContext)) Log.w(TAG, "eglMakeCurrent failed")
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("shader compile: $log")
        }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    // ------------------------------------------------------------------ geometry

    /** Column-major affine map: s = a*u + b*v + c ; t = d*u + e*v + f */
    private fun affine(m: FloatArray, a: Float, b: Float, c: Float, d: Float, e: Float, f: Float) {
        Matrix.setIdentityM(m, 0)
        m[0] = a; m[1] = d; m[4] = b; m[5] = e; m[12] = c; m[13] = f
    }

    /** Maps coords of an image rotated clockwise by k quarter turns back to the source image. */
    private fun rotInv(out: FloatArray, k: Int) {
        Matrix.setIdentityM(out, 0)
        val step = FloatArray(16)
        affine(step, 0f, -1f, 1f, 1f, 0f, 0f) // s = 1 - v, t = u
        val tmp = FloatArray(16)
        repeat(((k % 4) + 4) % 4) {
            Matrix.multiplyMM(tmp, 0, out, 0, step, 0)
            System.arraycopy(tmp, 0, out, 0, 16)
        }
    }

    /** Extra quarter turns needed if the camera HAL did not rotate the SurfaceTexture itself. */
    private fun extraTurns(): Int {
        val so = sensorOrientation
        return if (so % 180 == 90 && !quarterInSt) so / 90 else 0
    }

    /** Size of the camera image after SurfaceTexture transform + extra turns ("as seen on the phone held upright"). */
    private fun naturalDims(): Pair<Int, Int> {
        var w = streamW; var h = streamH
        if (quarterInSt) { val t = w; w = h; h = t }
        if (extraTurns() % 2 == 1) { val t = w; w = h; h = t }
        return w to h
    }

    /** Builds uXf: output uv -> zoom -> rotation -> centre crop -> SurfaceTexture transform. */
    private fun buildXf(outW: Int, outH: Int, o: Int) {
        val k = (extraTurns() + o / 90) % 4
        // camera image dims in SurfaceTexture-output space
        var qw = streamW.toFloat(); var qh = streamH.toFloat()
        if (quarterInSt) { val t = qw; qw = qh; qh = t }
        val aQ = qw / qh
        val aOut = if (k % 2 == 0) outW.toFloat() / outH else outH.toFloat() / outW
        var cs = 1f; var ct = 1f
        if (aOut < aQ) cs = aOut / aQ else ct = aQ / aOut

        val z = if (plain) 1f else (digitalZoomBase * pinchZoom).coerceIn(1f, 12f)
        val zm = FloatArray(16); affine(zm, 1f / z, 0f, 0.5f - 0.5f / z, 0f, 1f / z, 0.5f - 0.5f / z)
        val rm = FloatArray(16); rotInv(rm, k)
        val cm = FloatArray(16); affine(cm, cs, 0f, 0.5f - 0.5f * cs, 0f, ct, 0.5f - 0.5f * ct)
        Matrix.multiplyMM(tmpA, 0, rm, 0, zm, 0)
        Matrix.multiplyMM(tmpB, 0, cm, 0, tmpA, 0)
        Matrix.multiplyMM(xf, 0, stM, 0, tmpB, 0)
    }

    /** Output frame size (w,h) at device rotation o. */
    private fun dims(lw: Int, lh: Int, o: Int): Pair<Int, Int> =
        if (outputLandscape(o)) lw to lh else lh to lw

    private fun previewDims(lk: Look): Pair<Int, Int> {
        val w = if (plain) 1440 else 960 // NORMAL preview sharp enough to judge focus
        val h = (w.toFloat() * lk.photoH / lk.photoW).toInt() and 1.inv()
        return w to h
    }

    // ------------------------------------------------------------------ per frame

    private fun onFrame() {
        if (released || !ready) return
        makeCurrent(if (winSurface != EGL14.EGL_NO_SURFACE) winSurface else pbuffer)
        val st = surfaceTexture ?: return
        try { st.updateTexImage() } catch (e: Exception) { Log.w(TAG, "updateTexImage", e); return }
        frameCount++
        st.getTransformMatrix(stM)
        quarterInSt = abs(stM[0]) < 0.5f && abs(stM[5]) < 0.5f

        val lk = look
        val now = System.nanoTime()
        val pr = photoRequest

        val o = deviceOrientation
        val (lw, lh) = previewDims(lk)
        val (w, h) = dims(lw, lh, o)
        ensureFbo(w, h)

        if (plain) {
            drawPlain(w, h, o)
        } else {
            renderVhs(lk, w, h, o, st.timestamp, now)
        }

        if (winSurface != EGL14.EGL_NO_SURFACE) {
            GLES20.glViewport(0, 0, winW, winH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val r = previewRect
            if (r.width() > 0 && r.height() > 0) {
                GLES20.glViewport(r.left, winH - r.bottom, r.width(), r.height())
                val dm = FloatArray(16)
                rotInv(dm, (4 - o / 90) % 4)
                drawTexture(fboTex, dm)
            }
            EGL14.eglSwapBuffers(eglDisplay, winSurface)
        }

        if (pr != null) {
            photoRequest = null
            if (plain) { pr(null, 0); return }
            val bmp = try { renderPhoto(lk, o, now) } catch (e: Throwable) { Log.e(TAG, "photo", e); null }
            pr(bmp, lk.jpegQuality)
        }
    }

    /** VHS viewfinder frame: meter, stamp, effect into the FBO. */
    private fun renderVhs(lk: Look, w: Int, h: Int, o: Int, frameTs: Long, now: Long) {
        if (frameCount % 2 == 0L) meter(w, h, o, frameTs)

        // stamp for the viewfinder
        val so = stampOpts
        val key = "$w|$h|" + Stamp.key(so)
        if (key != stampKey) {
            stampKey = key
            uploadStamp(stampTex, Stamp.render(w, h, so))
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        renderEffect(lk, w, h, o, stampTex, now)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /** NORMAL viewfinder frame: the camera image as it is (the meter shader with gain 1 is a plain copy). */
    private fun drawPlain(w: Int, h: Int, o: Int) {
        buildXf(w, h, o)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(meterProg)
        GLES20.glUniformMatrix4fv(uMeterXf, 1, false, xf, 0)
        GLES20.glUniform1f(uMeterGain, 1f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0) // never leave the render target bound while drawing into it
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        drawQuad()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /** Draws the plain camera image into a 32x24 buffer: centre-weighted mean brightness + clipped share. */
    private fun meter(w: Int, h: Int, o: Int, frameTs: Long) {
        val gain = digitalGain
        buildXf(w, h, o)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, meterFbo)
        GLES20.glViewport(0, 0, METER_W, METER_H)
        GLES20.glUseProgram(meterProg)
        GLES20.glUniformMatrix4fv(uMeterXf, 1, false, xf, 0)
        GLES20.glUniform1f(uMeterGain, gainUniform(gain))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        drawQuad()
        meterBuf.rewind()
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(0, 0, METER_W, METER_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, meterBuf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        var sum = 0f
        var wsum = 0f
        var clipped = 0
        for (y in 0 until METER_H) for (x in 0 until METER_W) {
            val i = (y * METER_W + x) * 4
            val r = meterBuf.get(i).toInt() and 0xFF
            val g = meterBuf.get(i + 1).toInt() and 0xFF
            val b = meterBuf.get(i + 2).toInt() and 0xFF
            if (maxOf(r, g, b) >= 250) clipped++
            val l = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            val dx = (x + 0.5f) / METER_W - 0.5f
            val dy = (y + 0.5f) / METER_H - 0.5f
            val wt = 1f - 1.6f * (dx * dx + dy * dy) // 1 in the centre, 0.6 in the corners
            sum += l * wt; wsum += wt
        }
        meter = MeterSample(++meterSeq, frameTs, sum / wsum, clipped.toFloat() / (METER_W * METER_H), gain)
    }

    /** digitalGain is linear light; the camera image is gamma encoded, so scale by gain^(1/2.2). */
    private fun gainUniform(g: Float = digitalGain): Float = Math.pow(g.toDouble(), 1.0 / 2.2).toFloat()

    private fun ensureFbo(w: Int, h: Int) {
        if (fbo != 0 && w == fboW && h == fboH) return
        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
        }
        val ids = newFbo(w, h)
        fbo = ids[0]; fboTex = ids[1]; fboW = w; fboH = h
    }

    private fun newFbo(w: Int, h: Int): IntArray {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        texParams(GLES20.GL_LINEAR)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) Log.e(TAG, "FBO incomplete $status (${w}x$h)")
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return intArrayOf(f[0], t[0])
    }

    private fun uploadStamp(tex: Int, bmp: Bitmap) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        bmp.recycle()
    }

    private fun renderEffect(lk: Look, w: Int, h: Int, o: Int, stamp: Int, now: Long) {
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(effectProg)
        buildXf(w, h, o)
        GLES20.glUniformMatrix4fv(u("uXf"), 1, false, xf, 0)
        GLES20.glUniform2f(u("uRes"), w.toFloat(), h.toFloat())
        GLES20.glUniform1f(u("uS"), minOf(w, h) / 480f)
        GLES20.glUniform1f(u("uTime"), ((now - t0) % 600_000_000_000L) / 1e9f)
        GLES20.glUniform1f(u("uSeed"), Random.nextFloat() * 500f)
        GLES20.glUniform1f(u("uLumaBlur"), lk.lumaBlur)
        GLES20.glUniform1f(u("uChromaBlur"), lk.chromaBlur)
        GLES20.glUniform1f(u("uChromaShift"), lk.chromaShift)
        GLES20.glUniform1f(u("uSharpen"), lk.sharpen)
        GLES20.glUniform1f(u("uSat"), lk.sat)
        GLES20.glUniform1f(u("uContrast"), lk.contrast)
        GLES20.glUniform1f(u("uBright"), lk.bright)
        GLES20.glUniform1f(u("uLift"), lk.lift)
        GLES20.glUniform1f(u("uFade"), lk.fade)
        GLES20.glUniform3f(u("uTint"), lk.tint[0], lk.tint[1], lk.tint[2])
        GLES20.glUniform1f(u("uNoise"), lk.noise)
        GLES20.glUniform1f(u("uChromaNoise"), lk.chromaNoise)
        GLES20.glUniform1f(u("uGrain"), lk.grain)
        GLES20.glUniform1f(u("uScan"), lk.scan)
        GLES20.glUniform1f(u("uVignette"), lk.vignette)
        GLES20.glUniform1f(u("uJitter"), lk.jitter)
        GLES20.glUniform1f(u("uTracking"), lk.tracking)
        GLES20.glUniform1f(u("uWeave"), lk.weave)
        GLES20.glUniform1f(u("uDust"), lk.dust)
        GLES20.glUniform1f(u("uFlicker"), lk.flicker)
        GLES20.glUniform1f(u("uLeak"), lk.leak)
        GLES20.glUniform1f(u("uBloom"), lk.bloom)
        GLES20.glUniform1f(u("uFringe"), lk.fringe)
        GLES20.glUniform1f(u("uRound"), lk.round)
        GLES20.glUniform1f(u("uStampOn"), 1f)
        GLES20.glUniform1f(u("uGain"), gainUniform())

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stamp)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0) // never leave the render target bound while drawing into it
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        drawQuad()
    }

    private fun drawTexture(tex: Int, m: FloatArray) {
        GLES20.glUseProgram(displayProg)
        GLES20.glUniformMatrix4fv(uDisplayM, 1, false, m, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        drawQuad()
    }

    private fun drawQuad() {
        quad.position(0)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Full-resolution still: same shader, rendered at the photo size, read back. */
    private fun renderPhoto(lk: Look, o: Int, now: Long): Bitmap {
        val (w, h) = dims(lk.photoW, lk.photoH, o)
        val ids = newFbo(w, h)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        val tmpStamp = t[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tmpStamp)
        texParams(GLES20.GL_LINEAR)
        uploadStamp(tmpStamp, Stamp.render(w, h, stampOpts))
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
        renderEffect(lk, w, h, o, tmpStamp, now)
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, intArrayOf(ids[0]), 0)
        GLES20.glDeleteTextures(1, intArrayOf(ids[1]), 0)
        GLES20.glDeleteTextures(1, intArrayOf(tmpStamp), 0)
        buf.rewind()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }
}

/** One meter reading: [ts] is the camera frame's sensor timestamp, [gain] the shader gain it was measured with. */
class MeterSample(val seq: Int, val ts: Long, val luma: Float, val clipped: Float, val gain: Float)
