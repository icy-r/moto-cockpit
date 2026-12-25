package dev.fz.cockpit.core

/** [start][count]{[idHi][idLo][len][data]}[counter][checksum]; the whole frame sums to 0 mod 256. */
class Frame(val start: Int, val locals: Map<Int, ByteArray>, val counter: Int) {
    companion object {
        fun checksum(b: ByteArray, len: Int = b.size): Int {
            var s = 0
            for (i in 0 until len) s += b[i].toInt() and 0xFF
            return (256 - (s and 0xFF)) and 0xFF
        }

        fun build(start: Int, locals: List<Pair<Int, ByteArray>>, counter: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            out.write(start); out.write(locals.size)
            for ((id, data) in locals) {
                require(data.size <= 255)
                out.write(id shr 8); out.write(id); out.write(data.size); out.write(data)
            }
            out.write(counter)
            val body = out.toByteArray()
            return body + checksum(body).toByte()
        }
    }
}
