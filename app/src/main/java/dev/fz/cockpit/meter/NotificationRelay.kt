package dev.fz.cockpit.meter

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import dev.fz.cockpit.core.Prefs

private const val MAPS = "com.google.android.apps.maps"
private val SMS = setOf("com.google.android.apps.messaging", "com.android.mms", "com.android.mms.service", "com.samsung.android.messaging")

/** Feeds [Meter.state]. Message contents are never logged or stored. */
class NotificationRelay : NotificationListenerService() {
    private val main = Handler(Looper.getMainLooper())
    private val checkCall = Runnable { currentCall() ?: Meter.state.call(MeterState.Call.NONE) }
    private var shown: Triple<String, String, String>? = null // key, sender, text
    private var destination: String? = null // kept, because Maps drops the distance just before the end

    override fun onListenerConnected() {
        current().forEach { if (isNavigation(it)) navigation(it) }
        currentCall()?.let { call(it) }
    }

    override fun onListenerDisconnected() { Meter.state.nav = null }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        when {
            isNavigation(sbn) -> navigation(sbn)
            isCall(sbn) -> call(sbn)
            isMessage(sbn) -> message(sbn)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        when {
            isNavigation(sbn) -> Meter.state.nav = null
            // The dialer swaps its ringing notification for an in-call one, so look again shortly.
            isCall(sbn) -> { main.removeCallbacks(checkCall); main.postDelayed(checkCall, 700) }
            sbn.key == shown?.first -> { shown = null; Meter.state.messageGone(slots(sbn.packageName)) }
        }
    }

    private fun isNavigation(s: StatusBarNotification) = s.packageName == MAPS && s.isOngoing &&
        (s.notification.category == null || s.notification.category == Notification.CATEGORY_NAVIGATION)

    private fun isCall(s: StatusBarNotification) = s.notification.category == Notification.CATEGORY_CALL &&
        s.packageName == getSystemService(TelecomManager::class.java).defaultDialerPackage

    private fun isMessage(s: StatusBarNotification) = s.packageName in Prefs.messageApps && !s.isOngoing &&
        s.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 && s.notification.category != Notification.CATEGORY_CALL

    private fun current(): List<StatusBarNotification> = runCatching { activeNotifications?.toList() }.getOrNull().orEmpty()
    private fun currentCall() = current().firstOrNull { isCall(it) && callState(it) != MeterState.Call.NONE }

    private fun navigation(s: StatusBarNotification) {
        val n = s.notification
        val title = n.text(Notification.EXTRA_TITLE); val text = n.text(Notification.EXTRA_TEXT); val sub = n.text(Notification.EXTRA_SUB_TEXT)
        val chip = n.text("android.shortCriticalText")
        val left = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX) - n.extras.getInt(Notification.EXTRA_PROGRESS)
        Meter.state.nav = MapsParser.parse(title, text, sub, chip, left, destination = destination)
            ?.also { if (it.instruction.isNotEmpty()) destination = it.instruction.takeIf { _ -> it.icon == MapsParser.ARRIVE } }
    }

    private fun callState(s: StatusBarNotification): MeterState.Call = when (s.notification.extras.getInt(Notification.EXTRA_CALL_TYPE)) {
        Notification.CallStyle.CALL_TYPE_INCOMING, Notification.CallStyle.CALL_TYPE_SCREENING -> MeterState.Call.RINGING
        Notification.CallStyle.CALL_TYPE_ONGOING -> MeterState.Call.ACTIVE
        else -> when (getSystemService(AudioManager::class.java).mode) {
            AudioManager.MODE_RINGTONE -> MeterState.Call.RINGING
            AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> MeterState.Call.ACTIVE
            else -> MeterState.Call.NONE // a missed-call notice, for example
        }
    }

    private fun call(s: StatusBarNotification) {
        val state = callState(s)
        if (state == MeterState.Call.NONE) return
        main.removeCallbacks(checkCall)
        Meter.state.call(state, s.notification.text(Notification.EXTRA_TITLE).orEmpty())
    }

    private fun message(s: StatusBarNotification) {
        if (!Meter.active) return
        val n = s.notification
        val sender = n.text(Notification.EXTRA_TITLE_BIG) ?: n.text(Notification.EXTRA_TITLE) ?: return
        val body = n.text(Notification.EXTRA_BIG_TEXT) ?: n.text(Notification.EXTRA_TEXT).orEmpty()
        val now = Triple(s.key, sender, body)
        if (now == shown) return // apps re-post the same notification to update it
        shown = now
        Meter.state.message(sender, body, slots(s.packageName))
    }

    /** Stock's notification slots: 3 any message, 4 social apps, 5 mail. */
    private fun slots(pkg: String) = when (pkg) { in SMS -> intArrayOf(3); "com.google.android.gm" -> intArrayOf(3, 5); else -> intArrayOf(3, 4) }

    private fun Notification.text(key: String) = extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

    companion object { fun component(c: Context) = ComponentName(c, NotificationRelay::class.java) }
}
