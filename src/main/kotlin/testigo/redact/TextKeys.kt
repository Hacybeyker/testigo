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
 * (logcat corta las líneas largas) se enmascara hasta el final de la línea; lo que sigue en la otra, con [LogBlocks].
 */
internal object TextKeys {
    /** Una clave puede llevar tildes o ñ. PHP las escribe `\u00f1`. */
    private const val LETTERS = """\p{L}\p{N}_"""
    private val WORD: Pattern = Pattern.compile("""(?<![$LETTERS\-])(?!\d)(?:[$LETTERS\-]|\\{1,8}u00[c-fC-F][0-9A-Fa-f])++""")

    /**
     * Un número en grupos o una fecha con espacios: `987 654 321`, `(01) 555 1234`, `4111 1111 1111 1111`, `12 / 29`, `1 de enero de
     * 1990`. Una hora o una fecha que siga no es parte de él.
     */
    private val NUMBER_GROUPS: Pattern = Pattern.compile(
        """\d{1,2} / \d{2,4}|\d{1,2} de \p{L}+ de \d{4}|[+(]?\d[\d.\-]*\)?(?: \(?\d{1,4}\)?(?![\d:/.\-]))++""",
    )

    /** Una etiqueta que abre, y las de HTML que dan formato: el valor de la clave puede estar dentro. */
    private val OPEN_TAG: Pattern = Pattern.compile("""<(\p{L}[$LETTERS:.\-]*)(?:\s[^<>\r\n]*)?>""")
    private const val MAX_TAGGED = 500
    private val FORMAT_TAGS = setOf(
        "a", "b", "big", "br", "code", "div", "em", "font", "i", "input", "label", "li", "p", "pre", "small", "span", "strong", "td", "th", "tr", "u",
    )

    /** Las claves cuyo valor puede llevar espacios aunque no vaya entre comillas. */
    private val PHRASES = setOf("password", "passwd")

    /** `clave larga user=`: lo que falta de una frase, si después viene otro campo. */
    private val PHRASE: Pattern = Pattern.compile("""(?:[ \t]+[^\s=,;&()\[\]{}"'<>]+){1,8}?(?=[ \t]+[A-Za-z_][\w.\-]*=)""")

    /** Después de un separador, el parámetro o el campo que sigue: `&x=1`, `; Path=/`, `,b:2`. */
    private val NEXT_PAIR: Pattern = Pattern.compile("""[&;,](?:amp;)?[$LETTERS.%\[\]\-]+[=:]""")

    /** Lo que va después de unas comillas que cierran un string de JSON, de un HTML o de un programa. */
    private val AFTER_STRING: Pattern = Pattern.compile("""[\s,:)\]}>/+]|\z""")

    /** Unas comillas simples al final de la línea; con una `\`, la de un comando que sigue en la otra. */
    private val LAST_QUOTE: Pattern = Pattern.compile("""[)\]},;: \t]*\\?(?:[\r\n]|\z)""")

    /** En un string de JSON, el final de la línea va escrito `\r\n`. */
    private val ESCAPED_NEWLINE: Pattern = Pattern.compile("""(?:\\{1,8}+r)?\\{1,8}+n""")

    /** `</i>`, `<br/>`, `<a href=…`. */
    private val TAG: Pattern = Pattern.compile("""</?\p{L}[$LETTERS:.\-]*(?:\s|/?>)|<!--""")

    /** Número, true o false después de una clave entre comillas. */
    private val SCALAR: Pattern = Pattern.compile("""[^\s,{}\[\]"\\]+""")

    /** `Bearer abc`: el secreto es la palabra siguiente. */
    private val SCHEME: Pattern = Pattern.compile("""(?:bearer|basic|digest|token)[ \t]+""", Pattern.CASE_INSENSITIVE)

    /** En un `toString()`, donde empieza el campo siguiente. */
    private val NEXT_FIELD: Pattern = Pattern.compile(""",\s*[\p{L}_][$LETTERS.\-]*=""")

    /** En una lista de headers, donde empieza el siguiente: `[Authorization:Basic abc, X-Trace:t-1]`. */
    private val NEXT_HEADER: Pattern = Pattern.compile(""",\s*[$LETTERS\-]+:""")

    /** Lo mismo en un objeto de Dart o de JavaScript: `{user: qa, password: mi clave}`. */
    private val NEXT_COLON_FIELD: Pattern = Pattern.compile(""",\s*['"]?[\p{L}_][$LETTERS.\-]*['"]?:\s""")

