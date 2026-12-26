package dev.fz.cockpit.link

import dev.fz.cockpit.core.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeTest {
    @Test fun sleepsOnlyWhilePlainlyWaiting() = assertEquals(listOf(LinkState.WAITING), LinkState.entries.filter(Wake::maySleep))
    @Test fun statusFitsTheHomeScreen() = LinkState.entries.forEach { assertTrue(it.text, it.text.length <= 20) }
}
