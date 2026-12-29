package testigo.policy

import testigo.config.EnvFile
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/** Regla de la política local-only que incumple un flow. */
enum class PolicyRule(val label: String) {
    AI_COMMAND("comando de IA"),
    EXTERNAL_NETWORK("red externa"),
    CREDENTIAL("credencial en el flow"),
    UNVERIFIABLE("no verificable"),
}

/** Una violación, con archivo y línea. El mensaje nunca incluye el valor de una credencial. */
data class PolicyViolation(val file: Path, val line: Int?, val rule: PolicyRule, val message: String)

/**
 * Un archivo que Maestro no acepta: le falta la configuración (`appId` y `---`), que exige en cada archivo, también en los
 * subflows, o un comando está mal armado. No es de la política: la corrida termina con 2, no con 3. [fix] dice qué hacer y
 * [snippet], qué escribir.
 */
data class FlowProblem(val file: Path, val line: Int?, val message: String, val fix: String, val snippet: List<String>)

/** Una variable de los flows y de dónde sale: el archivo de variables, o `--env`. */
class FlowVariable(val name: String, val value: String, val source: Path) {
    override fun toString(): String = "FlowVariable(name=$name, source=$source)"
}

data class LintResult(
    val checkedFiles: List<Path>,
    val violations: List<PolicyViolation>,
    val problems: List<FlowProblem> = emptyList(),
    val warnings: List<FlowWarning> = emptyList(),
) {
    /** Cumple la política local-only. Los [problems] se revisan aparte. */
    val passed: Boolean get() = violations.isEmpty()
}

/** Resultado de la política para una corrida: el lint y las variables del shell que el runner quitará. */
data class PolicyReport(val lint: LintResult, val removedEnv: List<String>)

/**
 * Lint de la política local-only. Revisa cada flow, sus subflows (`runFlow` y `retry` con `file`), sus scripts (`runScript`)
 * y cada expresión `${…}`, también las que traen los valores de las variables, y bloquea:
 * - los comandos de IA (`assertWithAI`, `assertNoDefectsWithAI`, `extractTextWithAI` y cualquier `*WithAI`);
 * - `http` en JavaScript hacia un host que no sea localhost;
 * - un flow web (`url`): Maestro lo corre en un Chrome de esta máquina, que no pasa por el proxy cerrado;
 * - credenciales escritas en el YAML.
 * Lo que no puede verificar (una ruta dinámica, un archivo que no existe, un script que no entiende) también es violación.
 *
 * Revisa además que cada archivo YAML, subflows incluidos, tenga la forma que Maestro exige: la configuración con `appId`,
 * `---` y los comandos, cada uno con una sola clave. Sin eso Maestro falla antes de ejecutar nada.
 */
class FlowLinter internal constructor(private val parser: YamlTreeParser) {

    constructor() : this(KamlTreeParser())

    /**
     * [appId] es el que se sugiere escribir en un archivo sin configuración, si no hay uno mejor: para un subflow, se usa el
     * del flow que lo llama; si no, este; si no, el primero que declare algún flow. [variables] son las que se le pasan a Maestro.
     * [skipped] son los flows que `--tags` deja fuera: de esos solo se revisa que se puedan leer sus tags.
     */
    fun lint(
        flows: List<Path>,
        appId: String? = null,
        variables: List<FlowVariable> = emptyList(),
        skipped: List<Path> = emptyList(),
    ): LintResult {
        val run = Run()
        flows.forEach { run.yamlFile(it.toAbsolutePath().normalize(), parentAppId = null) }
        skipped.forEach { run.skippedFlow(it.toAbsolutePath().normalize()) }
        variables.forEach(run::variable)
        val suggested = appId ?: run.declaredAppIds.firstOrNull() ?: PLACEHOLDER_APP_ID
        val warnings = FlowAdvisor(run.documents, variables).warnings(flows)
        return LintResult(run.checked.toList(), run.violations.distinct(), run.problems.map { it(suggested) }, warnings)
    }

