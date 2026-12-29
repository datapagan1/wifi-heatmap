package dev.datapagan.heatmap

import android.app.Application
import org.robolectric.Shadows.shadowOf

// No Play install service exists in Robolectric. Reject binding instead of delivering a null
// binder.
internal fun disableTestArCoreService(app: Application) {
    shadowOf(app)
        .declareActionUnbindable("com.google.android.play.core.install.BIND_INSTALL_SERVICE")
}
