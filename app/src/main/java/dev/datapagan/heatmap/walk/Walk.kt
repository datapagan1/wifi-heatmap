package dev.datapagan.heatmap.walk

import android.app.Activity
import android.content.Context
import android.media.Image
import android.opengl.EGL14
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.ar.core.*
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import dev.datapagan.heatmap.Point3
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.ArFeed
import dev.datapagan.heatmap.capture.CODED_UV
import dev.datapagan.heatmap.capture.depthIntrinsics
import dev.datapagan.heatmap.evidence.DepthBreak
import dev.datapagan.heatmap.evidence.DepthResult
import dev.datapagan.heatmap.evidence.EvidencePath
import dev.datapagan.heatmap.evidence.RawDepthInput
import dev.datapagan.heatmap.evidence.plausibleEvidenceFloor
import dev.datapagan.heatmap.overlay.ArFloorOverlay
import dev.datapagan.heatmap.overlay.SignalOverlay
import dev.datapagan.heatmap.tracking.CameraStates
import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import dev.datapagan.heatmap.tracking.TIMING_COLLECTING
import dev.datapagan.heatmap.tracking.TIMING_DEPTH
import dev.datapagan.heatmap.tracking.TIMING_DOTS
import dev.datapagan.heatmap.tracking.TIMING_FIELD
import dev.datapagan.heatmap.tracking.TIMING_RECORDING
import dev.datapagan.heatmap.tracking.Tracking
import dev.datapagan.heatmap.tracking.TrackingHealth
import dev.datapagan.heatmap.tracking.WalkTiming
import dev.datapagan.heatmap.tracking.canDeliverTracking
import dev.datapagan.heatmap.tracking.imuProbe
import dev.datapagan.heatmap.tracking.isNewPoseFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

private fun floats(vararg data: Float) =
    ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(data)
        rewind()
    }

private class Preview {
    private val vertices = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val uv = floats(*FloatArray(8))
    @Suppress("SpreadOperator") // Copied once.
    private val coded = floats(*CODED_UV)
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
            """
            #extension GL_OES_EGL_image_external : require
                        precision mediump float;
                        uniform samplerExternalOES image;
                        varying vec2 uv;
                        void main(){ gl_FragColor=texture2D(image,uv); }
            """
                .trimIndent(),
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
        paint(uv)
    }

    /** The camera image alone, uncropped and in its own orientation, for the recording. */
    fun drawCoded() = paint(coded)

    private fun paint(uv: FloatBuffer) {
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        for ((key, data) in listOf("p" to vertices, "t" to uv)) {
            val attr = glGetAttribLocation(program, key)
            glEnableVertexAttribArray(attr)
            data.rewind()
            glVertexAttribPointer(attr, 2, GL_FLOAT, false, 0, data)
        }
        try {
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            for (key in listOf("p", "t")) glDisableVertexAttribArray(
                glGetAttribLocation(program, key)
            )
        }
    }
}

private const val EGL_RECORDABLE_ANDROID = 0x3142
private const val COLOR_BITS = 8
private const val DEPTH_BITS = 16
private const val LIGHT_FPS = 30

/**
 * GLSurfaceView's default config (RGB 8/8/8, depth 16, ES2, window), preferably one that a video
 * encoder's surface can use too, so that the recording can draw to it.
 */
