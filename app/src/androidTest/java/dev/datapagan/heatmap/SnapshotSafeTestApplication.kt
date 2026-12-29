package dev.datapagan.heatmap

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager

// The test runner launches its EmptyActivity in the test APK's separate process. API 37's
// emulator mapper aborts system_server on real task-preview readback during its teardown.
class SnapshotSafeTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT < 37) return
        Log.i("SnapshotSafeTests", "Installing API 37 task-preview guard in test application")
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                private fun protectPreview(activity: Activity) {
                    if (Build.VERSION.SDK_INT >= 37) {
                        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        activity.setRecentsScreenshotEnabled(false)
                        Log.i(
                            "SnapshotSafeTests",
                            "Preview disabled for ${activity.javaClass.simpleName}",
                        )
                    }
                }

                override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) =
                    protectPreview(activity)

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                    protectPreview(activity)

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityResumed(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) =
                    Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        )
    }
}
