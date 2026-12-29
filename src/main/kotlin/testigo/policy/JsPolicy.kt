package testigo.policy

import java.net.URI

/**
 * Revisa el JavaScript de un flow: archivos de `runScript` y expresiones `${…}`.
 * Solo permite `http.<método>(…)` hacia localhost, con la URL escrita al menos hasta la primera `/` después del host. Lo que no
 * puede verificar, lo bloquea.
 */
internal object JsPolicy {
    data class Finding(val line: Int, val rule: PolicyRule, val message: String)

    private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "[::1]", "::1")

    /** Globales que salen a la red o permiten esconder código al análisis. */
    private val BLOCKED = mapOf(
        "fetch" to PolicyRule.EXTERNAL_NETWORK,
        "XMLHttpRequest" to PolicyRule.EXTERNAL_NETWORK,
        "WebSocket" to PolicyRule.EXTERNAL_NETWORK,
        "Java" to PolicyRule.UNVERIFIABLE,
        "Packages" to PolicyRule.UNVERIFIABLE,
        "eval" to PolicyRule.UNVERIFIABLE,
        "Function" to PolicyRule.UNVERIFIABLE,
        "import" to PolicyRule.UNVERIFIABLE,
        "Reflect" to PolicyRule.UNVERIFIABLE,
        // De GraalJS: ejecutan el código que reciben.
        "load" to PolicyRule.UNVERIFIABLE,
        "loadWithNewGlobal" to PolicyRule.UNVERIFIABLE,
    )

    /**
     * Objetos a través de los cuales `x.http` sigue siendo el cliente http global. En Maestro 2.11.0 solo existe `globalThis`
     * (`this` es undefined, porque corre en modo estricto), pero no cuesta cubrir los demás.
     */
    private val GLOBAL_OBJECTS = setOf("globalThis", "this", "self", "window", "global")

    private val BEFORE_LIST = setOf("(", "=", ":", "[", ";", "&", "|", "!")

    /** Lo que `globalThis` hereda de `Object` y puede devolverlo a él mismo. */
    private val INHERITED = setOf("valueOf", "toString", "toLocaleString", "hasOwnProperty", "isPrototypeOf", "propertyIsEnumerable")

    fun check(code: String): List<Finding> {
        val tokens = try {
            JsTokenizer.tokenize(code)
        } catch (e: JsSyntaxException) {
            return listOf(Finding(e.line, PolicyRule.UNVERIFIABLE, "no se puede analizar el script (${e.message}): corrígelo o escribe esa línea de otra forma"))
        }
        val findings = mutableListOf<Finding>()
        val constants = constants(tokens)
        for ((i, token) in tokens.withIndex()) {
            when (token.kind) {
                JsToken.Kind.IDENT -> {
                    if (isConstructorAccess(tokens, i)) findings += constructorFinding(token.line)
                    if (isPropertyOfAnotherObject(tokens, i) || isObjectKey(tokens, i) || isMethodDefinition(tokens, i)) continue
                    when (token.text) {
                        "http" -> checkHttp(tokens, i, constants)?.let(findings::add)
                        // `globalThis.x` se sigue; guardarlo, `globalThis[…]` o `globalThis.valueOf` esconden a qué se accede.
                        "globalThis" -> if (!tokens.isSymbol(i + 1, ".") || tokens.getOrNull(i + 2)?.text.orEmpty().let { it in INHERITED || it.startsWith("__") }) {
                            findings += Finding(token.line, PolicyRule.UNVERIFIABLE, "uso de `globalThis` que no se puede verificar; usa el nombre directo")
                        }
                        in BLOCKED -> {
                            val rule = BLOCKED.getValue(token.text)
                            val instead = if (rule == PolicyRule.EXTERNAL_NETWORK) "usa http.get con una URL de localhost" else "quítalo"
                            findings += Finding(
                                token.line, rule, "`${token.text}` no está permitido en los scripts de los flows: $instead o, si es un nombre tuyo, cámbialo",
                            )
                        }
                    }
                }
                JsToken.Kind.STRING -> {
                    // `['http', 'https'].includes(x)` es una lista, no un acceso.
                    val indirect = tokens.isSymbol(i - 1, "[") && !startsList(tokens, i - 1)
                    if (token.text == "constructor") {
                        findings += constructorFinding(token.line)
                    } else if (indirect && tokens.getOrNull(i - 2)?.text != "globalThis" && (token.text == "http" || token.text in BLOCKED)) {
                        findings += Finding(token.line, PolicyRule.UNVERIFIABLE, "acceso indirecto a `${token.text}` que no se puede verificar; usa el nombre directo")
                    }
                }
                else -> Unit
            }
        }
        return findings
    }

    private fun checkHttp(tokens: List<JsToken>, i: Int, constants: Map<String, String>): Finding? {
        val line = tokens[i].line
        val method = tokens.getOrNull(i + 2)
        if (!tokens.isSymbol(i + 1, ".") || method?.kind != JsToken.Kind.IDENT || !tokens.isSymbol(i + 3, "(")) {
            return Finding(
                line,
                PolicyRule.UNVERIFIABLE,
                "uso de `http` que no se puede verificar; solo se permite http.<método>('http://127.0.0.1:…')",
            )
        }
        val call = "http.${method.text}"
        val url = JsUrl.read(tokens, i + 4, constants)?.let { if (it.complete) it.text else AUTHORITY.find(it.text)?.groupValues?.get(1) }
            ?: return Finding(
                line,
                PolicyRule.UNVERIFIABLE,
                "$call con una URL dinámica: escribe el texto fijo hasta la primera / después del host, como 'http://localhost:8080/' + id",
            )
        val host = hostOf(url)
            ?: return Finding(line, PolicyRule.EXTERNAL_NETWORK, "$call con una URL sin un host válido: usa http://localhost:<puerto>/…")
        return if (host in LOCAL_HOSTS) {
            null
        } else {
            Finding(
                line,
                PolicyRule.EXTERNAL_NETWORK,
                "$call hacia $host; solo se permite localhost: pasa ese dato con --env, o sírvelo desde esta máquina",
            )
        }
    }

    /** Hasta donde ya no puede cambiar el host: lo que sigue a la primera `/` es la ruta. */
    private val AUTHORITY = Regex("""^\s*(https?://[^/?#\\\s]+)/""", RegexOption.IGNORE_CASE)

    /**
     * Las `const NOMBRE = '…'` del script, para seguir `http.get(BASE + '/x')`. Solo las de fuera de toda función y todo bloque, y
     * solo si el nombre no se define otra vez en ningún lugar: con un parámetro que se llame igual, la URL sería otra.
     */
    private fun constants(tokens: List<JsToken>): Map<String, String> {
        // Dentro de un `with`, un nombre puede ser la propiedad de un objeto.
        if (tokens.indices.any { tokens[it].isName("with") && !tokens.isSymbol(it - 1, ".") }) return emptyMap()
        var depth = 0
        val declared = mutableMapOf<String, Pair<Int, String>>()
        for ((i, token) in tokens.withIndex()) {
            if (token.kind == JsToken.Kind.PUNCT && token.text in OPENING) depth++
            if (token.kind == JsToken.Kind.PUNCT && token.text in CLOSING) depth--
            if (depth != 0 || !token.isName("const") || tokens.isSymbol(i - 1, ".")) continue
            val name = tokens.getOrNull(i + 1)?.takeIf { it.kind == JsToken.Kind.IDENT } ?: continue
            val value = tokens.getOrNull(i + 3)?.takeIf { it.kind == JsToken.Kind.STRING && it.template == null } ?: continue
            val next = tokens.getOrNull(i + 4)
            // En la línea que sigue, un símbolo seguiría la expresión: `'http://localhost'` y debajo `+ x`.
            val ends = next == null || tokens.isSymbol(i + 4, ";") ||
                (next.kind == JsToken.Kind.IDENT && next.startsLine && next.text !in setOf("in", "instanceof"))
            if (tokens.isSymbol(i + 2, "=") && ends) declared[name.text] = i + 1 to value.text
        }
        return declared.filter { (name, declaration) ->
            tokens.indices.all { it == declaration.first || !tokens[it].isName(name) || tokens.isSymbol(it - 1, ".") || isRead(tokens, it) }
        }.mapValues { it.value.second }
    }

    /**
     * El nombre de [i] solo se lee: se suma, es la URL de `http` o empieza el primer `${…}` de una plantilla. En cualquier otro
     * lugar podría ser donde se define (un parámetro, un `catch`, una desestructuración), y no se adivina.
     */
    private fun isRead(tokens: List<JsToken>, i: Int): Boolean {
        val before = tokens.getOrNull(i - 1)
        // `let B` y, en la línea siguiente, `+1`, son dos sentencias.
        if (before?.kind == JsToken.Kind.IDENT && before.text in DECLARING) return false
        val added = tokens.isSymbol(i + 1, "+") && !tokens.isSymbol(i + 2, "=")
        val url = tokens.isSymbol(i - 1, "(") && tokens.isSymbol(i - 3, ".") && tokens.getOrNull(i - 4)?.isName("http") == true &&
            !isPropertyOfAnotherObject(tokens, i - 4) && (added || tokens.isSymbol(i + 1, ")") || tokens.isSymbol(i + 1, ","))
        val interpolated = before?.template?.expressions?.first()?.let { it.size == 1 || added } == true
        return added || url || interpolated
    }

    /**
     * `load() {` en una clase o en un objeto. Un nombre, sus paréntesis y una `{` en la misma línea también son
     * `class A extends load(…) {`, que es una llamada: antes tiene que haber terminado otro miembro, o empezar las llaves.
     */
    private fun isMethodDefinition(tokens: List<JsToken>, i: Int): Boolean {
        var before = i - 1
        while (tokens.getOrNull(before)?.let { it.kind == JsToken.Kind.IDENT && it.text in MODIFIERS } == true || tokens.isSymbol(before, "*")) before--
        if (tokens.getOrNull(before)?.let { it.kind == JsToken.Kind.PUNCT && it.text in MEMBER_START } != true) return false
        if (enclosing(tokens, i) != "{" || !tokens.isSymbol(i + 1, "(") || isInTemplate(tokens, i)) return false
        var depth = 0
        for (index in i + 1 until tokens.size) {
            if (tokens.isSymbol(index, "(")) depth++
            // Con un salto de línea antes de la `{`, sería una llamada y un bloque aparte.
            if (tokens.isSymbol(index, ")") && --depth == 0) return tokens.isSymbol(index + 1, "{") && !tokens[index + 1].startsLine
        }
        return false
    }

    /** [i] está en un `${…}` de una plantilla: la lista no marca dónde termina, y la `{` que sigue puede ser de afuera. */
    private fun isInTemplate(tokens: List<JsToken>, i: Int): Boolean =
        (0 until i).any { start -> tokens[start].template?.let { i <= start + it.size } == true }

    /** El paréntesis, corchete o llave que sigue abierto en [i]. */
    private fun enclosing(tokens: List<JsToken>, i: Int): String? {
        var depth = 0
        for (index in i - 1 downTo 0) {
            if (tokens[index].kind != JsToken.Kind.PUNCT) continue
            if (tokens[index].text in CLOSING) depth++
            if (tokens[index].text in OPENING && --depth < 0) return tokens[index].text
        }
        return null
    }

    private fun JsToken.isName(name: String): Boolean = kind == JsToken.Kind.IDENT && text == name

    private val MODIFIERS = setOf("async", "get", "set", "static")
    private val MEMBER_START = setOf("{", "}", ",", ";")
    private val DECLARING = setOf("let", "var", "const", "function", "class", "import", "async", "static", "get", "set")
    private val OPENING = setOf("(", "[", "{")
    private val CLOSING = setOf(")", "]", "}")

    private fun hostOf(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        return uri.host?.lowercase()
    }

    /** `algo.http` no es el cliente global, salvo que `algo` sea `globalThis`, `this`… */
    private fun isPropertyOfAnotherObject(tokens: List<JsToken>, i: Int): Boolean {
        if (!tokens.isSymbol(i - 1, ".")) return false
        val owner = tokens.getOrNull(i - 2)
        return !(owner?.kind == JsToken.Kind.IDENT && owner.text in GLOBAL_OBJECTS)
    }

    /** El `[` de [i] abre una lista: lo que hay antes no puede ser un objeto. Ante la duda, es un acceso. */
    private fun startsList(tokens: List<JsToken>, i: Int): Boolean =
        i == 0 || tokens[i - 1].let { it.kind == JsToken.Kind.PUNCT && it.text in BEFORE_LIST }

    /** `{ http: 1 }`: una clave de objeto, no el cliente. */
    private fun isObjectKey(tokens: List<JsToken>, i: Int): Boolean =
        tokens.isSymbol(i + 1, ":") && (tokens.isSymbol(i - 1, "{") || tokens.isSymbol(i - 1, ","))

    /**
     * `x.constructor("código")`, `{constructor: c} = x`: el constructor de una función compila texto. Se permiten el de una
     * clase (`constructor(a) {`) y `x.constructor.name`, que solo da un nombre.
     */
    private fun isConstructorAccess(tokens: List<JsToken>, i: Int): Boolean {
        if (tokens[i].text != "constructor") return false
        return if (tokens.isSymbol(i - 1, ".")) {
            !(tokens.isSymbol(i + 1, ".") && tokens.getOrNull(i + 2)?.text == "name")
        } else {
            !tokens.isSymbol(i + 1, "(")
        }
    }

    private fun constructorFinding(line: Int) =
        Finding(line, PolicyRule.UNVERIFIABLE, "`constructor` permite ejecutar código que no se puede revisar; usa la clase por su nombre")
}

