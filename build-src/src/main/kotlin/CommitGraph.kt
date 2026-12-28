internal enum class License(val pomName: String, val title: String) {
    APACHE("Apache", "Apache License 2.0"),
    MSAL("Moderne Source Available", "Moderne Source Available License"),
}

internal data class Repository(
    val id: String,
    val description: String,
    val versions: Set<String>,
    val licenses: Set<License>,
    val dependencies: Set<String>,
) {
    val name = id.substringAfter('/')
    val url = "https://github.com/$id"
    val releaseUrl = versions.singleOrNull()?.let { "$url/releases/tag/v$it" } ?: "$url/releases"
}

/// Draws repositories the way `git log --graph` draws commits: one row each, in build order, with a line running down
/// from every repository to the ones that depend on it.
internal class CommitGraph(private val rounds: List<List<Repository>>) {

    private companion object {
        const val ROW_HEIGHT = 22
        const val LANE_WIDTH = 20
        const val HEADER_HEIGHT = 36
        const val MARGIN = 12
        const val RADIUS = 5
        const val DEFAULT_COLOR = "#c9c9c4"

        /// Distinguishable from one another with color vision deficiency
        val HUB_COLORS = listOf("#8b8b86", "#257de0", "#00b894", "#a3247a", "#f47230")

        val STYLE = """
            |text { font: 13px system-ui, -apple-system, "Segoe UI", sans-serif; fill: #1c1c1c; }
            |a text { text-decoration: none; }
            |a:hover text, a:focus text { text-decoration: underline; }
            |.name { font-weight: 600; }
            |.muted { fill: #666; }
            |.dependency { fill: none; stroke-width: 2; }
            |.license { fill: #fff; stroke: #1c1c1c; stroke-width: 1.5; }
            |.license.msal, .license.both { fill: #1c1c1c; }
            |.row { fill: transparent; }
            |.separator { stroke: #e4e4e0; }
            |""".trimMargin()
    }

    private val repositories = rounds.flatten()
    private val rows = repositories.withIndex().associate { (row, repository) -> repository.id to row }
    private val lanes = lanes()
    private val colors = colors()

    private val roundX = laneX(lanes.values.max()) + 30
    private val nameX = roundX + 72
    private val versionX = nameX + repositories.maxOf { it.name.length } * 7 + 20
    private val descriptionX = versionX + repositories.maxOf { versions(it).length } * 7 + 24
    private val width = descriptionX + repositories.maxOf { it.description.length } * 7 + MARGIN
    private val height = HEADER_HEIGHT + repositories.size * ROW_HEIGHT + MARGIN

    fun svg() = buildString {
        appendLine("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$width\" height=\"$height\" viewBox=\"0 0 $width $height\">")
        appendLine("<style>\n$STYLE</style>")
        appendLine("<rect width=\"$width\" height=\"$height\" fill=\"#fff\"/>")
        appendLine(legend())
        var firstRow = 0
        rounds.forEachIndexed { round, repositories ->
            if (round > 0) {
                val y = rowY(firstRow) - ROW_HEIGHT / 2
                appendLine("<path class=\"separator\" d=\"M$roundX ${y}H${width - MARGIN}\"/>")
            }
            appendLine("<text class=\"muted\" x=\"$roundX\" y=\"${rowY(firstRow) + 4}\">Round $round</text>")
            firstRow += repositories.size
        }
        repositories.forEach { repository ->
            repository.dependencies.forEach { appendLine(dependency(it, repository.id)) }
        }
        repositories.forEach { appendLine(row(it)) }
        appendLine("</svg>")
    }

