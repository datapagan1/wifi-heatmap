package dev.datapagan.heatmap.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val FRAME_RATE = 30
private const val KEY_FRAME_SECONDS = 1
private const val PIXELS_PER_BIT = 5 // 0.2 bits per pixel.
private const val DRAIN_MS = 500L
private const val VIEWPORT_VALUES = 4

internal class Choice(val info: MediaCodecInfo, val mime: String, val codec: CaptureVideoCodec) {
    val video
        get() = checkNotNull(info.getCapabilitiesForType(mime).videoCapabilities)
}

// A codec whose vendor code throws is left out.
private fun encoders(mime: String, codec: CaptureVideoCodec) = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
}
    .getOrDefault(emptyList())
    .filter { info ->
        runCatching {
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in
                        info.getCapabilitiesForType(mime).colorFormats
            }
            .getOrDefault(false)
    }
    .map { Choice(it, mime, codec) }

/** In order of preference: hardware H.265, then H.264 with hardware first. */
private fun choices() =
    encoders(MediaFormat.MIMETYPE_VIDEO_HEVC, CaptureVideoCodec.H265).filter {
        it.info.isHardwareAccelerated
    } +
        encoders(MediaFormat.MIMETYPE_VIDEO_AVC, CaptureVideoCodec.H264).sortedBy {
            !it.info.isHardwareAccelerated
        }

internal fun videoAvailable() = choices().isNotEmpty()

/** The given size if [supported], else the largest smaller one with exactly the same shape. */
internal fun videoSize(width: Int, height: Int, supported: (Int, Int) -> Boolean): Pair<Int, Int>? {
    var a = width
    var b = height
    while (b != 0) a = b.also { b = a % b }
    return (a downTo 1)
        .asSequence()
        .map { width / a * it to height / a * it }
        .firstOrNull { supported(it.first, it.second) }
}

/** The first of [candidates] that opens. */
internal fun <T, E : Any> firstWorking(candidates: List<T>, open: (T) -> E): E =
    candidates.firstNotNullOfOrNull { runCatching { open(it) }.getOrNull() }
        ?: error("No video encoder")

internal fun openEncoder(textureWidth: Int, textureHeight: Int, output: VideoOutput) =
    firstWorking(choices()) { CodecEncoder(it, textureWidth, textureHeight, output) }

