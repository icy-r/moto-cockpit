package dev.fz.cockpit.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test

class LabelTest {
    @Test fun readsTheUnitsLabelFromAPicture() {
        val plain = "0008040012ABCD" + "135790" + "2468" // made up
        val order = intArrayOf(7, 14, 20, 0, 12, 17, 6, 22, 2, 13, 10, 1, 16, 19, 8, 21, 23, 5, 15, 3, 9, 18, 4, 11)
        val code = CharArray(24).also { out -> order.forEachIndexed { i, at -> out[at] = plain[i] } }.concatToString()
        val m = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 300, 300)
        val label = parseLabel(readQr(300, 300, IntArray(300 * 300) { if (m[it % 300, it / 300]) -0x1000000 else -1 })!!)!!
        assertEquals("0008040012ABCD", label.ccuId)
        assertEquals("135790", label.passkey)
    }

    @Test fun otherCodesAreNotALabel() {
        assertNull("a chassis number", parseLabel("ME1TEST0000000000"))
        assertNull("right length, wrong content", parseLabel("https://example.com/abcd"))
        assertNull("no code in the picture", readQr(50, 50, IntArray(2500) { -1 }))
    }

    @Test fun bikeIdComesOnlyFromAProperName() {
        assertEquals("0008040012ABCD", bikeIdIn("YCCU_0008040012ABCD"))
        assertEquals("0008040012ABCD", bikeIdIn("YSCCU_0008040012abcd"))
        listOf("YCCU_", "YCCU_00080400", "YCCU_0008040012ABCZ", "YCCU_\u0660008040012ABCD", "Headset 0008040012ABCD").forEach { assertNull(it, bikeIdIn(it)) }
    }
}
