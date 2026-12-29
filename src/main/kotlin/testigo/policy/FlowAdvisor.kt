package testigo.policy

import testigo.util.displayFrom
import java.io.IOException
import java.nio.file.Path

/**
 * Algo que no detiene la corrida pero casi siempre es un error del flow. [message] sigue a la ruta («flows/login.yaml:9 usa …»)
 * y [fix] dice qué hacer. [more]: en cuántos lugares más pasa lo mismo.
 */
data class FlowWarning(val file: Path, val line: Int?, val message: String, val fix: String, val more: Int = 0) {
    /** Lo que pasa, con su lugar: `flows/login.yaml:9 (y 2 lugares más) usa ${USER}, que no tiene valor…`. */
    fun title(cwd: Path): String {
        val others = when (more) {
            0 -> ""
            1 -> " (y 1 lugar más)"
            else -> " (y $more lugares más)"
        }
        return file.displayFrom(cwd) + (line?.let { ":$it" } ?: "") + "$others $message"
    }

    fun text(cwd: Path): String = "${title(cwd)}. $fix."
}

/** Un documento YAML ya leído. [lineOffset]: cuántas líneas del archivo hay antes. */
internal class ParsedDocument(val tree: TreeNode, val lineOffset: Int)

/**
 * Recorre los flows como Maestro, de cada uno a sus subflows y con las variables que ve cada archivo, y avisa de lo que Maestro
 * acepta sin decir nada: una variable sin valor, un `env` que gana a `--env`, un subflow que se puede saltar sus comandos y un
 * enlace que lleva un valor afuera.
 *
 * Qué variables ve cada archivo, comprobado con Maestro 2.11.0: las de `-e`, las que ve quien lo llama, las del `env` de su
 * `runFlow` y las de su propia configuración, que ganan. Las de un mismo `env` no se ven entre sí, y al volver del subflow las
 * suyas ya no están.
 */
internal class FlowAdvisor(private val documents: Map<Path, List<ParsedDocument>>, variables: List<FlowVariable>) {
    private val supplied = variables.associate { it.name to it.value }
    private val undefined = linkedMapOf<String, LinkedHashSet<Pair<Path, Int>>>()
    private val others = linkedSetOf<FlowWarning>()
    private val visited = mutableSetOf<Triple<Path, Set<String>, Boolean>>()

    fun warnings(flows: List<Path>): List<FlowWarning> {
        flows.forEach { visit(it.toAbsolutePath().normalize(), supplied.keys, subflow = false) }
        return undefined.map { (name, places) ->
            val (file, line) = places.first()
            FlowWarning(
                file, line, "usa \${$name}, que no tiene valor: Maestro escribirá «undefined»", "Ponla en .env.testigo o pásala con --env",
                places.size - 1,
            )
        } + others
    }

    private fun visit(file: Path, scope: Set<String>, subflow: Boolean) {
        val header = documents[file]?.firstOrNull() ?: return
        if (!visited.add(Triple(file, scope, subflow))) return
        val config = header.tree as? TreeMap
        val env = config?.value("env") as? TreeMap
        val inner = scope + env.names()
        val walker = Walker(file, header.lineOffset)
        env?.let {
            walker.walk(it, scope)
            overriding(file, header.lineOffset, it)
        }
        for (hook in listOf("onFlowStart", "onFlowComplete")) config?.value(hook)?.let { walker.walk(it, inner) }
        if (subflow) config?.let { skippable(file, header.lineOffset, it) }
        documents.getValue(file).drop(1).forEach { Walker(file, it.lineOffset).walk(it.tree, inner) }
    }

    private fun overriding(file: Path, lineOffset: Int, env: TreeMap) {
        for ((key, value) in env.entries) {
            if (value !is TreeScalar || "\${" in value.text || supplied[key.text].let { it == null || it == value.text }) continue
            others += FlowWarning(
                file, lineOffset + key.line, "fija ${key.text} en su env, que gana a --env y a .env.testigo: el valor que le pasas no se usa",
                "Si es un valor por defecto, escribe ${key.text}: \${${key.text} || '…'}",
            )
        }
    }

    /** Dentro de un `runFlow`, Maestro corre los comandos solo si algo de `onFlowStart` cambió el dispositivo. Si no, sigue en verde. */
    private fun skippable(file: Path, lineOffset: Int, config: TreeMap) {
        val (key, hook) = config.entries.firstOrNull { it.first.text == "onFlowStart" } ?: return
        if (hook !is TreeList || hook.items.isEmpty() || !hook.items.all(::mayChangeNothing)) return
        others += FlowWarning(
            file, lineOffset + key.line,
            "es un subflow y su onFlowStart puede no cambiar nada en el dispositivo: si pasa, Maestro se salta los demás comandos sin avisar",
            "Pasa esos comandos debajo del ---",
        )
    }

