package dev.datapagan.heatmap.trial

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

private const val CHOOSE = 1
private const val SAVE = 2
private const val PADDING = 48
private const val SECOND = 1000L
private const val SHORT = 8
private const val MEGA = 1_000_000
private const val MAX_SPLATS = 60_000
@Suppress("MagicNumber") private val STEPS = listOf(100, 500)

/** Trains a Gaussian splat of the bundled home, in a process of its own. */
class SplatActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var choose: Button
    private lateinit var start: List<Button>
    private lateinit var save: Button
    @Volatile private var running = false

    private val library by lazy { File(filesDir, "brush.so") }
    private val folder by lazy { File(filesDir, "splat") }
    private val log by lazy { File(folder, "log.txt") }
    private val splat by lazy { File(filesDir, "splat.ply") }
    private val progress by lazy { TrialProgress(File(filesDir, "splat-progress.txt")) }
    private val results by lazy { File(filesDir, "splat-results.txt") }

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
        fun document(action: String) = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
        choose =
            button("Choose the Brush library") {
                val request = document(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                @Suppress("DEPRECATION") startActivityForResult(request, CHOOSE)
            }
        start = STEPS.map {
            val note = if (it == STEPS.first()) "Start here" else "Only if the short one finished"
            button("Train $it steps. $note") { train(it) }
        }
        button("Copy result") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Splat trial", text.text))
        }
        save =
            button("Save the splat") {
                val request =
                    document(Intent.ACTION_CREATE_DOCUMENT)
                        .setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_TITLE, "splat.ply")
                @Suppress("DEPRECATION") startActivityForResult(request, SAVE)
            }
        column.addView(text)
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                addView(column)
            }
        )
        // Leftovers of a run or copy that ended with the process. What is known goes to the
        // results.
        cacheDir.listFiles()?.forEach { it.delete() }
        progress.previous()?.let {
            if (log.exists()) results.appendText(log.readText().trim() + "\n")
            results.appendText(previousTrialReport(this, it) + "\n\n")
            progress.clear()
        }
        folder.deleteRecursively()
        text.text =
            if (results.exists()) results.readText()
            else
                "This trains a 3D view of a bundled, made-up home. Leaving this screen ends the run."
        ready(true)
    }

    private fun ready(yes: Boolean) {
        running = !yes
        choose.isEnabled = yes
        start.forEach { it.isEnabled = yes && library.exists() }
        save.isEnabled = yes && splat.exists()
        val awake = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (yes) window.clearFlags(awake) else window.addFlags(awake)
    }

    private fun say(line: String) = runOnUiThread { text.append("$line\n") }

    /** Kept in a file at once, so that it is still there if the process ends. */
    private fun keep(line: String) {
        results.appendText("$line\n")
        say(line)
    }

    private fun busy(show: (String) -> Unit, task: () -> String) {
        ready(false)
        thread {
            // Any failure is a result of this measurement.
            @Suppress("TooGenericExceptionCaught")
            val result =
                try {
                    task()
                } catch (e: Throwable) {
                    "Failed: $e"
                }
            show("$result\n")
            progress.clear()
            runOnUiThread { ready(true) }
        }
    }

    private fun train(steps: Int) =
        busy(::keep) {
            val run = TrialRun(Process.myPid(), System.currentTimeMillis())
            fun record(stage: String) = progress.record(run, "Splat, $steps steps: $stage")
            record("Starting")
            keep("Splat, $steps steps on ${Build.MANUFACTURER} ${Build.MODEL}")
            keep("Android ${Build.VERSION.RELEASE}, process ${run.pid}")
            keep(
                "Library ${SPLAT_SHA.take(SHORT)}, page size ${Os.sysconf(OsConstants._SC_PAGESIZE)}"
            )
            splat.delete()
            folder.deleteRecursively()
            assets.writeDataset(File(folder, "dataset"))
            val power = getSystemService(PowerManager::class.java)
            keep("Heat level at the start: ${power.heat}")
            keep(getSystemService(ActivityManager::class.java).freeMemory())
            keep("Free storage: ${filesDir.usableSpace / MEGA} MB")
            val meter = Meter(power)
            try {
                record("Loading the library")
                Splat.load(library, folder)
                measure(steps, ::record)
            } finally {
                if (log.exists()) keep(log.readText().trim())
                keep(meter.stop())
                folder.deleteRecursively()
            }
            "Finished"
        }

    private fun measure(steps: Int, record: (String) -> Unit) {
        val begin = SystemClock.elapsedRealtime()
        val clock = thread {
            var last = -1
            try {
                while (true) {
                    val step = Splat.step()
                    if (step != last) {
                        record("Step $step")
                        val seconds = (SystemClock.elapsedRealtime() - begin) / SECOND
                        say("$seconds s: step $step of $steps")
                    }
                    last = step
                    Thread.sleep(SECOND)
                }
            } catch (_: InterruptedException) {
                // The run is over.
            }
        }
        val code =
            try {
                Splat.train(steps, MAX_SPLATS)
            } finally {
                clock.interrupt()
                clock.join()
            }
        val seconds = (SystemClock.elapsedRealtime() - begin) / SECOND
        keep("$seconds s for ${Splat.step()} of $steps steps")
        val found = File(folder, "out").listFiles { it.extension == "ply" }.orEmpty()
        check(code == 0 && found.size == 1) { "No finished splat, code $code" }
        check(found.single().renameTo(splat)) { "Could not keep the splat" }
    }

    /** Brush cannot stop, so the process does. The next start tells how far it came. */
    override fun onStop() {
        super.onStop()
        if (!running) return
        if (progress.previous() != null) results.appendText("Ended by leaving the screen\n")
        Process.killProcess(Process.myPid())
    }

    @Deprecated("The replacement needs a library this app does not otherwise use")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        busy(::say) {
            if (requestCode == SAVE) export(uri)
            else
                (contentResolver.openInputStream(uri) ?: throw IOException("No access")).use {
                    Splat.keep(it, File.createTempFile("copy", null, cacheDir), library)
                }
        }
    }

    private fun export(uri: Uri): String {
        val target = contentResolver.openOutputStream(uri) ?: throw IOException("No access")
        target.use { to -> splat.inputStream().use { it.copyTo(to) } }
        return "Saved"
    }
}
