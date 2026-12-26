package dev.fz.cockpit.core

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow

/** Pairing secrets: app-private storage only. Never log them or put them in an export. */
class Pairing(val mac: String, val ccuId: String, val passkey: String, val phoneUuid: String) {
    override fun toString() = "Pairing(hidden)"
}

object Prefs {
    private lateinit var saved: SharedPreferences
    /** Same count as [version], for Compose: whatever reads a setting on screen is redrawn when settings change. */
    private var changes by mutableIntStateOf(0)
    val sp: SharedPreferences get() { changes; return saved }
    /** Bumped on every settings change so services can observe. */
    val version = MutableStateFlow(0)

    fun init(c: Context) {
        saved = c.getSharedPreferences("cockpit", Context.MODE_PRIVATE)
        Bike.lifetime.value = loadLifetime()
    }

    fun savePairing(p: Pairing) {
        val mac = p.mac.uppercase()
        val ccu = p.ccuId.uppercase()
        val uuid = p.phoneUuid.lowercase()
        require(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(mac)) { "The bike address must look like AA:BB:CC:DD:EE:FF" }
        require(ccu.length == 14 && ccu.all { it.isDigit() || it in 'A'..'F' }) { "The bike ID must be 14 hex characters" }
        require(p.passkey.length == 6 && p.passkey.all { it.code in 33..126 }) { "The passkey must be 6 characters" }
        require(uuid.length == 32 && uuid.all { it.isDigit() || it in 'a'..'f' }) { "The phone ID must be 32 hex characters" }
        set { putString("mac", mac); putString("ccu", ccu); putString("pass", p.passkey); putString("uuid", uuid); putBoolean("shortOk", false) }
    }

    fun pairing(): Pairing? {
        return Pairing(sp.getString("mac", null) ?: return null, sp.getString("ccu", null) ?: return null, sp.getString("pass", null) ?: return null, sp.getString("uuid", null) ?: return null)
    }

    fun forgetPairing() = set { remove("mac"); remove("ccu"); remove("pass"); remove("uuid"); remove("shortOk") }

    /** New 32-character phone identity for a fresh pairing. */
    fun newPhoneUuid(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    /** User-chosen name shown on the home screen. */
    val bikeName: String get() = sp.getString("bikeName", null)?.takeIf { it.isNotBlank() } ?: "My bike"
    fun setBikeName(name: String) = set { putString("bikeName", name.trim().take(24)) }

    /** The bike's model code, kept from the last connection. The demo pretends to be the FZ-S. */
    val bikeModel: String? get() = if (demo) "BST1" else sp.getString("model", null)
    fun saveModel(code: String) { if (code != sp.getString("model", null)) sp.edit { putString("model", code) } }

    /** Kept so the garage can show it while the bike is away. */
    fun saveLifetime(l: Lifetime) = sp.edit { putInt("lifeStarts", l.starts ?: -1); putLong("lifeA", l.engineSecondsA ?: -1); putLong("lifeB", l.engineSecondsB ?: -1); putInt("lifeKeys", l.keyOns ?: -1) }
    private fun loadLifetime() = Lifetime(sp.getInt("lifeStarts", -1).takeIf { it >= 0 }, sp.getLong("lifeA", -1).takeIf { it >= 0 }, sp.getLong("lifeB", -1).takeIf { it >= 0 }, sp.getInt("lifeKeys", -1).takeIf { it >= 0 })

    fun set(block: SharedPreferences.Editor.() -> Unit) { sp.edit(commit = true, action = block); version.value++; changes = version.value }

    /** The bike has accepted the reconnect key before, so the passkey is not sent again unless the owner asks. */
    val shortKeyWorks get() = sp.getBoolean("shortOk", false)
    /** The owner's leave to send the passkey once more: for one try, and only for as long as they are likely to stand by the bike. */
    fun pairAgain() = set { putLong("pairAgainUntil", System.currentTimeMillis() + 120_000) }
    val mayPairAgain get() = sp.getLong("pairAgainUntil", 0) - System.currentTimeMillis() in 1..120_000
    fun pairAgainUsed() = sp.edit { remove("pairAgainUntil") }
    val linkEnabled get() = sp.getBoolean("link", true)
    val meterEnabled get() = sp.getBoolean("meter", false) // off until reading is proven on the bike
    val messageApps: Set<String> get() = sp.getStringSet("apps", null) ?: setOf("com.whatsapp")
    val weather get() = sp.getBoolean("weather", false) // sends the rough position to a weather service
    val rideInfo get() = sp.getBoolean("rideInfo", true)
    val mirrorNavigation get() = sp.getBoolean("nav", true)
    val capture get() = sp.getBoolean("capture", true) // raw frame log
    val tempLimit: Int? get() = sp.getInt("tempLimit", 0).takeIf { it > 0 }
    val wake get() = sp.getBoolean("wake", false) // Android starts the app instead of the app waiting
    val wokenMs: Long? get() = sp.getLong("woken", 0).takeIf { it > 0 }
    val demo get() = sp.getBoolean("demo", false)
}
