package dev.fz.cockpit.core

import android.app.Application
import androidx.core.content.edit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PairAgainTest {
    @Test fun leaveToSendThePasskeyIsForOneTryAndExpires() {
        Prefs.init(RuntimeEnvironment.getApplication())
        assertFalse(Prefs.mayPairAgain)
        Prefs.pairAgain(); assertTrue(Prefs.mayPairAgain)
        Prefs.pairAgainUsed(); assertFalse(Prefs.mayPairAgain)
        Prefs.sp.edit { putLong("pairAgainUntil", System.currentTimeMillis() - 1) }; assertFalse("too late", Prefs.mayPairAgain)
        Prefs.sp.edit { putLong("pairAgainUntil", System.currentTimeMillis() + 86_400_000) }; assertFalse("the clock was set back", Prefs.mayPairAgain)
    }
}
