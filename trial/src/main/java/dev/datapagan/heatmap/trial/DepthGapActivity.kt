package dev.datapagan.heatmap.trial

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.ar.core.ArCoreApk

private const val GAP_PADDING = 24
private const val GAP_RECHECK_MS = 200L

/** One fresh session per run; deliberately no link to maps, surveys or recorded images. */
class DepthGapActivity : Activity() {
    private lateinit var control: Button
    private lateinit var restart: Button
    private lateinit var stop: Button
    private lateinit var status: TextView
    private lateinit var result: TextView
    private var camera: TapeCamera? = null
    private var current: DepthGapRun? = null
    private var finished = false
    private var resumed = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                fitsSystemWindows = true
            }
        val preview = LinearLayout(this)
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        val controls =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(GAP_PADDING, GAP_PADDING, GAP_PADDING, GAP_PADDING)
            }
        status = TextView(this)
        controls.addView(status)
        fun button(label: String, click: () -> Unit) =
            Button(this).apply {
                text = label
                setOnClickListener { click() }
                controls.addView(this)
            }
        control = button("Control (no restart)") { begin(false) }
        restart = button("Experimental restart") { begin(true) }
        stop = button("Stop and show report") { finishRun() }
        button("Copy result") {
            getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("Depth gaps", result.text))
        }
        result =
            TextView(this).apply {
                setTextIsSelectable(true)
                text =
                    "One normal walk, then stop. Repeat the same route in a fresh trial for the other mode. " +
                        "Experimental mode may toggle depth once; " +
                        "no survey, images or coordinates are saved or sent. " +
                        "Uses Google Play Services for AR, governed by Google's Privacy Policy."
            }
        controls.addView(result)
        root.addView(
            ScrollView(this).apply { addView(controls) },
            LinearLayout.LayoutParams(-1, 0, 1f),
        )
        setContentView(root)
        controlsEnabled(false)
        val version = runCatching {
            packageManager.getPackageInfo("com.google.ar.core", 0).versionName
        }
            .getOrNull()
        if (version == null)
            status.text = "Google Play Services for AR is missing or too old on this phone"
        else check(preview)
    }

    private fun check(preview: LinearLayout) {
        val found = runCatching { ArCoreApk.getInstance().checkAvailability(this) }.getOrNull()
        if (found?.isTransient == true) {
            handler.postDelayed({ check(preview) }, GAP_RECHECK_MS)
            return
        }
        if (found != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
            status.text = "Google Play Services for AR is missing or too old on this phone"
            return
        }
        val view = TapeCamera(this, AimView(this), { _, _ -> }, status::setText)
        camera = view
        preview.addView(view, LinearLayout.LayoutParams(-1, -1))
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 0)
        else if (resumed) startCamera()
    }

    private fun controlsEnabled(ready: Boolean) {
        control.isEnabled = ready
        restart.isEnabled = ready
        stop.isEnabled = current != null
    }

    private fun startCamera() {
        if (finished) return
        camera?.start()
        controlsEnabled(camera?.running == true && current == null)
    }

    private fun begin(experimental: Boolean) {
        val view = camera?.takeIf { it.running } ?: return
        if (current != null || finished) return
        val run = DepthGapRun(experimental)
        current = run
        view.queueEvent { view.gapRun = run }
        result.text = "Walk normally. Stop to show the report."
        controlsEnabled(false)
    }

    /** Stop drains GL before reading its aggregate; another run needs a fresh session. */
    private fun finishRun() {
        val run = current ?: return
        current = null
        finished = true
        camera?.stop()
        camera?.gapRun = null
        val version = runCatching {
            packageManager.getPackageInfo("com.google.ar.core", 0).versionName
        }
            .getOrNull()
        val trial = packageManager.getPackageInfo(packageName, 0).versionName
        result.text =
            run.report(
                "Depth gaps · ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · " +
                    "trial $trial · ARCore ${version ?: "-"}"
            ) + "\nReturn to the main trial screen and reopen Depth gaps for the other run."
        controlsEnabled(false)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        results: IntArray,
    ) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED && resumed) startCamera()
        else status.text = "Camera permission refused. Nothing was measured."
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
    }

    override fun onPause() {
        resumed = false
        if (current != null) finishRun() else camera?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        camera?.release()
        super.onDestroy()
    }
}