    private enum class Shape { EMPTY, NO_CONFIG, NO_APP_ID, NO_SEPARATOR, NO_COMMANDS }

    private data class ShapeIssue(val file: Path, val line: Int?, val shape: Shape, val appId: String?) {
        fun problem(fallback: String): FlowProblem {
            val id = appId ?: fallback
            return when (shape) {
                Shape.EMPTY -> FlowProblem(
                    file, null, "está vacío; Maestro necesita la configuración (appId y ---) y los comandos", "Escribe, por ejemplo:",
                    listOf("appId: $id", "---", "- launchApp"),
                )
                Shape.NO_CONFIG -> FlowProblem(
                    file, null, "no empieza con la configuración (appId y ---), que Maestro exige en cada archivo, también en los subflows",
                    "Agrega al inicio:", listOf("appId: $id", "---"),
                )
                Shape.NO_APP_ID -> FlowProblem(
                    file, line, "la configuración no tiene appId, que Maestro exige en cada archivo, también en los subflows",
                    "Agrega en la configuración, antes del ---:", listOf("appId: $id"),
                )
                Shape.NO_SEPARATOR -> FlowProblem(
                    file, null, "tiene la configuración, pero le falta el --- y los comandos",
                    "Agrega debajo de la configuración una línea con --- y, después, los comandos.", emptyList(),
                )
                Shape.NO_COMMANDS -> FlowProblem(
                    file, null, "no tiene comandos después del ---", "Agrega los comandos debajo del ---.", emptyList(),
                )
            }
        }
    }

