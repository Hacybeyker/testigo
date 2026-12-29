package testigo.redact

import java.util.regex.Pattern

/**
 * Las claves declaradas en texto libre (logcat, consola, HTML, un body que no es JSON o que Chucker cortó). Reconoce:
 * - `"clave": valor` con cualquier nivel de escape (`\"clave\": \"valor\"`), también si el valor es un objeto o una lista,
 * - `clave=valor` y `clave: valor`, con el valor entre comillas o sin ellas, y `user[clave]=valor`,
 * - los `toString()` de Kotlin y Java (`Login(user=qa, password=mi clave)`, `{clave=Objeto(a=1)}`),
 * - `Header: valor` hasta el fin de la línea, para los headers declarados (logs de OkHttp),
 * - los campos de un formulario multipart, los elementos de un XML y un JSON dentro de un HTML (`&quot;`).
 *
 * En la duda enmascara de más: lo que esto no reconoce tampoco lo encuentra el leak scan. Un valor sin cerrar en su línea
 * (logcat corta las líneas largas) se enmascara hasta el final de la línea; la que sigue ya no dice de qué clave es.
 */
internal object TextKeys {
    private val WORD: Pattern = Pattern.compile("""(?<![A-Za-z0-9_\-])[A-Za-z][A-Za-z0-9_\-]*""")

    /** Después de un separador, el parámetro o el campo que sigue: `&x=1`, `; Path=/`, `,b:2`. */
    private val NEXT_PAIR: Pattern = Pattern.compile("""[&;,](?:amp;)?[\w.%\[\]\-]+[=:]""")

    /** Lo que va después de unas comillas que cierran un string de JSON, de un HTML o de un programa. */
    private val AFTER_STRING: Pattern = Pattern.compile("""[\s,:)\]}>/+]|\z""")
    private val LAST_QUOTE: Pattern = Pattern.compile("""[)\]},;: \t]*(?:[\r\n]|\z)""")

    /** `</i>`, `<br/>`, `<a href=…`. */
    private val TAG: Pattern = Pattern.compile("""</?[A-Za-z][\w:.\-]*(?:\s|/?>)|<!--""")

    /** Número, true o false después de una clave entre comillas. */
    private val SCALAR: Pattern = Pattern.compile("""[^\s,{}\[\]"\\]+""")

    /** `Bearer abc`: el secreto es la palabra siguiente. */
    private val SCHEME: Pattern = Pattern.compile("""(?:bearer|basic|digest|token)[ \t]+""", Pattern.CASE_INSENSITIVE)

    /** En un `toString()`, donde empieza el campo siguiente. */
    private val NEXT_FIELD: Pattern = Pattern.compile(""",\s*[A-Za-z_][\w.\-]*=""")

    /** Una línea de log empieza con su hora: un valor no sigue en ella. */
    private val LOG_LINE: Pattern = Pattern.compile("""[\[(]?(?:\d{4}-)?(?:\d\d-\d\d[ T])?\d\d:\d\d:\d\d""")

    private val FORM_FIELD = Regex("""Content-Disposition:[^\r\n]*?\bname=(?:"([^"\r\n]+)"|'([^'\r\n]+)'|([^\s;"']+))""", RegexOption.IGNORE_CASE)

    /** Con espacios: `network.txt` y logcat ponen sangría también en las líneas vacías. */
    private val BLANK_LINE = Regex("""\r?\n[ \t]*\r?\n[ \t]*""")
    private val BOUNDARY = Regex("""\r?\n[ \t]*--""")
    private val XML_TAG = Regex("""<((?:[A-Za-z][\w.\-]*:)?([A-Za-z][\w.\-]*))(?:\s[^<>]*)?(?<!/)>""")

    fun find(text: String, rules: RedactRules): List<KeyHit> {
        if (rules.keys.isEmpty()) return emptyList()
        val hits = mutableListOf<KeyHit>()
        val words = WORD.matcher(text)
        val line = LineState(text)
        var from = 0
        while (from < text.length && words.find(from)) {
            from = words.end()
            val normalized = RedactRules.normalize(text.substring(words.start(), words.end()))
            if (normalized !in rules.keys) continue
            val hit = Finder(text, words.start(), words.end(), normalized, rules, line).find() ?: continue
            hits += hit
            from = hit.end
        }
        return (hits + multipart(text, rules) + xml(text, rules)).sortedBy { it.start }
    }

