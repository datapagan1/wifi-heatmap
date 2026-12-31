package dev.datapagan.heatmap

import android.app.Instrumentation
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.SystemClock
import android.view.Surface
import androidx.core.os.bundleOf
import androidx.test.platform.app.InstrumentationRegistry
import dev.datapagan.heatmap.capture.CaptureStream
import dev.datapagan.heatmap.capture.CaptureStreamState
import dev.datapagan.heatmap.capture.CaptureVideoCodec
import dev.datapagan.heatmap.capture.VideoEncoder
import dev.datapagan.heatmap.capture.VideoOutput
import dev.datapagan.heatmap.capture.complete
import dev.datapagan.heatmap.capture.hasAnnexBStart
import dev.datapagan.heatmap.capture.merge
import dev.datapagan.heatmap.capture.openEncoder
import dev.datapagan.heatmap.capture.sourceStates
import dev.datapagan.heatmap.capture.videoAvailable
import dev.datapagan.heatmap.walk.WalkConfig
import java.nio.ByteBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val FRAME_NS = 33_000_000L
private const val FRAMES = 5
private const val WIDTH = 640
private const val HEIGHT = 360
private const val DECODE_MS = 5_000L
private const val WAIT_US = 10_000L
private const val MARGIN_ROWS = 4
private const val BRIGHT = 180
private const val DARK = 75
private const val LUMA = 0xff

private class Encoded : VideoOutput {
    var config: ByteArray? = null
    val units = mutableListOf<Triple<ByteArray, Long, Boolean>>()
    var broken = false

    override fun config(codec: CaptureVideoCodec, bytes: ByteArray) =
        synchronized(this) { config = codec.merge(config, bytes) }

    override fun unit(bytes: ByteArray, ptsUs: Long, keyFrame: Boolean): Unit =
        synchronized(this) { units.add(Triple(bytes, ptsUs, keyFrame)) }

    override fun failed() = synchronized(this) { broken = true }
}

/**
 * The real MediaCodec and EGL path, with the walk's EGL config and plain colours instead of the
 * camera. No activity.
 */
