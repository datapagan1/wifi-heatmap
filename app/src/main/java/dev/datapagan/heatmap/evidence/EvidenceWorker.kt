package dev.datapagan.heatmap.evidence

import java.util.concurrent.Executors
import java.util.concurrent.Future

/** At most one depth image in flight. No queue of stale images can accumulate. */
internal class EvidenceWorker {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var pending: Future<*>? = null
    private var released = false

    val busy: Boolean
        get() = pending?.isDone == false

    @Synchronized
    fun offer(task: () -> Unit): Boolean {
        if (released || busy) return false
        pending = worker.submit(task)
        return true
    }

    /** The caller must stop offering images first. Wait only off the UI/GL threads. */
    fun awaitIdle() {
        pending?.get()
    }

    @Synchronized
    fun release() {
        released = true
        worker.shutdown()
    }
}
