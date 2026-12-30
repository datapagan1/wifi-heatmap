package dev.datapagan.heatmap.viewer

import android.opengl.GLES20.GL_CLAMP_TO_EDGE
import android.opengl.GLES20.GL_COLOR_BUFFER_BIT
import android.opengl.GLES20.GL_CULL_FACE
import android.opengl.GLES20.GL_DEPTH_BUFFER_BIT
import android.opengl.GLES20.GL_DEPTH_TEST
import android.opengl.GLES20.GL_FLOAT
import android.opengl.GLES20.GL_LEQUAL
import android.opengl.GLES20.GL_LESS
import android.opengl.GLES20.GL_LINEAR
import android.opengl.GLES20.GL_LINES
import android.opengl.GLES20.GL_NO_ERROR
import android.opengl.GLES20.GL_POINTS
import android.opengl.GLES20.GL_RGBA
import android.opengl.GLES20.GL_TEXTURE0
import android.opengl.GLES20.GL_TEXTURE_2D
import android.opengl.GLES20.GL_TEXTURE_MAG_FILTER
import android.opengl.GLES20.GL_TEXTURE_MIN_FILTER
import android.opengl.GLES20.GL_TEXTURE_WRAP_S
import android.opengl.GLES20.GL_TEXTURE_WRAP_T
import android.opengl.GLES20.GL_TRIANGLES
import android.opengl.GLES20.GL_TRIANGLE_STRIP
import android.opengl.GLES20.GL_UNSIGNED_BYTE
import android.opengl.GLES20.glActiveTexture
import android.opengl.GLES20.glBindTexture
import android.opengl.GLES20.glClear
import android.opengl.GLES20.glClearColor
import android.opengl.GLES20.glDepthFunc
import android.opengl.GLES20.glDisable
import android.opengl.GLES20.glDisableVertexAttribArray
import android.opengl.GLES20.glDrawArrays
import android.opengl.GLES20.glEnable
import android.opengl.GLES20.glEnableVertexAttribArray
import android.opengl.GLES20.glGenTextures
import android.opengl.GLES20.glGetAttribLocation
import android.opengl.GLES20.glGetError
import android.opengl.GLES20.glGetUniformLocation
import android.opengl.GLES20.glTexImage2D
import android.opengl.GLES20.glTexParameteri
import android.opengl.GLES20.glUniform1f
import android.opengl.GLES20.glUniform1i
import android.opengl.GLES20.glUniform4fv
import android.opengl.GLES20.glUniformMatrix4fv
import android.opengl.GLES20.glUseProgram
import android.opengl.GLES20.glVertexAttribPointer
import android.opengl.GLES20.glViewport
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import dev.datapagan.heatmap.overlay.arProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

private const val MATRIX_SIZE = 16
private const val POSITION_SIZE = 3
private const val FLOOR_STRIDE = 5
private const val FLOOR_VERTEX_COUNT = 4
private const val COLOR_MAX = 255f
private const val CHANNEL_MASK = 255
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val BUFFER_COMPONENT_BYTES = 4
private const val NEAR = .05f
private const val FIT_MARGIN = 1.15f
private const val DISTANCE_FACTOR = 4f
private const val FAR_FACTOR = 8f
private const val POINT_SIZE = 2.5f
private const val HALF = .5f
private const val WALL_FLOATS = 18
private const val EDGE_FLOATS = 24
private const val A_BOTTOM = 0
private const val B_BOTTOM = POSITION_SIZE
private const val A_TOP = POSITION_SIZE * 2
private const val B_TOP = POSITION_SIZE * 5
private val EDGE_CORNERS =
    intArrayOf(A_BOTTOM, B_BOTTOM, B_BOTTOM, B_TOP, B_TOP, A_TOP, A_TOP, A_BOTTOM)
private const val CONFIRMED_COLOR = 0xff8292a3.toInt()
private const val ESTIMATED_COLOR = 0xffd99636.toInt()
private const val EDGE_COLOR = 0xff394a58.toInt()
private const val ESTIMATED_EDGE_COLOR = 0xff8a501b.toInt()
private const val POINT_COLOR = 0xff43c6bf.toInt()

internal data class ModelFrame(
    val geometry: PlanModel,
    val texture: ModelTexture,
    val points: ModelPoints?,
    val background: Int,
    val pointsUnavailable: Boolean = false,
)

private fun FloatArray.direct(): FloatBuffer =
    ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(this@direct)
            rewind()
        }

