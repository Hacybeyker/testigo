package testigo.policy

import java.net.URI

/**
 * Revisa el JavaScript de un flow: archivos de `runScript` y expresiones `${…}`.
 * Solo permite `http.<método>('<url fija>')` hacia localhost. Lo que no puede verificar, lo bloquea.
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
            return listOf(Finding(e.line, PolicyRule.UNVERIFIABLE, "no se puede analizar el script (${e.message})"))
        }
        val findings = mutableListOf<Finding>()
        for ((i, token) in tokens.withIndex()) {
            when (token.kind) {
                JsToken.Kind.IDENT -> {
                    if (isConstructorAccess(tokens, i)) findings += constructorFinding(token.line)
                    if (isPropertyOfAnotherObject(tokens, i) || isObjectKey(tokens, i)) continue
                    when (token.text) {
                        "http" -> checkHttp(tokens, i)?.let(findings::add)
                        // `globalThis.x` se sigue; guardarlo, `globalThis[…]` o `globalThis.valueOf` esconden a qué se accede.
                        "globalThis" -> if (!tokens.isSymbol(i + 1, ".") || tokens.getOrNull(i + 2)?.text.orEmpty().let { it in INHERITED || it.startsWith("__") }) {
                            findings += Finding(token.line, PolicyRule.UNVERIFIABLE, "uso de `globalThis` que no se puede verificar; usa el nombre directo")
                        }
                        in BLOCKED -> findings += Finding(
                            token.line,
                            BLOCKED.getValue(token.text),
                            "`${token.text}` no está permitido en los scripts de los flows (si es un nombre tuyo, cámbialo)",
                        )
                    }
                }
                JsToken.Kind.STRING -> {
                    // `['http', 'https'].includes(x)` es una lista, no un acceso.
                    val indirect = tokens.isSymbol(i - 1, "[") && !startsList(tokens, i - 1)
                    if (token.text == "constructor") {
                        findings += constructorFinding(token.line)
                    } else if (indirect && tokens.getOrNull(i - 2)?.text != "globalThis" && (token.text == "http" || token.text in BLOCKED)) {
                        findings += Finding(token.line, PolicyRule.UNVERIFIABLE, "acceso indirecto a `${token.text}`: no se puede verificar")
                    }
                }
                else -> Unit
            }
        }
        return findings
    }

    private fun checkHttp(tokens: List<JsToken>, i: Int): Finding? {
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
        val url = tokens.getOrNull(i + 4)
        if (url?.kind != JsToken.Kind.STRING || url.interpolated || !(tokens.isSymbol(i + 5, ")") || tokens.isSymbol(i + 5, ","))) {
            return Finding(line, PolicyRule.UNVERIFIABLE, "$call con una URL dinámica; debe ser un texto fijo hacia localhost")
        }
        val host = hostOf(url.text)
            ?: return Finding(line, PolicyRule.EXTERNAL_NETWORK, "$call con una URL sin un host válido")
        return if (host in LOCAL_HOSTS) null else Finding(line, PolicyRule.EXTERNAL_NETWORK, "$call hacia $host; solo se permite localhost")
    }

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
        Finding(line, PolicyRule.UNVERIFIABLE, "`constructor` permite ejecutar código que no se puede revisar")
}

/** Extrae las expresiones `${…}` de un texto del YAML: Maestro evalúa cada una como JavaScript. */
internal object JsExpressions {
    /** La misma expresión de Maestro: llega hasta la última `}` antes del siguiente `$`, también si la primera ya cierra. */
    private val EXPRESSION = Regex("""(?<!\\)\$\{([^$]*)\}""")

    fun extract(text: String): List<String> = EXPRESSION.findAll(text).map { it.groupValues[1] }.toList()
}

internal class JsSyntaxException(message: String, val line: Int) : Exception(message)

/** Token de JavaScript. En los textos, [text] es el valor ya sin comillas ni escapes. */
internal data class JsToken(val kind: Kind, val text: String, val line: Int, val interpolated: Boolean = false) {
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

        /** Cuántos tokens había después del último `i++` o `i--`: una `/` justo ahí divide. */
        private var afterPostfix = -1

        /** Por cada `(` abierto, si lo que sigue a su `)` es una sentencia: `if (x) /re/.test(y)`. */
        private val parentheses = ArrayDeque<Boolean>()

        fun scan(untilBrace: Boolean) {
            var depth = 0
            while (pos < src.length) {
                val c = src[pos]
                when {
                    c == '\n' -> { line++; pos++ }
                    c.isWhitespace() || c == '\uFEFF' -> pos++
                    c == '/' && peek(1) == '/' -> skipLineComment()
                    c == '/' && peek(1) == '*' -> skipBlockComment()
                    c == '\'' || c == '"' -> readString(c)
                    c == '`' -> readTemplate()
                    c == '/' && startsRegex() -> readRegex()
                    // `<!--` y `-->` abren un comentario de línea, herencia de los navegadores.
                    src.startsWith("<!--", pos) || src.startsWith("-->", pos) -> throw JsSyntaxException("comentario de HTML", line)
                    c.isLetter() || c == '_' || c == '$' -> readIdentifier()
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
            line += src.substring(pos, end).count { it == '\n' }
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
            var interpolated = false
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
                        interpolated = true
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
                        if (inner.isNotEmpty()) inner += JsToken(JsToken.Kind.PUNCT, ";", line)
                        inner += expression
                    }
                    else -> {
                        if (c == '\n') line++
                        value.append(c)
                        pos++
                    }
                }
            }
            out += JsToken(JsToken.Kind.STRING, value.toString(), startLine, interpolated)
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
    // Sin `#` ni `@`: un campo privado puede llamarse como una palabra reservada (`this.#return`), y casi nadie los usa aquí.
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
