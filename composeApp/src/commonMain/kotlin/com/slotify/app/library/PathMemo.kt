package com.slotify.app.library

/**
 * Bounded memo for filesystem identity helpers used on scroll/group paths.
 * `canonicalPath` / `readSymbolicLink` are syscalls — doing them per row per
 * frame froze large libraries. Cache is process-wide; [clear] on library
 * scan/reload so moved/renamed paths do not go stale.
 *
 * Thread-safe (Composes on Main + grouping on Default/IO).
 */
object PathMemo {
    private const val MAX_ENTRIES = 2048

    private val canonical = LinkedHashMap<String, String>(256, 0.75f, true)
    private val symlink = LinkedHashMap<String, String>(256, 0.75f, true)

    fun canonicalDir(path: String): String {
        synchronized(canonical) {
            canonical[path]?.let { return it }
        }
        val computed = computeCanonicalDir(path)
        synchronized(canonical) {
            if (canonical.size >= MAX_ENTRIES) canonical.clear()
            canonical[path] = computed
        }
        return computed
    }

    fun resolveSymlinkTarget(path: String): String {
        synchronized(symlink) {
            symlink[path]?.let { return it }
        }
        val computed = computeResolveSymlinkTarget(path)
        synchronized(symlink) {
            if (symlink.size >= MAX_ENTRIES) symlink.clear()
            symlink[path] = computed
        }
        return computed
    }

    /** Drop all memoized paths (library scan / reload / rename). */
    fun clear() {
        synchronized(canonical) { canonical.clear() }
        synchronized(symlink) { symlink.clear() }
    }

    private fun computeCanonicalDir(path: String): String {
        val n = path.replace('\\', '/').trimEnd('/')
        if (n.isEmpty()) return ""
        return try {
            java.io.File(n).canonicalPath.replace('\\', '/').trimEnd('/')
        } catch (_: Exception) {
            n
        }
    }

    private fun computeResolveSymlinkTarget(path: String): String = try {
        val p = java.nio.file.Paths.get(path)
        if (java.nio.file.Files.isSymbolicLink(p)) {
            val link = java.nio.file.Files.readSymbolicLink(p)
            val abs = if (link.isAbsolute) link else p.parent?.resolve(link) ?: link
            abs.normalize().toString()
        } else {
            path
        }
    } catch (_: Exception) {
        path
    }
}
