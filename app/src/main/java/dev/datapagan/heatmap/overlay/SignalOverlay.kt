package dev.datapagan.heatmap.overlay

import android.opengl.GLES20.GL_ALIASED_POINT_SIZE_RANGE
import android.opengl.GLES20.GL_COMPILE_STATUS
import android.opengl.GLES20.GL_DEPTH_TEST
import android.opengl.GLES20.GL_FLOAT
import android.opengl.GLES20.GL_FRAGMENT_SHADER
import android.opengl.GLES20.GL_LINK_STATUS
import android.opengl.GLES20.GL_NO_ERROR
import android.opengl.GLES20.GL_POINTS
import android.opengl.GLES20.GL_TRUE
import android.opengl.GLES20.GL_VERTEX_SHADER
import android.opengl.GLES20.glAttachShader
import android.opengl.GLES20.glCompileShader
import android.opengl.GLES20.glCreateProgram
import android.opengl.GLES20.glCreateShader
import android.opengl.GLES20.glDeleteProgram
import android.opengl.GLES20.glDeleteShader
import android.opengl.GLES20.glDisable
import android.opengl.GLES20.glDisableVertexAttribArray
import android.opengl.GLES20.glDrawArrays
import android.opengl.GLES20.glEnableVertexAttribArray
import android.opengl.GLES20.glGetAttribLocation
import android.opengl.GLES20.glGetError
import android.opengl.GLES20.glGetFloatv
import android.opengl.GLES20.glGetProgramiv
import android.opengl.GLES20.glGetShaderiv
import android.opengl.GLES20.glGetUniformLocation
import android.opengl.GLES20.glLinkProgram
import android.opengl.GLES20.glShaderSource
import android.opengl.GLES20.glUniform1f
import android.opengl.GLES20.glUniformMatrix4fv
import android.opengl.GLES20.glUseProgram
import android.opengl.GLES20.glVertexAttribPointer
import android.opengl.Matrix
import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import dev.datapagan.heatmap.Layer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

// The GL thread derives this position in a nearby anchor frame at the same time as the pose.
data class SignalPosition(val anchor: Int, val x: Float, val y: Float, val z: Float)

internal data class SignalMark(val position: SignalPosition, val rssi: Int, val stale: Boolean)

internal const val MAX_SIGNAL_MARKS = 512
private const val MAX_SIGNAL_ANCHORS = 24
private const val ANCHOR_RADIUS_METERS = 6f
private const val POINT_SIZE_DP = 14f
private const val NEAR_METERS = .1f
private const val FAR_METERS = 100f
private const val MATRIX_SIZE = 16
private const val MAX_PENDING_GL_ERRORS = 8
private const val COLOR_MAX = 255
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private val RGB_SHIFTS = intArrayOf(RED_SHIFT, GREEN_SHIFT, 0)
private const val VERTEX_FLOATS = 7
private const val POSITION_FLOATS = 3
private const val COLOR_FLOATS = 4

// Cap only the live overlay; never truncate the saved survey or its minimap samples.
internal fun appendSignalMark(
    previous: List<SignalMark>,
    position: SignalPosition?,
    rssi: Int?,
    stale: Boolean,
): List<SignalMark> =
    if (position == null || rssi == null || !position.valid()) previous
    else previous.takeLast(MAX_SIGNAL_MARKS - 1) + SignalMark(position, rssi, stale)

private fun SignalPosition.valid() = anchor >= 0 && x.isFinite() && y.isFinite() && z.isFinite()

internal fun signalBatches(marks: List<SignalMark>) = marks.groupBy { it.position.anchor }

internal fun anchorLocalPosition(id: Int, anchor: Pose, camera: Pose): SignalPosition {
    val local = anchor.inverse().compose(camera)
    return SignalPosition(id, local.tx(), local.ty(), local.tz())
}

// Overlay failures are terminal for this walk, never failures of the camera or measurement loop.
internal enum class SignalRenderStatus {
    Starting,
    Ready,
    Failed,
}

internal class SignalRenderGuard(private val report: (Exception) -> Unit = {}) {
    @Volatile
    var status = SignalRenderStatus.Starting
        private set

    @Suppress("TooGenericExceptionCaught") // Optional rendering must never break the survey.
    private inline fun protect(action: () -> Unit) {
        if (status == SignalRenderStatus.Failed) return
        try {
            action()
        } catch (failure: Exception) {
            status = SignalRenderStatus.Failed
            runCatching { report(failure) }
        }
    }

    fun initialize(build: () -> Unit) = protect {
        build()
        status = SignalRenderStatus.Ready
    }

    fun render(draw: () -> Unit) {
        if (status == SignalRenderStatus.Ready) protect(draw)
    }
}

