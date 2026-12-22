package io.base14.scout.core

/**
 * Report ids made from what identifies a report (e.g. the installation, the process and when the
 * hang began), so a report sent again on a later launch carries the same id and the copies can be
 * told apart from two reports. UUID-shaped (version 8, RFC 9562), from two 64-bit FNV-1a hashes.
 */
object ReportIds {
    fun of(vararg parts: String): String {
        val text = parts.joinToString("\u0000")
        val hi = fnv1a(text, 0xcbf29ce484222325uL)
        val lo = fnv1a(text, 0x84222325cbf29ce4uL)
        // Version 8 and the RFC 4122 variant, as UUID parsers expect.
        val h = (hi and 0xffffffffffff0fffuL) or 0x0000000000008000uL
        val l = (lo and 0x3fffffffffffffffuL) or 0x8000000000000000uL
        val hex = h.toString(16).padStart(16, '0') + l.toString(16).padStart(16, '0')
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    private fun fnv1a(
        text: String,
        offset: ULong,
    ): ULong {
        var hash = offset
        for (b in text.encodeToByteArray()) {
            hash = hash xor b.toUByte().toULong()
            hash *= 0x100000001b3uL
        }
        return hash
    }
}