    /** Un nombre y su valor por separado, desde la palabra `name`: `{"name":"token","value":"abc"}`, `Header(name=token, value=abc)`. */
    private val PAIR: Pattern = Pattern.compile(
        """(?:name|key|id|field)(?:(\\{0,9}")\s*:\s*\1([^"\\\n]{1,64})\1\s*,\s*\1value\1\s*:\s*|=([$LETTERS.\-]{1,64}), value=)""",
        Pattern.CASE_INSENSITIVE,
    )

    private const val MAX_LIST_MARGIN = 60
    private val PAIR_NAMES = setOf("name", "key", "id", "field")

    /** Antes de la primera comilla de `[["token","abc"], …]`. */
    private val PAIR_LIST = Regex("""[\[,]\s{0,20}\[\s{0,20}\\{0,9}$""")

    /** Una línea de log empieza con su hora: un valor no sigue en ella. */
    private val LOG_LINE: Pattern = Pattern.compile("""[\[(]?(?:\d{4}-)?(?:\d\d-\d\d[ T])?\d\d:\d\d:\d\d""")

    /**
     * Lo que Android llama token o sesión: el identificador de una ventana, de una actividad o de una consulta. No es un secreto.
     * Un token de cuatro números sí puede serlo: el código de un SMS.
     */
    private val SYSTEM_TOKEN = Regex("""android\.os\.Binder(?:Proxy)?@[0-9a-f]+""")
    private val SYSTEM_OBJECT: Pattern = Pattern.compile("""\w*Token\{[0-9a-f]+ """)
    private val SYSTEM_NUMBERS = mapOf("token" to Regex("""-?\d{1,3}"""), "sessionid" to Regex("""-?\d{1,4}"""))

    private val FORM_FIELD = Regex("""Content-Disposition:[^\r\n]{0,300}?\bname=(?:"([^"\r\n]+)"|'([^'\r\n]+)'|([^\s;"']+))""", RegexOption.IGNORE_CASE)

    /** Con espacios: `network.txt` y logcat ponen sangría también en las líneas vacías. */
    private val BLANK_LINE = Regex("""\r?\n[ \t]*\r?\n[ \t]*""")
    private val BOUNDARY = Regex("""\r?\n[ \t]*--""")
    private val XML_TAG = Regex("""<((?:[A-Za-z][\w.\-]*:)?([\p{L}_][$LETTERS.\-]*))(?:\s[^<>]*)?(?<!/)>""")

    /** `<string name="token">…</string>`, `<param name="password" value="…"/>`. */
    private val XML_WITH_ATTRIBUTES = Regex("""<([A-Za-z][\w:.\-]*)(?=\s)""")
    private val NAME_ATTRIBUTES = listOf("name", "key")
    private val ANY_TAG = Regex("""<(/?)([\p{L}_][$LETTERS:.\-]*)(?=[\s/>])""")

    /** Las etiquetas de HTML que nunca se cierran: `<input name="password">`. */
    private val NEVER_CLOSED = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")

    /** Hasta dónde se busca, hacia atrás, el separador de un campo multipart: sus headers son pocas líneas. */
    private const val PART_HEADERS = 6

    /** [cut]: [text] puede ser un body que Chucker cortó, y un objeto o una etiqueta que no cierra llega hasta el final. */
    fun find(text: String, rules: RedactRules, cut: Boolean = true): List<KeyHit> {
        if (rules.keys.isEmpty()) return emptyList()
        val hits = mutableListOf<KeyHit>()
        val words = WORD.matcher(text)
        val line = LineState(text)
        val brackets = Brackets(text)
        var from = 0
        while (from < text.length && words.find(from)) {
            from = words.end()
            if (!precedesValue(text, from)) continue
            val word = text.substring(words.start(), from)
            val normalized = rules.keyOf(word)
            val hit = when {
                normalized != null -> Finder(text, words.start(), words.end(), normalized, rules, line, brackets, cut).find()
                word.lowercase() in PAIR_NAMES -> pair(text, words.start(), rules, line, brackets, cut)
                else -> null
            } ?: continue
            hits += hit
            from = hit.end
        }
        return (hits + multipart(text, rules) + xml(text, rules, cut)).sortedBy { it.start }
    }