private fun ModelTexture.bytes(): ByteBuffer =
    ByteBuffer.allocateDirect(pixels.size * BUFFER_COMPONENT_BYTES).apply {
        for (argb in pixels) {
            put((argb ushr RED_SHIFT).toByte())
            put((argb ushr GREEN_SHIFT).toByte())
            put(argb.toByte())
            put(CHANNEL_MASK.toByte())
        }
        rewind()
    }

private fun color(rgb: Int) =
    floatArrayOf(
        (rgb ushr RED_SHIFT and CHANNEL_MASK) / COLOR_MAX,
        (rgb ushr GREEN_SHIFT and CHANNEL_MASK) / COLOR_MAX,
        (rgb and CHANNEL_MASK) / COLOR_MAX,
        1f,
    )

// A wall is two triangles; draw its outline with the same positions, without the diagonal.
private fun FloatArray.edges(): FloatBuffer {
    val result = FloatArray(size / WALL_FLOATS * EDGE_FLOATS)
    for (wall in 0 until size / WALL_FLOATS) {
        val offset = wall * WALL_FLOATS
        EDGE_CORNERS.forEachIndexed { index, corner ->
            copyInto(
                result,
                wall * EDGE_FLOATS + index * POSITION_SIZE,
                offset + corner,
                offset + corner + POSITION_SIZE,
            )
        }
    }
    return result.direct()
}

private class ModelBuffers(val frame: ModelFrame) {
    val floor = frame.geometry.bounds.floorVertices().direct()
    val confirmed = frame.geometry.confirmed.direct()
    val estimated = frame.geometry.estimated.direct()
    val confirmedEdges = frame.geometry.confirmed.edges()
    val estimatedEdges = frame.geometry.estimated.edges()
    val points = frame.points?.vertices?.direct()
}

/** Matrices are local to the independent viewer, never acquired from ARCore. */
internal fun modelMatrix(bounds: ModelBounds, orbit: ModelOrbit, aspect: Float): FloatArray {
    val y = bounds.height * HALF
    val yaw = Math.toRadians(orbit.azimuth.toDouble())
    val pitch = Math.toRadians(orbit.elevation.toDouble())
    val distance = bounds.radius * DISTANCE_FACTOR
    val horizontal = distance * cos(pitch).toFloat()
    val view = FloatArray(MATRIX_SIZE)
    Matrix.setLookAtM(
        view,
        0,
        horizontal * sin(yaw).toFloat(),
        y + distance * sin(pitch).toFloat(),
        horizontal * cos(yaw).toFloat(),
        0f,
        y,
        0f,
        0f,
        1f,
        0f,
    )
    val extent = bounds.radius * FIT_MARGIN / orbit.zoom
    val halfX = extent * max(1f, aspect)
    val halfY = extent * max(1f, 1f / aspect)
    val projection = FloatArray(MATRIX_SIZE)
    Matrix.orthoM(
        projection,
        0,
        (-1f + orbit.panX) * halfX,
        (1f + orbit.panX) * halfX,
        (-1f + orbit.panY) * halfY,
        (1f + orbit.panY) * halfY,
        NEAR,
        bounds.radius * FAR_FACTOR,
    )
    return FloatArray(MATRIX_SIZE).also { Matrix.multiplyMM(it, 0, projection, 0, view, 0) }
}

private fun modelFloorProgram() =
    arProgram(
        """
        attribute vec3 position;
        attribute vec2 uv;
        uniform mat4 mvp;
        varying vec2 tex;
        void main() {
            tex = uv;
            gl_Position = mvp * vec4(position, 1.0);
        }
        """
            .trimIndent(),
        """
        precision mediump float;
        uniform sampler2D field;
        varying vec2 tex;
        void main() { gl_FragColor = texture2D(field, tex); }
        """
            .trimIndent(),
    )

private fun modelSolidProgram() =
    arProgram(
        """
        attribute vec3 position;
        uniform mat4 mvp;
        uniform float pointSize;
        void main() {
            gl_PointSize = pointSize;
            gl_Position = mvp * vec4(position, 1.0);
        }
        """
            .trimIndent(),
        """
        precision mediump float;
        uniform vec4 tint;
        uniform float hatched;
        void main() {
            float stripe = step(1.0, mod((gl_FragCoord.x + gl_FragCoord.y) / 6.0, 2.0));
            gl_FragColor = vec4(tint.rgb * (1.0 - 0.35 * stripe * hatched), tint.a);
        }
        """
            .trimIndent(),
    )

