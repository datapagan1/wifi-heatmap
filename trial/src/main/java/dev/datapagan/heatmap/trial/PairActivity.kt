package dev.datapagan.heatmap.trial

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val PADDING = 48
private const val STEADY = 1
private const val LOOSE = 0

// One run at a time, also while an earlier screen is still closing the camera.
private val working = AtomicBoolean()

/** Measures whether two rear lenses stream together. No picture is kept. */
class PairActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var start: List<Button>
    private var run: PairRun? = null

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
        start =
            listOf(
                button("Measure, stabiliser on") { ask(STEADY) },
                button("Measure, stabiliser off") { ask(LOOSE) },
            )
        button("Copy result") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Two lenses", text.text))
        }
        column.addView(text)
        setContentView(
            ScrollView(this).apply {
                fitsSystemWindows = true
                addView(column)
            }
        )
        text.text =
            "This uses the camera for $PAIR_SECONDS seconds to see whether two rear lenses " +
                "deliver pictures together, and how their times match. Only times and camera " +
                "settings are read. Pictures are not saved, shown or sent. Leaving this screen " +
                "ends the run.\n"
    }

    private fun ask(mode: Int) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            measure(mode)
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), mode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) measure(requestCode)
        else say("Camera permission refused. Nothing was measured.")
    }

    private fun say(line: String) = runOnUiThread { text.append("\n$line") }

    private fun ready(yes: Boolean) {
        start.forEach { it.isEnabled = yes }
        val awake = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (yes) window.clearFlags(awake) else window.addFlags(awake)
    }

    private fun measure(mode: Int) {
        if (!working.compareAndSet(false, true)) {
            say("The last run is still closing. Try again")
            return
        }
        ready(false)
        text.text =
            "Two lenses on ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        val cameras = getSystemService(CameraManager::class.java)
        val next = cameras?.let {
            PairRun(it, getSystemService(SensorManager::class.java), mode == STEADY, ::say)
        }
        run = next
        thread {
            // Any failure is the result of this measurement.
            @Suppress("TooGenericExceptionCaught")
            try {
                checkNotNull(next) { "No camera service" }.run()
                say("Finished")
            } catch (_: CancellationException) {
                say("Stopped early: left the screen")
            } catch (e: ExecutionException) {
                say("Failed: ${e.cause}")
            } catch (e: Throwable) {
                say("Failed: $e")
            } finally {
                working.set(false)
                runOnUiThread { ready(true) }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        run?.stop()
    }
}
