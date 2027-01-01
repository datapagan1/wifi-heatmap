package dev.datapagan.heatmap.trial

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.google.ar.core.ArCoreApk

private const val PADDING = 48
private const val BIG_PADDING = 96
private const val RECHECK_MS = 200L
private const val SHORTEST_CM = 20
private const val LONGEST_CM = 200
private const val FARTHEST_M = 3
private val SLIDE_CM = SHORTEST_CM..LONGEST_CM
private val DISTANCES_M = 1..FARTHEST_M

/** The widgets: the preview, and the controls below it or, in landscape, beside it. */
private class TapeViews(context: Context) {
    val root = LinearLayout(context)
    val preview = FrameLayout(context)
    val aim = AimView(context)
    private val column = LinearLayout(context)
    private val distance = RadioGroup(context)
    private val slide = EditText(context)
    val start: Button
    val step: Button
    val stop: Button
    val copy: Button
    val status = TextView(context)
    val text = TextView(context)

    init {
        preview.addView(aim)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(PADDING, PADDING, PADDING, PADDING)
        column.addView(status)
        distance.orientation = RadioGroup.HORIZONTAL
        for (metres in DISTANCES_M) distance.addView(
            RadioButton(context).apply {
                id = metres
                text = "$metres m"
            }
        )
        column.addView(distance)
        slide.hint = "Slide length in cm"
        slide.inputType = InputType.TYPE_CLASS_NUMBER
        column.addView(slide)
        fun button(label: String) =
            Button(context).apply {
                text = label
                column.addView(this)
            }
        start = button("Start")
        step = button("Press Start first")
        step.setPadding(PADDING, BIG_PADDING, PADDING, BIG_PADDING)
        stop = button("Stop")
        copy = button("Copy result")
        text.setTextIsSelectable(true)
        column.addView(text)
        root.fitsSystemWindows = true
        root.addView(preview)
        root.addView(ScrollView(context).apply { addView(column) })
        arrange(context.resources.configuration)
        running(false)
    }

    fun arrange(configuration: Configuration) {
        val wide = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        root.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        for (i in 0 until root.childCount) root.getChildAt(i).layoutParams =
            LinearLayout.LayoutParams(
                if (wide) 0 else MATCH_PARENT,
                if (wide) MATCH_PARENT else 0,
                1f,
            )
    }

    /** A new run from the fields, or null if they are not filled in. */
    fun newRun(): TapeRun? {
        val metres = distance.checkedRadioButtonId
        val cm = slide.text.toString().toIntOrNull()
        return if (metres in DISTANCES_M && cm != null && cm in SLIDE_CM) TapeRun(metres, cm)
        else null
    }

    fun running(yes: Boolean) {
        val fields: List<View> =
            listOf(start, slide) + DISTANCES_M.map { distance.findViewById(it) }
        fields.forEach { it.isEnabled = !yes }
        step.isEnabled = yes
        stop.isEnabled = yes
        if (!yes) step.text = "Press Start first"
    }

    /** [rests] marks are measured. */
    fun prompt(rests: Int) {
        val where =
            when {
                rests == 0 -> "Rest at LEFT mark"
                rests % 2 == 1 -> "Slide to RIGHT, rest"
                else -> "Slide to LEFT, rest"
            }
        step.text = "$where, then tap (${rests + 1} of $MARKS)"
        step.isEnabled = true
    }
}

/** Raw depth against a taped distance and AR travel against a taped length. Numbers only. */
class TapeActivity : Activity() {
    private lateinit var views: TapeViews
    private var camera: TapeCamera? = null
    private var run: TapeRun? = null
    private var resumed = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        views = TapeViews(this)
        setContentView(views.root)
        views.text.text =
            "Aim the circle at a flat, patterned wall or closed door at the taped distance. No " +
                "picture is saved or sent. This uses Google Play Services for AR (ARCore), " +
                "provided by Google and governed by the Google Privacy Policy."
        views.start.setOnClickListener {
            val next = views.newRun()
            val camera = camera
            if (camera == null || !camera.running) views.status.text = "The camera is not running"
            else if (next == null)
                views.status.text = "Choose a distance and a slide length from 20 to 200 cm"
            else {
                run = next
                camera.run = next
                views.text.text = ""
                views.running(true)
                views.prompt(0)
            }
        }
        views.step.setOnClickListener {
            val current = run ?: return@setOnClickListener
            views.step.isEnabled = false
            views.step.text = "Keep still..."
            camera?.queueEvent { current.tap() }
        }
        views.stop.setOnClickListener {
            views.step.isEnabled = false
            views.stop.isEnabled = false
            camera?.let {
                it.queueEvent {
                    it.run = null
                    handler.post(::finishRun)
                }
            }
        }
        views.copy.setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Taped depth", views.text.text))
        }
        check()
    }

    private fun arCoreVersion() = runCatching {
        packageManager.getPackageInfo("com.google.ar.core", 0).versionName
    }
        .getOrNull()

    private fun check() {
        // Without ARCore installed, checkAvailability would ask the Play Store about it.
        val found =
            arCoreVersion()?.let {
                runCatching { ArCoreApk.getInstance().checkAvailability(this) }.getOrNull()
            }
        if (found?.isTransient == true) handler.postDelayed(::check, RECHECK_MS)
        else if (found != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
            views.status.text = "Google Play Services for AR is missing or too old on this phone"
            views.start.isEnabled = false
        } else {
            val view =
                TapeCamera(
                    this,
                    views.aim,
                    { from, rests ->
                        if (from !== run) return@TapeCamera
                        if (from.done) finishRun() else views.prompt(rests)
                    },
                    views.status::setText,
                )
            camera = view
            views.preview.addView(view, 0)
            if (
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
            )
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 0)
            else if (resumed) view.start()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED)
            views.status.text = "Camera permission refused. Nothing was measured."
        else if (resumed) camera?.start()
    }

    /** Only once the camera's thread no longer feeds the run. */
    private fun finishRun() {
        val finished = run ?: return
        run = null
        camera?.run = null
        val trial = packageManager.getPackageInfo(packageName, 0).versionName
        views.text.text =
            finished.report(
                "Taped depth, ${Build.MANUFACTURER} ${Build.MODEL}, " +
                    "Android ${Build.VERSION.RELEASE}, trial $trial, ARCore ${arCoreVersion() ?: "-"}"
            )
        views.running(false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        views.arrange(newConfig)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            camera?.start()
    }

    override fun onPause() {
        resumed = false
        camera?.stop()
        finishRun()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        camera?.release()
        super.onDestroy()
    }
}
