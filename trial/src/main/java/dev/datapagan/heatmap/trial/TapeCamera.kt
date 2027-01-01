package dev.datapagan.heatmap.trial

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.Image
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.GL_CLAMP_TO_EDGE
import android.opengl.GLES20.GL_FLOAT
import android.opengl.GLES20.GL_FRAGMENT_SHADER
import android.opengl.GLES20.GL_LINEAR
import android.opengl.GLES20.GL_TEXTURE0
import android.opengl.GLES20.GL_TEXTURE_MAG_FILTER
import android.opengl.GLES20.GL_TEXTURE_MIN_FILTER
import android.opengl.GLES20.GL_TEXTURE_WRAP_S
import android.opengl.GLES20.GL_TEXTURE_WRAP_T
import android.opengl.GLES20.GL_TRIANGLE_STRIP
import android.opengl.GLES20.GL_VERTEX_SHADER
import android.opengl.GLES20.glActiveTexture
import android.opengl.GLES20.glAttachShader
import android.opengl.GLES20.glBindTexture
import android.opengl.GLES20.glCompileShader
import android.opengl.GLES20.glCreateProgram
import android.opengl.GLES20.glCreateShader
import android.opengl.GLES20.glDeleteShader
import android.opengl.GLES20.glDisableVertexAttribArray
import android.opengl.GLES20.glDrawArrays
import android.opengl.GLES20.glEnableVertexAttribArray
import android.opengl.GLES20.glGenTextures
import android.opengl.GLES20.glGetAttribLocation
import android.opengl.GLES20.glLinkProgram
import android.opengl.GLES20.glShaderSource
import android.opengl.GLES20.glTexParameteri
import android.opengl.GLES20.glUseProgram
import android.opengl.GLES20.glVertexAttribPointer
import android.opengl.GLES20.glViewport
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.View
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.concurrent.thread
import kotlin.math.hypot

private const val IMU_PERIOD_US = 8_000
private const val CAMERA_FPS = 30
private const val UNSIGNED_BYTE = 0xff
private const val UNSIGNED_SHORT = 0xffff
private const val CORNERS = 4
private const val STROKE_PX = 5f

private object IgnoreImu : SensorEventListener {
    override fun onSensorChanged(event: SensorEvent) = Unit

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

private fun floats(data: FloatArray) =
    ByteBuffer.allocateDirect(data.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(data)
            rewind()
        }

/** The camera image on the whole view, as the walk draws it. */
private class CameraImage {
    private val vertices = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv = floats(FloatArray(2 * CORNERS))
    private var program = 0
    var texture = 0

    fun create() {
        val textures = IntArray(1)
        glGenTextures(1, textures, 0)
        texture = textures[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        program = glCreateProgram()
        fun shader(type: Int, code: String) {
            val s = glCreateShader(type)
            glShaderSource(s, code)
            glCompileShader(s)
            glAttachShader(program, s)
            glDeleteShader(s)
        }
        shader(
            GL_VERTEX_SHADER,
            "attribute vec2 p,t; varying vec2 uv; void main(){ uv=t; gl_Position=vec4(p,0.,1.); }",
        )
        shader(
            GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float; uniform samplerExternalOES image; varying vec2 uv;" +
                "void main(){ gl_FragColor=texture2D(image,uv); }",
        )
        glLinkProgram(program)
    }

    fun draw(frame: Frame) {
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
            vertices,
            Coordinates2d.TEXTURE_NORMALIZED,
            uv,
        )
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        val attributes =
            listOf("p" to vertices, "t" to uv).map { (name, data) ->
                glGetAttribLocation(program, name).also {
                    glEnableVertexAttribArray(it)
                    data.rewind()
                    glVertexAttribPointer(it, 2, GL_FLOAT, false, 0, data)
                }
            }
        glDrawArrays(GL_TRIANGLE_STRIP, 0, CORNERS)
        attributes.forEach(::glDisableVertexAttribArray)
    }
}

/** A circle around the part of the picture that is measured. */
internal class AimView(context: Context) : View(context) {
    private var circle = Triple(0f, 0f, 0f)
    private val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = STROKE_PX
        }

