package dev.datapagan.heatmap.reconstruction

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption

private const val PINHOLE_VALUES = 4
private const val MATRIX_VALUES = 12

/**
 * One validated capture-v1 binary record. The index adapter must also establish source identity,
 * exact pose/segment linkage and freshness; this class does not infer a missing pose.
 */
@Suppress("LongParameterList") // One record of the documented capture schema.
internal class ReplayDepth(
    val width: Int,
    val height: Int,
    val raw: Boolean,
    val offset: Long,
    val depthBytes: Long,
    val confidenceBytes: Long,
    intrinsics: FloatArray,
) {
    private val lens = intrinsics.copyOf()
    private val pixels = width.toLong() * height

    init {
        require(width > 0 && height > 0 && pixels <= Int.MAX_VALUE / Short.SIZE_BYTES) {
            "Invalid depth dimensions"
        }
        require(depthBytes == pixels * Short.SIZE_BYTES) { "Invalid depth byte count" }
        require(confidenceBytes == if (raw) pixels else 0L) { "Invalid confidence byte count" }
        require(offset >= 0) { "Invalid depth offset" }
        require(
            lens.size == PINHOLE_VALUES && lens.all { it.isFinite() } && lens[0] > 0 && lens[1] > 0
        ) {
            "Invalid depth intrinsics"
        }
    }

    val workingBytes: Long
        get() = depthBytes * 2 + confidenceBytes

    val end: Long
        get() = Math.addExact(Math.addExact(offset, depthBytes), confidenceBytes)

    /**
     * Read one frame; maxWorkingBytes is a caller budget for temporary byte/short arrays, not a
     * recording size cap. Close the file before handing the result to the engine.
     */
    fun read(payload: File, anchorToCamera: FloatArray, maxWorkingBytes: Long): DepthFrame {
        require(anchorToCamera.size == MATRIX_VALUES && anchorToCamera.all { it.isFinite() }) {
            "Invalid replay transform"
        }
        val samples = readPixels(payload, maxWorkingBytes)
        return DepthFrame(
            width,
            height,
            samples.millimetres,
            samples.confidence,
            lens.copyOf(),
            anchorToCamera.copyOf(),
        )
    }

    /** Read actual sensor samples without creating or requiring any spatial transform. */
    fun readPixels(payload: File, maxWorkingBytes: Long): ReplayDepthSamples {
        require(Files.isRegularFile(payload.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Invalid depth payload"
        }
        require(workingBytes <= maxWorkingBytes) {
            "Depth frame exceeds memory budget"
        }
        require(end <= payload.length()) { "Depth payload is truncated" }
        return RandomAccessFile(payload, "r").use { file ->
            file.seek(offset)
            val bytes = ByteArray(depthBytes.toInt())
            file.readFully(bytes)
            val depth = ShortArray(pixels.toInt())
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(depth)
            val confidence =
                if (raw) ByteArray(confidenceBytes.toInt()).also(file::readFully) else null
            ReplayDepthSamples(depth, confidence)
        }
    }
}

internal data class ReplayDepthSamples(val millimetres: ShortArray, val confidence: ByteArray?)
