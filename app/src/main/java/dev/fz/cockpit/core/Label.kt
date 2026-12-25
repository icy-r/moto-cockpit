package dev.fz.cockpit.core

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** What the QR code on the bike's Bluetooth unit holds. */
class Label(val ccuId: String, val passkey: String) {
    override fun toString() = "Label(hidden)"
}

/** The code's 24 characters are in mixed order: character n of the plain text sits at ORDER[n]. */
private val ORDER = intArrayOf(7, 14, 20, 0, 12, 17, 6, 22, 2, 13, 10, 1, 16, 19, 8, 21, 23, 5, 15, 3, 9, 18, 4, 11)
private val PLAIN = Regex("([0-9A-F]{14})([0-9]{6})[0-9]{4}")

/** Null for any other QR code. */
fun parseLabel(code: String): Label? {
    if (code.length != ORDER.size) return null
    val (ccu, passkey) = PLAIN.matchEntire(String(CharArray(ORDER.size) { code[ORDER[it]] }))?.destructured ?: return null
    return Label(ccu, passkey)
}

/** The text of a QR code in an ARGB picture, or null. */
fun readQr(width: Int, height: Int, pixels: IntArray): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels))), mapOf(DecodeHintType.TRY_HARDER to true)).text
} catch (_: ReaderException) { null }

/** The bike ID in a Bluetooth name such as YCCU_0008…, or null when the device is not one of these units. */
fun bikeIdIn(name: String): String? = Regex("YS?CCU_([0-9A-Fa-f]{14}).*").matchEntire(name)?.groupValues?.get(1)?.uppercase()