    fun show(next: Triple<Float, Float, Float>) {
        if (next == circle) return
        circle = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(circle.first, circle.second, circle.third, paint)
    }
}

private fun Camera.pinhole(width: Int, height: Int): Pinhole {
    val intrinsics = textureIntrinsics
    val (w, h) = intrinsics.imageDimensions
    val x = width.toDouble() / w
    val y = height.toDouble() / h
    val (fx, fy) = intrinsics.focalLength
    val (cx, cy) = intrinsics.principalPoint
    return Pinhole(fx * x, fy * y, cx * x, cy * y)
}

private fun Camera.at(): CameraAt {
    val p = pose
    val z = p.zAxis // The camera looks along -z.
    return CameraAt(
        Vec(p.tx().toDouble(), p.ty().toDouble(), p.tz().toDouble()),
        Vec(-z[0].toDouble(), -z[1].toDouble(), -z[2].toDouble()),
    )
}

/** Reads the images in place, so they must stay open while the grid is used. */
private fun grid(depth: Image, confidence: Image?): DepthGrid {
    val d = depth.planes[0]
    val mm = d.buffer.order(ByteOrder.LITTLE_ENDIAN)
    val c = confidence?.planes?.get(0)
    val sure = c?.buffer
    require(confidence == null || confidence.width == depth.width)
    require(confidence == null || confidence.height == depth.height)
    return DepthGrid(
        depth.width,
        depth.height,
        { col, row ->
            mm.getShort(row * d.rowStride + col * d.pixelStride).toInt() and UNSIGNED_SHORT
        },
        { col, row ->
            if (c == null || sure == null) UNSIGNED_BYTE
            else sure.get(row * c.rowStride + col * c.pixelStride).toInt() and UNSIGNED_BYTE
        },
    )
}

// GL thread only. Every image is closed before this returns.
private fun measureDepth(run: TapeRun, frame: Frame, camera: Camera, kind: Kind) {
    val image = runCatching {
        if (kind == Kind.RAW) frame.acquireRawDepthImage16Bits()
        else frame.acquireDepthImage16Bits()
    }
        .getOrElse {
            if (it is NotYetAvailableException) run.missing(kind) else run.invalid(kind)
            return
        }
    image.use { depth ->
        run.image(kind, depth.timestamp, frame.timestamp) {
            runCatching {
                val confidence =
                    if (kind == Kind.RAW) frame.acquireRawDepthConfidenceImage() else null
                confidence.use {
                    centralPixels(grid(depth, it), camera.pinhole(depth.width, depth.height))
                        .also { _ ->
                            if (it != null && it.timestamp != depth.timestamp) run.unpaired()
                        }
                }
            }
                .getOrNull()
        }
    }
}

// The walk's session settings, with its light mode's frame rate limit.
private fun Session.setUp() {
    val current = cameraConfig
    if (current.fpsRange.upper > CAMERA_FPS) {
        val filter =
            CameraConfigFilter(this).setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
        getSupportedCameraConfigs(filter)
            .firstOrNull {
                it.cameraId == current.cameraId &&
                    it.textureSize == current.textureSize &&
                    it.imageSize == current.imageSize
            }
            ?.let { cameraConfig = it }
    }
    check(isDepthModeSupported(Config.DepthMode.AUTOMATIC)) { "This phone has no AR depth" }
    configure(
        config.apply {
            planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            depthMode = Config.DepthMode.AUTOMATIC
        }
    )
}

/**
 * The AR session and its preview. [start], [stop] and [release] are for the main thread. [run] is
 * fed on the GL thread: change it there with queueEvent, or read it after [stop].
 */
