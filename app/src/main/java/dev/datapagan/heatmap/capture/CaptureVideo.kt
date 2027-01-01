package dev.datapagan.heatmap.capture

private const val FULL_TURN = 360
private const val QUARTER_TURN = 90
private const val SHORT_START = 3
private const val LONG_START = 4

private const val H264_TYPE = 0x1f
private const val H265_TYPE = 0x3f
private val START_CODE = byteArrayOf(0, 0, 1)
private const val H264_SPS = 7
private const val H264_PPS = 8
private const val H265_VPS = 32
private const val H265_SPS = 33
private const val H265_PPS = 34
private val H264_SETS = setOf(H264_SPS, H264_PPS)
private val H265_SETS = setOf(H265_VPS, H265_SPS, H265_PPS)

internal enum class CaptureVideoCodec {
    H264,
    H265,
}

/** The live feed copies encoder buffers; these are camera-only native observations. */
internal sealed class CaptureVideo(val elapsedNs: Long, val segment: Int, val bytes: ByteArray) {
    init {
        require(elapsedNs >= 0 && segment >= 0)
        require(hasAnnexBStart(bytes)) { "Expected Annex B video payload" }
    }

    /** The writer assigns a contiguous clip ID; a configuration change begins a new clip. */
    @Suppress("LongParameterList") // One record of the documented capture schema.
    class Clip(
        elapsedNs: Long,
        segment: Int,
        val codec: CaptureVideoCodec,
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        config: ByteArray,
    ) : CaptureVideo(elapsedNs, segment, config) {
        init {
            require(width > 0 && height > 0)
            require(rotationDegrees in 0 until FULL_TURN && rotationDegrees % QUARTER_TURN == 0)
        }

        fun fields(id: Long, offset: Long) =
            listOf(
                id,
                elapsedNs,
                segment,
                codec,
                width,
                height,
                rotationDegrees,
                offset,
                bytes.size,
            )
    }

    /** One encoder output access unit in decode order, with actual acquisition/encoder clocks. */
    @Suppress("LongParameterList")
    class AccessUnit(
        elapsedNs: Long,
        segment: Int,
        val clipId: Long,
        val frameNs: Long,
        val poseId: Long?,
        val ptsUs: Long,
        val keyFrame: Boolean,
        val intrinsics: CaptureIntrinsics?,
        data: ByteArray,
    ) : CaptureVideo(elapsedNs, segment, data) {
        init {
            require(clipId >= 0 && frameNs >= 0 && ptsUs >= 0)
            require(poseId == null || poseId >= 0)
        }

        fun fields(id: Long, offset: Long) =
            listOf(
                id,
                clipId,
                elapsedNs,
                frameNs,
                segment,
                poseId,
                ptsUs,
                keyFrame,
                intrinsics?.fx,
                intrinsics?.fy,
                intrinsics?.cx,
                intrinsics?.cy,
                offset,
                bytes.size,
            )
    }
}

internal fun hasAnnexBStart(bytes: ByteArray): Boolean {
    val prefix =
        if (bytes.size > LONG_START && bytes[2] == 0.toByte()) LONG_START - 1 else SHORT_START - 1
    return bytes.size > prefix + 1 &&
        bytes.take(prefix).all { it == 0.toByte() } &&
        bytes[prefix] == 1.toByte()
}

/** Tracks only the current clip, never an ever-growing index in memory. */
internal class VideoTracker {
    var clipCount = 0L
        private set

    var frameCount = 0L
        private set

    private var configOffset = 0L
    private var frameOffset = 0L
    private var currentSegment: Int? = null
    private var currentStart = 0L
    private var lastElapsed = 0L
    private var hasFrame = false

    /** Writes a whole payload/index pair through the parent writer's storage/poison contract. */
    fun append(event: CaptureVideo, write: (Boolean, List<Any?>, ByteArray) -> Unit): Long =
        when (event) {
            is CaptureVideo.Clip -> {
                require(event.elapsedNs >= lastElapsed) { "Video clip predates previous clip" }
                val id = clipCount
                write(true, event.fields(id, configOffset), event.bytes)
                configOffset += event.bytes.size
                currentStart = event.elapsedNs
                lastElapsed = event.elapsedNs
                currentSegment = event.segment
                hasFrame = false
                clipCount++
                id
            }
            is CaptureVideo.AccessUnit -> {
                require(
                    clipCount > 0 &&
                        event.clipId == clipCount - 1 &&
                        event.segment == currentSegment
                )
                require(event.elapsedNs >= currentStart)
                require(hasFrame || event.keyFrame) { "First access unit must be a keyframe" }
                val id = frameCount
                write(false, event.fields(id, frameOffset), event.bytes)
                frameOffset += event.bytes.size
                lastElapsed = maxOf(lastElapsed, event.elapsedNs)
                hasFrame = true
                frameCount++
                id
            }
        }
}

/** The NAL units of an Annex B stream without their start codes, or null if it is not one. */
internal fun nalUnits(bytes: ByteArray): List<ByteArray>? {
    if (!hasAnnexBStart(bytes)) return null
    val codes =
        (0..bytes.size - START_CODE.size).filter { at ->
            START_CODE.indices.all { bytes[at + it] == START_CODE[it] }
        }
    val units = codes.mapIndexed { i, code ->
        val from = code + START_CODE.size
        var to = codes.getOrElse(i + 1) { bytes.size }
        while (to > from && bytes[to - 1] == 0.toByte()) to-- // Padding, or a longer code.
        bytes.copyOfRange(from, to)
    }
    // The first bit of a unit is always 0.
    return units.takeIf { all -> all.all { it.isNotEmpty() && it[0] >= 0 } }
}

private fun CaptureVideoCodec.type(unit: ByteArray) =
    if (this == CaptureVideoCodec.H264) unit[0].toInt() and H264_TYPE
    else unit[0].toInt() shr 1 and H265_TYPE

/** Whether [config] has every kind of parameter set that a decoder needs. */
internal fun CaptureVideoCodec.complete(config: ByteArray) =
    nalUnits(config)
        .orEmpty()
        .map(::type)
        .containsAll(if (this == CaptureVideoCodec.H264) H264_SETS else H265_SETS)

/**
 * [old] updated with [new], which an encoder may deliver in parts or repeat. A complete [new] is
 * kept as it is. Null if [new] is not Annex B, which MediaCodec promises.
 */
internal fun CaptureVideoCodec.merge(old: ByteArray?, new: ByteArray): ByteArray? {
    val next = nalUnits(new) ?: return null
    val known = old?.let(::nalUnits).orEmpty()
    val replaced = next.map(::type)
    return when {
        next.all { unit -> known.any(unit::contentEquals) } -> old
        complete(new) -> new
        else ->
            (known.filter { type(it) !in replaced } + next).sortedBy(::type).fold(ByteArray(0)) {
                all,
                unit ->
                all + 0 + START_CODE + unit
            }
    }
}