    /** El valor de un campo multipart empieza después de la línea en blanco que cierra sus headers, y termina en el separador. */
    private fun multipart(text: String, rules: RedactRules): List<KeyHit> =
        FORM_FIELD.findAll(text).mapNotNull { match ->
            val name = match.groupValues.drop(1).first { it.isNotEmpty() }
            val normalized = KeyValues.normalizeField(name).takeIf { it in rules.keys } ?: return@mapNotNull null
            val blank = BLANK_LINE.find(text, match.range.last) ?: return@mapNotNull null
            // Cortado antes de la línea en blanco: lo que sigue es de otra parte.
            if (BOUNDARY.find(text, match.range.last)?.let { it.range.first < blank.range.first } == true) return@mapNotNull null
            val start = blank.range.last + 1
            // Un campo vacío: el separador va pegado a la línea en blanco.
            if (text.startsWith("--", start)) return@mapNotNull null
            val end = BOUNDARY.find(text, start)?.range?.first ?: text.length
            whole(start until end, text.substring(start, end), name, normalized, rules)
        }.toList()

    private fun xml(text: String, rules: RedactRules): List<KeyHit> {
        if ("</" !in text) return emptyList()
        return XML_TAG.findAll(text).mapNotNull { match ->
            val normalized = RedactRules.normalize(match.groupValues[2]).takeIf { it in rules.keys } ?: return@mapNotNull null
            val start = match.range.last + 1
            val end = text.indexOf("</${match.groupValues[1]}>", start).takeIf { it >= 0 } ?: return@mapNotNull null
            whole(start until end, text.substring(start, end), match.groupValues[2], normalized, rules)
        }.toList()
    }

    private fun whole(range: IntRange, value: String, key: String, normalized: String, rules: RedactRules): KeyHit? {
        if (value.isBlank()) return null
        return KeyHit(range.first, range.last + 1, key, KeyValues.mask(normalized, value, rules), KeyValues.isMasked(value))
    }

    /** Qué quedó abierto en la línea antes de una clave. Avanza con las claves, sin volver a leer una línea larga por cada una. */
    private class LineState(private val text: String) {
        private var position = 0
        private var tag = false
        private val open = ArrayDeque<Char>()

        /** Comillas sin escapar: si son impares, la clave está dentro de un string. */
        var inDouble = false
            private set
        var inSingle = false
            private set

        /** Dentro de `<a …`: un `>` lo cierra. */
        val inTag: Boolean get() = tag

        fun opened(closing: Char): Boolean = open.lastOrNull()?.let { OPENING.indexOf(it) == CLOSING.indexOf(closing) } == true

        fun moveTo(target: Int) {
            while (position < target) {
                when (val c = text[position]) {
                    '\n' -> {
                        inDouble = false
                        inSingle = false
                        tag = false
                        open.clear()
                    }
                    '\\' -> if (position + 1 < target && text[position + 1] != '\n') position++
                    '"' -> inDouble = !inDouble
                    // Entre dos letras es un apóstrofo (`don't`), no unas comillas.
                    '\'' -> if (inSingle || !(text.getOrNull(position - 1).isWordPart() && text.getOrNull(position + 1).isWordPart())) inSingle = !inSingle
                    '<' -> tag = true
                    '>' -> tag = false
                    in OPENING -> open.addLast(c)
                    in CLOSING -> if (opened(c)) open.removeLast()
                }
                position++
            }
        }
    }