    /** Lo que sigue a una palabra puede ser el separador de una clave. Casi ninguna palabra de un log pasa de aquí. */
    private fun precedesValue(text: String, end: Int): Boolean {
        var i = end
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
        return text.getOrNull(i) in if (i == end) AFTER_KEY else SEPARATORS
    }

    /** El par que empieza en la palabra `name` de [start], si nombra una clave declarada. */
    private fun pair(text: String, start: Int, rules: RedactRules, line: LineState, brackets: Brackets, cut: Boolean): KeyHit? {
        val match = PAIR.matcher(text).region(start, text.length).takeIf { it.lookingAt() } ?: return null
        val group = if (match.start(2) >= 0) 2 else 3
        val normalized = rules.keyOf(KeyValues.field(match.group(group))) ?: return null
        return Finder(text, match.start(group), match.end(group), normalized, rules, line, brackets, cut).valueAt(match.end(), quoted = group == 2)
    }

    /** El valor de un campo multipart empieza después de la línea en blanco que cierra sus headers, y termina en el separador. */
    private fun multipart(text: String, rules: RedactRules): List<KeyHit> {
        val blanks = Next(text, BLANK_LINE)
        val boundaries = Next(text, BOUNDARY)
        var covered = 0
        return FORM_FIELD.findAll(text).mapNotNull { match ->
            // Sin separador, el valor de otro campo ya llega hasta aquí.
            if (match.range.first < covered) return@mapNotNull null
            val name = match.groupValues.drop(1).first { it.isNotEmpty() }
            val normalized = rules.keyOf(KeyValues.field(name)) ?: return@mapNotNull null
            val blank = blanks.from(match.range.last) ?: return@mapNotNull null
            // Cortado antes de la línea en blanco: lo que sigue es de otra parte.
            if (boundaries.from(match.range.last)?.let { it.first < blank.first } == true) return@mapNotNull null
            val start = blank.last + 1
            // Lo mismo en network.txt: lo que sigue es la próxima sección.
            if (Redactor.OWN_LINE.matchesAt(text, start)) return@mapNotNull null
            // Un valor también puede empezar con `--`, o tener una línea así (un certificado): se compara con el separador entero.
            val boundary = boundaryOf(text, match.range.first)
            // Un campo vacío: el separador va pegado a la línea en blanco.
            if (boundary != null && text.startsWith(boundary, start)) return@mapNotNull null
            val end = (if (boundary == null) boundaries.from(start)?.first else separator(text, boundary, start)) ?: text.length
            whole(start until end, text.substring(start, end), name, normalized, rules)?.also { if (!it.masked) covered = end }
        }.toList()
    }

    /** El separador de la parte que tiene su `Content-Disposition` en [position], o null si no está en las líneas de antes. */
    private fun boundaryOf(text: String, position: Int): String? {
        var end = text.lastIndexOf('\n', position - 1)
        repeat(PART_HEADERS) {
            if (end < 0) return null
            val start = text.lastIndexOf('\n', end - 1) + 1
            val line = text.substring(start, end).trim()
            if (line.startsWith("--")) return line
            if (line.isEmpty()) return null
            end = start - 1
        }
        return null
    }

    /** Dónde termina, desde [from], el valor que va antes de la próxima línea que empieza con [boundary]: sin su salto de línea. */
    private fun separator(text: String, boundary: String, from: Int): Int? {
        var i = text.indexOf(boundary, from)
        while (i >= 0) {
            var line = i
            while (line > from && text[line - 1] in " \t") line--
            if (line > from && text[line - 1] == '\n') return if (line - 1 > from && text[line - 2] == '\r') line - 2 else line - 1
            i = text.indexOf(boundary, i + 1)
        }
        return null
    }

    /** La próxima vez que aparece [regex] desde una posición que solo avanza, sin volver a recorrer el texto por cada consulta. */
    private class Next(private val text: String, private val regex: Regex) {
        private var searched = -1
        private var found: IntRange? = null

        fun from(position: Int): IntRange? {
            val last = found
            if (searched < 0 || position < searched || (last != null && last.first < position)) {
                found = regex.find(text, position)?.range
                searched = position
            }
            return found
        }
    }