// A named object, not a lambda: unit tests have no EGL10, which a lambda resolves as soon as it
// is made.
internal object WalkConfig : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val wanted =
            intArrayOf(
                EGL10.EGL_RED_SIZE,
                COLOR_BITS,
                EGL10.EGL_GREEN_SIZE,
                COLOR_BITS,
                EGL10.EGL_BLUE_SIZE,
                COLOR_BITS,
                EGL10.EGL_DEPTH_SIZE,
                DEPTH_BITS,
                EGL10.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT,
                EGL10.EGL_SURFACE_TYPE,
                EGL10.EGL_WINDOW_BIT,
            )
        fun value(config: EGLConfig, attribute: Int) =
            IntArray(1).also { egl.eglGetConfigAttrib(display, config, attribute, it) }[0]
        fun first(attributes: IntArray): EGLConfig? {
            val count = IntArray(1)
            egl.eglChooseConfig(display, attributes, null, 0, count)
            val configs = arrayOfNulls<EGLConfig>(count[0])
            egl.eglChooseConfig(display, attributes, configs, configs.size, count)
            // Exactly these sizes: deeper colour sorts first.
            return configs.filterNotNull().firstOrNull {
                value(it, EGL10.EGL_RED_SIZE) == COLOR_BITS &&
                    value(it, EGL10.EGL_GREEN_SIZE) == COLOR_BITS &&
                    value(it, EGL10.EGL_BLUE_SIZE) == COLOR_BITS &&
                    value(it, EGL10.EGL_ALPHA_SIZE) == 0
            }
        }
        return checkNotNull(
            first(wanted + intArrayOf(EGL_RECORDABLE_ANDROID, 1, EGL10.EGL_NONE))
                ?: first(wanted + EGL10.EGL_NONE)
        )
    }
}

