package testigo.config

import testigo.TestigoException
import testigo.util.reason
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Un valor de testigo.yaml para guardar: `app.artifact`, `defaults.profile` y otros escalares. [applied] comprueba en el
 * archivo ya leído que el valor quedó como se quería.
 */
class ConfigEdit internal constructor(
    val key: String,
    /** Como se muestra: `../MiApp/app-debug.apk`. */
    val value: String,
    internal val yaml: String,
    internal val applied: (ProjectConfig) -> Boolean,
) {
    override fun toString(): String = "$key: $value"

    companion object {
        fun artifact(path: String) = ConfigEdit("app.artifact", path, YamlScalar.string(path)) { it.app.artifact == path }

        fun profile(profile: Profile) = ConfigEdit("defaults.profile", profile.cliName, profile.cliName) { it.defaults.profile == profile }

        fun videoBitrate(mbps: Int) = ConfigEdit("video.bitrate_mbps", "$mbps", "$mbps") { it.video.bitrateMbps == mbps }

        fun networkFormat(format: NetworkFormat) =
            ConfigEdit("network.format", format.cliName, format.cliName) { it.network.format == format }

        fun redact(enabled: Boolean) = ConfigEdit("redact.enabled", "$enabled", "$enabled") { it.redact.enabled == enabled }

        fun evidenceDir(path: String) = ConfigEdit("evidence.dir", path, YamlScalar.string(path)) { it.evidence.dir == path }

        fun flows(path: String) = ConfigEdit("flows", path, YamlScalar.string(path)) { it.flows == path }
    }
}

/**
 * Cambia valores de testigo.yaml línea por línea: conserva los comentarios, el orden y el formato del resto del archivo.
 * Solo toca escalares de primer o segundo nivel (`flows`, `app.artifact`), en bloque (`app:` y debajo) o en una línea
 * (`maestro: { version: "2.11.0" }`). Antes de escribir, lee el resultado con el parser real: si no queda igual a lo
 * pedido, no escribe nada.
 */
object ConfigEditor {