    /** Dónde está el cierre de cada elemento de [text], por la posición de su `<`. Las etiquetas del mismo nombre se emparejan de adentro hacia afuera. */
    private fun closings(text: String): Map<Int, Int> {
        val open = mutableMapOf<String, ArrayDeque<Int>>()
        val closings = mutableMapOf<Int, Int>()
        ANY_TAG.findAll(text).forEach { match ->
            val (slash, tag) = match.destructured
            when {
                slash.isNotEmpty() -> open[tag]?.removeLastOrNull()?.let { closings[it] = match.range.first }
                text.getOrNull(attributes(text, match.range.last + 1).second - 2) != '/' -> open.getOrPut(tag, ::ArrayDeque).addLast(match.range.first)
            }
        }
        return closings
    }

    /** Los elementos y campos que llevan el nombre de una clave: `<token>…</token>`, `<input name="password" value="…">`. */
    fun xml(text: String, rules: RedactRules, cut: Boolean = true): List<KeyHit> {
        if ('<' !in text) return emptyList()
        // Un body que Chucker cortó: el elemento sin cerrar llega hasta el final. Un HTML puede nombrar un `<token>` en su texto.
        val document = cut && text.trimStart().startsWith("<") && !HtmlTexts.isHtml(text)
        val closings by lazy(LazyThreadSafetyMode.NONE) { closings(text) }
        fun content(open: Int, start: Int, tag: String): IntRange? =
            closings[open]?.let { start until it } ?: when {
                tag.lowercase() in NEVER_CLOSED -> null
                document -> start until text.length
                // Una línea de log cortada tiene el valor pegado al `>`. En `falta <token> en values` es solo texto.
                text.getOrNull(start)?.let { !it.isWhitespace() && it != '<' } == true ->
                    start until (text.indexOfAny(charArrayOf('\n', '\r'), start).takeIf { it >= 0 } ?: text.length)
                else -> null
            }
        // Uno dentro de otro ya va enmascarado con el de afuera, salvo que ese no se toque porque ya traía su `***`.
        fun outermost(hits: Sequence<KeyHit?>): List<KeyHit> {
            var covered = 0
            return hits.filterNotNull().filter { hit -> (hit.start >= covered).also { if (it && !hit.masked) covered = hit.end } }.toList()
        }
        val named = XML_WITH_ATTRIBUTES.findAll(text).mapNotNull { match ->
            val (attributes, end) = attributes(text, match.range.last + 1)
            val name = NAME_ATTRIBUTES.firstNotNullOfOrNull { attributes[it] }?.let(text::substring) ?: return@mapNotNull null
            val normalized = rules.keyOf(KeyValues.field(name)) ?: return@mapNotNull null
            val range = attributes["value"] ?: attributes["content"] ?: if (text.getOrNull(end - 1) != '>' || text[end - 2] == '/') null else content(match.range.first, end, match.groupValues[1])
            range?.let { whole(it, text.substring(it), name, normalized, rules) }
        }
        return outermost(named) + outermost(XML_TAG.findAll(text).map { match ->
            val normalized = rules.keyOf(match.groupValues[2]) ?: return@map null
            val start = match.range.last + 1
            content(match.range.first, start, match.groupValues[1])?.let { whole(it, text.substring(it), match.groupValues[2], normalized, rules) }
        })
    }

    /**
     * Los atributos de una etiqueta desde [from], con la posición de su valor sin comillas, y dónde termina la etiqueta. Un `>`
     * o la otra comilla dentro de un valor no lo cortan; una comilla sin cerrar llega hasta el final de la línea. En un log, la
     * comilla puede ir escapada: `name=\"token\"`.
     */
    fun attributes(text: String, from: Int): Pair<Map<String, IntRange>, Int> {
        val found = linkedMapOf<String, IntRange>()
        fun skip(start: Int, matches: (Char) -> Boolean): Int {
            var p = start
            while (p < text.length && matches(text[p])) p++
            return p
        }
        var pos = from
        while (pos < text.length && text[pos] != '<') {
            if (text[pos] == '>') return found to pos + 1
            val nameEnd = skip(pos) { !it.isWhitespace() && it !in "=<>\"'/" }
            if (nameEnd == pos) {
                pos++
                continue
            }
            val equals = skip(nameEnd) { it.isWhitespace() }
            if (text.getOrNull(equals) != '=') {
                pos = nameEnd
                continue
            }
            val start = skip(equals + 1) { it.isWhitespace() }
            val slashes = skip(start) { it == '\\' } - start
            val quote = text.getOrNull(start + slashes)?.takeIf { it == '"' || it == '\'' }?.let { text.substring(start, start + slashes) + it }
            val value = if (quote == null) {
                start until skip(start) { !it.isWhitespace() && it !in "<>" }.let { if (text.startsWith("/>", it - 1)) it - 1 else it }
            } else {
                val inside = start + quote.length
                val close = text.indexOf(quote, inside)
                inside until if (close >= 0) close else skip(inside) { it != '\n' && it != '\r' }
            }
            found.putIfAbsent(text.substring(pos, nameEnd), value)
            pos = value.last + 1 + (quote?.length ?: 0)
        }
        return found to pos
    }

