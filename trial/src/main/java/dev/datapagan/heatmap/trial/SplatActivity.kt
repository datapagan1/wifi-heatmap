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
import android.provider.DocumentsContract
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
internal const val SAVE = 2
private const val PADDING = 48
private const val SECOND = 1000L
private const val LETTERS = 8
private const val MILLIS = 1000f
private const val MEGA = 1_000_000
private const val MAX_SPLATS = 60_000
@Suppress("MagicNumber") private val STEPS = listOf(100, 500)

/** Trains a Gaussian splat of the bundled home, in a process of its own. */
class SplatActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var choose: Button
    private lateinit var start: List<Button>
    private lateinit var save: Button
    /** Only read and written on the main thread. */
    private var training = false

    private val library by lazy { File(filesDir, "brush.so") }
    private val copy by lazy { File(filesDir, "brush.copy") }
    private val folder by lazy { File(filesDir, "splat") }
    private val log by lazy { File(folder, "log.txt") }
    private val splat by lazy { File(filesDir, "splat.ply") }
    /** Holds the library that finished the short run. */
    private val short by lazy { File(filesDir, "splat-short.txt") }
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
        if (!Splat.working.get()) {
            copy.delete()
            progress.previous()?.let {
                if (log.exists()) results.appendText(log.readText().trim() + "\n")
                results.appendText(previousTrialReport(this, it) + "\n\n")
                progress.clear()
            }
            folder.deleteRecursively()
        }
        text.text =
            if (results.exists()) results.readText()
            else
                "This trains a 3D view of a bundled, made-up home. Leaving this screen ends the run.\n"
        ready()
    }

    /** Looks again until the work of this process is over, also that of an earlier screen. */
    private fun ready() {
        val yes = !Splat.working.get()
        if (!yes) text.postDelayed(::ready, SECOND)
        choose.isEnabled = yes
        val can = yes && !Splat.used && library.exists()
        start.forEachIndexed { i, button ->
            button.isEnabled = can && (i == 0 || short.exists() && short.readText() == SPLAT_SHA)
        }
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
        if (!Splat.working.compareAndSet(false, true)) return
        ready()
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
            // Work begins and ends on the main thread, so that no button sees half of it.
            runOnUiThread {
                Splat.working.set(false)
                training = false
                ready()
                if (Splat.used) say("For another run, go back and open this screen again")
            }
        }
    }

    private fun train(steps: Int) {
        if (Splat.working.get()) return ready()
        training = true
        busy(::keep) {
            val run = TrialRun(Process.myPid(), System.currentTimeMillis())
            fun record(stage: String) = progress.record(run, "Splat, $steps steps: $stage")
            record("Starting")
            keep("Splat, $steps steps on ${Build.MANUFACTURER} ${Build.MODEL}")
            keep("Android ${Build.VERSION.RELEASE}, process ${run.pid}")
            val page = Os.sysconf(OsConstants._SC_PAGESIZE)
            keep("Library ${SPLAT_SHA.take(LETTERS)}, page size $page")
            val power = getSystemService(PowerManager::class.java)
            keep("Heat level at the start: ${power.heat}")
            keep(getSystemService(ActivityManager::class.java).freeMemory())
            keep("Free storage: ${filesDir.usableSpace / MEGA} MB")
            val meter = Meter(power)
            try {
                timed("Preparing and loading", ::keep) {
                    folder.deleteRecursively()
                    assets.writeDataset(File(folder, "dataset"))
                    record("Loading the library")
                    Splat.load(library, folder)
                }
                measure(steps, ::record)
            } finally {
                if (log.exists()) keep(log.readText().trim().withoutTrust())
                keep(meter.stop())
            }
            promote(steps)
        }
    }

    private fun measure(steps: Int, record: (String) -> Unit) {
        val clock = thread {
            var last = -1
            try {
                while (true) {
                    val step = Splat.step()
                    if (step != last) {
                        record("Step $step")
                        say("Step $step of $steps")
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
                timed("Training with set-up, score and export", ::keep) {
                    Splat.train(steps, MAX_SPLATS)
                }
            } finally {
                clock.interrupt()
                clock.join()
            }
        check(code == 0 && Splat.step() == steps) { "Stopped at step ${Splat.step()}, code $code" }
    }

    /** Only now does the new splat take the place of the last one. */
    private fun promote(steps: Int): String {
        val found = File(folder, "out").listFiles { it.extension == "ply" }.orEmpty().singleOrNull()
        check(found != null && found.length() > 0 && found.renameTo(splat)) { "No splat" }
        folder.deleteRecursively()
        if (steps == STEPS.first()) short.writeText(SPLAT_SHA)
        return "Finished. This splat can be saved"
    }

    /**
     * Brush cannot stop, so the process does, and the next start tells how far it came. A copy goes
     * on. After a run, the next one needs a new process.
     */
    override fun onStop() {
        super.onStop()
        if (training) results.appendText("Ended by leaving the screen\n")
        val over = isFinishing && Splat.used && !Splat.working.get()
        if (training || over) Process.killProcess(Process.myPid())
    }

    @Deprecated("The replacement needs a library this app does not otherwise use")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        // Work only starts on the main thread, so this cannot change before busy.
        if (Splat.working.get()) {
            say("Still copying. Try again")
            // The picker has already made an empty file.
            if (requestCode == SAVE) say(discard(uri))
            return
        }
        busy(::say) {
            if (requestCode == SAVE) export(splat, uri)
            else
                (contentResolver.openInputStream(uri) ?: throw IOException("No access")).use {
                    Splat.keep(it, copy, library)
                }
        }
    }
}

private fun Activity.export(splat: File, uri: Uri): String = runCatching {
    val target = contentResolver.openOutputStream(uri) ?: throw IOException("No access")
    target.use { to -> splat.inputStream().use { it.copyTo(to) } }
    "Saved"
}
    .getOrElse { "Failed: $it\n${discard(uri)}" }

/** Half a file is worse than none. */
private fun Activity.discard(uri: Uri): String {
    val gone = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    return if (gone.getOrDefault(false)) "Nothing was saved"
    else "An incomplete file is left where you chose to save. Please delete it"
}

private fun <T> timed(name: String, show: (String) -> Unit, task: () -> T): T {
    val begin = SystemClock.elapsedRealtime()
    try {
        return task()
    } finally {
        show("$name: %.1f s".format((SystemClock.elapsedRealtime() - begin) / MILLIS))
    }
}