/** Extrae las expresiones `${…}` de un texto del YAML: Maestro evalúa cada una como JavaScript. */
internal object JsExpressions {
    /** La misma expresión de Maestro: llega hasta la última `}` antes del siguiente `$`, también si la primera ya cierra. */
    private val EXPRESSION = Regex("""(?<!\\)\$\{([^$]*)\}""")

    fun extract(text: String): List<String> = EXPRESSION.findAll(text).map { it.groupValues[1] }.toList()
}

internal class JsSyntaxException(message: String, val line: Int) : Exception(message)

/** Lo fijo de una URL: entera si [complete]; si no, el comienzo, hasta lo primero que no se conoce. */
internal data class JsUrl(val text: String, val complete: Boolean) {
    companion object {
        /**
         * El argumento que empieza en [start], hasta su `,` o su `)`: textos, plantillas y [constants] unidos con `+`. null si es
         * otra cosa: en `'http://localhost/' + x || otra`, el comienzo no dice adónde va.
         */
        fun read(tokens: List<JsToken>, start: Int, constants: Map<String, String>): JsUrl? {
            val known = StringBuilder()
            var complete = true
            var i = start
            while (true) {
                val token = tokens.getOrNull(i) ?: return null
                val value = if (token.kind == JsToken.Kind.IDENT) constants[token.text] else null
                val fixed = when {
                    token.kind == JsToken.Kind.STRING && token.template == null -> token.text to true
                    token.kind == JsToken.Kind.STRING -> token.template!!.known(constants)
                    value != null -> value to true
                    else -> null
                }
                if (fixed != null) {
                    if (complete) known.append(fixed.first)
                    complete = complete && fixed.second
                    i += 1 + (token.template?.size ?: 0)
                } else {
                    if (i == start) return null
                    complete = false
                    i = skipOperand(tokens, i) ?: return null
                }
                when {
                    tokens.isSymbol(i, ",") || tokens.isSymbol(i, ")") -> return JsUrl(known.toString(), complete)
                    tokens.isSymbol(i, "+") && !tokens.isSymbol(i + 1, "+") -> i++
                    else -> return null
                }
            }
        }

        /** Un valor cualquiera, con sus propiedades y llamadas (`datos.id(1)[0]`): dónde termina. */
        private fun skipOperand(tokens: List<JsToken>, start: Int): Int? {
            var i = start
            while (true) {
                val token = tokens.getOrNull(i) ?: return null
                i = when {
                    token.kind == JsToken.Kind.STRING -> i + 1 + (token.template?.size ?: 0)
                    token.kind != JsToken.Kind.PUNCT || token.text == "." -> i + 1
                    token.text == "(" || token.text == "[" -> skipGroup(tokens, i) ?: return null
                    else -> return i.takeIf { it > start }
                }
            }
        }

        private fun skipGroup(tokens: List<JsToken>, start: Int): Int? {
            var depth = 0
            for (i in start until tokens.size) {
                if (tokens[i].kind != JsToken.Kind.PUNCT) continue
                if (tokens[i].text in setOf("(", "[", "{")) depth++
                if (tokens[i].text in setOf(")", "]", "}") && --depth == 0) return i + 1
            }
            return null
        }
    }
}

