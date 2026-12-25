package dev.fz.cockpit.link

import dev.fz.cockpit.core.Frame
import java.io.File
import java.io.FileWriter
import java.time.LocalDate

/** Raw frame log for working out what the bike really sends: "epochMs direction hex". Auth, VIN and message text are never written. */
class Capture(private val dir: File) {
    private var day: LocalDate? = null
    private var file: File? = null
    private var out: java.io.BufferedWriter? = null

    fun frame(nowMs: Long, direction: String, f: Frame) = when {
        f.start == AUTH -> line(nowMs, direction, "AA redacted")
        f.start == 0x61 -> line(nowMs, direction, "61 redacted") // caller names and message text
        0xF190 in f.locals -> line(nowMs, direction, "%02X redacted, other locals: %s".format(f.start, f.locals.filterKeys { it != 0xF190 }.map { (id, b) -> "%04X=%s".format(id, hex(b)) }.joinToString(" ")))
        else -> line(nowMs, direction, hex(Frame.build(f.start, f.locals.toList(), f.counter)))
    }

    /** Length only: a damaged piece cannot be proven free of the VIN. */
    fun dropped(nowMs: Long, bytes: ByteArray) = line(nowMs, "bad", "${bytes.size} bytes")

    // A full disk must not take the bike link down with it.
    private fun line(nowMs: Long, direction: String, text: String) { runCatching {
        val today = LocalDate.now()
        if (today != day) {
            close()
            dir.mkdirs()
            dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP - 1)?.forEach { it.delete() }
            file = File(dir, "$today.log")
            out = FileWriter(file, true).buffered()
            day = today
        }
        if (file!!.length() < MAX_BYTES) out?.write("$nowMs $direction $text\n")
    } }

    fun flush() { runCatching { out?.flush() } }
    fun close() { runCatching { out?.close() }; out = null; day = null }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

    private companion object {
        const val MAX_BYTES = 40_000_000L // roughly two hours of riding
        const val KEEP = 4
    }
}
