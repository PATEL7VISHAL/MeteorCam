package com.meteorcam.session.model

object GalleryLocation {
    const val DEFAULT = "DCIM/MeteorCam"

    private val sharedRoots = setOf("DCIM", "Pictures", "Download")

    /** A relative shared-storage path. Empty, absolute, and parent segments are removed. */
    fun sanitize(raw: String?): String {
        val parts = raw.orEmpty()
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { part ->
                part.isNotEmpty() && part != "." && part != ".." && '\u0000' !in part
            }
        if (parts.isEmpty()) return DEFAULT
        val rooted = if (parts.first() in sharedRoots) parts else listOf("DCIM") + parts
        return rooted.joinToString("/").take(80)
    }
}