/** Una plantilla con `${…}`: los [texts] alrededor de sus [expressions], que siguen al token en la lista, separadas por `;`. */
internal class JsTemplate(val texts: List<String>, val expressions: List<List<JsToken>>) {
    /** Cuántos tokens de la lista son de sus expresiones. */
    val size: Int get() = expressions.filter { it.isNotEmpty() }.let { filled -> filled.sumOf { it.size } + maxOf(filled.size - 1, 0) }

    /** Su comienzo, hasta la primera expresión que no es una de [constants], y si con eso está entera. */
    fun known(constants: Map<String, String>): Pair<String, Boolean> {
        val text = StringBuilder(texts.first())
        expressions.forEachIndexed { index, expression ->
            val value = expression.singleOrNull()?.takeIf { it.kind == JsToken.Kind.IDENT }?.let { constants[it.text] } ?: return text.toString() to false
            text.append(value).append(texts[index + 1])
        }
        return text.toString() to true
    }
}

/** Token de JavaScript. En los textos, [text] es el valor ya sin comillas ni escapes; [template], solo si lleva `${…}`. */
internal class JsToken(val kind: Kind, val text: String, val line: Int, val template: JsTemplate? = null) {
    /** Es lo primero de su línea. JavaScript corta también con `\r`, U+2028 y U+2029, que [line] no cuenta. */
    var startsLine: Boolean = false

