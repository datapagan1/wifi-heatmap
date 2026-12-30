package dev.datapagan.heatmap.overlay

import android.opengl.GLES20.GL_BLEND
import android.opengl.GLES20.GL_CLAMP_TO_EDGE
import android.opengl.GLES20.GL_CULL_FACE
import android.opengl.GLES20.GL_DEPTH_TEST
import android.opengl.GLES20.GL_FLOAT
import android.opengl.GLES20.GL_NEAREST
import android.opengl.GLES20.GL_NO_ERROR
import android.opengl.GLES20.GL_ONE_MINUS_SRC_ALPHA
import android.opengl.GLES20.GL_RGBA
import android.opengl.GLES20.GL_SRC_ALPHA
import android.opengl.GLES20.GL_TEXTURE0
import android.opengl.GLES20.GL_TEXTURE_2D
import android.opengl.GLES20.GL_TEXTURE_MAG_FILTER
import android.opengl.GLES20.GL_TEXTURE_MIN_FILTER
import android.opengl.GLES20.GL_TEXTURE_WRAP_S
import android.opengl.GLES20.GL_TEXTURE_WRAP_T
import android.opengl.GLES20.GL_TRIANGLE_STRIP
import android.opengl.GLES20.GL_UNSIGNED_BYTE
import android.opengl.GLES20.glActiveTexture
import android.opengl.GLES20.glBindTexture
import android.opengl.GLES20.glBlendFunc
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
import android.opengl.GLES20.glUniform1i
import android.opengl.GLES20.glUniformMatrix4fv
import android.opengl.GLES20.glUseProgram
import android.opengl.GLES20.glVertexAttribPointer
import android.opengl.Matrix
import com.google.ar.core.Camera
import com.google.ar.core.Pose
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val QUAD_COMPONENTS = 2
private const val QUAD_VERTICES = 4
private const val MATRIX_SIZE = 16
private const val NEAR_METERS = .1f
private const val FAR_METERS = 100f
private const val CHANNEL_BITS = 8
private const val RED_BITS = 16
private const val ALPHA_BITS = 24
private const val RGBA_BYTES = 4

// GL's first uploaded row is v=0. Raster row zero is negative Z, never flip it.
internal fun floorQuadVertices() =
    floatArrayOf(
        -AR_TILE_HALF_METRES,
        -AR_TILE_HALF_METRES,
        0f,
        0f,
        AR_TILE_HALF_METRES,
        -AR_TILE_HALF_METRES,
        1f,
        0f,
        -AR_TILE_HALF_METRES,
        AR_TILE_HALF_METRES,
        0f,
        1f,
        AR_TILE_HALF_METRES,
        AR_TILE_HALF_METRES,
        1f,
        1f,
    )

internal fun floorTextureBytes(pixels: IntArray): ByteBuffer =
    ByteBuffer.allocateDirect(pixels.size * RGBA_BYTES).apply {
        for (argb in pixels) {
            put((argb ushr RED_BITS).toByte())
            put((argb ushr CHANNEL_BITS).toByte())
            put(argb.toByte())
            put((argb ushr ALPHA_BITS).toByte())
        }
        rewind()
    }

/** GL-thread-owned texture/program, recreated when the EGL context is recreated. */
internal class FloorQuad {
    private val vertices =
        ByteBuffer.allocateDirect(QUAD_VERTICES * RGBA_BYTES * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floorQuadVertices())
                rewind()
            }
    private val view = FloatArray(MATRIX_SIZE)
    private val projection = FloatArray(MATRIX_SIZE)
    private val model = FloatArray(MATRIX_SIZE)
    private val viewProjection = FloatArray(MATRIX_SIZE)
    private val mvp = FloatArray(MATRIX_SIZE)
    private var texture = 0
    private var program = 0
    private var uploaded: FloorSignalTile? = null

    fun create() {
        clearArGlErrors()
        uploaded = null
        program =
            arProgram(
                """
                attribute vec2 position;
                attribute vec2 uv;
                uniform mat4 mvp;
                varying vec2 tex;
                void main() {
                    tex = uv;
                    gl_Position = mvp * vec4(position.x, 0.0, position.y, 1.0);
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
        check(program != 0)
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        texture = ids[0]
        check(texture != 0)
        glBindTexture(GL_TEXTURE_2D, texture)
        // Do not blur across transparent/unknown mask boundaries.
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        check(glGetError() == GL_NO_ERROR)
    }

    private fun upload(tile: FloorSignalTile) {
        if (uploaded === tile) return
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            GL_RGBA,
            AR_TILE_EDGE,
            AR_TILE_EDGE,
            0,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            floorTextureBytes(tile.pixels),
        )
        uploaded = tile
    }

    fun draw(camera: Camera, anchor: Pose, tile: FloorSignalTile) {
        clearArGlErrors()
        camera.getViewMatrix(view, 0)
        camera.getProjectionMatrix(projection, 0, NEAR_METERS, FAR_METERS)
        anchor.toMatrix(model, 0)
        Matrix.multiplyMM(viewProjection, 0, projection, 0, view, 0)
        Matrix.multiplyMM(mvp, 0, viewProjection, 0, model, 0)
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        upload(tile)
        glUniform1i(glGetUniformLocation(program, "field"), 0)
        glUniformMatrix4fv(glGetUniformLocation(program, "mvp"), 1, false, mvp, 0)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_CULL_FACE)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        val position = glGetAttribLocation(program, "position")
        val uv = glGetAttribLocation(program, "uv")
        try {
            glEnableVertexAttribArray(position)
            glEnableVertexAttribArray(uv)
            val stride = RGBA_BYTES * Float.SIZE_BYTES
            vertices.position(0)
            glVertexAttribPointer(position, QUAD_COMPONENTS, GL_FLOAT, false, stride, vertices)
            vertices.position(QUAD_COMPONENTS)
            glVertexAttribPointer(uv, QUAD_COMPONENTS, GL_FLOAT, false, stride, vertices)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, QUAD_VERTICES)
        } finally {
            glDisableVertexAttribArray(position)
            glDisableVertexAttribArray(uv)
            glDisable(GL_BLEND)
            glBindTexture(GL_TEXTURE_2D, 0)
        }
        check(glGetError() == GL_NO_ERROR) { "OpenGL floor field error" }
    }
}
