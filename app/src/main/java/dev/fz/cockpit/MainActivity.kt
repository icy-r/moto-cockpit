package dev.fz.cockpit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import dev.fz.cockpit.link.BikeService
import dev.fz.cockpit.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        setContent { CockpitTheme { Surface(Modifier.fillMaxSize(), color = Night) { Root() } } }
    }

    override fun onStart() {
        super.onStart()
        if (hasLinkPermissions(this)) BikeService.start(this)
    }
}

private val tabs = listOf("Garage" to R.drawable.ic_garage, "Live" to R.drawable.ic_ride, "Rides" to R.drawable.ic_rides, "Health" to R.drawable.ic_health)

@Composable
private fun Root() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var ride by rememberSaveable { mutableStateOf<Long?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    val live by Store.rides.live.collectAsStateWithLifecycle()

    var pairingEdit by rememberSaveable { mutableStateOf(false) }
    val prefsVersion by Prefs.version.collectAsStateWithLifecycle()
    val paired = remember(prefsVersion) { Prefs.pairing() != null }
    val demo = remember(prefsVersion) { Prefs.demo }
    val firstRun = !paired && !demo

    // The cockpit opens itself once per ride; closing it sticks until the next one.
    var opened by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(live?.id) { live?.id?.let { if (it != opened) { opened = it; tab = 1; ride = null; settings = false; pairingEdit = false } } }

    BackHandler(pairingEdit || ride != null || settings || tab != 0) {
        if (pairingEdit) pairingEdit = false else if (ride != null) ride = null else if (settings) settings = false else tab = 0
    }

    when {
        pairingEdit -> PairingScreen(existing = Prefs.pairing(), onDone = { pairingEdit = false }, onCancel = { pairingEdit = false })
        firstRun -> PairingScreen(onDone = {}, onCancel = null)
        ride != null -> RideDetail(ride!!) { ride = null }
        settings -> Settings({ settings = false }, { pairingEdit = true })
        tab == 1 -> RideMode { tab = 0 }
        else -> Box(Modifier.fillMaxSize()) {
            AnimatedContent(tab, transitionSpec = { (fadeIn(tween(220)) + scaleIn(tween(220), .97f)) togetherWith fadeOut(tween(120)) }, label = "tab") { shown ->
                when (shown) {
                    0 -> Garage({ ride = it }, { settings = true }, { tab = 3 }, { tab = 2 }, { pairingEdit = true })
                    2 -> Rides { ride = it }
                    else -> Health()
                }
            }
            NavBar(tab, Modifier.align(Alignment.BottomCenter)) { tab = it }
        }
    }
}

/** Floating bar. Pages fade out completely behind it. */
@Composable
private fun NavBar(tab: Int, modifier: Modifier, pick: (Int) -> Unit) = Box(
    modifier.fillMaxWidth().background(Brush.verticalGradient(0f to Color.Transparent, .22f to Night, 1f to Night)).navigationBarsPadding().padding(bottom = 12.dp, top = 28.dp),
    contentAlignment = Alignment.Center,
) {
    Row(Modifier.clip(CircleShape).background(Kerb).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        tabs.forEachIndexed { i, (name, icon) ->
            val on = i == tab
            Column(
                Modifier.clip(CircleShape).background(if (on) Ice else Color.Transparent).selectable(on, role = Role.Tab) { pick(i) }.size(76.dp, 56.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, if (on) Night else Headlight, 22)
                Text(name, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.labelSmall, color = if (on) Night else Headlight, maxLines = 1)
            }
        }
    }
}