    enum class Kind { IDENT, STRING, NUMBER, REGEX, PUNCT }
}

/** El token de [index] es el símbolo [symbol], y no un texto que dice lo mismo (`'.'`). */
private fun List<JsToken>.isSymbol(index: Int, symbol: String): Boolean =
    getOrNull(index)?.let { it.kind == JsToken.Kind.PUNCT && it.text == symbol } == true

/**
 * Tokenizador mínimo de JavaScript: separa identificadores, textos (con sus escapes), números, expresiones regulares y
 * símbolos, e ignora comentarios. El código dentro de `${…}` de una plantilla se tokeniza también.
 *
 * Leer mal un solo carácter puede esconder el código que sigue (una comilla dentro de una regex abre un texto que no existe):
 * donde no se distingue una regex de una división, o ante algo que no conoce, el script queda como no verificable.
 */
internal object JsTokenizer {
    fun tokenize(code: String): List<JsToken> {
        val scanner = Scanner(code)
        scanner.scan(untilBrace = false)
        return scanner.out
    }

    private class Scanner(private val src: String) {
        var out = mutableListOf<JsToken>()
        private var pos = 0
        private var line = 1
        private var atLineStart = true

        /** Cuántos tokens había después del último `i++` o `i--`: una `/` justo ahí divide. */
        private var afterPostfix = -1

