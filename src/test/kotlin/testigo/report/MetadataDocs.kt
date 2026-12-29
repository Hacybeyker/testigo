package testigo.report

import java.nio.file.Path
import kotlin.io.path.readText

/** Los campos de `metadata.json` que documenta `docs/USO.md`, para compararlos con los que se escriben. */
internal object MetadataDocs {
    private val NAME = Regex("`([a-z][a-z0-9_]*)`")
    private val section = Path.of("docs/USO.md").readText().substringAfter("**`metadata.json`.**").substringBefore("\n**")
    private val rows = section.lines().filter { it.startsWith("| `") }.map { row -> row.trim('|').split(" | ") }
    private val entry = section.substringAfter("Cada entrada de `flows`:")

    private fun names(text: String) = NAME.findAll(text).map { it.groupValues[1] }.filter { it != "null" }.toSet()

    private fun inside(key: String) = entry.substringAfter("`$key` (").substringBefore(")")

    val top: Set<String> = rows.flatMapTo(mutableSetOf()) { names(it[0]) }

    /** Los de adentro de [key]: `git`, `app`, `options`… */
    fun of(key: String): Set<String> = names(rows.single { names(it[0]) == setOf(key) }[1])

    val flow: Set<String> = names(entry.replace(Regex("\\([^)]*\\)"), ""))
    val network: Set<String> = names(inside("network").substringBefore("cada una con"))
    val alert: Set<String> = names(inside("network").substringAfter("cada una con"))
    val leak: Set<String> = names(inside("leaks"))
}