internal class TapeCamera(
    context: Context,
    private val aim: AimView,
    private val rested: (TapeRun, Int) -> Unit,
    private val status: (String) -> Unit,
) : GLSurfaceView(context), GLSurfaceView.Renderer {
    @Volatile private var session: Session? = null
    @Volatile
    var running = false
        private set

    @Volatile var run: TapeRun? = null
    // Also used by the independent, no-recording depth-gap trial.
    @Volatile var gapRun: DepthGapRun? = null
    private var gapRestoreFailed = false
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val image = CameraImage()
    // GL thread only.
    private var geometry: Triple<Int, Int, Int>? = null
    private var texture = 0
    private var lastFrame = 0L
    private var said = ""

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(this)
    }

    fun start() {
        if (running) return
        runCatching {
            val ar =
                session
                    ?: Session(context).also { new ->
                        runCatching { new.setUp() }.onFailure { new.close() }.getOrThrow()
                        session = new
                    }
            // Before the session resumes, or tracking may drop on some phones. See
            // https://github.com/google-ar/arcore-android-sdk/issues/1799.
            for (type in
                intArrayOf(
                    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
                    Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
                )) sensors?.getDefaultSensor(type)?.let {
                sensors.registerListener(IgnoreImu, it, IMU_PERIOD_US)
            }
            ar.resume()
        }
            .onSuccess {
                running = true
                onResume()
            }
            .onFailure {
                sensors?.unregisterListener(IgnoreImu)
                status("AR unavailable: $it")
            }
    }

    /** Returns once the GL thread has paused. */
    fun stop() {
        if (!running) return
        running = false
        onPause()
        session?.pause()
        sensors?.unregisterListener(IgnoreImu)
    }

    fun release() {
        stop()
        val old = session
        session = null
        thread { old?.close() }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        image.create()
        texture = 0 // A new surface may reuse the old name.
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) =
        glViewport(0, 0, width, height)

    private fun say(line: String) {
        if (line == said) return
        said = line
        post { status(line) }
    }

    override fun onDrawFrame(gl: GL10?) {
        val ar = session?.takeIf { running && !gapRestoreFailed } ?: return
        val frame =
            runCatching {
                // ARCore wants these only when they change, not on every frame.
                val now = Triple(display?.rotation ?: 0, width, height)
                if (now != geometry) {
                    ar.setDisplayGeometry(now.first, width, height)
                    geometry = now
                }
                if (image.texture != texture) {
                    ar.setCameraTextureName(image.texture)
                    texture = image.texture
                }
                ar.update()
            }
                .onFailure {
                    run?.failed()
                    gapRun?.failure()
                    say("Camera error: $it")
                }
                .getOrNull() ?: return
        runCatching {
            if (frame.timestamp != 0L) image.draw(frame)
            if (frame.timestamp != lastFrame) {
                lastFrame = frame.timestamp
                gapRun?.let { measureGap(ar, frame, it) } ?: measure(frame)
            }
        }
            .onFailure {
                run?.failed()
                gapRun?.failure()
                say("Camera error: $it")
            }
    }

    private fun measureGap(ar: Session, frame: Frame, run: DepthGapRun) {
        if (gapRestoreFailed) return
        val camera = frame.camera
        if (frame.timestamp == 0L || camera.trackingState != TrackingState.TRACKING) {
            run.interruption()
            say("Not tracking: ${camera.trackingFailureReason}")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (run.timestamps.due(now)) {
            val (trigger, line) = observeGap(frame, camera, run, now)
            say(line)
            if (trigger) {
                gapRestoreFailed = !restartDepth(ar, run)
                if (gapRestoreFailed)
                    say("Depth mode restoration failed. Stop this trial and reopen it.")
            }
        }
    }

    private fun measure(frame: Frame) {
        val camera = frame.camera
        val tracking = camera.trackingState == TrackingState.TRACKING
        say(if (tracking) "Tracking" else "Not tracking: ${camera.trackingFailureReason}")
        val intrinsics = camera.textureIntrinsics
        val (w, h) = intrinsics.imageDimensions
        val (cx, cy) = intrinsics.principalPoint
        val edge = cx + CENTRAL_RADIUS.toFloat() * intrinsics.focalLength[0]
        val onView = FloatArray(CORNERS)
        frame.transformCoordinates2d(
            Coordinates2d.TEXTURE_NORMALIZED,
            floatArrayOf(cx / w, cy / h, edge / w, cy / h),
            Coordinates2d.VIEW,
            onView,
        )
        val (x, y, edgeX) = onView
        val edgeY = onView[CORNERS - 1]
        post { aim.show(Triple(x, y, hypot(edgeX - x, edgeY - y))) }

        val run = run ?: return
        val rests = run.rests
        run.frame(frame.timestamp, if (tracking) camera.at() else null)
        val count = run.rests
        if (count > rests) post { rested(run, count) }
        // During rests too, to know which images have been seen.
        if (tracking && !run.done) for (kind in Kind.entries) measureDepth(run, frame, camera, kind)
    }
}