        /** Por cada `(` abierto, si lo que sigue a su `)` es una sentencia: `if (x) /re/.test(y)`. */
        private val parentheses = ArrayDeque<Boolean>()

        fun scan(untilBrace: Boolean) {
            var depth = 0
            while (pos < src.length) {
                val c = src[pos]
                val before = out.size
                val startsLine = atLineStart
                if (c in LINE_ENDS) atLineStart = true
                when {
                    c == '\n' -> { line++; pos++ }
                    c.isWhitespace() || c == '\uFEFF' -> pos++
                    c == '/' && peek(1) == '/' -> skipLineComment()
                    c == '/' && peek(1) == '*' -> skipBlockComment()
                    c == '\'' || c == '"' -> readString(c)
                    c == '`' -> readTemplate()
                    c == '/' && startsRegex() -> readRegex()
                    // `<!--` y `-->` abren un comentario de línea, herencia de los navegadores. `-->`, solo si es lo primero de
                    // la línea: en `n --> 0` es un `--` y un `>`.
                    src.startsWith("<!--", pos) || (src.startsWith("-->", pos) && atLineStart) ->
                        throw JsSyntaxException("comentario de HTML; usa //", line)
                    c.isLetter() || c == '_' || c == '$' -> readIdentifier()
                    // Un campo privado, con el `#` en el nombre: `this.#return` no es la palabra reservada. Al empezar no puede haber uno.
                    c == '#' && out.isNotEmpty() && peek(1).let { it != null && (it.isLetter() || it == '_' || it == '$') } -> readIdentifier()
                    c.isDigit() -> readNumber()
                    c == '\\' -> throw JsSyntaxException("escape fuera de un texto", line)
                    // Un token propio: `...globalThis` no es una propiedad.
                    src.startsWith("...", pos) -> {
                        out += JsToken(JsToken.Kind.PUNCT, "...", line)
                        pos += 3
                    }
                    (c == '+' || c == '-') && peek(1) == c && followsOperand() -> {
                        repeat(2) { out += JsToken(JsToken.Kind.PUNCT, c.toString(), line) }
                        pos += 2
                        afterPostfix = out.size
                    }
                    else -> {
                        if (untilBrace && c == '}') {
                            if (depth == 0) {
                                pos++
                                return
                            }
                            depth--
                        }
                        if (untilBrace && c == '{') depth++
                        if (c !in SYMBOLS) throw JsSyntaxException("carácter inesperado", line)
                        if (c == '(') parentheses.addLast(opensCondition())
                        lastClosesCondition = c == ')' && parentheses.removeLastOrNull() == true
                        out += JsToken(JsToken.Kind.PUNCT, c.toString(), line)
                        pos++
                    }
                }
                if (out.size > before) {
                    out[before].startsLine = startsLine
                    atLineStart = false
                }
            }
            if (untilBrace) throw JsSyntaxException("falta la } de una plantilla", line)
        }