    private fun whole(range: IntRange, value: String, key: String, normalized: String, rules: RedactRules): KeyHit? {
        if (value.isBlank()) return null
        // Un body cortado, ya enmascarado, dentro de network.txt: lo que sigue es de otra llamada.
        val masked = KeyValues.isMasked(value) || value.startsWith(Redactor.MASK + "\n")
        return KeyHit(range.first, range.last + 1, key, KeyValues.mask(normalized, value, rules), masked)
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

    /**
     * Dónde cierra cada objeto o lista. Lo que se recorrió una vez se recuerda: en un body cortado con miles de `{` sin cerrar,
     * buscar el cierre de cada uno desde cero tardaría minutos.
     */
    private class Brackets(private val text: String) {
        private val ends = HashMap<Int, Int>()

        /** Lo que suman los que abren y restan los que cierran hasta cada carácter de la última línea que se pidió, y su mínimo desde ahí. */
        private var lineStart = 0
        private var depths = IntArray(0)
        private var lowest = IntArray(0)

        /** La posición después del cierre de lo que abre en [from], o la del final de su línea de log. null si no cierra. */
        fun end(from: Int): Int? {
            if (from !in ends) scan(from)
            return ends.getValue(from).takeIf { it != OPEN }
        }

        private fun scan(from: Int) {
            val open = ArrayDeque<Int>()
            var quoted = false
            var i = from
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\n' && LOG_LINE.matcher(text).region(i + 1, text.length).lookingAt() -> break
                    c == '\\' -> i++
                    c == '"' -> quoted = !quoted
                    quoted -> Unit
                    c in OPENING -> open.addLast(i)
                    c in CLOSING -> {
                        ends[open.removeLast()] = i + 1
                        if (open.isEmpty()) return
                    }
                }
                i++
            }
            open.forEach { ends[it] = if (i < text.length) i else OPEN }
        }

        /** En lo que queda de la línea, después de [index], hay otro cierre sin su apertura: el del objeto donde está. */
        fun closesAfter(index: Int): Boolean {
            if (index !in lineStart until lineStart + depths.size) measure(index)
            return lowest[index - lineStart] < depths[index - lineStart]
        }

        private fun measure(index: Int) {
            lineStart = index
            while (lineStart > 0 && text[lineStart - 1] != '\n' && text[lineStart - 1] != '\r') lineStart--
            val end = text.indexOfAny(charArrayOf('\n', '\r'), index).let { if (it < 0) text.length else it }
            var depth = 0
            depths = IntArray(end - lineStart) {
                val c = text[lineStart + it]
                if (c in OPENING) depth++ else if (c in CLOSING) depth--
                depth
            }
            lowest = depths.copyOf()
            for (i in lowest.size - 2 downTo 0) lowest[i] = minOf(lowest[i], lowest[i + 1])
        }

