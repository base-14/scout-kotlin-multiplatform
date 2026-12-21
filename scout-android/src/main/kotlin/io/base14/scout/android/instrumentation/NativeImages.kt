package io.base14.scout.android.instrumentation

/** The loaded-images file scout_crash.c writes, as the crash view's binary images JSON. */
internal object NativeImages {
    /**
     * One `{name, load_address, uuid, image_size}` per line. Lines are
     * `<name> <load address> <build id or -> <size>`; files from older SDKs have no size and no
     * build id when the image had none. Every image is listed: one without a build id has an
     * empty uuid, and image_size is left out when unknown. The name may hold spaces, so a line
     * with a size is read from its end: the last three fields are address, build id and size.
     */
    fun toJson(images: String): String {
        val sb = StringBuilder("[")
        var first = true
        for (line in images.lineSequence()) {
            val parts = line.trim().split(" ")
            if (parts.size < 2) continue
            val n = parts.size
            val sized = n >= 4 && parts[n - 1].startsWith("0x") && parts[n - 3].startsWith("0x")
            val name = if (sized) parts.subList(0, n - 3).joinToString(" ") else parts[0]
            val address = if (sized) parts[n - 3] else parts[1]
            val buildId = (if (sized) parts[n - 2] else parts.getOrNull(2))?.takeIf { it != "-" } ?: ""
            val size = if (sized) parts[n - 1].removePrefix("0x").toLongOrNull(16)?.takeIf { it > 0 } else null
            if (!first) sb.append(",")
            first = false
            sb.append("{\"name\":\"").append(escape(name))
                .append("\",\"load_address\":\"").append(address)
                .append("\",\"uuid\":\"").append(buildId).append("\"")
            size?.let { sb.append(",\"image_size\":").append(it) }
            sb.append("}")
        }
        return sb.append("]").toString()
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