class Walk(
    private val activity: Activity,
    val light: Boolean = false,
    internal val estimateWalls: Boolean = true,
    val notify: (Tracking) -> Unit,
) : GLSurfaceView(activity), GLSurfaceView.Renderer {
    private val imu = imuProbe(activity)
    internal val imuSummary: String
        get() = imu.summary()

    private val preview = Preview()
    internal val signalOverlay = SignalOverlay(activity.resources.displayMetrics.density)
    internal val floorOverlay = ArFloorOverlay(signalOverlay)
    @Volatile private var session: Session? = null
    internal var depth = false
        private set

    internal var wallSummary = ""

    /** The running data recording, if any. */
    internal var feed by mutableStateOf<ArFeed?>(null)
    @Volatile internal var alignment: Registration? = null
    private val health = TrackingHealth()
    internal val timing = WalkTiming()
    internal val trackingDurations: String
        get() = health.durations.summary(SystemClock.elapsedRealtime())

    internal var cameraTimingInfo = "Camera configuration unavailable"
        private set

    internal var thermalAtStart: String? = null
        private set

    @Volatile
    internal var latestTracking = Tracking("Starting camera…")
        private set

    // What the session was last given. A Walk has one session. GL thread only.
    private var sessionGeometry: Triple<Int, Int, Int>? = null
    private var sessionTexture = 0
    internal val cameraStates = CameraStates()
    private var last = 0L
    private var lastFrameTimestamp = 0L
    private var lastCameraTimestamp = 0L
    private var lastCameraArrival = 0L
    private var lastDepth = 0L
    internal val cloudDepth = WalkSurveyStats()

    private var floor: Float? = null
    private var walls = emptyList<Wall>()
    internal val planeStats = PlaneStats()
    @Volatile
    internal var running = false
        private set

    @Volatile private var generation = 0L
    internal val trackingGeneration: Long
        get() = generation

    private var requested = false
    val cloud = Voxels()
    internal val evidencePath = EvidencePath()
    internal val rawDepthInput = RawDepthInput()
    @Volatile
    var collecting = true
        set(value) {
            val changed = field != value
            field = value
            if (changed) {
                if (!light) planeStats.gap()
                evidencePath.gap()
                queueEvent { depthGap(DepthBreak.COLLECTION) }
                floorOverlay.invalidate()
            }
        }

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(WalkConfig)
        preserveEGLContextOnPause = true
        setRenderer(this)
    }

    fun start() {
        if (running) return
        generation++
        health.resume(SystemClock.elapsedRealtime())
        timing.resume()
        cameraStates.resume()
        depthGap(if (session == null) DepthBreak.START else DepthBreak.RESUME, resetThrottle = true)
        evidencePath.gap()
        if (thermalAtStart == null) thermalAtStart = thermalStatus(activity)
        lastCameraTimestamp = 0L
        lastCameraArrival = 0L
        latestTracking = unavailable("Starting camera…")
        notify(latestTracking)
        try {
            if (session == null) {
                val status = ArCoreApk.getInstance().requestInstall(activity, !requested)
                if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    requested = true
                    return
                }
                imu.start()
                val ar = Session(activity)
                session = ar
                val depthSupport = ar.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                knownDepthSupport = depthSupport
                depth = depthSupport && !light
                if (light) ar.limitFrameRate()
                ar.configure(
                    ar.config.apply {
                        planeFindingMode =
                            if (light) Config.PlaneFindingMode.HORIZONTAL
                            else Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        if (depth) depthMode = Config.DepthMode.AUTOMATIC
                    }
                )
            }
            cameraTimingInfo =
                runCatching {
                        val config = session!!.cameraConfig
                        val fps = config.fpsRange
                        val cpu = config.imageSize
                        val gpu = config.textureSize
                        "Configured FPS: ${fps.lower}–${fps.upper} · CPU: ${cpu.width}×${cpu.height}" +
                            " · texture: ${gpu.width}×${gpu.height}"
                    }
                    .getOrDefault("Camera configuration unavailable")
            imu.start()
            session!!.resume()
            running = true
            onResume()
        } catch (_: Exception) {
            imu.stop()
            latestTracking =
                unavailable(
                    "AR unavailable. Check camera access and Google Play Services for AR, or use manual mode."
                )
            notify(latestTracking)
        }
    }

    fun endRecording() {
        val old = feed ?: return
        feed = null
        old.recording.stop()
        // The GL thread owns its anchor. It takes queued events before it pauses.
        queueEvent(old::release)
    }

    fun stop() {
        try {
            endRecording() // Leaving the walk or the app ends it.
            if (!running) {
                health.durations.pause(SystemClock.elapsedRealtime())
                return
            }
            running = false
            generation++
            onPause()
            health.durations.pause(SystemClock.elapsedRealtime())
            latestTracking = unavailable("Paused")
            floorOverlay.invalidate()
            session?.pause()
        } finally {
            imu.stop()
            if (!light) planeStats.gap()
            evidencePath.gap()
            depthGap(DepthBreak.COLLECTION)
        }
    }

    fun release() {
        stop()
        rawDepthInput.release()
        floorOverlay.release()
        signalOverlay.release()
        val old = session
        session = null
        Thread { old?.close() }.start()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        preview.create()
        sessionTexture = 0 // A new surface may reuse the old name.
        signalOverlay.create()
        floorOverlay.create()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) =
        glViewport(0, 0, width, height)

    private fun unavailable(message: String) =
        Tracking(
            message,
            floor = floor,
            walls = walls,
            count = cloud.size,
            depth = depth,
            health = health.evidence,
        )

    private fun postTracking(epoch: Long, state: Tracking) {
        if (!canDeliverTracking(epoch, generation, running)) return
        latestTracking = state
        post { if (canDeliverTracking(epoch, generation, running)) notify(state) }
    }

    override fun onDrawFrame(gl: GL10?) {
        val epoch = generation
        val ar = session ?: return
        if (!running) return
        val started = SystemClock.elapsedRealtimeNanos()
        var updateStarted = -1L
        var returned = -1L
        var timestamp = -1L
        var error = false
        val flags =
            (if (depth) TIMING_DEPTH else 0) or
                (if (signalOverlay.enabled) TIMING_DOTS else 0) or
                (if (floorOverlay.enabled) TIMING_FIELD else 0) or
                (if (feed != null) TIMING_RECORDING else 0) or
                (if (collecting) TIMING_COLLECTING else 0)
        var stage = "SESSION_UPDATE"
        var cameraPaused = false
        try {
            // ARCore wants these only when they change, not on every frame.
            val geometry = Triple(display?.rotation ?: 0, width, height)
            if (geometry != sessionGeometry) {
                ar.setDisplayGeometry(geometry.first, width, height)
                sessionGeometry = geometry
            }
            if (preview.texture != sessionTexture) {
                ar.setCameraTextureName(preview.texture)
                sessionTexture = preview.texture
            }
            updateStarted = SystemClock.elapsedRealtimeNanos()
            val frame = ar.update()
            returned = SystemClock.elapsedRealtimeNanos()
            timestamp = frame.timestamp
            if (timestamp == 0L) {
                cloudDepth.callback(CameraCallbackKind.ZERO)
                evidencePath.gap()
                depthGap(DepthBreak.CAMERA)
                floorOverlay.invalidate()
                if (!light) planeStats.gap()
                if (latestTracking.position != null) {
                    health.observe("INTERRUPTED", "NO_CAMERA_FRAME", SystemClock.elapsedRealtime())
                    postTracking(epoch, unavailable("Waiting for a new camera frame"))
                }
                return
            }
            val now = SystemClock.elapsedRealtime()
            val camera = frame.camera
            val tracking = camera.trackingState
            val reason = camera.trackingFailureReason.name
            val newCameraFrame = isNewPoseFrame(frame.timestamp, lastCameraTimestamp)
            if (newCameraFrame) {
                lastCameraTimestamp = frame.timestamp
                lastCameraArrival = now
                cameraStates.add(tracking == TrackingState.TRACKING)
            }
            if (!newCameraFrame) cloudDepth.callback(CameraCallbackKind.REPEATED)
            if (!collecting) cloudDepth.callback(CameraCallbackKind.PAUSED)
            if (
                tracking == TrackingState.TRACKING && now - lastCameraArrival > MAX_TRACKING_AGE_MS
            ) {
                cloudDepth.callback(CameraCallbackKind.FROZEN)
                if (health.observe("INTERRUPTED", "FROZEN_FRAME", SystemClock.elapsedRealtime())) {
                    postTracking(epoch, unavailable("Waiting for a new camera frame"))
                }
                evidencePath.gap()
                depthGap(DepthBreak.CAMERA)
                floorOverlay.invalidate()
                if (!light) planeStats.gap()
                return
            }
            cameraPaused = tracking != TrackingState.TRACKING
            if (cameraPaused) cloudDepth.callback(CameraCallbackKind.NONTRACKING)
            if (cameraPaused || !collecting) {
                if (!light) planeStats.gap()
                evidencePath.gap()
                depthGap(if (cameraPaused) DepthBreak.TRACKING else DepthBreak.COLLECTION)
            }
            if (cameraPaused && health.observe(tracking.name, reason, now)) {
                postTracking(epoch, unavailable(health.message(tracking.name, reason)))
            }
            stage = "PREVIEW_OR_OVERLAY"
            preview.draw(frame)
            floorOverlay.draw(ar, frame, now, collecting)
            signalOverlay.draw(frame.camera)
            stage = "RECORDING_FRAME"
            feed?.frame(ar, frame, floor, alignment, preview::drawCoded)
            val evidenceEnabled = collecting && depth && estimateWalls
            val evidenceAttempted =
                newCameraFrame &&
                    !cameraPaused &&
                    evidenceEnabled &&
                    rawDepthInput.capture(frame, camera, camera.pose, now)
            if (now - last < 150) return
            last = now
            if (tracking != TrackingState.TRACKING) return
            if (!isNewPoseFrame(frame.timestamp, lastFrameTimestamp)) return
            stage = "POSE_OR_GEOMETRY"
            val pose = camera.pose
            if (collecting && depth) cloudDepth.observe(now, pose.tx(), pose.tz())
            if (collecting) {
                var subsumedVertical = 0
                var subsumedAvailable = true
                val planes =
                    ar.getAllTrackables(Plane::class.java).filter {
                        val tracked = it.trackingState == TrackingState.TRACKING
                        val subsumed = tracked && it.subsumedBy != null
                        if (!light && subsumed) {
                            try {
                                if (it.type == Plane.Type.VERTICAL) subsumedVertical++
                            } catch (_: RuntimeException) {
                                subsumedAvailable = false
                            }
                        }
                        tracked && !subsumed
                    }
                val ground =
                    planes
                        .filter {
                            it.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                                it.centerPose.ty() < pose.ty() - .55f &&
                                it.extentX * it.extentZ > .35f
                        }
                        .minOfOrNull { it.centerPose.ty() }
                if (ground != null) floor = min(floor ?: ground, ground)
                updateEvidenceFloor(
                    planes,
                    pose.ty(),
                    now,
                    rawDepthInput.takeIf { estimateWalls && depth },
                )
                val vertical = planes.filter { it.type == Plane.Type.VERTICAL }
                val lines =
                    vertical
                        .filter { it.extentZ >= .5f }
                        .map { plane ->
                            val center = plane.centerPose
                            val normal = center.yAxis
                            val offset = Pt(normal[2], -normal[0]) * (plane.extentX / 2)
                            val p = Pt(center.tx(), center.tz())
                            Wall(p - offset, p + offset, estimated = true)
                        }
                if (lines.isNotEmpty()) walls = mergeWalls(lines)
                if (!light) {
                    planeStats.observe(
                        now,
                        vertical.size,
                        subsumedVertical.takeIf { subsumedAvailable },
                        vertical.size - lines.size,
                        walls,
                    )
                }
                if (depth && now - lastDepth > 350) {
                    lastDepth = now
                    capture(frame, camera, pose, evidenceAttempted, now)
                }
            }
            val signalPosition =
                if (collecting && !light)
                    signalOverlay.capture(ar, pose, floorOverlay.enabled && floorOverlay.available)
                else null
            // A successful, fresh pose is the recovery boundary, not a camera state observed
            // before a possibly failing frame. Throttled frames cannot fake recovery either.
            if (collecting && !light && estimateWalls) evidencePath.add(pose.tx(), pose.tz(), now)
            health.observe("TRACKING", "NONE", SystemClock.elapsedRealtime())
            lastFrameTimestamp = frame.timestamp
            val status =
                Tracking(
                    if (floor == null) "Sweep the floor slowly" else "Tracking",
                    Point3(Pt(pose.tx(), pose.tz()), pose.ty()),
                    floor,
                    walls,
                    cloud.size,
                    depth,
                    observedAtMs = now,
                    health = health.evidence,
                    signalPosition = signalPosition,
                )
            postTracking(epoch, status)
        } catch (_: Exception) {
            error = true
            if (!light) planeStats.gap()
            evidencePath.gap()
            depthGap(DepthBreak.ERROR)
            floorOverlay.invalidate()
            val reason = stage
            if (
                !cameraPaused &&
                    health.observe("INTERRUPTED", reason, SystemClock.elapsedRealtime())
            ) {
                postTracking(epoch, unavailable(health.message("INTERRUPTED", reason)))
            }
        } finally {
            val ended = SystemClock.elapsedRealtimeNanos()
            timing.record(
                ended - started,
                if (returned >= 0L) returned - updateStarted else -1L,
                if (returned >= 0L) ended - returned else -1L,
                timestamp,
                returned,
                flags,
                error,
            )
        }
    }

    private fun capture(
        frame: Frame,
        camera: Camera,
        pose: Pose,
        evidenceAttempted: Boolean,
        now: Long,
    ) {
        cloudDepth.attempt(evidenceAttempted)
        var result = DepthResult.ERROR
        try {
            val image =
                try {
                    frame.acquireDepthImage16Bits()
                } catch (_: NotYetAvailableException) {
                    cloudDepth.unavailable(evidenceAttempted)
                    result = DepthResult.UNAVAILABLE
                    return
                }
            val stamp = image.use {
                it.addToSurveyCloud(camera, pose, cloud)
                it.timestamp
            }
            result = cloudDepth.consumed(stamp, now)
        } catch (error: ResourceExhaustedException) {
            result = DepthResult.EXHAUSTED
            throw error
        } finally {
            if (result == DepthResult.ERROR || result == DepthResult.EXHAUSTED) cloudDepth.error()
            if (evidenceAttempted) rawDepthInput.outage.cloud(now, result)
        }
    }
}

