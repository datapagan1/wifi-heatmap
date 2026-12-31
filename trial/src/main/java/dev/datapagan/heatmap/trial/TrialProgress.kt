package dev.datapagan.heatmap.trial

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.AtomicFile
import java.io.File
import java.io.IOException

private const val VERSION = "trial-progress-v1"
private const val EXIT_HISTORY_LIMIT = 8
private const val MARKER_FIELDS = 4

internal data class TrialRun(val pid: Int, val startedMs: Long)

internal data class TrialStage(val run: TrialRun?, val recordedMs: Long?, val stage: String) {
    fun encode(): String =
        listOf(VERSION, checkNotNull(run).pid, run.startedMs, checkNotNull(recordedMs), stage)
            .joinToString("\n")

    companion object {
        fun decode(text: String): TrialStage {
            if (!text.startsWith("$VERSION\n")) return TrialStage(null, null, text)
            val fields = text.removePrefix("$VERSION\n").split('\n', limit = MARKER_FIELDS)
            return if (fields.size != MARKER_FIELDS) TrialStage(null, null, "Unknown")
            else {
                val (pidText, startedText, recordedText) = fields
                val stage = fields.last()
                val pid = pidText.toIntOrNull()?.takeIf { it > 0 }
                val started = startedText.toLongOrNull()?.takeIf { it > 0 }
                val recorded = recordedText.toLongOrNull()
                val run =
                    if (pid != null && started != null && recorded != null)
                        TrialRun(pid, started).takeIf { recorded >= started }
                    else null
                TrialStage(run, recorded, stage)
            }
        }
    }
}

/** Only an app-private, synthetic trial stage and process identity; no logs or survey data. */
internal class TrialProgress(file: File) {
    private val marker = AtomicFile(file)

    fun record(run: TrialRun, stage: String) {
        val bytes = TrialStage(run, System.currentTimeMillis(), stage).encode().toByteArray()
        val out = marker.startWrite()
        try {
            out.write(bytes)
            marker.finishWrite(out)
        } catch (e: IOException) {
            marker.failWrite(out)
            throw e
        }
    }

    fun clear() = marker.delete()

    fun previous(): TrialStage? =
        try {
            TrialStage.decode(marker.readFully().decodeToString())
        } catch (_: IOException) {
            null
        }
}

internal fun previousTrialReport(context: Context, previous: TrialStage): String {
    val result = "The previous trial did not record completion.\nLast stage:\n${previous.stage}"
    val run = previous.run
    val exit =
        when {
            run == null -> "No matching process ID/time was saved."
            run.pid == Process.myPid() -> "Same process; no process death established."
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                "Android 11 or later is required for exit-reason history."
            else ->
                "Previous process ${run.pid}\n" +
                    exitReport(context, run, checkNotNull(previous.recordedMs))
        }
    return "$result\n$exit"
}

@TargetApi(Build.VERSION_CODES.R)
private fun exitReport(context: Context, run: TrialRun, stageMs: Long): String {
    val now = System.currentTimeMillis()
    val matching =
        runCatching {
            context
                .getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, run.pid, EXIT_HISTORY_LIMIT)
                .filter {
                    it.pid == run.pid &&
                        it.processName.substringBefore(':') == context.packageName &&
                        it.timestamp in stageMs..now
                }
        }
            .getOrNull() ?: return "Android exit history is unavailable."
    return matching.singleOrNull()?.let(::describeExit) ?: "No unique matching Android exit record."
}

@TargetApi(Build.VERSION_CODES.R)
private fun describeExit(exit: ApplicationExitInfo): String {
    val reason =
        when (exit.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "Low memory"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
            ApplicationExitInfo.REASON_CRASH -> "Java crash"
            ApplicationExitInfo.REASON_ANR -> "App not responding"
            ApplicationExitInfo.REASON_SIGNALED -> "Process signaled (not necessarily low memory)"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "User/system requested exit"
            ApplicationExitInfo.REASON_EXIT_SELF -> "Process exited itself"
            else -> "Other or unknown"
        }
    fun sample(kib: Long) = if (kib > 0) "$kib KiB" else "unavailable"
    return "Android exit: $reason (reason ${exit.reason}, status ${exit.status})\n" +
        "Last Android sample: PSS ${sample(exit.pss)}, RSS ${sample(exit.rss)} (not peak)"
}
