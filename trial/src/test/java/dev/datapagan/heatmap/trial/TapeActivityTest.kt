package dev.datapagan.heatmap.trial

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TapeActivityTest {
    private fun View.all(): List<View> =
        listOf(this) +
            (this as? ViewGroup)
                ?.let { group -> (0 until group.childCount).map { group.getChildAt(it) } }
                .orEmpty()
                .flatMap { it.all() }

    @Test
    fun `without ARCore the screen says so and cannot start`() {
        val screen = Robolectric.buildActivity(TapeActivity::class.java).setup()
        ShadowLooper.idleMainLooper()
        val views = screen.get().window.decorView.all()
        assertTrue(
            views.filterIsInstance<TextView>().any {
                it.text == "Google Play Services for AR is missing or too old on this phone"
            }
        )
        assertFalse(views.filterIsInstance<Button>().single { it.text == "Start" }.isEnabled)
        screen.pause().stop().destroy()
    }
}