private fun Walk.depthGap(reason: DepthBreak, resetThrottle: Boolean = false) {
    rawDepthInput.gap(reason, resetThrottle)
    cloudDepth.gap()
}

private const val CLOUD_AXES = 3
private const val CLOUD_STRIDE = 4
private const val CLOUD_PIXEL_MASK = 65535
private const val CLOUD_MM_TO_METRE = .001f
private const val CLOUD_MIN_RANGE = .25f
private const val CLOUD_MAX_RANGE = 5f
private const val CLOUD_PIXEL_CENTRE = .5f

private fun Image.addToSurveyCloud(camera: Camera, pose: Pose, cloud: Voxels) {
    val plane = planes[0]
    val data = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
    val lens = camera.depthIntrinsics(width, height)
    val v = FloatArray(CLOUD_AXES)
    val world = FloatArray(CLOUD_AXES)
    for (row in 0 until height step CLOUD_STRIDE) for (col in 0 until width step CLOUD_STRIDE) {
        val z =
            (data.getShort(plane.rowStride * row + plane.pixelStride * col).toInt() and
                CLOUD_PIXEL_MASK) * CLOUD_MM_TO_METRE
        if (z !in CLOUD_MIN_RANGE..CLOUD_MAX_RANGE) continue
        v[0] = (col + CLOUD_PIXEL_CENTRE - lens.cx) * z / lens.fx
        v[1] = -(row + CLOUD_PIXEL_CENTRE - lens.cy) * z / lens.fy
        v[2] = -z
        pose.transformPoint(v, 0, world, 0)
        cloud.add(Point3(Pt(world[0], world[2]), world[1]))
    }
}

