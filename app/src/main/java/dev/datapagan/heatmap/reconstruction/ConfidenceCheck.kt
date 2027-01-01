package dev.datapagan.heatmap.reconstruction

/** Of [empty] pixels without depth, [confident] have confidence, from [pairs] pairs of images. */
internal data class ConfidenceCount(val pairs: Int, val empty: Long, val confident: Long)

/**
 * ARCore promises that a pixel without valid raw depth has depth 0 and confidence 0. So [same]
 * should have almost no confident pixels, and [previous], the same depth against the confidence of
 * the raw image before it, clearly more.
 *
 * This is necessary, not proof that the two images belong together. With few empty pixels, or with
 * similar shares in both, it says nothing. Confidence 0 where there is depth is allowed.
 */
internal class ConfidenceCheck {
    var same = ConfidenceCount(0, 0, 0)
        private set

    var previous = ConfidenceCount(0, 0, 0)
        private set

    private var lastWidth = 0
    private var last = ByteArray(0)

    /** Takes the distinct raw images of one segment in order. Keeps only the last confidence. */
    fun add(width: Int, millimetres: ShortArray, confidence: ByteArray) {
        same += millimetres against confidence
        if (width == lastWidth && confidence.size == last.size) {
            previous += millimetres against last
        }
        lastWidth = width
        last = confidence
    }

    private infix fun ShortArray.against(confidence: ByteArray): ConfidenceCount {
        require(size == confidence.size) { "Confidence size" }
        val zero = 0.toShort()
        return ConfidenceCount(
            1,
            count { it == zero }.toLong(),
            indices.count { this[it] == zero && confidence[it] != 0.toByte() }.toLong(),
        )
    }

    private operator fun ConfidenceCount.plus(other: ConfidenceCount) =
        ConfidenceCount(
            pairs + other.pairs,
            empty + other.empty,
            confident + other.confident,
        )
}
