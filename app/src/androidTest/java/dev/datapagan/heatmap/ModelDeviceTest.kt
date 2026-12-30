package dev.datapagan.heatmap

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20.GL_NO_ERROR
import android.opengl.GLES20.GL_RGBA
import android.opengl.GLES20.GL_UNSIGNED_BYTE
import android.opengl.GLES20.glGetError
import android.opengl.GLES20.glReadPixels
import android.opengl.Matrix
import dev.datapagan.heatmap.viewer.ModelFrame
import dev.datapagan.heatmap.viewer.ModelOrbit
import dev.datapagan.heatmap.viewer.ModelRenderer
import dev.datapagan.heatmap.viewer.ModelTexture
import dev.datapagan.heatmap.viewer.PlanModel
import dev.datapagan.heatmap.viewer.modelMatrix
import dev.datapagan.heatmap.viewer.planModel
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDeviceTest {
    @Test
    fun realGlesRendersFloorOrientationWallsAndOrbitWithoutArCore() = withModelEgl {
        val model = modelFixture()
        // Four broad, solid texture quadrants. Row zero is north (negative plan y).
        val red = 0xffe72535.toInt()
        val blue = 0xff315fd8.toInt()
        val green = 0xff329744.toInt()
        val yellow = 0xffe3d329.toInt()
        val pixels =
            IntArray(64) { i ->
                if (i / 8 < 4) if (i % 8 < 4) red else blue else if (i % 8 < 4) green else yellow
            }
        var failed = false
        val renderer = ModelRenderer { failed = true }
        renderer.frame = ModelFrame(model, ModelTexture(8, 8, pixels), null, 0xffeeeeee.toInt())
        renderer.orbit = ModelOrbit(azimuth = 0f, elevation = 80f)
        renderer.onSurfaceCreated(null, null)
        renderer.onSurfaceChanged(null, EDGE, EDGE)
        renderer.onDrawFrame(null)
        assertFalse(failed)
        assertEquals(GL_NO_ERROR, glGetError())
        val first = readPixels()
        // Project the centres of unoccluded floor quadrants and verify the actual uploaded row.
        val mvp = modelMatrix(model.bounds, renderer.orbit, 1f)
        for ((p, expected) in
            listOf(
                Pt(2f, 1f) to red,
                Pt(6f, 1f) to blue,
                Pt(2f, 3f) to green,
                Pt(6f, 3f) to yellow,
            )) {
            val projected = FloatArray(4)
            Matrix.multiplyMV(
                projected,
                0,
                mvp,
                0,
                floatArrayOf(model.bounds.x(p), 0f, model.bounds.z(p), 1f),
                0,
            )
            val x = ((projected[0] / projected[3] + 1f) * EDGE / 2f).toInt()
            val y = ((projected[1] / projected[3] + 1f) * EDGE / 2f).toInt()
            assertTrue("floor color at $p", closeColor(expected, rgb(first, x, y)))
        }
        renderer.orbit = renderer.orbit.rotate(35f, -35f).magnify(1.2f)
        renderer.onDrawFrame(null)
        assertFalse(failed)
        assertEquals(GL_NO_ERROR, glGetError())
        val second = readPixels()
        assertFalse(first.contentEquals(second))
        // Distinct colors from the actual confirmed and provisional wall surfaces.
        assertTrue(second.indices.step(4).any { closeColor(0x8292a3, rgbAt(second, it)) })
        assertTrue(second.indices.step(4).any { closeColor(0xd99636, rgbAt(second, it)) })
    }

    private fun modelFixture(): PlanModel {
        val walls =
            (room(Pt(0f, 0f), Pt(4f, 4f)) + room(Pt(4f, 0f), Pt(8f, 4f))).insertDoor(Pt(4f, 2f))
        val floor =
            Floor(
                "Test",
                "Room",
                width = 8f,
                height = 4f,
                walls =
                    walls.map {
                        if (it.a.x == 8f && it.b.x == 8f) it.copy(estimated = true) else it
                    },
            )
        return planModel(floor, floor.surveys.single(), 2.5f)
    }

    private fun readPixels(): ByteArray {
        val buffer = ByteBuffer.allocateDirect(EDGE * EDGE * 4)
        glReadPixels(0, 0, EDGE, EDGE, GL_RGBA, GL_UNSIGNED_BYTE, buffer)
        return ByteArray(buffer.capacity()).also {
            buffer.position(0)
            buffer.get(it)
        }
    }

    private fun rgb(pixels: ByteArray, x: Int, y: Int) = rgbAt(pixels, (y * EDGE + x) * 4)

    private fun rgbAt(pixels: ByteArray, index: Int) =
        ((pixels[index].toInt() and 255) shl 16) or
            ((pixels[index + 1].toInt() and 255) shl 8) or
            (pixels[index + 2].toInt() and 255)

    private fun closeColor(a: Int, b: Int) =
        listOf(0, 8, 16).all { shift ->
            kotlin.math.abs((a shr shift and 255) - (b shr shift and 255)) <= 2
        }

    companion object {
        private const val EDGE = 256
    }
}

private fun withModelEgl(block: () -> Unit) {
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0))
    val attributes =
        intArrayOf(
            EGL14.EGL_SURFACE_TYPE,
            EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE,
            EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE,
            8,
            EGL14.EGL_GREEN_SIZE,
            8,
            EGL14.EGL_BLUE_SIZE,
            8,
            EGL14.EGL_DEPTH_SIZE,
            16,
            EGL14.EGL_NONE,
        )
    val configs = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0)
    val config = requireNotNull(configs[0])
    val context =
        EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
    check(context != EGL14.EGL_NO_CONTEXT)
    val surface =
        EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 256, EGL14.EGL_HEIGHT, 256, EGL14.EGL_NONE),
            0,
        )
    check(surface != EGL14.EGL_NO_SURFACE)
    try {
        check(EGL14.eglMakeCurrent(display, surface, surface, context))
        block()
    } finally {
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
    }
}
