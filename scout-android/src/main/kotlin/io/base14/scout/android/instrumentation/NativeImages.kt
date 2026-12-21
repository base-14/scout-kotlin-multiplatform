package io.base14.scout.android.instrumentation

/** The loaded-images file scout_crash.c writes, as the crash view's binary images JSON. */
internal object NativeImages {
    /**
     * One `{name, load_address, uuid, image_size}` per line. Lines are
     * `<name> <load address> <build id or -> <size>`; files from older SDKs have no size and no
     * build id when the image had none. Every image is listed: one without a build id has an
     * empty uuid, and image_size is left out when unknown.
     */
    fun toJson(images: String): String {
        val sb = StringBuilder("[")
        var first = true
        for (line in images.lineSequence()) {
            val parts = line.trim().split(" ")
            if (parts.size < 2) continue
            val buildId = parts.getOrNull(2)?.takeIf { it != "-" } ?: ""
            val size = parts.getOrNull(3)?.removePrefix("0x")?.toLongOrNull(16)?.takeIf { it > 0 }
            if (!first) sb.append(",")
            first = false
            sb.append("{\"name\":\"").append(escape(parts[0]))
                .append("\",\"load_address\":\"").append(parts[1])
                .append("\",\"uuid\":\"").append(buildId).append("\"")
            size?.let { sb.append(",\"image_size\":").append(it) }
            sb.append("}")
        }
        return sb.append("]").toString()
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