/** Live, bounded display only. Anchors are GL-thread-owned; the UI publishes immutable samples. */
internal class SignalOverlay(private val density: Float) {
    private val anchors = mutableListOf<Anchor>()
    @Volatile private var marks = emptyList<SignalMark>()
    @Volatile var enabled = true
    private val renderGuard = SignalRenderGuard {
        Log.w("SignalOverlay", "AR signal overlay disabled", it)
    }
    val renderAvailable: Boolean
        get() = renderGuard.status == SignalRenderStatus.Ready

    val renderFailed: Boolean
        get() = renderGuard.status == SignalRenderStatus.Failed

    private var drawnMarks: List<SignalMark>? = null
    private var batches = emptyMap<Int, FloatBuffer>()
    private var program = 0
    private val view = FloatArray(MATRIX_SIZE)
    private val projection = FloatArray(MATRIX_SIZE)
    private val viewProjection = FloatArray(MATRIX_SIZE)
    private val model = FloatArray(MATRIX_SIZE)
    private val mvp = FloatArray(MATRIX_SIZE)
    private var pointSize = POINT_SIZE_DP * density

    fun capture(session: Session, pose: Pose, fieldEnabled: Boolean = false): SignalPosition? =
        runCatching {
            if (renderFailed && !fieldEnabled) return@runCatching null
            // Reuse a nearby tracked anchor, rather than one anchor for every sample.
            fun distanceSquared(anchor: Anchor): Float {
                val p = anchor.pose
                val x = p.tx() - pose.tx()
                val y = p.ty() - pose.ty()
                val z = p.tz() - pose.tz()
                return x * x + y * y + z * z
            }
            val nearest =
                anchors.indices
                    .filter { anchors[it].trackingState == TrackingState.TRACKING }
                    .minByOrNull { distanceSquared(anchors[it]) }
                    ?.takeIf {
                        distanceSquared(anchors[it]) <= ANCHOR_RADIUS_METERS * ANCHOR_RADIUS_METERS
                    }
            val index =
                nearest
                    ?: if (
                        anchors.size < MAX_SIGNAL_ANCHORS &&
                            anchors.none {
                                it.trackingState == TrackingState.PAUSED &&
                                    distanceSquared(it) <=
                                        ANCHOR_RADIUS_METERS * ANCHOR_RADIUS_METERS
                            }
                    ) {
                        val anchor = session.createAnchor(pose)
                        anchors += anchor
                        anchors.lastIndex
                    } else return@runCatching null
            anchorLocalPosition(index, anchors[index].pose, pose)
        }
        .getOrNull()

    fun mark(position: SignalPosition?, rssi: Int?, stale: Boolean) {
        marks = appendSignalMark(marks, position, rssi, stale)
    }

    // A changed set of tracked source anchors invalidates asynchronous floor work.
    fun trackedAnchorMask(): Int =
        anchors.indices.fold(0) { mask, index ->
            if (anchors[index].trackingState == TrackingState.TRACKING) mask or (1 shl index)
            else mask
        }

    // Stale readings remain visible as hollow dots, but are never used as floor field support.
    fun floorReadings(floor: Pose): List<FloorSignalReading> {
        val inverse = floor.inverse()
        return marks.mapNotNull { mark ->
            if (mark.stale) return@mapNotNull null
            val p = mark.position
            val anchor =
                anchors.getOrNull(p.anchor)?.takeIf {
                    it.trackingState == TrackingState.TRACKING
                } ?: return@mapNotNull null
            val relative = inverse.compose(anchor.pose)
            floorReadingPosition(relative, p.x, p.y, p.z)?.let { FloorSignalReading(it, mark.rssi) }
        }
    }

    fun create() = renderGuard.initialize {
        clearArGlErrors()
        program = linkProgram()
        check(program != 0) { "Could not initialize signal overlay" }
        val range = FloatArray(2)
        glGetFloatv(GL_ALIASED_POINT_SIZE_RANGE, range, 0)
        if (range[1] >= range[0] && range[0] > 0) pointSize = pointSize.coerceIn(range[0], range[1])
    }

    fun draw(camera: Camera) {
        if (!enabled) return
        renderGuard.render {
            if (camera.trackingState == TrackingState.TRACKING) drawMarks(camera)
        }
    }