    /// Assigns lanes from the last row up, so that a lane is free again above the repository it leads to
    private fun lanes(): Map<String, Int> {
        val assigned = mutableMapOf<String, Int>()
        val occupied = mutableListOf<Boolean>()
        fun occupy(from: Int): Int {
            val lane = (from..occupied.size).first { it == occupied.size || !occupied[it] }
            if (lane == occupied.size) occupied.add(true) else occupied[lane] = true
            return lane
        }
        for (repository in repositories.reversed()) {
            val lane = assigned.getOrPut(repository.id) { occupy(0) }
            occupied[lane] = false
            repository.dependencies.sortedByDescending { rows.getValue(it) }
                .forEach { dependency -> assigned.getOrPut(dependency) { occupy(lane) } }
        }
        return assigned
    }

    private fun colors(): Map<String, String> {
        val dependents = repositories.flatMap { it.dependencies }.groupingBy { it }.eachCount()
        return dependents.keys.sortedWith(compareByDescending<String> { dependents[it] }.thenBy { rows[it] })
            .take(HUB_COLORS.size)
            .sortedBy { rows[it] }
            .zip(HUB_COLORS)
            .toMap()
    }

    private fun legend() = buildString {
        var x = MARGIN + RADIUS
        listOf(setOf(License.APACHE), setOf(License.MSAL), License.entries.toSet()).forEach { licenses ->
            val title = if (licenses.size > 1) "Both" else licenses.single().title
            append(license(x, 14, licenses))
            append("<text class=\"muted\" x=\"${x + 12}\" y=\"18\">$title</text>")
            x += title.length * 7 + 40
        }
    }

    private fun dependency(from: String, to: String): String {
        val fromX = laneX(lanes.getValue(from))
        val toX = laneX(lanes.getValue(to))
        val toY = rowY(rows.getValue(to))
        val bendY = toY - ROW_HEIGHT
        return "<path class=\"dependency\" data-from=\"$from\" data-to=\"$to\" stroke=\"${colors[from] ?: DEFAULT_COLOR}\" " +
                "d=\"M$fromX ${rowY(rows.getValue(from))}V${bendY}C$fromX ${bendY + 15} $toX ${bendY + 7} $toX $toY\"/>"
    }

    private fun row(repository: Repository): String {
        val y = rowY(rows.getValue(repository.id))
        val licenses = repository.licenses.joinToString(" and ") { it.title }
        return "<g class=\"repository\" data-id=\"${repository.id}\">" +
                "<title>${repository.id} ($licenses)</title>" +
                "<rect class=\"row\" x=\"$roundX\" y=\"${y - ROW_HEIGHT / 2}\" width=\"${width - MARGIN - roundX}\" height=\"$ROW_HEIGHT\"/>" +
                license(laneX(lanes.getValue(repository.id)), y, repository.licenses) +
                "<a href=\"${repository.url}\"><text class=\"name\" x=\"$nameX\" y=\"${y + 4}\">${repository.name}</text></a>" +
                "<a href=\"${repository.releaseUrl}\"><text class=\"muted\" x=\"$versionX\" y=\"${y + 4}\">${versions(repository)}</text></a>" +
                "<text class=\"muted\" x=\"$descriptionX\" y=\"${y + 4}\">${escape(repository.description)}</text>" +
                "</g>"
    }

    private fun license(x: Int, y: Int, licenses: Set<License>): String {
        val style = licenses.singleOrNull()?.name?.lowercase() ?: "both"
        val apacheHalf = "<path fill=\"#fff\" d=\"M$x ${y - RADIUS + 1}a${RADIUS - 1} ${RADIUS - 1} 0 0 0 0 ${2 * (RADIUS - 1)}z\"/>"
        return "<circle class=\"license $style\" cx=\"$x\" cy=\"$y\" r=\"$RADIUS\"/>" + if (licenses.size > 1) apacheHalf else ""
    }

    private fun versions(repository: Repository) = repository.versions.joinToString(", ")

    private fun laneX(lane: Int) = MARGIN + RADIUS + lane * LANE_WIDTH

    private fun rowY(row: Int) = HEADER_HEIGHT + row * ROW_HEIGHT + ROW_HEIGHT / 2

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")
}