    private fun mayChangeNothing(command: TreeNode): Boolean {
        if (command is TreeScalar) return command.text in PASSIVE
        val (name, options) = (command as? TreeMap)?.entries?.singleOrNull() ?: return false
        val conditional = options is TreeMap && (options.value("when") != null || (options.value("optional") as? TreeScalar)?.text == "true")
        val inline = (options as? TreeMap)?.value("commands") as? TreeList
        return conditional || name.text in PASSIVE || inline?.items?.all(::mayChangeNothing) == true
    }

    private inner class Walker(private val file: Path, private val lineOffset: Int) {
        fun walk(node: TreeNode, scope: Set<String>) {
            when (node) {
                is TreeMap -> node.entries.forEach { (key, value) -> entry(key, value, scope) }
                is TreeList -> node.items.forEach { walk(it, scope) }
                is TreeScalar -> scalar(node, scope)
                is TreeNull -> Unit
            }
        }

        private fun entry(key: TreeScalar, value: TreeNode, scope: Set<String>) {
            scalar(key, scope)
            when {
                key.text == "runFlow" || key.text == "retry" -> call(value, scope)
                // Una condición con una variable sin valor es falsa: así se escribe un paso opcional.
                key.text in CONDITIONS && value is TreeScalar -> Unit
                else -> {
                    if (key.text == "openLink") link(if (value is TreeMap) value.value("link") else value)
                    walk(value, scope)
                }
            }
        }

        private fun call(value: TreeNode, scope: Set<String>) {
            if (value is TreeScalar) return subflow(value.text, scope)
            val options = value as? TreeMap ?: return
            val inner = scope + (options.value("env") as? TreeMap).names()
            for ((key, option) in options.entries) {
                when (key.text) {
                    "file" -> if (option is TreeScalar) subflow(option.text, inner)
                    "commands" -> walk(option, inner)
                    else -> entry(key, option, scope)
                }
            }
        }

        private fun subflow(target: String, scope: Set<String>) {
            val written = file.resolveSibling(target)
            // En una carpeta enlazada, la revisión puede haber leído el archivo por su ruta real.
            val known = written.normalize().takeIf { it in documents } ?: try {
                written.toRealPath()
            } catch (_: IOException) {
                return
            }
            visit(known, scope, subflow = true)
        }

        private fun link(target: TreeNode?) {
            if (target !is TreeScalar || "\${" !in target.text) return
            val host = WEB_LINK.find(target.text)?.groupValues?.get(1) ?: return
            if (host.substringBefore(':').lowercase() in LOCAL) return
            others += FlowWarning(
                file, lineOffset + target.line,
                "abre un enlace a ${if ("\${" in host) "una web" else host} con el valor de una variable: ese valor sale del dispositivo",
                "Revisa que no sea una clave ni un dato personal",
            )
        }

        private fun scalar(node: TreeScalar, scope: Set<String>) {
            for (expression in JsExpressions.extract(node.text)) {
                val name = expression.trim()
                if (NAME.matches(name) && name !in scope && name !in GLOBALS && !name.startsWith("MAESTRO_")) {
                    undefined.getOrPut(name) { linkedSetOf() } += file to lineOffset + node.line
                }
            }
        }
    }

    private fun TreeMap.value(name: String): TreeNode? = entries.firstOrNull { it.first.text == name }?.second

    private fun TreeMap?.names(): Set<String> = this?.entries.orEmpty().map { it.first.text }.toSet()

    private companion object {
        /** Solo un nombre: `${X || 'y'}` y `${typeof X}` ya cuentan con que falte. */
        val NAME = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
        val GLOBALS = setOf("http", "faker", "output", "maestro", "json", "relativePoint", "undefined", "null", "true", "false")
        val CONDITIONS = setOf("true", "assertTrue", "condition")
        val WEB_LINK = Regex("""^\s*https?://([^/?#\s]*)""", RegexOption.IGNORE_CASE)
        val LOCAL = setOf("localhost", "127.0.0.1", "10.0.2.2")

        /** Los comandos con los que, para Maestro, nada cambió en el dispositivo. */
        val PASSIVE = setOf(
            "assertVisible", "assertNotVisible", "assertTrue", "extendedWaitUntil", "assertScreenshot", "assertDarkMode", "assertLightMode",
            "takeScreenshot", "copyTextFrom", "setClipboard", "setPermissions", "startRecording", "stopRecording",
        )
    }
}