class CaptureVideoDeviceTest {
    @Test
    fun encodesFramesDrawnOnItsSurface() {
        if (!videoAvailable()) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val states = sourceStates(context, emptySet(), camera = true, depth = false)
            assertEquals(CaptureStreamState.UNAVAILABLE, states[CaptureStream.VIDEO])
            report("UNAVAILABLE, no surface encoder")
            return
        }
        val encoded = Encoded()
        lateinit var encoder: VideoEncoder
        withContext {
            encoder = openEncoder(WIDTH, HEIGHT, encoded)
            try {
                repeat(FRAMES) { frame ->
                    encoder.draw((frame + 1) * FRAME_NS) { topWhite(encoder.height, encoder.width) }
                }
            } finally {
                encoder.close()
            }
        }
        synchronized(encoded) {
            assertFalse(encoded.broken)
            assertTrue(encoder.codec.complete(checkNotNull(encoded.config)))
            assertEquals(
                (1..FRAMES).map { it * FRAME_NS / 1_000 },
                encoded.units.map { it.second },
            )
            assertTrue(encoded.units.first().third)
            encoded.units.forEach { assertTrue(hasAnnexBStart(it.first)) }
            val rows = decode(encoder, checkNotNull(encoded.config), encoded.units)
            assertEquals("Decoded frames", FRAMES, rows.size)
            report("${encoder.codec} ${encoder.width}x${encoder.height}, ${rows.size} decoded")
            rows.forEach { (first, last) ->
                assertTrue("The first coded row is not the top: $first, $last", first > BRIGHT)
                assertTrue("The last coded row is not the bottom: $first, $last", last < DARK)
            }
        }
    }

    // Shown in the log of the emulator job, so that a skipped encoder is not taken for a tested
    // one.
    private fun report(text: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(
                0,
                bundleOf(Instrumentation.REPORT_KEY_STREAMRESULT to "\nVideo: $text\n"),
            )

    // GL rows count from the bottom.
    private fun topWhite(height: Int, width: Int) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(0, height / 2, width, height - height / 2)
        GLES20.glClearColor(1f, 1f, 1f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /** The mean luma near the first and the last row of each decoded frame. */
    private fun decode(
        encoder: VideoEncoder,
        config: ByteArray,
        units: List<Triple<ByteArray, Long, Boolean>>,
    ): List<Pair<Int, Int>> {
        val mime =
            if (encoder.codec == CaptureVideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
            else MediaFormat.MIMETYPE_VIDEO_AVC
        // Android's own if the image lists it: the test is about the encoder, not about what the
        // emulator's decoder can do.
        val name =
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .codecInfos
                .filter { !it.isEncoder && mime in it.supportedTypes }
                .maxBy { it.isSoftwareOnly }
                .name
        report("decoding with $name")
        val decoder = MediaCodec.createByCodecName(name)
        val format =
            MediaFormat.createVideoFormat(mime, encoder.width, encoder.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                setByteBuffer("csd-0", ByteBuffer.wrap(config))
            }
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            return drain(decoder, units)
        } finally {
            decoder.release()
        }
    }

    private fun drain(
        decoder: MediaCodec,
        units: List<Triple<ByteArray, Long, Boolean>>,
    ): List<Pair<Int, Int>> {
        val rows = mutableListOf<Pair<Int, Int>>()
        val info = MediaCodec.BufferInfo()
        val end = SystemClock.elapsedRealtime() + DECODE_MS
        var fed = 0
        var ended = false
        while (!ended) {
            assertTrue("The decoder did not finish", SystemClock.elapsedRealtime() < end)
            if (fed <= units.size) fed += feed(decoder, units, fed)
            val output = decoder.dequeueOutputBuffer(info, WAIT_US)
            if (output >= 0) {
                if (info.size > 0) rows.add(ends(checkNotNull(decoder.getOutputImage(output))))
                decoder.releaseOutputBuffer(output, false)
                ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            }
        }
        return rows
    }

    // Unit [next], or the end of the stream after the last one. Returns how many were taken.
    private fun feed(
        decoder: MediaCodec,
        units: List<Triple<ByteArray, Long, Boolean>>,
        next: Int,
    ): Int {
        val input = decoder.dequeueInputBuffer(WAIT_US)
        if (input < 0) return 0
        val unit = units.getOrNull(next)
        if (unit != null) checkNotNull(decoder.getInputBuffer(input)).put(unit.first)
        decoder.queueInputBuffer(
            input,
            0,
            unit?.first?.size ?: 0,
            unit?.second ?: 0,
            if (unit == null) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
        )
        return 1
    }

    private fun ends(image: Image): Pair<Int, Int> = image.use {
        val luma = it.planes[0]
        val crop = it.cropRect
        fun mean(row: Int) =
            (crop.left until crop.right)
                .map { x ->
                    luma.buffer.get(row * luma.rowStride + x * luma.pixelStride).toInt() and LUMA
                }
                .average()
                .toInt()
        mean(crop.top + MARGIN_ROWS) to mean(crop.bottom - 1 - MARGIN_ROWS)
    }

    // As on the walk: its config and a window surface, here one that nothing shows.
    private fun withContext(block: () -> Unit) {
        val egl = EGLContext.getEGL() as EGL10
        val chooserDisplay = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
        check(egl.eglInitialize(chooserDisplay, IntArray(2)))
        val id = IntArray(1)
        val chosen = WalkConfig.chooseConfig(egl, chooserDisplay)
        check(egl.eglGetConfigAttrib(chooserDisplay, chosen, EGL10.EGL_CONFIG_ID, id))
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0))
        val context =
            EGL14.eglCreateContext(
                display,
                configs[0],
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
        val texture = SurfaceTexture(false)
        val shown = Surface(texture)
        val surface =
            EGL14.eglCreateWindowSurface(
                display,
                configs[0],
                shown,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
        check(EGL14.eglMakeCurrent(display, surface, surface, context))
        try {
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
            shown.release()
            texture.release()
        }
    }
}