/** MediaCodec fed through its input surface from the current EGL context. */
// The encoder interface and the codec callbacks.
@Suppress("TooManyFunctions")
internal class CodecEncoder(
    choice: Choice,
    textureWidth: Int,
    textureHeight: Int,
    private val output: VideoOutput,
) : VideoEncoder, MediaCodec.Callback() {
    override val codec = choice.codec
    override val width: Int
    override val height: Int
    private val media: MediaCodec
    private val thread = HandlerThread("capture-video")
    private val handler by lazy { Handler(thread.looper) }
    private val askKeyFrame = Runnable {
        runCatching {
            media.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
        }
    }
    // The monitor guards these three. No EGL or codec call is made with it held. [input] is null
    // once closed.
    private var input: Surface? = null
    private var display: EGLDisplay? = null
    private var window: EGLSurface? = null
    private val ended = CountDownLatch(1)
    private val accepting = Any()
    private var started = false
    @Volatile private var broken = false

    init {
        val size =
            checkNotNull(videoSize(textureWidth, textureHeight, choice.video::isSizeSupported))
        width = size.first
        height = size.second
        val format =
            MediaFormat.createVideoFormat(choice.mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                val range = choice.video.bitrateRange
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    (width * height / PIXELS_PER_BIT * FRAME_RATE).coerceIn(
                        range.lower,
                        range.upper,
                    ),
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_SECONDS)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // Asks for output in input order.
            }
        media = MediaCodec.createByCodecName(choice.info.name)
        runCatching {
            thread.start()
            media.setCallback(this, handler)
            media.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            input = media.createInputSurface()
            // Callbacks wait here to learn whether this encoder is used or the next one is tried.
            synchronized(accepting) {
                media.start()
                check(!broken)
                started = true
            }
        }
            .onFailure { release() }
            .getOrThrow()
    }

    override fun draw(timestampNs: Long, paint: () -> Unit) {
        val current = EGL14.eglGetCurrentDisplay()
        val context = EGL14.eglGetCurrentContext()
        val drawn = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val read = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        // The only context state changed here that the next draw does not set itself.
        val viewport = IntArray(VIEWPORT_VALUES)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0)
        val target = synchronized(this) { window } ?: surface(current, context)
        check(EGL14.eglMakeCurrent(current, target, target, context))
        try {
            GLES20.glViewport(0, 0, width, height)
            paint()
            check(EGLExt.eglPresentationTimeANDROID(current, target, timestampNs))
            check(EGL14.eglSwapBuffers(current, target))
        } finally {
            if (!EGL14.eglMakeCurrent(current, drawn, read, context)) {
                // Rather draw nothing than the walk's screen into the video.
                EGL14.eglMakeCurrent(
                    current,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
                error("The view's surface is gone")
            }
            val (x, y) = viewport
            val (w, h) = viewport.drop(2)
            GLES20.glViewport(x, y, w, h)
        }
    }

    // With the context's own config, so that the same context can draw to it.
    private fun surface(current: EGLDisplay, context: EGLContext): EGLSurface {
        val id = IntArray(1)
        check(EGL14.eglQueryContext(current, context, EGL14.EGL_CONFIG_ID, id, 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(current, wanted, 0, configs, 0, 1, IntArray(1), 0))
        val source = checkNotNull(synchronized(this) { input })
        val made =
            EGL14.eglCreateWindowSurface(
                current,
                configs[0],
                source,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
        check(made != null && made != EGL14.EGL_NO_SURFACE)
        val open =
            synchronized(this) {
                (input != null).also {
                    if (it) {
                        display = current
                        window = made
                    }
                }
            }
        // Closed in the meantime, so nothing else would free it.
        if (!open) EGL14.eglDestroySurface(current, made)
        check(open)
        return made
    }

    override fun requestKeyFrame() {
        handler.removeCallbacks(askKeyFrame)
        handler.post(askKeyFrame)
    }

    override fun close() {
        if (!broken)
            runCatching {
                media.signalEndOfInputStream()
                ended.await(DRAIN_MS, TimeUnit.MILLISECONDS)
            }
        release()
    }

    private fun release() {
        broken = true // A callback that is still queued now fails without counting.
        val (target, source) =
            synchronized(this) {
                (window to input).also {
                    window = null
                    input = null
                }
            }
        // One that is still being drawn to is destroyed once it is no longer current.
        target?.let { runCatching { EGL14.eglDestroySurface(display, it) } }
        runCatching { media.stop() }
        runCatching { media.release() }
        runCatching { source?.release() }
        thread.quitSafely()
    }

    private fun fail() {
        val report =
            synchronized(accepting) {
                if (broken) return
                broken = true
                started
            }
        ended.countDown()
        if (report) output.failed()
    }

    private fun inUse() = synchronized(accepting) { started && !broken }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

    override fun onOutputBufferAvailable(
        codec: MediaCodec,
        index: Int,
        info: MediaCodec.BufferInfo,
    ) {
        if (!inUse()) return
        runCatching {
            val bytes = ByteArray(info.size)
            try {
                checkNotNull(codec.getOutputBuffer(index))
                    .apply { position(info.offset) }
                    .get(bytes)
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
            if (bytes.isNotEmpty()) deliver(bytes, info)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended.countDown()
        }
            .onFailure { fail() }
    }

    private fun deliver(bytes: ByteArray, info: MediaCodec.BufferInfo) =
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0)
            output.config(this.codec, bytes)
        else
            output.unit(
                bytes,
                info.presentationTimeUs,
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
            )

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
        if (!inUse()) return
        runCatching {
            val sets = ByteArrayOutputStream()
            // csd-0 and csd-1 hold the parameter sets.
            listOf("csd-0", "csd-1").forEach { key ->
                format.getByteBuffer(key)?.duplicate()?.let {
                    sets.write(ByteArray(it.remaining()).also(it::get))
                }
            }
            if (sets.size() > 0) output.config(this.codec, sets.toByteArray())
        }
            .onFailure { fail() }
    }

    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail()
}