    private fun drawMarks(camera: Camera) {
        clearArGlErrors()
        val snapshot = marks
        if (snapshot !== drawnMarks) {
            batches = signalBatches(snapshot).mapValues { (_, points) -> vertices(points) }
            drawnMarks = snapshot
        }
        if (batches.isEmpty()) return
        camera.getViewMatrix(view, 0)
        camera.getProjectionMatrix(projection, 0, NEAR_METERS, FAR_METERS)
        Matrix.multiplyMM(viewProjection, 0, projection, 0, view, 0)
        glUseProgram(program)
        glDisable(GL_DEPTH_TEST) // No depth occlusion is claimed for this first overlay.
        val matrix = glGetUniformLocation(program, "mvp")
        glUniform1f(glGetUniformLocation(program, "pointSize"), pointSize)
        val position = glGetAttribLocation(program, "position")
        val color = glGetAttribLocation(program, "color")
        try {
            glEnableVertexAttribArray(position)
            glEnableVertexAttribArray(color)
            for ((id, buffer) in batches) {
                val anchor =
                    anchors.getOrNull(id)?.takeIf { it.trackingState == TrackingState.TRACKING }
                        ?: continue
                anchor.pose.toMatrix(model, 0)
                Matrix.multiplyMM(mvp, 0, viewProjection, 0, model, 0)
                glUniformMatrix4fv(matrix, 1, false, mvp, 0)
                val stride = VERTEX_FLOATS * Float.SIZE_BYTES
                buffer.position(0)
                glVertexAttribPointer(position, POSITION_FLOATS, GL_FLOAT, false, stride, buffer)
                buffer.position(POSITION_FLOATS)
                glVertexAttribPointer(color, COLOR_FLOATS, GL_FLOAT, false, stride, buffer)
                glDrawArrays(GL_POINTS, 0, buffer.capacity() / VERTEX_FLOATS)
            }
        } finally {
            glDisableVertexAttribArray(position)
            glDisableVertexAttribArray(color)
        }
        check(glGetError() == GL_NO_ERROR) { "OpenGL signal overlay error" }
    }

    fun release() {
        // Walk.stop() has joined the GL thread before this is called.
        anchors.forEach { runCatching { it.detach() } }
        anchors.clear()
        marks = emptyList()
        drawnMarks = null
        batches = emptyMap()
    }

    private fun vertices(points: List<SignalMark>): FloatBuffer =
        ByteBuffer.allocateDirect(points.size * VERTEX_FLOATS * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                for (mark in points) {
                    val p = mark.position
                    put(p.x)
                    put(p.y)
                    put(p.z)
                    val rgb = Layer.Signal.rgb(mark.rssi.toFloat())
                    for (shift in RGB_SHIFTS) put(
                        (rgb shr shift and COLOR_MAX).toFloat() / COLOR_MAX
                    )
                    put(if (mark.stale) 0f else 1f)
                }
                rewind()
            }

    private fun linkProgram(): Int =
        arProgram(
            """
            attribute vec3 position;
            attribute vec4 color;
            uniform mat4 mvp;
            uniform float pointSize;
            varying vec4 tint;
            void main() {
                tint = color;
                gl_Position = mvp * vec4(position, 1.0);
                gl_PointSize = pointSize;
            }
            """
                .trimIndent(),
            """
            precision mediump float;
            varying vec4 tint;
            void main() {
                float radius = length(gl_PointCoord * 2.0 - 1.0);
                if (radius > 1.0 || (tint.a < 0.5 && radius < 0.55)) discard;
                vec3 rgb = radius > 0.84 ? vec3(0.08) : tint.rgb;
                gl_FragColor = vec4(rgb, 1.0);
            }
            """
                .trimIndent(),
        )
}

internal fun clearArGlErrors() {
    repeat(MAX_PENDING_GL_ERRORS) { if (glGetError() == GL_NO_ERROR) return }
}

private fun arShader(type: Int, source: String): Int {
    val id = glCreateShader(type)
    glShaderSource(id, source)
    glCompileShader(id)
    val status = IntArray(1)
    glGetShaderiv(id, GL_COMPILE_STATUS, status, 0)
    if (status[0] == GL_TRUE) return id
    glDeleteShader(id)
    return 0
}

internal fun arProgram(vertexCode: String, fragmentCode: String): Int {
    val vertex = arShader(GL_VERTEX_SHADER, vertexCode)
    val fragment = arShader(GL_FRAGMENT_SHADER, fragmentCode)
    if (vertex == 0 || fragment == 0) {
        if (vertex != 0) glDeleteShader(vertex)
        if (fragment != 0) glDeleteShader(fragment)
        return 0
    }
    val id = glCreateProgram()
    glAttachShader(id, vertex)
    glAttachShader(id, fragment)
    glLinkProgram(id)
    glDeleteShader(vertex)
    glDeleteShader(fragment)
    val status = IntArray(1)
    glGetProgramiv(id, GL_LINK_STATUS, status, 0)
    return if (status[0] == GL_TRUE) id
    else {
        glDeleteProgram(id)
        0
    }
}