        private fun peek(offset: Int): Char? = src.getOrNull(pos + offset)

        private fun skipLineComment() {
            while (pos < src.length && src[pos] !in LINE_ENDS) pos++
        }

        private fun skipBlockComment() {
            val startLine = line
            val end = src.indexOf("*/", pos + 2)
            if (end < 0) throw JsSyntaxException("comentario sin cerrar", startLine)
            val comment = src.substring(pos, end)
            line += comment.count { it == '\n' }
            if (comment.any { it in LINE_ENDS }) atLineStart = true
            pos = end + 2
        }

        /** El último `)` cierra la condición de un `if`, un `while`, un `for` o un `with`. */
        private var lastClosesCondition = false

        private fun opensCondition(): Boolean {
            val last = out.lastOrNull() ?: return false
            val keyword = if (last.text == "await" && out.getOrNull(out.size - 2)?.text == "for") out.size - 2 else out.size - 1
            return isKeyword(keyword, CONDITIONS)
        }

        /** Una palabra reservada, y no una propiedad que se llama igual (`x.return`). */
        private fun isKeyword(index: Int, words: Set<String>): Boolean =
            out[index].kind == JsToken.Kind.IDENT && out[index].text in words && !out.isSymbol(index - 1, ".")

        /** En la misma línea y justo antes de [pos] hay un nombre o un `]`: `i++`, y no el `++` de `a \n ++b`. */
        private fun followsOperand(): Boolean {
            var index = pos - 1
            while (index >= 0 && (src[index] == ' ' || src[index] == '\t')) index--
            val before = src.getOrNull(index) ?: return false
            return when {
                before == ']' -> out.isSymbol(out.size - 1, "]")
                before.isLetterOrDigit() || before == '_' || before == '$' ->
                    out.lastOrNull()?.kind == JsToken.Kind.IDENT && !isKeyword(out.size - 1, BEFORE_REGEX) && !isKeyword(out.size - 1, OTHER_WORDS)
                else -> false
            }
        }