private const val MIN_EVIDENCE_FLOOR_AREA = .35f

private fun updateEvidenceFloor(
    planes: List<Plane>,
    cameraY: Float,
    now: Long,
    input: RawDepthInput?,
) {
    if (input == null) return
    val candidate =
        planes
            .filter {
                it.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                    it.extentX * it.extentZ > MIN_EVIDENCE_FLOOR_AREA
            }
            .map { it.centerPose.ty() }
            .filter { plausibleEvidenceFloor(cameraY, it) }
            .minOrNull()
    input.observeFloor(now, candidate)
}

// The same camera and image size at 30 frames a second, if the phone would use more.
private fun Session.limitFrameRate() {
    val current = cameraConfig
    if (current.fpsRange.upper <= LIGHT_FPS) return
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

private fun arCoreVersion(context: Context): String =
    runCatching { context.packageManager.getPackageInfo("com.google.ar.core", 0).versionName }
        .getOrNull() ?: "Unavailable"

private fun thermalStatus(context: Context): String =
    when (
        runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }
            .getOrNull()
    ) {
        PowerManager.THERMAL_STATUS_NONE -> "None"
        PowerManager.THERMAL_STATUS_LIGHT -> "Light"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
        else -> "Unavailable"
    }

internal fun Walk.trackingReport(context: Context): String =
    (if (light) "Light camera walk\n" else "") +
        latestTracking.health.summary() +
        "\n" +
        trackingDurations +
        "\n" +
        cameraStates.summary() +
        "\n$imuSummary" +
        (if (depth && estimateWalls) "\n${rawDepthInput.report}" else "") +
        (if (depth) "\n${cloudDepth.report}" else "") +
        wallSummary +
        planeStats.report +
        (if (cloud.saturated) "\nSurvey depth cloud partial (point budget reached)" else "") +
        (if (evidencePath.saturated) "\nWalk path budget reached; evidence walls disabled"
        else "") +
        "\nARCore: ${arCoreVersion(context)}\n" +
        cameraTimingInfo +
        (if (light) "\nPlanes: horizontal" else "\nPlanes: horizontal + vertical") +
        "\n" +
        "Thermal status: ${thermalAtStart ?: "Unavailable"} at start · ${thermalStatus(context)} now\n" +
        timing.summary() +
        (if (depth && estimateWalls) "\n${rawDepthInput.details}" else "") +
        (if (depth) "\n${cloudDepth.details}" else "")
