package dev.fz.cockpit.ui

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import dev.fz.cockpit.core.*
import dev.fz.cockpit.data.SqlRideStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SettingsScrollTest {
    private fun settle() = repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
    private fun root(v: View): RootForTest? = v as? RootForTest ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { root(g.getChildAt(it)) } }
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }

    /** Every switch must show its new state while the page stays where it was. */
    @Test fun aToggleChangesInPlace() {
        val app = RuntimeEnvironment.getApplication()
        Prefs.init(app); Store.rides = SqlRideStore(app)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { CockpitTheme { Settings({}, {}) } }
        settle()
        fun nodes() = root(activity.window.decorView)!!.semanticsOwner.rootSemanticsNode.all()
        fun page() = nodes().first { SemanticsProperties.VerticalScrollAxisRange in it.config }
        fun scrolled() = page().config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun row(title: String) = nodes().first { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true && SemanticsActions.OnClick in n.config }

        page().config[SemanticsActions.ScrollBy].action!!(0f, 300f); settle()
        val before = scrolled()
        assertTrue("the page must be scrolled for this test", before > 0)

        for ((title, read) in listOf<Pair<String, () -> Boolean>>(
            "Send to the bike's display" to { Prefs.meterEnabled }, "Ride stats on the music screen" to { Prefs.rideInfo },
            "Weather on the bike" to { Prefs.weather }, "Google Maps directions" to { Prefs.mirrorNavigation }, "Record raw bike messages" to { Prefs.capture },
        )) repeat(2) {
            val id = row(title).id; val was = read()
            row(title).config[SemanticsActions.OnClick].action!!(); settle()
            assertEquals("$title is saved", !was, read())
            assertEquals("$title: scroll position", before, scrolled(), 0f)
            assertEquals("$title: same row, not a rebuilt page", id, row(title).id)
        }
        // The screen shows what is saved, not only the first value.
        Prefs.setBikeName("Test bike"); settle()
        row("Test bike")
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName!!
        assertTrue("the version is on the page", nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == version } == true })
    }
}
