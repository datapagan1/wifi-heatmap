package dev.datapagan.heatmap

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle

// The test runner launches its EmptyActivity in the test APK's separate process. API 37's
// emulator mapper aborts system_server on real task-preview readback during its teardown.
class SnapshotSafeTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT < 37) return
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (Build.VERSION.SDK_INT >= 37) activity.setRecentsScreenshotEnabled(false)
                }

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
