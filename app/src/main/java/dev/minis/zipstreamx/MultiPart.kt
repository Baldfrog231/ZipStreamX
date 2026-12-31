package dev.minis.zipstreamx

/**
 * Groups pasted links into multi-part archive sets.
 *
 * A multi-part archive is one logical file split into several hosted parts
 * (e.g. `game.part1.rar` … `game.part3.rar`, `game.zip.001` … `game.zip.003`,
 * `game.z01` … `game.z03` + `game.zip`). Parts may come from different hosts
 * (mirrors), so grouping keys on the URL path + base name, never the host.
 * Links that are not parts of a set stay singletons, in their original order.
 */
object MultiPart {

    /** One detected part: [index] is 1-based in playback order. */
    private data class Part(val url: String, val key: String, val index: Int)

    private val PART_NAMED = Regex("""^(.*)\.part(\d+)\.(rar|zip|7z)$""")
    private val NUMERIC = Regex("""^(.*)\.(\d{3})$""")
    private val Z_SUFFIX = Regex("""^(.*)\.z(\d{2})$""")
    private val R_SUFFIX = Regex("""^(.*)\.r(\d{2})$""")

    /** Path segment of [url] (no query/fragment), or the whole string if unparsable. */
    fun pathOf(url: String): String =
        url.substringBefore('?').substringBefore('#')

    fun fileNameOf(url: String): String =
        pathOf(url).trimEnd('/').substringAfterLast('/')

    /**
     * Directory part of the URL path (everything before the file name), with
     * scheme and host stripped — part links may be spread over mirror hosts.
     */
    fun dirOf(url: String): String {
        val p = pathOf(url).trimEnd('/')
        val afterScheme = p.substringAfter("://", p)
        val slash = afterScheme.indexOf('/')
        val path = if (slash >= 0) afterScheme.substring(slash) else ""
        return path.substringBeforeLast('/', "")
    }

    /**
     * The archive base name for [fileName] with any part suffix (and the archive
     * extension, for display names) removed: `game.part1.rar` -> `game`,
     * `game.z01` -> `game`, `game.zip.001` -> `game`.
     */
    fun baseName(fileName: String): String {
        val lower = fileName.lowercase()
        PART_NAMED.matchEntire(lower)?.let { return it.groupValues[1] }
        NUMERIC.matchEntire(lower)?.let { return stripArchiveExt(it.groupValues[1]) }
        Z_SUFFIX.matchEntire(lower)?.let { return it.groupValues[1] }
        R_SUFFIX.matchEntire(lower)?.let { return it.groupValues[1] }
        return stripArchiveExt(lower)
    }

    /**
     * Like [baseName] but keeps the original casing (for folder names):
     * pattern groups have the same length in the original and its lowercase.
     */
    fun baseNamePreservingCase(fileName: String): String {
        val lower = fileName.lowercase()
        val prefixLen = PART_NAMED.matchEntire(lower)?.groupValues?.get(1)?.length
            ?: NUMERIC.matchEntire(lower)?.let { stripArchiveExt(it.groupValues[1]).length }
            ?: Z_SUFFIX.matchEntire(lower)?.groupValues?.get(1)?.length
            ?: R_SUFFIX.matchEntire(lower)?.groupValues?.get(1)?.length
            ?: stripArchiveExt(lower).length
        return fileName.take(prefixLen.coerceAtMost(fileName.length))
    }

    private fun stripArchiveExt(name: String): String =
        name.removeSuffix(".zip").removeSuffix(".7z").removeSuffix(".rar")

    /** Detects whether [fileName] looks like one part of a larger set, and its 1-based index. */
    private fun partIndex(fileName: String): Int? {
        val lower = fileName.lowercase()
        PART_NAMED.matchEntire(lower)?.let { return it.groupValues[2].toInt() }
        NUMERIC.matchEntire(lower)?.let { return it.groupValues[2].toInt() }
        Z_SUFFIX.matchEntire(lower)?.let { return it.groupValues[2].toInt() }
        // Old-style RAR: file.rar is part 1, file.r00 part 2, file.r01 part 3, …
        R_SUFFIX.matchEntire(lower)?.let { return it.groupValues[2].toInt() + 2 }
        if (lower.endsWith(".rar")) return 1
        if (lower.endsWith(".zip")) return Int.MAX_VALUE // last part of a .z01… series
        return null
    }

    private fun isPartLike(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return PART_NAMED.matches(lower) || NUMERIC.matches(lower) ||
            Z_SUFFIX.matches(lower) || R_SUFFIX.matches(lower) ||
            // `.rar` can be volume 1 of a `.r00…` series; `.zip` arrived as the
            // tail of a `.z01…` series or as a plain single archive (a bucket
            // with only one distinct index falls back to a singleton anyway).
            lower.endsWith(".rar") || lower.endsWith(".zip")
    }

    /**
     * Groups [urls] into archive sets: each returned list is one job's links in
     * playback order. A true multi-part set needs at least two links; a lone
     * `.part1.rar`-style link stays a singleton (its other parts were not
     * pasted) — except that a `.zip` grouped with `.z01` parts is the tail.
     */
    fun group(urls: List<String>): List<List<String>> {
        val singles = mutableListOf<Pair<Int, String>>() // (input order, url)
        val sets = LinkedHashMap<String, MutableList<Part>>()
        val setOrder = mutableListOf<String>()

        urls.forEachIndexed { order, url ->
            val name = fileNameOf(url)
            if (!isPartLike(name)) {
                singles += order to url
                return@forEachIndexed
            }
            val key = dirOf(url).lowercase() + "|" + baseName(name)
            val index = partIndex(name) ?: run {
                singles += order to url
                return@forEachIndexed
            }
            val bucket = sets.getOrPut(key) { mutableListOf() }
            if (bucket.isEmpty()) setOrder += key
            bucket += Part(url, key, index)
        }

        // A bucket only counts as a set with >= 2 distinct part indexes; a lone
        // part (or the .rar/.zip head without continuations) stays a singleton.
        val out = mutableListOf<Pair<Int, List<String>>>()
        for (key in setOrder) {
            val parts = sets.getValue(key)
            val distinct = parts.distinctBy { it.index }
            if (distinct.size >= 2) {
                val sorted = distinct.sortedBy { it.index }.map { it.url }
                out += urls.indexOf(sorted.first()) to sorted
            } else {
                parts.forEach { out += urls.indexOf(it.url) to listOf(it.url) }
            }
        }
        singles.forEach { out += it.first to listOf(it.second) }
        return out.sortedBy { it.first }.map { it.second }
    }

    /** True when [urls] form one multi-part set (more than one link). */
    fun isMultiPart(urls: List<String>): Boolean = urls.size > 1

    /**
     * Maps a global offset into (part index, offset within that part) for parts
     * with the given [sizes]. Returns null past the end.
     */
    fun locate(sizes: LongArray, offset: Long): Pair<Int, Long>? {
        if (offset < 0) return null
        var start = 0L
        for ((i, size) in sizes.withIndex()) {
            if (offset < start + size) return i to (offset - start)
            start += size
        }
        return null
    }
}