        private companion object {
            const val OPEN = -1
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
        private val brackets: Brackets,
        private val cut: Boolean,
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
            if (separator == ',' && keyMark != null && PAIR_LIST.containsMatchIn(text.subSequence(maxOf(0, start - MAX_LIST_MARGIN), start - keyMark.quote.length))) {
                return valueAt(blanks(p + 1), quoted = true)
            }
            // El toString() de protobuf: `document { number: "123" }`.
            if (separator == '{' && keyMark == null && p > end) return hit(blockEnd(p), null)
            val arrow = separator == '=' && text.getOrNull(p + 1) == '>'
            if (separator != ':' && (separator != '=' || (keyMark != null && !arrow))) return null
            // `password := abc`, `token == null`, `password => abc`, `password:: abc`: los dos son el separador.
            if (arrow || text.getOrNull(p + 1) == '=' || text.startsWith("::", p)) p++
            p = blanks(p + 1)
            if (p >= text.length) return null
            line.moveTo(start)

            if (keyMark == null && normalized in rules.headers) return header(separator)
            val valueMark = markAt(p)
            // Antes de buscar dónde termina: en una línea larga con miles de estos sin cerrar, tardaría minutos.
            if (valueMark == null && looksAt(SYSTEM_OBJECT, p)) return null
            return when {
                valueMark != null -> if (keyMark == null && closes(valueMark)) null else quoted(valueMark)
                text[p] == '{' || text[p] == '[' -> hit(if (keyMark == null) valueEnd(p) else blockEnd(p), keyMark)
                keyMark != null -> hit(match(SCALAR, p) ?: return null, keyMark)
                separator == '=' && !inBrackets && inFields() -> hit(fieldEnd(), null)
                separator == ':' && !inBrackets && line.opened('}') && inFields() -> hit(fieldEnd(NEXT_COLON_FIELD), null)
                else -> bare()
            }
        }

        /** El valor que está en [from], lejos de su clave. [quoted]: es de un JSON. */
        fun valueAt(from: Int, quoted: Boolean): KeyHit? {
            p = from
            if (p >= text.length) return null
            line.moveTo(start)
            val mark = markAt(p)
            return when {
                mark != null -> quoted(mark)
                !quoted -> hit(fieldEnd(), null)
                text[p] == '{' || text[p] == '[' -> hit(blockEnd(p), Mark(0, "\""))
                else -> hit(match(SCALAR, p) ?: return null, Mark(0, "\""))
            }
        }

        private fun hit(valueEnd: Int, mark: Mark?): KeyHit? {
            val raw = text.substring(p, valueEnd).trimEnd()
            val value = if (raw.length <= 2 && raw.firstOrNull() in OPENING) "" else raw
            return hit(p + raw.length, value, mark?.text.orEmpty(), mark?.text.orEmpty())
        }

        private fun hit(valueEnd: Int, value: String, open: String, close: String): KeyHit? {
            if (value.isEmpty() || value in KeyValues.LITERALS || SYSTEM_TOKEN.matches(value)) return null
            if (open.isEmpty() && SYSTEM_NUMBERS[normalized]?.matches(value) == true) return null
            val replacement = open + KeyValues.mask(normalized, value, rules) + close
            return KeyHit(p, valueEnd, text.substring(start, end), replacement, KeyValues.isMasked(value))
        }