    /** El valor de la clave que está en [start]..[end]. */
    private class Finder(
        private val text: String,
        private val start: Int,
        private val end: Int,
        private val normalized: String,
        private val rules: RedactRules,
        private val line: LineState,
    ) {
        /** Unas comillas con las barras que las escapan (`"`, `\"`, `\\\"`, `'`), o como las escribe un HTML (`&quot;`). */
        private data class Mark(val slashes: Int, val quote: String) {
            val text: String get() = "\\".repeat(slashes) + quote
        }

        /** Donde empieza el valor. */
        private var p = 0

        fun find(): KeyHit? {
            val keyMark = markAt(end)?.takeIf { it == markBefore(start) }
            val inBrackets = keyMark == null && text.getOrNull(start - 1) == '[' && text.getOrNull(end) == ']'
            p = blanks(end + (keyMark?.text?.length ?: if (inBrackets) 1 else 0))
            val separator = text.getOrNull(p) ?: return null
            if (separator != ':' && (separator != '=' || keyMark != null)) return null
            p = blanks(p + 1)
            if (p >= text.length) return null
            line.moveTo(start)

            if (keyMark == null && normalized in rules.headers) return header(separator)
            val valueMark = markAt(p)
            return when {
                valueMark != null -> if (keyMark == null && closes(valueMark)) null else quoted(valueMark)
                text[p] == '{' || text[p] == '[' -> hit(blockEnd(p), keyMark)
                keyMark != null -> hit(match(SCALAR, p) ?: return null, keyMark)
                separator == '=' && !inBrackets && inFields() -> hit(fieldEnd(), null)
                else -> bare()
            }
        }

        private fun hit(valueEnd: Int, mark: Mark?): KeyHit? {
            val raw = text.substring(p, valueEnd).trimEnd()
            val value = if (raw.length <= 2 && raw.firstOrNull() in OPENING) "" else raw
            return hit(p + raw.length, value, mark?.text.orEmpty(), mark?.text.orEmpty())
        }

        private fun hit(valueEnd: Int, value: String, open: String, close: String): KeyHit? {
            if (value.isEmpty() || value in KeyValues.LITERALS) return null
            val replacement = open + KeyValues.mask(normalized, value, rules) + close
            return KeyHit(p, valueEnd, text.substring(start, end), replacement, KeyValues.isMasked(value))
        }

        /** `Authorization: Bearer …`: el resto de la línea o, si está dentro de un string, hasta que ese string cierre. */
        private fun header(separator: Char): KeyHit? {
            if (separator == '=') {
                if (text[p] in OPENING) return hit(blockEnd(p), null)
                if (inFields()) return hit(fieldEnd(), null)
            }
            var e = p
            // Un header llega al final de la línea. Unas comillas lo cierran solo si después no puede seguir su valor (`a="1"; b=2`).
            while (e < text.length && text[e] != '\n' && text[e] != '\r') {
                if (closesString(e) && looksAt(if (text[e] == '"') AFTER_STRING else LAST_QUOTE, e + 1)) break
                if (text[e] == '&' && separator == '=' && looksAt(NEXT_PAIR, e)) break
                e++
            }
            return hit(e, null)
        }

        private fun quoted(mark: Mark): KeyHit? {
            val from = p + mark.text.length
            var i = from
            while (i < text.length && text[i] != '\n' && text[i] != '\r') {
                if (text.startsWith(mark.quote, i)) {
                    val slashes = slashesBefore(i, from)
                    if (slashes == mark.slashes) return hit(i + mark.quote.length, text.substring(from, i - slashes), mark.text, mark.text)
                    // Cierra el string de afuera: el de adentro quedó cortado.
                    if (slashes < mark.slashes && mark.quote == "\"") return hit(i - slashes, text.substring(from, i - slashes), mark.text, "")
                }
                i++
            }
            return hit(i, text.substring(from, i), mark.text, "")
        }

        private fun bare(): KeyHit? {
            val scheme = SCHEME.matcher(text).region(p, text.length)
            val from = if (scheme.lookingAt()) scheme.end() else p
            val e = bareEnd(from).takeIf { it > from } ?: bareEnd(p).takeIf { it > p } ?: return null
            // `document=Document(number=123)`: el valor es el objeto entero.
            return hit(if (text.getOrNull(e) in OPENING) blockEnd(e) else e, null)
        }

        /**
         * Un valor sin comillas termina en un espacio o donde un separador lo es de verdad: en `ab"cd`, `ab;cd` o `ab)cd` es
         * parte del valor, y cortarlo ahí dejaría el resto a la vista.
         */
        private fun bareEnd(from: Int): Int {
            var i = from
            while (i < text.length) {
                val c = text[i]
                val ends = when {
                    c.isWhitespace() || c in OPENING -> true
                    c == '\\' -> markAt(i)?.let { !continues(i + it.text.length - 1) } == true
                    c == '"' || c == '\'' -> closesString(i) || !continues(i)
                    c == '&' || c == ';' || c == ',' -> !continues(i) || looksAt(NEXT_PAIR, i) || text.startsWith("&quot;", i)
                    c == '<' -> looksAt(TAG, i)
                    c == '>' -> line.inTag || !continues(i)
                    c in CLOSING -> line.opened(c) || !continues(i)
                    else -> false
                }
                if (ends) return i
                i++
            }
            return i
        }

        /** Después de [index] sigue una letra o un número: lo de [index] puede ser parte del valor. */
        private fun continues(index: Int): Boolean = text.getOrNull(index + 1).isWordPart()

        /** Las comillas de [index] cierran el string donde está la clave. Con una barra delante, son parte de su contenido. */
        private fun closesString(index: Int): Boolean =
            (text[index] == '"' && line.inDouble || text[index] == '\'' && line.inSingle && !continues(index)) && slashesBefore(index, p) % 2 == 0

        private fun looksAt(pattern: Pattern, index: Int): Boolean = match(pattern, index) != null

        /** La clave es un campo de un `toString()`: `Login(user=qa, password=…)`, `{token=…}`. */
        private fun inFields(): Boolean {
            var i = start - 1
            while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) i--
            return i >= 0 && (text[i] in OPENING || text[i] == ',')
        }

