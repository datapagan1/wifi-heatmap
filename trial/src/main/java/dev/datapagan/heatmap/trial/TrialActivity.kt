package dev.datapagan.heatmap.trial

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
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

private const val THREADS = 4
private const val PADDING = 48
private const val MILLIS = 1000f

/** One screen: choose the two network files, run them on the bundled home, copy the result. */
class TrialActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var choose: Button
    private lateinit var start: Button
    private lateinit var cancel: Button
    @Volatile private var cancelled = false
    private var runs = 0
    private var stop: OrtSession.RunOptions? = null
    private val first by lazy { File(filesDir, "first.onnx") }
    private val second by lazy { File(filesDir, "second.onnx") }

    // Written before each step. Still there on the next start if Android ended the app.
    private val progress by lazy { File(filesDir, "progress.txt") }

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
        choose = button("Choose the two network files", ::chooseFiles)
        start = button("Start", ::startRun)
        cancel = button("Cancel", ::cancelWork)
        button("Copy result") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Depth trial", text.text))
        }
        column.addView(text)
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                addView(column)
            }
        )
        text.text =
            if (progress.exists())
                "The app was ended during the last run. Too little memory is likely, not certain. " +
                    "It was at:\n" +
                    progress.readText()
            else "This runs a depth network on a bundled, made-up home. Nothing is sent."
        progress.delete()
        idle()
    }

    private fun idle() {
        choose.isEnabled = true
        start.isEnabled = first.exists() && second.exists()
        cancel.isEnabled = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun say(line: String) = runOnUiThread { text.append("\n$line") }

    /** Runs [task] in the background with the screen on. Its text, or what went wrong, is shown. */
    private fun busy(title: String, task: () -> String) {
        cancelled = false
        text.text = title
        choose.isEnabled = false
        start.isEnabled = false
        cancel.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            // Any failure is the result of this measurement, including too little memory.
            @Suppress("TooGenericExceptionCaught")
            val result =
                try {
                    task()
                } catch (e: Throwable) {
                    if (cancelled) "Cancelled" else "Failed: $e"
                }
            progress.delete()
            say(result)
            runOnUiThread(::idle)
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

    private fun chooseFiles() {
        val request =
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION") startActivityForResult(request, 1)
    }

    @Deprecated("The replacement needs a library this app does not otherwise use")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val clip = data?.clipData
        val files =
            if (clip != null) List(clip.itemCount) { clip.getItemAt(it).uri }
            else listOfNotNull(data?.data)
        if (resultCode != RESULT_OK || files.isEmpty()) return
        if (files.size > 2) text.text = "Choose only the two network files"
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
            val target =
                when (sha) {
                    FIRST_SHA -> first
                    SECOND_SHA -> second
                    else -> return "Not one of the two network files: ${uri.lastPathSegment}"
                }
            check(temporary.renameTo(target)) { "Could not keep the file" }
            return "The ${target.nameWithoutExtension} part is right"
        } finally {
            temporary.delete()
        }
    }

    private fun startRun() =
        busy("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}") {
            runs++
            say("Run $runs on this screen, process ${Process.myPid()}")
            val power = getSystemService(PowerManager::class.java)
            say("Heat level at the start: ${power.heat}")
            val begin = SystemClock.elapsedRealtime()
            fun step(name: String) {
                if (cancelled) throw CancellationException()
                progress.writeText(name)
                say("%.1f s: %s".format((SystemClock.elapsedRealtime() - begin) / MILLIS, name))
            }
            step("Preparing the pictures")
            val meter = Meter(power)
            try {
                // The first use of the runtime loads it, which belongs to the measurement.
                val runtime = OrtEnvironment.getEnvironment().version
                say("Runtime $runtime, processor only, $THREADS threads")
                OrtSession.RunOptions().use { options ->
                    synchronized(this) { stop = options }
                    try {
                        val scene = assets.scene()
                        val found = depth(first to second, scene, THREADS, options, ::step)
                        step("Comparing with the computer")
                        val result = scene.compare(found).toString()
                        step("Finished")
                        result
                    } finally {
                        synchronized(this) { stop = null }
                    }
                }
            } finally {
                say(meter.stop())
            }
        }
}
