package testigo.video

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import testigo.config.EnvFile
import testigo.policy.YamlDocuments

/**
 * El flow que corre Maestro para grabar: una copia del real con dos avisos al runner, el primero de `onFlowStart` y el último
 * de `onFlowComplete`. Los comandos y el resto de la configuración quedan como están.
 *
 * No es un flow que llame al real con `runFlow`: ahí Maestro (hasta la 2.14.0, al menos) se salta los comandos, sin error, si
 * nada de su `onFlowStart` cambió algo en el dispositivo (un `runFlow` con un `when` que no se cumple, un `assertVisible`).
 * El flow quedaba en verde sin haber corrido. Además ignora casi todo el header: `androidWebViewHierarchy`, `tags`, `properties`.
 */
internal object VideoFlow {
    private const val FILENAME = "MAESTRO_FILENAME"
    private val yaml = Yaml(
        configuration = YamlConfiguration(strictMode = false, anchorsAndAliases = AnchorsAndAliases.Permitted()),
    )

    /**
     * [fileName] es el nombre del flow sin extensión: Maestro lo pasa como `MAESTRO_FILENAME`, y con la copia pasaría el suyo.
     * null si la configuración está escrita de una forma que no se sabe editar: el resultado se vuelve a leer y tiene que ser
     * la misma configuración más los avisos.
     */
    fun copy(text: String, fileName: String, appId: String, startUrl: String, stopUrl: String): String? {
        val lines = text.removePrefix(EnvFile.BOM).lines()
        val document = YamlDocuments.split(lines.joinToString("\n")).firstOrNull() ?: return null
        val header = map(document.text) ?: return null
        val start = "evalScript: \"\${http.get('$startUrl')}\""
        val stop = "evalScript: \"\${http.get('$stopUrl')}\""
        val edited = Header(document.text, header).run {
            first("onFlowStart", start)
            last("onFlowComplete", stop)
            variable("env", FILENAME, quote(fileName))
            missing("name", quote(fileName))
            missing("appId", quote(appId))
            result()
        } ?: return null

        val expected = plain(header).toMutableMap()
        expected["onFlowStart"] = listOf(hook(start)) + list(expected["onFlowStart"])
        expected["onFlowComplete"] = list(expected["onFlowComplete"]) + hook(stop)
        expected["env"] = mapOf(FILENAME to fileName) + (expected["env"] as? Map<*, *>).orEmpty()
        expected.putIfAbsent("name", fileName)
        expected.putIfAbsent("appId", appId)
        if (map(edited)?.let(::plain) != expected) return null

        val before = lines.take(document.firstLine - 1)
        val after = lines.drop(before.size + document.text.lines().size)
        return (listOf("# Copia que generó testigo para grabar el video. Se borra al terminar el flow.") + before + edited.trimEnd('\n') + after).joinToString("\n")
    }

    private fun hook(command: String) = mapOf("evalScript" to command.substringAfter('"').substringBeforeLast('"'))

    private fun list(value: Any?): List<Any?> = value as? List<*> ?: emptyList()

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun map(text: String): YamlMap? = try {
        yaml.parseToYamlNode(text) as? YamlMap
    } catch (_: YamlException) {
        null
    }

    private fun plain(map: YamlMap): Map<String, Any?> = map.entries.entries.associate { (key, value) -> key.content to plain(value) }

    private fun plain(node: YamlNode): Any? = when (node) {
        is YamlMap -> plain(node)
        is YamlList -> node.items.map(::plain)
        is YamlScalar -> node.content
        is YamlNull -> null
        is YamlTaggedNode -> plain(node.innerNode)
    }

    /** Las ediciones del header, sobre su texto: volver a escribirlo entero perdería si un valor es texto o número. */
    private class Header(text: String, private val map: YamlMap) {
        private val text = text.trimEnd() + "\n"
        private val lineStarts = this.text.indices.filter { it == 0 || this.text[it - 1] == '\n' }
        private val entries = map.entries.entries.sortedBy { offset(it.key) }
        private val indent = " ".repeat((map.entries.keys.minOfOrNull { it.location.column } ?: 1) - 1)
        private val edits = mutableListOf<Pair<Int, String>>()

