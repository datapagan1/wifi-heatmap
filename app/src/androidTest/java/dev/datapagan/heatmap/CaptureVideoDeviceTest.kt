package dev.datapagan.heatmap

import android.app.Instrumentation
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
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
import dev.datapagan.heatmap.reconstruction.ReplayVideoClip
import dev.datapagan.heatmap.reconstruction.ReplayVideoIndex
import dev.datapagan.heatmap.reconstruction.ReplayVideoUnit
import dev.datapagan.heatmap.reconstruction.VideoRange
import dev.datapagan.heatmap.reconstruction.colourEncoding
import dev.datapagan.heatmap.reconstruction.decodeReplayVideo
import dev.datapagan.heatmap.reconstruction.replayRgb
import dev.datapagan.heatmap.walk.WalkConfig
import java.io.File
import java.nio.file.Files
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val FRAME_NS = 33_000_000L
private const val FRAMES = 5
private const val WIDTH = 640
private const val HEIGHT = 360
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
            val rows =
                decode(encoder, checkNotNull(encoded.config), encoded.units) { image, format, pixels
                    ->
                    checkColour(image, format, pixels)
                    ends(image)
                }
            assertEquals("Decoded frames", FRAMES, rows.size)
            report("${encoder.codec} ${encoder.width}x${encoder.height}, ${rows.size} decoded")
            rows.forEach { (first, last) ->
                assertTrue("The first coded row is not the top: $first, $last", first > BRIGHT)
                assertTrue("The last coded row is not the bottom: $first, $last", last < DARK)
            }
        }
    }

    @Test
    fun measuresGeneratedColourPatchesWithoutAssumingEncoderMatrix() {
        if (!videoAvailable()) {
            report("Colour patches: UNAVAILABLE, no surface encoder")
            return
        }
        val encoded = Encoded()
        lateinit var encoder: VideoEncoder
        withContext {
            encoder = openEncoder(WIDTH, HEIGHT, encoded)
            try {
                repeat(FRAMES) { frame ->
                    encoder.draw((frame + 1) * FRAME_NS) {
                        drawVideoColourPatches(encoder.width, encoder.height)
                    }
                }
            } finally {
                encoder.close()
            }
        }
        synchronized(encoded) {
            assertFalse(encoded.broken)
            assertTrue(encoder.codec.complete(checkNotNull(encoded.config)))
            assertEquals((1..FRAMES).map { it * FRAME_NS / 1_000 }, encoded.units.map { it.second })
            assertTrue(encoded.units.first().third)
            val reports =
                decode(encoder, checkNotNull(encoded.config), encoded.units) { image, format, _ ->
                    inspectVideoColourPatches(image, format)
                }
            assertEquals(FRAMES, reports.size)
            reports.forEach { report(it) }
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

    private fun checkColour(image: Image, format: MediaFormat, pixels: Long) {
        val encoding = runCatching { format.colourEncoding() }.getOrNull()
        if (encoding == null) {
            report("Unsupported codec colour metadata; learned replay refuses this output")
            return
        }
        val started = System.nanoTime()
        val rgb = image.replayRgb(encoding, pixels * 3) {}
        report("RGB conversion using $encoding in ${(System.nanoTime() - started) / 1_000_000} ms")
        val stride = image.cropRect.width() * 3
        val upper = stride * MARGIN_ROWS
        val lower = rgb.size - stride * (MARGIN_ROWS + 1)
        repeat(3) { channel ->
            assertTrue((rgb[upper + channel].toInt() and LUMA) > BRIGHT)
            assertTrue((rgb[lower + channel].toInt() and LUMA) < DARK)
        }
    }

    /** Borrow each decoded image synchronously, retaining only the test's numeric results. */
    private fun <T> decode(
        encoder: VideoEncoder,
        config: ByteArray,
        units: List<Triple<ByteArray, Long, Boolean>>,
        inspect: (Image, MediaFormat, Long) -> T,
    ): List<T> {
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
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root =
            Files.createTempDirectory(context.cacheDir.toPath(), "video-replay-test-").toFile()
        try {
            val configuration = File(root, "video_config.bin").apply { writeBytes(config) }
            val payload = File(root, "video.bin")
            val index = replayIndex(encoder, config.size, units, payload)
            val pixels = encoder.width.toLong() * encoder.height
            val maxBytes = maxOf(config.size, units.maxOf { it.first.size })
            assertThrows(InterruptedException::class.java) {
                decodeReplayVideo(
                    index,
                    configuration,
                    payload,
                    pixels,
                    maxBytes,
                    decoderName = name,
                ) { _, _, _ ->
                    throw InterruptedException("Cancel with a borrowed image")
                }
            }
            val rows = mutableListOf<T>()
            val times = mutableListOf<Long>()
            val actual =
                decodeReplayVideo(
                    index,
                    configuration,
                    payload,
                    pixels,
                    maxBytes,
                    decoderName = name,
                ) { unit, image, format ->
                    rows.add(inspect(image, format, pixels))
                    times.add(unit.ptsUs)
                }
            assertTrue(actual.isNotBlank())
            report("actual decoder $actual")
            assertEquals(units.map { it.second }, times)
            return rows
        } finally {
            root.deleteRecursively()
        }
    }

    private fun replayIndex(
        encoder: VideoEncoder,
        configBytes: Int,
        units: List<Triple<ByteArray, Long, Boolean>>,
        payload: File,
    ): ReplayVideoIndex {
        var offset = 0L
        val descriptors =
            payload.outputStream().use { out ->
                units.mapIndexed { i, (bytes, pts, key) ->
                    out.write(bytes)
                    ReplayVideoUnit(
                            i.toLong(),
                            pts * 1_000,
                            pts * 1_000,
                            i.toLong(),
                            pts,
                            key,
                            null,
                            VideoRange(offset, bytes.size),
                        )
                        .also { offset += bytes.size }
                }
            }
        return ReplayVideoIndex(
            ReplayVideoClip(
                0,
                0,
                0,
                encoder.codec,
                encoder.width,
                encoder.height,
                0,
                VideoRange(0, configBytes),
            ),
            descriptors,
        )
    }

    private fun ends(image: Image): Pair<Int, Int> {
        val luma = image.planes[0]
        val crop = image.cropRect
        fun mean(row: Int) =
            (crop.left until crop.right)
                .map { x ->
                    luma.buffer.get(row * luma.rowStride + x * luma.pixelStride).toInt() and LUMA
                }
                .average()
                .toInt()
        return mean(crop.top + MARGIN_ROWS) to mean(crop.bottom - 1 - MARGIN_ROWS)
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