/** Context-local GL resources are rebuilt after EGL loss. The UI publishes immutable frames. */
internal class ModelRenderer(private val failed: () -> Unit) : GLSurfaceView.Renderer {
    @Volatile var frame: ModelFrame? = null
    @Volatile var orbit = ModelOrbit()
    private var buffers: ModelBuffers? = null
    private var textureId = 0
    private var floorProgram = 0
    private var solidProgram = 0
    private var aspect = 1f
    private var available = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        buffers = null
        available =
            runCatching {
                floorProgram = modelFloorProgram()
                solidProgram = modelSolidProgram()
                check(floorProgram != 0 && solidProgram != 0)
                val ids = IntArray(1)
                glGenTextures(1, ids, 0)
                textureId = ids[0]
                check(textureId != 0)
                glBindTexture(GL_TEXTURE_2D, textureId)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glEnable(GL_DEPTH_TEST)
                glDisable(GL_CULL_FACE)
                check(glGetError() == GL_NO_ERROR)
            }
                .isSuccess
        if (!available) failed()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        aspect = max(1, width).toFloat() / max(1, height)
        glViewport(0, 0, width, height)
    }

    private fun upload(frame: ModelFrame): ModelBuffers {
        val current = buffers
        if (current?.frame === frame) return current
        val texture = frame.texture
        if (current?.frame?.texture !== texture) {
            glBindTexture(GL_TEXTURE_2D, textureId)
            glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_RGBA,
                texture.width,
                texture.height,
                0,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                texture.bytes(),
            )
        }
        return ModelBuffers(frame).also { buffers = it }
    }

    override fun onDrawFrame(gl: GL10?) {
        val current = frame
        val background = color(current?.background ?: CONFIRMED_COLOR)
        glClearColor(background[0], background[1], background[2], 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        if (!available || current == null) return
        val success = runCatching {
            val model = upload(current)
            val mvp = modelMatrix(current.geometry.bounds, orbit, aspect)
            drawFloor(model.floor, mvp)
            drawSolid(model.confirmed, mvp, CONFIRMED_COLOR, GL_TRIANGLES)
            drawSolid(model.estimated, mvp, ESTIMATED_COLOR, GL_TRIANGLES, hatched = true)
            glDepthFunc(GL_LEQUAL)
            drawSolid(model.confirmedEdges, mvp, EDGE_COLOR, GL_LINES)
            drawSolid(model.estimatedEdges, mvp, ESTIMATED_EDGE_COLOR, GL_LINES)
            glDepthFunc(GL_LESS)
            model.points?.let { drawSolid(it, mvp, POINT_COLOR, GL_POINTS) }
            check(glGetError() == GL_NO_ERROR)
        }
            .isSuccess
        if (!success) {
            available = false
            failed()
        }
    }

    private fun drawFloor(vertices: FloatBuffer, mvp: FloatArray) {
        glUseProgram(floorProgram)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, textureId)
        glUniform1i(glGetUniformLocation(floorProgram, "field"), 0)
        glUniformMatrix4fv(glGetUniformLocation(floorProgram, "mvp"), 1, false, mvp, 0)
        val position = glGetAttribLocation(floorProgram, "position")
        val uv = glGetAttribLocation(floorProgram, "uv")
        glEnableVertexAttribArray(position)
        glEnableVertexAttribArray(uv)
        vertices.position(0)
        val stride = FLOOR_STRIDE * Float.SIZE_BYTES
        glVertexAttribPointer(position, POSITION_SIZE, GL_FLOAT, false, stride, vertices)
        vertices.position(POSITION_SIZE)
        glVertexAttribPointer(uv, 2, GL_FLOAT, false, stride, vertices)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, FLOOR_VERTEX_COUNT)
        glDisableVertexAttribArray(position)
        glDisableVertexAttribArray(uv)
    }

    private fun drawSolid(
        vertices: FloatBuffer,
        mvp: FloatArray,
        tint: Int,
        primitive: Int,
        hatched: Boolean = false,
    ) {
        if (vertices.capacity() == 0) return
        glUseProgram(solidProgram)
        glUniformMatrix4fv(glGetUniformLocation(solidProgram, "mvp"), 1, false, mvp, 0)
        glUniform4fv(glGetUniformLocation(solidProgram, "tint"), 1, color(tint), 0)
        glUniform1f(glGetUniformLocation(solidProgram, "pointSize"), POINT_SIZE)
        glUniform1f(glGetUniformLocation(solidProgram, "hatched"), if (hatched) 1f else 0f)
        val position = glGetAttribLocation(solidProgram, "position")
        glEnableVertexAttribArray(position)
        vertices.position(0)
        glVertexAttribPointer(position, POSITION_SIZE, GL_FLOAT, false, 0, vertices)
        glDrawArrays(primitive, 0, vertices.capacity() / POSITION_SIZE)
        glDisableVertexAttribArray(position)
    }
}