        /** Las claves nuevas: después de todo lo demás, también de lo que se agrega al final de la última clave. */
        private val appended = StringBuilder()
        private var broken = false

        fun append(line: String) {
            appended.append("$indent$line\n")
        }

        /** Escribe la clave, o su valor si está vacía (`name:`). Con un valor, manda el del flow. */
        fun missing(key: String, value: String) {
            val entry = entries.firstOrNull { it.key.content == key } ?: return append("$key: $value")
            if (entry.value !is YamlNull) return
            if (isEmpty(entry.key)) edit(colon(entry.key) + 1, " $value") else broken = true
        }

        fun first(key: String, command: String) = into(key, "- $command") { node, _ ->
            val at = offset(node)
            when (char(at)) {
                '[' -> edit(at + 1, "{ $command }" + if ((node as YamlList).items.isEmpty()) "" else ", ")
                '-' -> edit(at, "- $command\n${before(at)}")
                else -> broken = true
            }
        }

        fun last(key: String, command: String) = into(key, "- $command") { node, end ->
            val at = offset(node)
            when (char(at)) {
                '[' -> edit(text.lastIndexOf(']', end), (if ((node as YamlList).items.isEmpty()) "" else ", ") + "{ $command }")
                '-' -> edit(end, "${before(at)}- $command\n")
                else -> broken = true
            }
        }

        fun variable(key: String, name: String, value: String) = into(key, "$name: $value") { node, _ ->
            val variables = (node as? YamlMap)?.entries?.keys.orEmpty()
            val at = offset(node)
            when {
                variables.any { it.content == name } -> Unit
                char(at) == '{' -> edit(at + 1, "$name: $value" + if (variables.isEmpty()) "" else ", ")
                variables.isEmpty() -> broken = true
                else -> variables.minOf(::offset).let { edit(it, "$name: $value\n${before(it)}") }
            }
        }

        fun result(): String? {
            if (broken) return null
            val result = StringBuilder(text)
            // De atrás hacia adelante, para que una edición no mueva las que faltan; en el mismo lugar, en el orden en que se pidieron.
            edits.withIndex().sortedWith(compareByDescending<IndexedValue<Pair<Int, String>>> { it.value.first }.thenByDescending { it.index })
                .forEach { (_, edit) -> result.insert(edit.first, edit.second) }
            return result.append(appended).toString()
        }

        /** Sin la clave, o con la clave sin valor, escribe [child] debajo; si no, [present] recibe su valor y dónde termina. */
        private fun into(key: String, child: String, present: (YamlNode, Int) -> Unit) {
            val index = entries.indexOfFirst { it.key.content == key }
            if (index < 0) {
                append("$key:\n$indent  $child")
                return
            }
            val end = entries.getOrNull(index + 1)?.let { lineStarts[it.key.location.line - 1] } ?: text.length
            val value = entries[index].value
            if (value !is YamlNull) {
                present(value, end)
                return
            }
            if (isEmpty(entries[index].key)) edit(lineEnd(entries[index].key) + 1, "$indent  $child\n") else broken = true
        }

        /** `clave:`, sin nada más que un comentario. Un `~` o un `null` también son vacíos, pero están escritos. */
        private fun isEmpty(key: YamlNode): Boolean = EMPTY_VALUE.matches(text.substring(colon(key), lineEnd(key)))

        private fun colon(key: YamlNode): Int = text.indexOf(':', offset(key))

        private fun lineEnd(key: YamlNode): Int = text.indexOf('\n', offset(key))

        private fun edit(at: Int, inserted: String) {
            if (at < 0) broken = true else edits += at to inserted
        }

        private fun char(at: Int): Char? = text.getOrNull(at)

        /** La sangría de lo que empieza en [at]. */
        private fun before(at: Int): String = text.substring(lineStarts.last { it <= at }, at)

        private fun offset(node: YamlNode): Int = lineStarts[node.location.line - 1] + node.location.column - 1
    }

    private val EMPTY_VALUE = Regex(""":\s*(#.*)?""")
}