        /** La `/` de [pos] empieza una expresión regular; si no, divide. Depende de lo que hay antes. */
        private fun startsRegex(): Boolean {
            val last = out.lastOrNull() ?: return true
            if (out.size == afterPostfix) return false
            return when (last.kind) {
                JsToken.Kind.STRING, JsToken.Kind.NUMBER, JsToken.Kind.REGEX -> false
                JsToken.Kind.IDENT -> {
                    if (isKeyword(out.size - 1, OTHER_WORDS)) throw ambiguousSlash()
                    isKeyword(out.size - 1, BEFORE_REGEX)
                }
                JsToken.Kind.PUNCT -> when (last.text) {
                    ")" -> lastClosesCondition
                    "]" -> false
                    "}" -> throw ambiguousSlash()
                    "+", "-" -> if (out.getOrNull(out.size - 2)?.text == last.text) throw ambiguousSlash() else true
                    else -> true
                }
            }
        }

        private fun ambiguousSlash() = JsSyntaxException("no se distingue si una / divide o abre una expresión regular; ponla en una variable", line)

        private fun readRegex() {
            val start = pos
            var inClass = false
            pos++
            while (true) {
                val c = src.getOrNull(pos)
                if (c == null || c in LINE_ENDS) throw JsSyntaxException("expresión regular sin cerrar", line)
                pos++
                when (c) {
                    '\\' -> if (peek(0).let { it != null && it !in LINE_ENDS }) pos++
                    '[' -> inClass = true
                    ']' -> inClass = false
                    '/' -> if (!inClass) break
                }
            }
            while (pos < src.length && src[pos].isLetter()) pos++
            out += JsToken(JsToken.Kind.REGEX, src.substring(start, pos), line)
        }