    private inner class Run {
        val checked = linkedSetOf<Path>()

        /** Un mismo archivo puede llamarse como subflow y como script: se revisa de las dos formas. */
        private val read = mutableSetOf<Pair<Path, String>>()
        val violations = mutableListOf<PolicyViolation>()

        /** Cada uno recibe el appId que se sugiere si no hay uno mejor: se sabe recién al terminar. */
        val problems = mutableListOf<(String) -> FlowProblem>()
        val declaredAppIds = linkedSetOf<String>()

        /** Los documentos de cada YAML revisado, si se pudo leer su configuración. */
        val documents = mutableMapOf<Path, MutableList<ParsedDocument>>()

        /** [parentAppId]: el appId del flow que llama a este archivo con runFlow, para sugerirlo si a este le falta. */
        fun yamlFile(file: Path, parentAppId: String?) {
            val text = read(file, "yaml")?.removePrefix(EnvFile.BOM) ?: return
            text.indexOfAny(INVISIBLE_BREAKS).takeIf { it >= 0 }?.let { index ->
                addViolation(
                    file, text.take(index).lines().size, PolicyRule.UNVERIFIABLE,
                    "trae un salto de línea invisible (U+%04X): Maestro puede leer ahí un comando que la revisión no ve. Bórralo".format(text[index].code),
                )
            }
            val documents = YamlDocuments.split(text)
            if (documents.isEmpty()) problems += ShapeIssue(file, null, Shape.EMPTY, parentAppId)::problem
            var appId = parentAppId
            documents.forEachIndexed { index, document ->
                val tree = try {
                    parser.parse(document.text)
                } catch (e: YamlSyntaxException) {
                    addViolation(file, document.firstLine + e.line - 1, PolicyRule.UNVERIFIABLE, "YAML inválido, no se puede revisar: ${cause(e, document)}")
                    return@forEachIndexed
                }
                if (index == 0) this.documents[file] = mutableListOf()
                this.documents[file]?.add(ParsedDocument(tree, document.firstLine - 1))
                if (index == 0) {
                    val declared = (tree as? TreeMap)?.let(::declaredAppId)
                    declared?.let { declaredAppIds += it }
                    (tree as? TreeMap)?.let(::webUrl)?.let {
                        addViolation(
                            file, document.firstLine + it.line - 1, PolicyRule.EXTERNAL_NETWORK,
                            "`url` lo hace un flow web: Maestro abriría un Chrome en esta máquina, fuera de la política. testigo prueba apps Android: usa `appId`",
                        )
                    }
                    appId = declared ?: parentAppId
                    shape(tree, documents.size, text.lines().any(YamlDocuments::isSeparator), document.firstLine - 1)
                        ?.let { problems += ShapeIssue(file, it.second, it.first, parentAppId)::problem }
                    header(file, tree, document.firstLine - 1)
                } else if (index == 1) {
                    commands(file, tree, document.firstLine - 1)
                }
                Walker(file, document.firstLine - 1, appId).walk(tree)
            }
        }

        /** Un flow que `--tags` deja fuera. Si sus tags no se pueden leer, no se sabe si había que correrlo. */
        fun skippedFlow(file: Path) {
            val text = read(file, "tags")?.removePrefix(EnvFile.BOM) ?: return
            val document = YamlDocuments.split(text).firstOrNull() ?: return
            try {
                header(file, parser.parse(document.text), document.firstLine - 1, hooks = false)
            } catch (e: YamlSyntaxException) {
                problem(file, document.firstLine + e.line - 1, "YAML inválido: no se pueden leer sus tags para saber si va en esta corrida", "${cause(e, document)}.")
            }
        }

        private fun cause(error: YamlSyntaxException, document: YamlDocuments.Document): String =
            YamlCause.explain(error.message.orEmpty(), document.text.lines().getOrNull(error.line - 1).orEmpty())

        private fun problem(file: Path, line: Int, message: String, fix: String, snippet: List<String> = emptyList()) {
            problems += { _ -> FlowProblem(file, line, message, fix, snippet) }
        }

        /** `name` y `tags`, que Maestro lee antes de empezar, y los comandos de los hooks. */
        private fun header(file: Path, config: TreeNode, lineOffset: Int, hooks: Boolean = true) {
            for ((key, value) in (config as? TreeMap)?.entries.orEmpty()) {
                val line = lineOffset + key.line
                when (key.text) {
                    "name" -> if (value !is TreeScalar && value !is TreeNull) {
                        problem(file, line, "name va con un solo texto, no con una lista ni con claves debajo", "Escribe, por ejemplo:", listOf("name: abrir_app"))
                    }
                    "tags" -> if (value !is TreeNull && (value as? TreeList)?.items?.all { it is TreeScalar } != true) {
                        problem(
                            file, line, "tags va con una lista, aunque sea de uno; Maestro no lo acepta de otra forma", "Escribe:",
                            listOf("tags: [${(value as? TreeScalar)?.text ?: "smoke"}]"),
                        )
                    }
                    "onFlowStart", "onFlowComplete" -> if (hooks && value !is TreeNull) commands(file, value, lineOffset)
                }
            }
        }

        /** Una lista donde cada comando lleva una sola clave, y sus opciones debajo con más sangría. */
        private fun commands(file: Path, node: TreeNode, lineOffset: Int) {
            if (node !is TreeList) {
                val written = (node as? TreeMap)?.entries?.firstOrNull()?.first?.text ?: (node as? TreeScalar)?.text?.takeIf { it.all(Char::isLetter) }
                problem(
                    file, lineOffset + node.line, "los comandos van en una lista, cada uno con su guion",
                    "Agrega el guion a cada comando:", listOf("- ${written ?: "launchApp"}" + if (node is TreeMap) ": …" else ""),
                )
                return
            }
            for (item in node.items) {
                val entries = (item as? TreeMap)?.entries ?: continue
                val (command, options) = entries.firstOrNull() ?: continue
                val line = lineOffset + command.line
                when {
                    entries.size > 1 -> problem(
                        file, lineOffset + entries[1].first.line, "${entries[1].first.text} queda al lado de ${command.text}, como si fuera otro comando",
                        "Dale más sangría si es una opción de ${command.text}, o un guion si es otro comando:",
                        listOf("- ${command.text}:", "    ${entries[1].first.text}: …"),
                    )
                    options is TreeNull -> problem(
                        file, line, "${command.text}: no lleva nada después de los dos puntos",
                        "Escribe su valor o, si el comando no lleva ninguno, como back, quita los dos puntos.",
                    )
                    options is TreeMap -> options.entries.filter { it.first.text == "commands" && it.second !is TreeNull }.forEach { commands(file, it.second, lineOffset) }
                }
            }
        }

        /** Lo que le falta al archivo según su primer documento, con la línea donde mirar; null si tiene la forma de Maestro. */
        private fun shape(first: TreeNode, documents: Int, separated: Boolean, lineOffset: Int): Pair<Shape, Int?>? = when {
            first !is TreeMap -> Shape.NO_CONFIG to null
            declaredAppId(first) == null && webUrl(first) == null -> Shape.NO_APP_ID to lineOffset + (first.entries.firstOrNull()?.first ?: first).line
            !separated -> Shape.NO_SEPARATOR to null
            documents < 2 -> Shape.NO_COMMANDS to null
            else -> null
        }

        private fun declaredAppId(config: TreeMap): String? =
            (config.entries.firstOrNull { it.first.text == "appId" }?.second as? TreeScalar)?.text?.takeIf { it.isNotBlank() }

        private fun webUrl(config: TreeMap): TreeNode? = config.entries.firstOrNull { it.first.text == "url" && it.second !is TreeNull }?.first

        fun jsFile(file: Path) {
            val code = read(file, "js") ?: return
            JsPolicy.check(code).forEach { addViolation(file, it.line, it.rule, it.message) }
        }

        /** Maestro ejecuta los `${…}` del valor de una variable. El mensaje no dice qué hay en ella: suele ser una clave. */
        fun variable(variable: FlowVariable) {
            JsExpressions.extract(variable.value).flatMap { JsPolicy.check(it) }.map { it.rule }.distinct().forEach { rule ->
                val problem = if (rule == PolicyRule.UNVERIFIABLE) "no se puede revisar" else "usa la red"
                addViolation(
                    variable.source, null, rule,
                    "el valor de `${variable.name}` trae una expresión \${…}, que Maestro ejecuta, y $problem. Si es solo texto, escribe \\\${ en vez de \${",
                )
            }
        }

        /** Lee el archivo la primera vez; null si ya se revisó como [type] o no se pudo leer. */
        private fun read(file: Path, type: String): String? {
            checked.add(file)
            if (!read.add(file to type)) return null
            return try {
                file.readText()
            } catch (e: IOException) {
                addViolation(file, null, PolicyRule.UNVERIFIABLE, "no se pudo leer el archivo: revisa sus permisos y que siga ahí")
                null
            }
        }

        fun addViolation(file: Path, line: Int?, rule: PolicyRule, message: String) {
            violations += PolicyViolation(file, line, rule, message)
        }

        private inner class Walker(private val file: Path, private val lineOffset: Int, private val appId: String?) {
            private val dir: Path = file.parent

            fun walk(node: TreeNode) {
                when (node) {
                    is TreeMap -> node.entries.forEach { (key, value) -> entry(key, value) }
                    is TreeList -> list(node)
                    is TreeScalar -> scalar(node)
                    is TreeNull -> Unit
                }
            }

            private fun entry(key: TreeScalar, value: TreeNode) {
                val name = key.text
                if (isAiCommand(name)) add(key, PolicyRule.AI_COMMAND, aiMessage(name))
                when (name) {
                    "runFlow" -> reference(value, name) { yamlFile(it, appId) }
                    // Sin forma corta: solo `retry: { file: … }` o con los comandos en línea.
                    "retry" -> if (value is TreeMap) reference(value, name) { yamlFile(it, appId) }
                    "runScript" -> reference(value, name) { jsFile(it) }
                    "env" -> if (value is TreeMap) env(value)
                }
                // Maestro también evalúa las claves: `arguments: { "${…}": 1 }`.
                scalar(key)
                walk(value)
            }

            /** Lista de comandos: además del recorrido normal, detecta texto fijo escrito en un campo de contraseña. */
            private fun list(node: TreeList) {
                var secretField: String? = null
                for (item in node.items) {
                    if (item is TreeScalar && isAiCommand(item.text)) add(item, PolicyRule.AI_COMMAND, aiMessage(item.text))
                    val command = (item as? TreeMap)?.entries?.singleOrNull()
                    val argument = command?.second
                    when (command?.first?.text) {
                        "tapOn" -> secretField = argument?.let(::secretSelector)
                        "inputText" -> {
                            val value = argument?.let(::inputTextValue)
                            if (secretField != null && value != null && isLiteral(value.text)) {
                                add(
                                    value,
                                    PolicyRule.CREDENTIAL,
                                    "inputText escribe un texto fijo en el campo `$secretField`; usa una variable de .env.testigo " +
                                        "(si no pide una credencial, selecciónalo de otra forma)",
                                )
                            }
                            secretField = null
                        }
                    }
                    walk(item)
                }
            }

            private fun scalar(node: TreeScalar) {
                for (expression in JsExpressions.extract(node.text)) {
                    JsPolicy.check(expression).forEach { add(node, it.rule, it.message) }
                }
                if (TOKEN_PATTERNS.any { it.containsMatchIn(node.text) }) {
                    add(node, PolicyRule.CREDENTIAL, "parece un token o una clave escrita en el flow; usa una variable de .env.testigo")
                }
            }

            private fun env(map: TreeMap) {
                for ((key, value) in map.entries) {
                    if (value is TreeScalar && isSecretName(key.text) && (isLiteral(value.text) || hasLiteralFallback(value.text))) {
                        add(
                            value,
                            PolicyRule.CREDENTIAL,
                            "`${key.text}` tiene un valor escrito en el flow; usa \${${key.text}} y ponlo en .env.testigo " +
                                "(si no es una credencial, cámbiale el nombre)",
                        )
                    }
                }
            }

            /** `runFlow`, `retry` o `runScript` con archivo: lo revisa también. Los comandos en línea los cubre [walk]. */
            private fun reference(value: TreeNode, command: String, next: (Path) -> Unit) {
                val target = when (value) {
                    is TreeScalar -> value
                    is TreeMap -> value.entries.firstOrNull { it.first.text == "file" }?.second as? TreeScalar ?: return
                    else -> return
                }
                if (target.text.contains("\${")) {
                    val several = if (command == "runFlow") "; para elegir entre varias, un runFlow con when por cada una" else ""
                    add(target, PolicyRule.UNVERIFIABLE, "$command con una ruta dinámica (${target.text}), que no se puede revisar: escribe la ruta fija$several")
                    return
                }
                val real = realPath(dir.resolve(target.text))
                if (real?.isRegularFile() != true) {
                    add(target, PolicyRule.UNVERIFIABLE, "$command apunta a un archivo que no existe: ${target.text} (la ruta se busca desde la carpeta de este archivo)")
                    return
                }
                // En una carpeta enlazada, `../x` sale de la carpeta real, no de la del enlace: puede ser otro archivo.
                val written = dir.resolve(target.text).normalize()
                when (realPath(written)) {
                    real -> next(written)
                    null -> next(real)
                    else -> add(target, PolicyRule.UNVERIFIABLE, "$command pasa por una carpeta enlazada y puede ser uno de dos archivos: ${target.text}. Escribe la ruta sin pasar por el enlace")
                }
            }

            private fun realPath(path: Path): Path? = try {
                path.toRealPath()
            } catch (e: IOException) {
                null
            }

            private fun add(node: TreeNode, rule: PolicyRule, message: String) =
                addViolation(file, lineOffset + node.line, rule, message)
        }
    }

