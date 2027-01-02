package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OrtSession

private const val BYTES_PER_DECODED_PIXEL = 6L

/** Bound video decoding and expansion in the same dynamic working-memory allowance as replay. */
internal fun learnedPictureLimits(budget: ReplayBudget): PictureLimits =
    PictureLimits(
        budget.maxFrameWorkingBytes / BYTES_PER_DECODED_PIXEL,
        budget.maxFrameWorkingBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        budget.maxFrameWorkingBytes,
    )

/**
 * Only kept clips require a model pair; unrelated portrait/landscape files need not be imported.
 */
internal fun requiredNetworkParts(index: ReplayColourIndex): Set<NetworkPart> {
    val clips = index.selected.values.map { it.clipId }.toSet()
    val orientations =
        index.clips
            .filter { it.clip.id in clips }
            .map { isUpright(it.clip.width, it.clip.height, it.clip.rotationDegrees) }
            .toSet()
    return NetworkPart.entries.filter { it.upright in orientations }.toSet()
}

/**
 * The runner calls [running] with null under this lock before closing RunOptions. A cancel either
 * completes setTerminate before that or sees no handle. No native session is created here.
 */
internal class LearnedCancellation {
    private var termination: (() -> Unit)? = null
    private var cancelled = false

    fun running(value: OrtSession.RunOptions?) {
        register(value?.let { { it.setTerminate(true) } })
    }

    /** Testable without constructing or loading the native runtime. */
    @Synchronized
    internal fun register(callback: (() -> Unit)?) {
        termination = callback
        if (cancelled) terminate()
    }

    @Synchronized
    fun cancel() {
        if (cancelled) return
        cancelled = true
        terminate()
    }

    private fun terminate() {
        // Coroutine cancellation still works at the next checkpoint if native termination throws.
        runCatching { termination?.invoke() }
    }
}
