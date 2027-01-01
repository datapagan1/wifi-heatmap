package dev.datapagan.heatmap.trial

import ai.onnxruntime.OrtSession
import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

private const val SHORT = 8
private const val THREADS = 4
private const val PADDING = 48
private const val MILLIS = 1000f

/** One screen: choose the two network files, run them on the bundled home, copy the result. */
class TrialActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var choose: Button
    private lateinit var start: List<Button>
    private lateinit var cancel: Button
    private lateinit var splat: Button
    private lateinit var pair: Button
    private lateinit var cameras: Button
    private lateinit var tape: Button
    private lateinit var gaps: Button
    @Volatile private var cancelled = false
    private var runs = 0
    private var stop: OrtSession.RunOptions? = null
    // Only the first part chosen last is kept, under its SHA-256.
    private val first
        get() = FIRST.keys.map { File(filesDir, "$it.onnx") }.singleOrNull { it.exists() }

    private val second by lazy { File(filesDir, "second.onnx") }

    // Written before each step. Still there on the next start if Android ended the app.
    private val progress by lazy { TrialProgress(File(filesDir, "progress.txt")) }

    // Every measurement and how it ended, for good.
    private val results by lazy { File(filesDir, "results.txt") }
    private val finished
        get() = if (results.exists()) results.readText() else ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(PADDING, PADDING, PADDING, PADDING)
        text = TextView(this)
        text.setTextIsSelectable(true)
        fun button(label: String, action: () -> Unit) =
            Button(this).apply {
                this.text = label
                setOnClickListener { action() }
                column.addView(this)
            }
        val request =
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        choose =
            button("Choose the two network files") {
                @Suppress("DEPRECATION") startActivityForResult(request, 1)
            }
        start = COUNTS.map {
            val note =
                when (it) {
                    COUNTS.first() -> ". Start here"
                    COUNTS[1] -> ""
                    else -> ". May close the app"
                }
            button("Run $it pictures$note") { startRun(it) }
        }
        cancel = button("Cancel", ::cancelWork)
        button("Copy result") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Depth trial", text.text))
        }
        splat =
            button("Gaussian splat trial") {
                startActivity(Intent(this, SplatActivity::class.java))
            }
        pair =
            button("Two lenses together") {
                startActivity(Intent(this, PairActivity::class.java))
            }
        tape = button("Taped depth") { startActivity(Intent(this, TapeActivity::class.java)) }
        gaps = button("Depth gaps") { startActivity(Intent(this, DepthGapActivity::class.java)) }
        cameras =
            button("Check the cameras") {
                // Shown, but not kept with the depth results.
                busy("") {
                    getSystemService(CameraManager::class.java)?.report() ?: "No camera service"
                }
            }
        column.addView(text)
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                addView(column)
            }
        )
        text.text =
            finished +
                (progress.previous()?.let { previousTrialReport(this, it) }
                    ?: "This runs a depth network on a bundled, made-up home. Nothing is sent.")
        ready(true)
    }

    private fun ready(yes: Boolean) {
        choose.isEnabled = yes
        start.forEach { it.isEnabled = yes && first != null && second.exists() }
        cancel.isEnabled = !yes
        // Two trials at once would measure each other.
        splat.isEnabled = yes
        pair.isEnabled = yes
        cameras.isEnabled = yes
        tape.isEnabled = yes
        gaps.isEnabled = yes
        val awake = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (yes) window.clearFlags(awake) else window.addFlags(awake)
    }

    private fun say(line: String) = runOnUiThread { text.append("\n$line") }

    /** Runs [task] in the background with the screen on. Its text, or what went wrong, is shown. */
    private fun busy(title: String, task: () -> String) {
        cancelled = false
        // What is known about a run that Android ended goes to the results before its marker goes.
        progress.previous()?.let {
            if (it.run?.pid != Process.myPid()) {
                results.appendText(previousTrialReport(this, it) + "\n\n")
                progress.clear()
            }
        }
        text.text = "$finished$title"
        ready(false)
        thread {
            // Any failure is the result of this measurement, including too little memory.
            @Suppress("TooGenericExceptionCaught")
            val result =
                try {
                    task()
                } catch (e: Throwable) {
                    if (cancelled) "Cancelled" else "Failed: $e"
                }
            // Only a run leaves a marker.
            if (progress.previous() != null) results.appendText("$result\n\n")
            progress.clear()
            say(result)
            runOnUiThread { ready(true) }
        }
    }

    private fun cancelWork() {
        cancelled = true
        synchronized(this) { stop?.setTerminate(true) }
    }

    override fun onStop() {
        super.onStop()
        cancelWork()
    }

    @Deprecated("The replacement needs a library this app does not otherwise use")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val clip = data?.clipData
        val files =
            if (clip != null) List(clip.itemCount) { clip.getItemAt(it).uri }
            else listOfNotNull(data?.data)
        if (resultCode != RESULT_OK || files.isEmpty()) return
        if (files.size > 2) text.text = "${finished}Choose only the two network files"
        else busy("Copying and checking") { files.joinToString("\n", transform = ::keep) }
    }

    /** Keeps a chosen file only if it is one of the two expected ones. */
    private fun keep(uri: Uri): String {
        val temporary = File(filesDir, "copy")
        try {
            val source = contentResolver.openInputStream(uri) ?: throw IOException("No access")
            val sha = source.use {
                copyWithSha(it, temporary, LARGEST_FILE) {
                    if (cancelled) throw CancellationException()
                }
            }
            val form = FIRST[sha]
            if (form == null && sha != SECOND_SHA)
                return "Not one of the network files: ${uri.lastPathSegment}"
            val target = if (form == null) second else File(filesDir, "$sha.onnx")
            // The old form goes first, so that there are never two to choose from.
            if (form != null)
                (FIRST.keys - sha)
                    .map { File(filesDir, "$it.onnx") }
                    .forEach { check(it.delete() || !it.exists()) { "Could not replace the file" } }
            check(temporary.renameTo(target)) { "Could not keep the file" }
            return if (form == null) "The second part is right"
            else "The first part is right: $form"
        } finally {
            temporary.delete()
        }
    }

    private fun startRun(count: Int) =
        busy("") {
            // Kept in a file at once, so that it is still there if Android ends the app.
            fun keep(line: String) {
                results.appendText("$line\n")
                say(line)
            }
            runs++
            val run = TrialRun(Process.myPid(), System.currentTimeMillis())
            val network = checkNotNull(first)
            val sha = network.nameWithoutExtension
            val title = "$count pictures, ${FIRST[sha]}"
            progress.record(run, "$title: Starting")
            keep(
                "$count pictures on ${Build.MANUFACTURER} ${Build.MODEL}, " +
                    "Android ${Build.VERSION.RELEASE}"
            )
            keep("Run $runs on this screen, process ${run.pid}")
            keep("First part: ${FIRST[sha]}, ${sha.take(SHORT)}. Second: ${SECOND_SHA.take(SHORT)}")
            check(network.sha256() == sha && second.sha256() == SECOND_SHA) {
                "A network file changed. Choose both again"
            }
            val power = getSystemService(PowerManager::class.java)
            // The first use of the runtime loads it, which belongs to the measurement.
            keep("Processor only, $THREADS threads. Heat level at the start: ${power.heat}")
            keep(getSystemService(ActivityManager::class.java).freeMemory())
            val meter = Meter(power)
            try {
                keep(measure(count, network) { progress.record(run, "$title: $it") })
            } finally {
                keep(meter.stop())
            }
            "Finished"
        }

    private fun measure(count: Int, network: File, record: (String) -> Unit): String {
        val begin = SystemClock.elapsedRealtime()
        fun timed(line: String) =
            "%.1f s: %s".format((SystemClock.elapsedRealtime() - begin) / MILLIS, line)
        fun step(name: String) {
            if (cancelled) throw CancellationException()
            record(name)
            say(timed(name))
        }
        OrtSession.RunOptions().use { options ->
            synchronized(this) { stop = options }
            try {
                step("Preparing")
                val scene = assets.scene(count)
                val found = depth(network to second, scene, THREADS, options, ::step)
                return timed(scene.compare(found).toString())
            } finally {
                synchronized(this) { stop = null }
            }
        }
    }
}