    fun save(file: Path, edits: List<ConfigEdit>, read: (String) -> ProjectConfig = { text -> parse(text, file) }) {
        if (edits.isEmpty()) return
        val updated = apply(file.readText(), edits)
        val config = try {
            read(updated)
        } catch (e: TestigoException) {
            throw TestigoException("${file.name} quedaría inválido; no lo cambié: ${e.message}")
        }
        edits.firstOrNull { !it.applied(config) }?.let {
            throw TestigoException("No pude dejar ${it.key} en ${file.name}; no lo cambié. Edítalo a mano: ${it.key}: ${it.value}")
        }
        var temp: Path? = null
        try {
            // El archivo real, si testigo.yaml es un enlace; con sus permisos: el temporal nace solo para su dueño.
            val target = file.toRealPath()
            temp = Files.createTempFile(target.parent, ".${target.name}.", ".tmp")
            temp.writeText(updated)
            runCatching { Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target)) }
                .onFailure { if (it !is UnsupportedOperationException) throw it }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            throw TestigoException("No pude escribir ${file.name}: ${e.reason()}")
        } finally {
            temp?.let(Files::deleteIfExists)
        }
    }

    private fun parse(text: String, file: Path): ProjectConfig =
        ConfigLoader.parse(text, file.toString()).also { ProjectValidator.validate(it, file.toString()) }

    fun apply(text: String, edits: List<ConfigEdit>): String {
        val bom = if (text.startsWith(EnvFile.BOM)) EnvFile.BOM else ""
        val lines = Lines(text.removePrefix(bom))
        edits.forEach { edit ->
            val parts = edit.key.split('.')
            when (parts.size) {
                1 -> setTop(lines, parts[0], edit.yaml)
                2 -> setChild(lines, parts[0], parts[1], edit.yaml)
                else -> throw TestigoException("No sé editar ${edit.key}.")
            }
        }
        return bom + lines.text()
    }

    /** Las líneas del archivo, cada una con su final: el que no se toca queda igual, aunque el archivo mezcle `\n` y `\r\n`. */
    private class Lines(text: String) {
        private val lines = text.split('\n').toMutableList()

        /** Lo nuevo lleva el final que más se repite. */
        private val cr = if (lines.count { it.endsWith('\r') } * 2 > lines.size - 1) "\r" else ""

        val size get() = lines.size

        operator fun get(index: Int) = lines[index].removeSuffix("\r")

        operator fun set(index: Int, line: String) {
            lines[index] = line + if (lines[index].endsWith('\r')) "\r" else ""
        }

        fun indexOfFirst(predicate: (String) -> Boolean) = (0 until size).firstOrNull { predicate(this[it]) } ?: -1

        fun addAfter(index: Int, line: String) {
            // La última no tiene final: ahora lo necesita, y la nueva queda como estaba ella.
            val last = index == size - 1
            if (last) lines[index] += cr
            lines.add(index + 1, if (last) line else line + cr)
        }

        /** Un bloque al final, separado por una línea en blanco. */
        fun append(block: List<String>) {
            // split deja un "" final si el archivo terminaba en salto de línea.
            if (lines.last().isEmpty()) lines.removeAt(size - 1) else lines[size - 1] += cr
            val blank = if (lines.isNotEmpty() && this[size - 1].isNotBlank()) listOf("") else emptyList()
            (blank + block).mapTo(lines) { it + cr }
            lines.add("")
        }

        fun text() = lines.joinToString("\n")
    }

    private fun keyLine(key: String) = Regex("^${Regex.escape(key)}:(?=\\s|$)")

    private fun indentOf(line: String) = line.length - line.trimStart(' ').length

    private fun isContent(line: String) = line.isNotBlank() && !line.trimStart().startsWith("#")

    private fun setTop(lines: Lines, key: String, yaml: String) {
        val index = lines.indexOfFirst { keyLine(key).containsMatchIn(it) }
        if (index < 0) {
            lines.append(listOf("$key: $yaml"))
            return
        }
        val (value, _) = splitComment(lines[index].substring(key.length + 1))
        if (value.isEmpty() && nextContentIndented(lines, index, 0)) throw TestigoException("$key no es un valor simple en testigo.yaml: edítalo a mano.")
        lines[index] = replaceValue(lines[index], key.length + 1, yaml)
    }

    private fun setChild(lines: Lines, parent: String, key: String, yaml: String) {
        val p = lines.indexOfFirst { keyLine(parent).containsMatchIn(it) }
        if (p < 0) {
            lines.append(listOf("$parent:", "  $key: $yaml"))
            return
        }
        val (inline, comment) = splitComment(lines[p].substring(parent.length + 1))
        if (inline.isNotEmpty()) {
            if (!(inline.startsWith("{") && inline.endsWith("}"))) throw TestigoException("$parent no es un bloque en testigo.yaml: edítalo a mano.")
            lines[p] = "$parent: " + setInFlowMap(inline, key, yaml, parent) + comment?.let { "   $it" }.orEmpty()
            return
        }
        // El bloque termina en la primera línea con contenido al margen izquierdo.
        var end = p + 1
        while (end < lines.size && (!isContent(lines[end]) || indentOf(lines[end]) > 0)) end++
        val children = (p + 1 until end).filter { isContent(lines[it]) && indentOf(lines[it]) > 0 }
        val childIndent = children.firstOrNull()?.let { indentOf(lines[it]) } ?: 2
        val child = children.firstOrNull { indentOf(lines[it]) == childIndent && keyLine(key).containsMatchIn(lines[it].substring(childIndent)) }
        if (child != null) {
            val keyEnd = childIndent + key.length + 1
            val (value, _) = splitComment(lines[child].substring(keyEnd))
            if (value.isEmpty() && nextContentIndented(lines, child, childIndent)) throw TestigoException("$parent.$key no es un valor simple en testigo.yaml: edítalo a mano.")
            lines[child] = replaceValue(lines[child], keyEnd, yaml)
            return
        }
        val after = children.lastOrNull() ?: p
        lines.addAfter(after, " ".repeat(childIndent) + "$key: $yaml")
    }

    /** La línea siguiente con contenido está más adentro: el valor es un bloque o una lista, no un escalar. */
    private fun nextContentIndented(lines: Lines, index: Int, indent: Int): Boolean {
        val next = (index + 1 until lines.size).firstOrNull { isContent(lines[it]) } ?: return false
        return indentOf(lines[next]) > indent || lines[next].trimStart().startsWith("- ")
    }

    /** Cambia el valor después de `clave:` y deja el comentario de la línea en su columna, si cabe. */
    private fun replaceValue(line: String, keyEnd: Int, yaml: String): String {
        val prefix = line.substring(0, keyEnd)
        val rest = line.substring(keyEnd)
        val base = "$prefix $yaml"
        val start = commentStart(rest) ?: return base
        val column = keyEnd + start
        val pad = if (base.length < column) column - base.length else COMMENT_GAP
        return base + " ".repeat(pad) + rest.substring(start)
    }

    private const val COMMENT_GAP = 3

    /** Valor y comentario (`# ...`) de lo que sigue a `clave:`. */
    internal fun splitComment(rest: String): Pair<String, String?> {
        val start = commentStart(rest) ?: return rest.trim() to null
        return rest.substring(0, start).trim() to rest.substring(start)
    }

    /** Una comilla a la mitad de un valor sin comillas (`D'A/app.apk`) es una letra más. Con [flow], dentro de `{ }` o `[ ]`, abre otro valor. */
    private fun opensQuote(text: String, at: Int, flow: Boolean): Boolean =
        text[at] in "\"'" && text.substring(0, at).trimEnd().lastOrNull().let { it == null || flow && it in "{[,:" }

    /** Dónde cierra la comilla que abre en [open]; el final, si no cierra. `''` y `\"` son una letra del valor. */
    private fun closingQuote(text: String, open: Int): Int {
        val quote = text[open]
        var i = open + 1
        while (i < text.length) {
            when {
                quote == '"' && text[i] == '\\' -> i++
                text[i] == quote && quote == '\'' && text.getOrNull(i + 1) == quote -> i++
                text[i] == quote -> return i
            }
            i++
        }
        return text.length
    }

    /** Dónde empieza el comentario. Un `#` dentro de comillas o pegado a una palabra no es comentario. */
    private fun commentStart(rest: String): Int? {
        val flow = rest.trimStart().firstOrNull() in setOf('{', '[')
        var i = 0
        while (i < rest.length) {
            if (rest[i] == '#' && (i == 0 || rest[i - 1].isWhitespace())) return i
            if (opensQuote(rest, i, flow)) i = closingQuote(rest, i)
            i++
        }
        return null
    }

    /** `{ version: "2.11.0" }` con [key] cambiado o agregado. Solo mapas simples, sin anidar. */
    private fun setInFlowMap(map: String, key: String, yaml: String, parent: String): String {
        val inner = map.removePrefix("{").removeSuffix("}").trim()
        if (inner.any { it == '{' || it == '[' }) throw TestigoException("$parent tiene valores anidados en una línea: edítalo a mano.")
        val entries = splitTopLevel(inner).filter { it.isNotBlank() }.map { entry ->
            val colon = entry.indexOf(':')
            if (colon <= 0) throw TestigoException("No entiendo $parent en testigo.yaml: edítalo a mano.")
            entry.substring(0, colon).trim() to entry.substring(colon + 1).trim()
        }.toMutableList()
        val index = entries.indexOfFirst { it.first == key }
        if (index >= 0) entries[index] = key to yaml else entries += key to yaml
        return entries.joinToString(", ", prefix = "{ ", postfix = " }") { "${it.first}: ${it.second}" }
    }

    private fun splitTopLevel(text: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == ',') {
                parts += text.substring(start, i)
                start = i + 1
            } else if (opensQuote(text, i, flow = true)) {
                i = closingQuote(text, i)
            }
            i++
        }
        parts += text.substring(start)
        return parts
    }
}

