package dev.datapagan.heatmap.walk

import android.content.Context
import com.google.ar.core.ArCoreApk
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal enum class WalkSupport {
    Checking,
    Supported,
    Unsupported,
    Unknown,
}

// What this process has already learned, for bug reports. Reading it never starts a check.
@Volatile internal var knownWalkSupport: WalkSupport? = null

@Volatile internal var knownDepthSupport: Boolean? = null

// An explicit choice always wins, even if a capability result arrives late.
internal fun surveyStartMode(support: WalkSupport, chosen: String?) =
    chosen
        ?: when (support) {
            WalkSupport.Checking -> null
            WalkSupport.Supported -> "Walk & Scan"
            WalkSupport.Unsupported,
            WalkSupport.Unknown -> "Draw"
        }

private const val WALK_SUPPORT_TIMEOUT_MS = 3000L

internal suspend fun checkWalkSupport(app: Context): WalkSupport =
    withTimeoutOrNull(WALK_SUPPORT_TIMEOUT_MS) {
        suspendCancellableCoroutine<WalkSupport> { continuation ->
            try {
                ArCoreApk.getInstance().checkAvailabilityAsync(app.applicationContext) { available
                    ->
                    val result =
                        when {
                            available.isSupported -> WalkSupport.Supported
                            available.isUnsupported -> WalkSupport.Unsupported
                            else -> WalkSupport.Unknown
                        }
                    knownWalkSupport = result
                    if (continuation.isActive) continuation.resume(result)
                }
            } catch (_: RuntimeException) {
                if (continuation.isActive) continuation.resume(WalkSupport.Unknown)
            }
        }
    } ?: WalkSupport.Unknown