// Both trials share the same camera setup. This path reads image metadata only, never pixels.
private fun observeGap(
    frame: Frame,
    camera: Camera,
    run: DepthGapRun,
    now: Long,
): Pair<Boolean, String> {
    try {
        if (frame.lightEstimate.state == LightEstimate.State.VALID)
            run.light(frame.lightEstimate.pixelIntensity)
    } catch (_: Exception) {
        // Light telemetry is optional and must not interrupt depth acquisition.
    }
    val pose = camera.pose
    val position =
        GapPose(
            pose.tx().toDouble(),
            pose.ty().toDouble(),
            pose.tz().toDouble(),
            pose.rotationQuaternion.map { it.toDouble() },
        )
    val raw = probeDepth(frame, run, true)
    val smooth = probeDepth(frame, run, false)
    return run.observe(now, position, raw, smooth) to
        "Tracking · raw ${raw.name} · smoothed ${smooth.name}"
}

private fun rawConfidence(frame: Frame, depth: Image): GapDepth =
    try {
        frame.acquireRawDepthConfidenceImage().use {
            if (
                it.timestamp == depth.timestamp &&
                    it.width == depth.width &&
                    it.height == depth.height
            )
                GapDepth.FRESH
            else GapDepth.ERROR
        }
    } catch (_: NotYetAvailableException) {
        GapDepth.CONFIDENCE_MISSING
    }

// Both acquired images close before any configuration change.
private fun probeDepth(frame: Frame, run: DepthGapRun, raw: Boolean): GapDepth =
    try {
        val depth = if (raw) frame.acquireRawDepthImage16Bits() else frame.acquireDepthImage16Bits()
        depth.use {
            val outcome =
                when {
                    !run.timestamps.fresh(raw, it.timestamp) -> GapDepth.OLD
                    raw -> rawConfidence(frame, it)
                    else -> GapDepth.FRESH
                }
            if (outcome == GapDepth.FRESH) run.timestamps.admit(raw, it.timestamp)
            outcome
        }
    } catch (_: NotYetAvailableException) {
        GapDepth.UNAVAILABLE
    } catch (_: ResourceExhaustedException) {
        GapDepth.RESOURCE_EXHAUSTED
    } catch (_: Exception) {
        GapDepth.ERROR
    }

// Only the explicit experimental trial can call this; never the normal survey.
private fun restartDepth(ar: Session, run: DepthGapRun): Boolean {
    val original = runCatching { ar.config }.getOrNull()
    val disabled = runCatching {
        ar.config.apply { depthMode = Config.DepthMode.DISABLED }
    }
        .getOrNull()
    if (original == null || disabled == null) {
        run.restartResult("Could not prepare mode change; no configuration changed")
        return true
    }
    // Let ARCore consume the disabled configuration before restoring. The old Frame
    // is no longer current after this update, and the caller must not use it again.
    val outcome =
        toggleDepth(
            {
                ar.configure(disabled)
                ar.update()
            },
            { ar.configure(original) },
        )
    run.restartResult(
        when (outcome) {
            DepthToggle.RESTORE_FAILED -> "Restoration failed; stop and reopen trial"
            DepthToggle.DISABLE_FAILED -> "Disable/update failed; previous mode restored"
            DepthToggle.BOTH_FAILED ->
                "Disable/update and restoration failed; stop and reopen trial"
            DepthToggle.RESTORED -> "Depth mode toggled and restored (recovery not yet proven)"
        }
    )
    return outcome != DepthToggle.RESTORE_FAILED && outcome != DepthToggle.BOTH_FAILED
}
