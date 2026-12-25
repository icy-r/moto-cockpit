package dev.fz.cockpit.meter

/** What the notification listener has seen and the sender has not yet shown. Mirrors stock's one-shot flag behaviour. */
class MeterState {
    enum class Call { NONE, RINGING, ACTIVE }

    @Volatile var nav: Nav? = null
    private val flags = IntArray(8)
    private var call = Call.NONE
    private var number = ""
    private var caller = ""
    private var message: Triple<String, String, String>? = null
    /** Pages of a long text still to show, and who is waiting behind it. */
    private val pages = ArrayDeque<Triple<String, String, String>>()
    private var messageSends = 0
    private var sequence = 0
    private var bumpSequence = false
    /** After a call ends the cleared caller must go out before the "ended" flag, as stock orders it. */
    private var callFlagsReady = true

    /**
     * The meter keeps the last six messages, newest on top, each as three lines: [head], then two lines of text.
     * A long text becomes several entries, sent last part first so that it reads downwards from the top.
     */
    @Synchronized fun message(head: String, text: String, slots: IntArray) {
        val parts = MeterText.pages(text, max = 6).chunked(2).ifEmpty { listOf(emptyList()) }
        pages.clear()
        parts.withIndex().reversed().forEach { (i, two) ->
            val count = if (parts.size > 1) " ${i + 1}/${parts.size}" else ""
            pages.addLast(Triple(MeterText.fit(head, METER_WIDTH - count.length) + count, two.getOrElse(1) { "" }, two.getOrElse(0) { "" }))
        }
        turnPage()
        slots.forEach { flags[it - 1] = 1 }
    }

    private fun turnPage() { message = pages.removeFirst(); bumpSequence = true; messageSends = 2 }

    @Synchronized fun messageGone(slots: IntArray) {
        clearMessage()
        slots.forEach { flags[it - 1] = 2 }
    }

    @Synchronized fun call(now: Call, who: String = "") {
        if (now != Call.NONE && who.isNotBlank()) {
            val isNumber = who.none { it.isLetter() } && who.count { it.isDigit() } >= 3
            number = if (isNumber) who else ""
            caller = if (isNumber) "" else who
        }
        if (now == call) return
        val was = call
        call = now
        when (now) {
            Call.RINGING -> callFlags(1, 0, 0)
            Call.ACTIVE -> callFlags(2, 0, 1)
            Call.NONE -> {
                if (was == Call.RINGING) callFlags(2, 1, 0) else callFlags(0, 0, 2)
                number = ""; caller = ""
                callFlagsReady = false
            }
        }
    }

    @Synchronized fun nextTel(): Tel {
        if (message != null && messageSends-- == 0) { if (pages.isEmpty()) clearMessage() else { turnPage(); messageSends-- } }
        if (bumpSequence) { bumpSequence = false; sequence = sequence % 15 + 1 }
        callFlagsReady = true
        val m = message
        return Tel(number, caller, m?.first.orEmpty(), m?.third.orEmpty(), m?.second.orEmpty(), sequence)
    }

    /** Each flag is reported once. */
    @Synchronized fun takeFlags(): IntArray {
        val out = IntArray(8)
        for (i in flags.indices) if (callFlagsReady || i !in CALL_SLOTS) { out[i] = flags[i]; flags[i] = 0 }
        return out
    }

    /** Not connected: forget messages and flags so nothing stale appears later. An ongoing call is kept. */
    @Synchronized fun dropPending() { clearMessage(); flags.fill(0); callFlagsReady = true }

    private fun clearMessage() { pages.clear(); if (message != null) bumpSequence = true; message = null }
    private fun callFlags(incoming: Int, missed: Int, talking: Int) { flags[0] = incoming; flags[1] = missed; flags[7] = talking; callFlagsReady = true }

    private companion object { val CALL_SLOTS = setOf(0, 1, 7) }
}