    internal companion object {
        /** Lo que se sugiere como appId cuando ningún flow declara uno. */
        const val PLACEHOLDER_APP_ID = "<applicationId de tu app>"

        private val SECRET_WORDS = setOf(
            "password", "passwd", "pass", "pwd", "secret", "token", "apikey", "pin", "otp", "cvv", "cvc",
            "clave", "contrasena", "contraseña",
        )
        private val SECRET_FRAGMENTS = listOf("password", "secret", "token", "apikey", "contrase")

        /** Texto de un selector que indica un campo de contraseña, PIN, token… */
        private val SECRET_FIELD =
            Regex("password|passwd|passcode|contrase|clave|secret|token|(^|[^a-z])(pass|pwd|pin|otp|cvv|cvc)([^a-z]|$)")

        /** Palabras y frases comunes que contienen una de las de arriba. Enteras: `secretaryPassword` no es una. */
        private val INNOCENT = Regex(
            "secretar(?:[ií]as?|ios?|iados?|y|ies|iats?|ial(?:es)?)(?![a-záéíóú])|(?<![a-z])(?:auto|en|c[oó]n)claves?(?![a-z])|palabras?[ _\u0000-]?claves?(?![a-z])|" +
                "clavel(?:es)?(?![a-z])|boarding[ _\u0000-]?pass(?![a-z])",
        )
        private val CAMEL = Regex("([a-z0-9])([A-Z])")

        /** Un selector en minúsculas y sin las palabras de [INNOCENT]. `conClave` son dos palabras, y `pinCode` sigue siendo una. */
        private fun plainWords(text: String): String =
            text.replace(CAMEL, "$1\u0000$2").lowercase().replace(INNOCENT, " ").replace("\u0000", "")

        /** Para YAML 1.1, que usa Maestro, cortan la línea; para el lector de la revisión, no. */
        private val INVISIBLE_BREAKS = charArrayOf('\u0085', '\u2028', '\u2029')
        private val FALLBACK_SYMBOLS = setOf("|", "||", "?", "??", ":")
        private val COMPARISONS = setOf("=", "==", "===", "!", "!=", "!==")
        private val SELECTOR_KEYS = setOf("id", "text", "label")

        private val TOKEN_PATTERNS = listOf(
            Regex("eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"), // JWT
            Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{16,}"),
            Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        )

        fun isAiCommand(name: String): Boolean =
            name.length > "WithAI".length && name.endsWith("WithAI", ignoreCase = true) && name.all { it.isLetter() }

        fun isSecretName(name: String): Boolean {
            val words = name.replace(CAMEL, "$1_$2")
                .lowercase()
                .replace(INNOCENT, " ")
                .split(Regex("[^a-z0-9ñ]+"))
                .filter { it.isNotEmpty() }
            val joined = words.joinToString("")
            return words.any { it in SECRET_WORDS } || SECRET_FRAGMENTS.any { it in joined }
        }

        fun isLiteral(text: String): Boolean = text.isNotBlank() && !text.contains("\${")

        /** `${PASSWORD || 'Secreta123'}`: un texto fijo que la expresión puede devolver tal cual. */
        fun hasLiteralFallback(text: String): Boolean = JsExpressions.extract(text).any { expression ->
            val tokens = runCatching { JsTokenizer.tokenize(expression) }.getOrDefault(emptyList())
            tokens.withIndex().any { (i, token) ->
                token.kind == JsToken.Kind.STRING && token.text.isNotBlank() &&
                    (i == 0 || tokens[i - 1].let { it.kind == JsToken.Kind.PUNCT && it.text in FALLBACK_SYMBOLS }) &&
                    tokens.getOrNull(i + 1)?.text !in COMPARISONS
            }
        }

        private fun secretSelector(selector: TreeNode): String? {
            val texts = when (selector) {
                is TreeScalar -> listOf(selector.text)
                is TreeMap -> selector.entries.filter { it.first.text in SELECTOR_KEYS }.mapNotNull { (it.second as? TreeScalar)?.text }
                else -> emptyList()
            }
            return texts.firstOrNull { SECRET_FIELD.containsMatchIn(plainWords(it)) }
        }

        /** `inputText: "x"` o `inputText: { text: "x" }`. */
        private fun inputTextValue(value: TreeNode): TreeScalar? = when (value) {
            is TreeScalar -> value
            is TreeMap -> value.entries.firstOrNull { it.first.text == "text" }?.second as? TreeScalar
            else -> null
        }

        private fun aiMessage(name: String) = "`$name` envía capturas de pantalla a un servicio de IA: usa assertVisible, assertScreenshot o copyTextFrom"
    }
}