        private fun readIdentifier() {
            val start = pos
            pos++
            while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '$')) pos++
            if (peek(0) == '\\') throw JsSyntaxException("escape dentro de un identificador", line)
            out += JsToken(JsToken.Kind.IDENT, src.substring(start, pos), line)
        }

        private fun readNumber() {
            // Exacto: en `1..constructor`, el número termina en el primer punto.
            val number = checkNotNull(NUMBER.matchAt(src, pos)).value
            pos += number.length
            out += JsToken(JsToken.Kind.NUMBER, number, line)
        }

        private fun readString(quote: Char) {
            val startLine = line
            val value = StringBuilder()
            pos++
            while (true) {
                val c = src.getOrNull(pos) ?: throw JsSyntaxException("texto sin cerrar", startLine)
                when (c) {
                    '\\' -> readEscape(value)
                    quote -> {
                        pos++
                        break
                    }
                    '\n', '\r' -> throw JsSyntaxException("texto sin cerrar", startLine)
                    else -> {
                        value.append(c)
                        pos++
                    }
                }
            }
            out += JsToken(JsToken.Kind.STRING, value.toString(), startLine)
        }

        /** Lo que se recuerda del token anterior no vale en otra lista. */
        private fun startExpression() {
            afterPostfix = -1
            lastClosesCondition = false
        }

        private fun readTemplate() {
            val startLine = line
            val value = StringBuilder()
            val inner = mutableListOf<JsToken>()
            val texts = mutableListOf<String>()
            val expressions = mutableListOf<List<JsToken>>()
            pos++
            while (true) {
                val c = src.getOrNull(pos) ?: throw JsSyntaxException("plantilla sin cerrar", startLine)
                when {
                    c == '\\' -> readEscape(value)
                    c == '`' -> {
                        pos++
                        break
                    }
                    c == '$' && peek(1) == '{' -> {
                        texts += value.toString()
                        value.clear()
                        pos += 2
                        val outer = out
                        // Cada `${…}` es una expresión aparte: con los tokens de la anterior a la vista, una `/` al empezar
                        // parecería una división.
                        val expression = mutableListOf<JsToken>()
                        out = expression
                        startExpression()
                        scan(untilBrace = true)
                        out = outer
                        startExpression()
                        if (inner.isNotEmpty() && expression.isNotEmpty()) inner += JsToken(JsToken.Kind.PUNCT, ";", line)
                        inner += expression
                        expressions += expression
                    }
                    else -> {
                        if (c == '\n') line++
                        value.append(c)
                        pos++
                    }
                }
            }
            texts += value.toString()
            out += JsToken(JsToken.Kind.STRING, texts.joinToString(""), startLine, JsTemplate(texts, expressions).takeIf { expressions.isNotEmpty() })
            out += inner
        }

        /** Lee el escape que empieza en `\` y agrega su valor a [value]. */
        private fun readEscape(value: StringBuilder) {
            val next = peek(1) ?: throw JsSyntaxException("texto sin cerrar", line)
            pos += 2
            when (next) {
                'n' -> value.append('\n')
                't' -> value.append('\t')
                'r' -> value.append('\r')
                'b' -> value.append('\b')
                'f' -> value.append('\u000C')
                'v' -> value.append('\u000B')
                '0' -> value.append('\u0000')
                'x' -> value.append(hex(2).toChar())
                'u' -> if (peek(0) == '{') {
                    val end = src.indexOf('}', pos)
                    val code = if (end < 0) null else src.substring(pos + 1, end).toIntOrNull(16)
                    if (code == null || code > 0x10FFFF) throw JsSyntaxException("escape \\u{…} inválido", line)
                    value.appendCodePoint(code)
                    pos = end + 1
                } else {
                    value.append(hex(4).toChar())
                }
                '\r' -> {
                    if (peek(0) == '\n') pos++
                    line++
                }
                '\n' -> line++
                '\u2028', '\u2029' -> Unit
                else -> value.append(next)
            }
        }

        private fun hex(length: Int): Int {
            val digits = src.substring(pos, minOf(pos + length, src.length))
            val code = digits.takeIf { it.length == length }?.toIntOrNull(16)
                ?: throw JsSyntaxException("escape hexadecimal inválido", line)
            pos += length
            return code
        }
    }

    private val LINE_ENDS = setOf('\n', '\r', '\u2028', '\u2029')
    private const val SYMBOLS = "{}()[];,<>=!+-*/%&|^~?:."
    private val NUMBER = Regex("""0[xXbBoO][0-9a-fA-F_]+n?|[0-9][0-9_]*(?:\.[0-9_]*)?(?:[eE][+-]?[0-9_]+)?n?""")
    private val CONDITIONS = setOf("if", "while", "for", "with")
    private val BEFORE_REGEX =
        setOf("return", "typeof", "case", "in", "instanceof", "delete", "void", "throw", "new", "else", "do", "extends", "default")

    /** Reservadas que casi nunca van antes de una `/`, o que también son nombres comunes: no se adivina. */
    private val OTHER_WORDS = setOf(
        "await", "yield", "of", "let", "static", "async", "get", "set", "break", "continue", "debugger", "var", "const", "function",
        "class", "import", "export", "try", "catch", "finally", "switch", "if", "while", "for", "with", "enum",
    )
}