        /** Hasta el campo siguiente o el cierre del objeto: un valor puede llevar espacios, `&` y comas. */
        private fun fieldEnd(): Int {
            var depth = 0
            var i = p
            while (i < text.length && text[i] != '\n' && text[i] != '\r' && !closesString(i)) {
                val c = text[i]
                if (c in OPENING) depth++
                // `password=ab)cd)`: el primero es parte del valor.
                if (c in CLOSING && depth-- == 0 && !(continues(i) && closedAfter(i))) return i
                if (c == ',' && depth <= 0 && looksAt(NEXT_FIELD, i)) return i
                i++
            }
            return i
        }

        /** En lo que queda de la línea hay otro cierre sin su apertura: el del objeto. */
        private fun closedAfter(index: Int): Boolean {
            var depth = 0
            var i = index + 1
            while (i < text.length && text[i] != '\n' && text[i] != '\r') {
                if (text[i] in OPENING) depth++
                if (text[i] in CLOSING && depth-- == 0) return true
                i++
            }
            return false
        }

        /**
         * Hasta el cierre del objeto o la lista que abre en [from]. Si no cierra, hasta el final de la línea; en un body que
         * Chucker cortó, hasta el final: todo lo que sigue es de ese objeto.
         */
        private fun blockEnd(from: Int): Int {
            var depth = 0
            var i = from
            var quoted = false
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\n' && LOG_LINE.matcher(text).region(i + 1, text.length).lookingAt() -> return i
                    c == '\\' -> i++
                    c == '"' -> quoted = !quoted
                    quoted -> Unit
                    c in OPENING -> depth++
                    c in CLOSING -> if (--depth == 0) return i + 1
                }
                i++
            }
            if (text.firstOrNull { !it.isWhitespace() } in OPENING) return text.length
            return text.indexOfAny(charArrayOf('\n', '\r'), from).let { if (it < 0) text.length else it }
        }

        private fun match(pattern: Pattern, from: Int): Int? = pattern.matcher(text).region(from, text.length).takeIf { it.lookingAt() }?.end()

        /** Estas comillas no abren el valor: cierran el texto donde está la clave (`"Ingresa tu token:", "otro"`). */
        private fun closes(mark: Mark): Boolean {
            val next = text.getOrNull(p + mark.text.length)
            return mark.quote == "\"" && line.inDouble && (next == null || next.isWhitespace() || next in ",:;)]}")
        }

        private fun slashesBefore(index: Int, from: Int): Int {
            var i = index
            while (i > from && text[i - 1] == '\\') i--
            return index - i
        }

        private fun markAt(index: Int): Mark? {
            var i = index
            while (text.getOrNull(i) == '\\') i++
            return QUOTES.firstOrNull { text.startsWith(it, i) }?.let { Mark(i - index, it) }
        }

        private fun markBefore(index: Int): Mark? {
            val quote = QUOTES.firstOrNull { text.startsWith(it, index - it.length) } ?: return null
            return Mark(slashesBefore(index - quote.length, 0), quote)
        }

        private fun blanks(from: Int): Int {
            var i = from
            while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
            return i
        }
    }

    private val QUOTES = listOf("\"", "'", "&quot;", "&#34;", "&#39;", "&apos;")
    private const val OPENING = "({["
    private const val CLOSING = ")}]"

    private fun Char?.isWordPart(): Boolean = this != null && isLetterOrDigit()

    private operator fun String.contains(char: Char?): Boolean = char != null && indexOf(char) >= 0
}