/** Escalares de YAML: sin comillas si se leen igual, entre comillas dobles si no (rutas con `:`, `#`, `true`, números). */
object YamlScalar {
    private val PLAIN = Regex("^[A-Za-z0-9_./~][A-Za-z0-9_./~+@() -]*$")
    private val RESERVED = Regex("^(true|false|yes|no|on|off|null|~|y|n)$", RegexOption.IGNORE_CASE)
    private val NUMBER = Regex("^[-+]?(\\d[\\d_]*(\\.\\d*)?|\\.\\d+)([eE][-+]?\\d+)?$")

    fun string(value: String): String {
        val plain = PLAIN.matches(value) && value == value.trim() && !RESERVED.matches(value) && !NUMBER.matches(value)
        if (plain) return value
        val escaped = buildString {
            value.forEach { c ->
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\t' -> append("\\t")
                    else -> if (c < ' ') append("\\x%02x".format(c.code)) else append(c)
                }
            }
        }
        return "\"$escaped\""
    }
}

/** Rutas para guardar en testigo.yaml o para el comando equivalente: relativas (así sirven en otra máquina con el mismo orden de repos). */
object ConfigPaths {
    private const val MAX_PARENTS = 3

    fun relative(dir: Path, target: Path): String {
        val base = dir.toAbsolutePath().normalize()
        val absolute = target.toAbsolutePath().normalize()
        val relative = runCatching { base.relativize(absolute) }.getOrNull() ?: return absolute.toString().replace('\\', '/')
        val parents = relative.takeWhile { it.toString() == ".." }.count()
        // Subir hasta la raíz no acorta nada: `../../../opt/app.apk`.
        if (parents > MAX_PARENTS || parents > 0 && parents == base.nameCount) return absolute.toString().replace('\\', '/')
        val shown = relative.toString().replace('\\', '/').ifEmpty { "." }
        // Una carpeta que se llama `~` no es la del usuario.
        return if (shown.startsWith("~")) "./$shown" else shown
    }
}