        /** `Authorization: Bearer …`: el resto de la línea o, si está dentro de un string, hasta que ese string cierre. */
        private fun header(separator: Char): KeyHit? {
            if (separator == '=') {
                if (text[p] in OPENING) return hit(valueEnd(p), null)
                if (inFields()) return hit(fieldEnd(), null)
            }
            if (line.opened(']') && inFields()) return hit(fieldEnd(NEXT_HEADER), null)
            var e = p
            // Un header llega al final de la línea. Unas comillas lo cierran solo si después no puede seguir su valor (`a="1"; b=2`).
            while (e < text.length && text[e] != '\n' && text[e] != '\r') {
                if (closesString(e) && looksAt(if (text[e] == '"') AFTER_STRING else LAST_QUOTE, e + 1)) break
                if (text[e] == '&' && separator == '=' && looksAt(NEXT_PAIR, e)) break
                if (text[e] == '\\' && looksAt(ESCAPED_NEWLINE, e)) break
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
            if (text[p] == '<') tagged()?.let { return hit(it, null) }
            match(NUMBER_GROUPS, p)?.let { return hit(it, null) }
            val scheme = SCHEME.matcher(text).region(p, text.length)
            val from = if (scheme.lookingAt()) scheme.end() else p
            val end = valueEnd(from).takeIf { it > from } ?: valueEnd(p).takeIf { it > p } ?: return null
            // El toString() de ContentValues separa los campos con un espacio y no pone comillas: `password=mi clave larga user=qa`.
            val phrase = if (PHRASES.any { normalized.endsWith(it) } && text.getOrNull(start - 1) !in "?&") match(PHRASE, end) else null
            return hit(phrase ?: end, null)
        }

        /** El valor va dentro de una etiqueta (`<b>abc</b>`) y [p] pasa a donde empieza, o él mismo parece una: `<abc>`. null si no es ninguno. */
        private fun tagged(): Int? {
            while (p < text.length) {
                val tag = OPEN_TAG.matcher(text).region(p, text.length).takeIf { it.lookingAt() } ?: return null
                val rest = text.substring(tag.end(), minOf(text.length, tag.end() + MAX_TAGGED)).substringBefore('\n')
                val isTag = tag.group(1).lowercase() in FORMAT_TAGS || "</${tag.group(1)}" in rest
                if (!isTag) return valueEnd(tag.end())
                p = blanks(tag.end())
            }
            return null
        }

        /** Un valor sin comillas sigue después de cada grupo que abre: `Document(number=123)`, `(ab)12`, `ab[c]d`. */
        private fun valueEnd(from: Int): Int {
            var e = bareEnd(from)
            while (text.getOrNull(e) in OPENING) e = bareEnd(if (e == from && text[e] == '(') parenthesisEnd(e) else blockEnd(e))
            return e
        }

        /**
         * El cierre del paréntesis con el que empieza el valor, sin contar los que van entre comillas. Si no cierra en su string o
         * en su línea, no se sabe dónde termina el valor: es todo lo que queda.
         */
        private fun parenthesisEnd(from: Int): Int {
            var depth = 0
            var i = from
            var opened: Mark? = null
            while (i < text.length && text[i] != '\n' && text[i] != '\r') {
                val mark = markAt(i)?.takeIf { it.quote != "'" }
                val quote = i + (mark?.slashes ?: 0)
                if (closesString(quote)) return quote
                if (mark != null) opened = if (opened == null) mark else opened.takeIf { it != mark }
                if (opened == null && text[i] == '(') depth++
                if (opened == null && text[i] == ')' && --depth == 0) return i + 1
                i += mark?.text?.length ?: 1
            }
            return if (i < text.length) maxOf(i, blockEnd(from)) else i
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
        private fun fieldEnd(next: Pattern = NEXT_FIELD): Int {
            var depth = 0
            var i = p
            while (i < text.length && text[i] != '\n' && text[i] != '\r' && !closesString(i)) {
                val c = text[i]
                if (c in OPENING) depth++
                // `password=ab)cd)`: el primero es parte del valor.
                if (c in CLOSING && depth-- == 0 && !(continues(i) && brackets.closesAfter(i))) return i
                if (c == ',' && depth <= 0 && looksAt(next, i)) return i
                i++
            }
            return i
        }

        /**
         * Hasta el cierre del objeto o la lista que abre en [from]. Si no cierra, hasta el final de la línea; en un body que
         * Chucker cortó, hasta el final: todo lo que sigue es de ese objeto.
         */
        private fun blockEnd(from: Int): Int = brackets.end(from) ?: when {
            cut && text.firstOrNull { !it.isWhitespace() } in OPENING -> text.length
            else -> text.indexOfAny(charArrayOf('\n', '\r'), from).let { if (it < 0) text.length else it }
        }

        private fun match(pattern: Pattern, from: Int): Int? = pattern.matcher(text).region(from, text.length).takeIf { it.lookingAt() }?.end()

        /** Estas comillas no abren el valor: cierran el texto donde está la clave (`"Ingresa tu token:", "otro"`). */
        private fun closes(mark: Mark): Boolean {
            val next = text.getOrNull(p + mark.text.length)
            return mark.quote == "\"" && line.inDouble && (next == null || next.isWhitespace() || next in ",:;)]}")
        }

        private fun slashesBefore(index: Int, from: Int): Int {
            var i = index
            while (i > from && text[i - 1] == '\\' && index - i < MAX_SLASHES) i--
            return index - i
        }

        private fun markAt(index: Int): Mark? {
            var i = index
            while (text.getOrNull(i) == '\\' && i - index < MAX_SLASHES) i++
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

    /** Un string dentro de otro duplica sus barras: seis niveles ya son 63. */
    private const val MAX_SLASHES = 64
    private val QUOTES = listOf("\"", "'", "&quot;", "&#34;", "&#39;", "&apos;")

    private const val SEPARATORS = ":={"

    /** También las comillas y los corchetes que rodean la clave. */
    private const val AFTER_KEY = "$SEPARATORS\"'\\&]"
    private const val OPENING = "({["
    private const val CLOSING = ")}]"

    private fun Char?.isWordPart(): Boolean = this != null && isLetterOrDigit()

    private operator fun String.contains(char: Char?): Boolean = char != null && indexOf(char) >= 0
}
