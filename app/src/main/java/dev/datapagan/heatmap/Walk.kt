package dev.datapagan.heatmap

import android.app.Activity
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.ar.core.*
import com.google.ar.core.exceptions.NotYetAvailableException
import dev.datapagan.heatmap.capture.ArFeed
import dev.datapagan.heatmap.capture.depthIntrinsics
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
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

class Walk(private val activity: Activity, val notify: (Tracking) -> Unit) :
    GLSurfaceView(activity), GLSurfaceView.Renderer {
    private val preview = Preview()
    internal val signalOverlay = SignalOverlay(activity.resources.displayMetrics.density)
    internal val floorOverlay = ArFloorOverlay(signalOverlay)
    @Volatile private var session: Session? = null
    internal var depth = false
        private set

    /** The running data recording, if any. */
    internal var feed by mutableStateOf<ArFeed?>(null)
    @Volatile internal var alignment: Registration? = null
    private var last = 0L
    private var lastFrameTimestamp = 0L
    private var lastDepth = 0L
    private var floor: Float? = null
    private var walls = emptyList<Wall>()
    @Volatile
    internal var running = false
        private set

    @Volatile private var generation = 0L
    private var requested = false
    val cloud = Voxels()
    @Volatile
    var collecting = true
        set(value) {
            val changed = field != value
            field = value
            if (changed) floorOverlay.invalidate()
        }

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(this)
    }

    fun start() {
        if (running) return
        generation++
        notify(Tracking("Starting camera…"))
        try {
            if (session == null) {
                val status = ArCoreApk.getInstance().requestInstall(activity, !requested)
                if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    requested = true
                    return
                }
                val ar = Session(activity)
                session = ar
                depth = ar.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                knownDepthSupport = depth
                ar.configure(
                    Config(ar).apply {
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        if (depth) depthMode = Config.DepthMode.AUTOMATIC
                        focusMode = Config.FocusMode.AUTO
                    }
                )
            }
            session!!.resume()
            running = true
            onResume()
        } catch (_: Exception) {
            notify(
                Tracking(
                    "AR unavailable. Check camera access and Google Play Services for AR, or use manual mode."
                )
            )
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
        endRecording() // Leaving the walk or the app ends it.
        if (!running) return
        running = false
        generation++
        onPause()
        floorOverlay.invalidate()
        session?.pause()
    }

    fun release() {
        stop()
        floorOverlay.release()
        signalOverlay.release()
        val old = session
        session = null
        Thread { old?.close() }.start()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        preview.create()
        signalOverlay.create()
        floorOverlay.create()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) =
        glViewport(0, 0, width, height)

    private fun postTracking(epoch: Long, state: Tracking) {
        post { if (canDeliverTracking(epoch, generation, running)) notify(state) }
    }

    override fun onDrawFrame(gl: GL10?) {
        val epoch = generation
        val ar = session ?: return
        if (!running) return
        try {
            ar.setDisplayGeometry(display?.rotation ?: 0, width, height)
            ar.setCameraTextureName(preview.texture)
            val frame = ar.update()
            if (frame.timestamp == 0L) {
                floorOverlay.invalidate()
                return
            }
            preview.draw(frame)
            val now = SystemClock.elapsedRealtime()
            floorOverlay.draw(ar, frame, now, collecting)
            signalOverlay.draw(frame.camera)
            feed?.frame(ar, frame, floor, alignment)
            if (now - last < 150) return
            last = now
            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                postTracking(
                    epoch,
                    Tracking("Tracking paused · face a textured area and move slowly"),
                )
                return
            }
            if (!isNewPoseFrame(frame.timestamp, lastFrameTimestamp)) return
            lastFrameTimestamp = frame.timestamp
            val pose = camera.pose
            if (collecting) {
                val planes =
                    ar.getAllTrackables(Plane::class.java).filter {
                        it.trackingState == TrackingState.TRACKING && it.subsumedBy == null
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
                val lines =
                    planes
                        .filter { it.type == Plane.Type.VERTICAL && it.extentZ >= .5f }
                        .map { plane ->
                            val center = plane.centerPose
                            val normal = center.yAxis
                            val offset = Pt(normal[2], -normal[0]) * (plane.extentX / 2)
                            val p = Pt(center.tx(), center.tz())
                            Wall(p - offset, p + offset, estimated = true)
                        }
                if (lines.isNotEmpty()) walls = mergeWalls(lines)
                if (depth && now - lastDepth > 350) {
                    lastDepth = now
                    capture(frame, camera, pose)
                }
            }
            val status =
                Tracking(
                    if (floor == null) "Sweep the floor slowly" else "Tracking",
                    Point3(Pt(pose.tx(), pose.tz()), pose.ty()),
                    floor,
                    walls,
                    cloud.size,
                    depth,
                    observedAtMs = now,
                    signalPosition =
                        if (collecting)
                            signalOverlay.capture(
                                ar,
                                pose,
                                floorOverlay.enabled && floorOverlay.available,
                            )
                        else null,
                )
            postTracking(epoch, status)
        } catch (_: Exception) {
            floorOverlay.invalidate()
            if (SystemClock.elapsedRealtime() - last > 500) {
                last = SystemClock.elapsedRealtime()
                postTracking(
                    epoch,
                    Tracking("Camera interrupted. Resume the app or switch to manual."),
                )
            }
        }
    }

    private fun capture(frame: Frame, camera: Camera, pose: Pose) {
        val image =
            try {
                frame.acquireDepthImage16Bits()
            } catch (_: NotYetAvailableException) {
                return
            }
        image.use {
            val plane = it.planes[0]
            val data = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
            val lens = camera.depthIntrinsics(it.width, it.height)
            val v = FloatArray(3)
            val world = FloatArray(3)
            for (row in 0 until it.height step 4) for (col in 0 until it.width step 4) {
                val z =
                    (data.getShort(plane.rowStride * row + plane.pixelStride * col).toInt() and
                        65535) * .001f
                if (z !in .25f..5f) continue
                v[0] = (col + .5f - lens.cx) * z / lens.fx
                v[1] = -(row + .5f - lens.cy) * z / lens.fy
                v[2] = -z
                pose.transformPoint(v, 0, world, 0)
                cloud.add(Point3(Pt(world[0], world[2]), world[1]))
            }
        }
    }
}
