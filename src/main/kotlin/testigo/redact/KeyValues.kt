package testigo.redact

import testigo.util.Json

/**
 * Valor de una clave declarada dentro de un texto. [start]..[end] es el valor tal como está escrito (con sus
 * comillas) y [replacement] lo que va en su lugar. [masked]: ya estaba enmascarado.
 */
internal data class KeyHit(val start: Int, val end: Int, val key: String, val replacement: String, val masked: Boolean) {
    /** Solo el valor, sin las comillas que lo rodean en [text]: en un texto codificado, ellas también lo están. */
    fun inside(text: String): PatternHit {
        val mask = replacement.trim { it in "\\\"'&;#" || it.isLetter() }
        val (open, close) = replacement.substringBefore(mask) to replacement.substringAfter(mask)
        val from = if (text.startsWith(open, start)) start + open.length else start
        val to = if (close.isNotEmpty() && text.startsWith(close, end - close.length)) end - close.length else end
        return PatternHit(from, maxOf(from, to), mask)
    }
}

internal object KeyValues {
    private val MASKED = Regex("""\*{3,}\d{0,4}""")
    private const val MIN_CARD_DIGITS = 12

    /** No son secretos: `"password": false` dice que un campo es de contraseña, no la contraseña. */
    val LITERALS = setOf("null", "true", "false")

    fun isMasked(value: String): Boolean = value.isEmpty() || MASKED.matches(value)

    /** `***`; de una clave de tarjeta, `***` y los últimos 4 dígitos. */
    fun mask(normalizedKey: String, value: String, rules: RedactRules): String {
        if (normalizedKey in rules.lastFour) {
            val digits = value.filter { it.isDigit() }
            if (digits.length >= MIN_CARD_DIGITS) return Redactor.MASK + digits.takeLast(4)
        }
        return Redactor.MASK
    }

    /** La clave de un campo de formulario: de `user[password]`, `password`. */
    fun field(name: String): String = if (name.endsWith("]")) name.substringAfterLast('[').removeSuffix("]") else name
}

/** Una parte de un JSON que hay que mirar. [start]..[end] es como está escrita, con sus comillas. */
internal sealed interface JsonPart {
    val start: Int
    val end: Int

    /** El valor completo de una clave declarada; si es un objeto o una lista, entero. */
    data class Declared(val hit: KeyHit) : JsonPart {
        override val start get() = hit.start
        override val end get() = hit.end
    }

    /** Un string que no es de una clave declarada, ya decodificado. [isKey]: es el nombre de un campo. */
    data class Text(override val start: Int, override val end: Int, val content: String, val isKey: Boolean) : JsonPart

    data class Number(override val start: Int, override val end: Int, val raw: String) : JsonPart
}

/**
 * Recorre un JSON completo (un body, `commands.json`, la jerarquía de la pantalla) sin re-escribirlo: quien lo usa cambia
 * solo las partes que enmascara, y el resto queda byte a byte.
 */
internal object JsonParts {

    /** null si [text] no es JSON. */
    fun of(text: String, rules: RedactRules): List<JsonPart>? {
        val first = text.firstOrNull { !it.isWhitespace() }
        if (first != '{' && first != '[') return null
        if (runCatching { Json.parse(text) }.isFailure) return null
        // Con miles de niveles se acaba la pila: se revisa como texto.
        return runCatching { Walker(text, rules).run() }.getOrNull()
    }

    /** Cómo se llaman el nombre de un par, y el id, la ayuda y el texto de un nodo de la pantalla. */
    private val NAMES = setOf("name", "key", "id", "field")
    private val LABELS = setOf("resourceid", "hinttext")
    private val TEXTS = setOf("text", "accessibilitytext")

    private class Walker(private val text: String, private val rules: RedactRules) {
        /** Una clave declarada como está escrita, y su nombre en [RedactRules.keys]. */
        private class Key(val written: String, val normalized: String)

        private var pos = 0
        private val parts = mutableListOf<JsonPart>()
        private val declared = mutableListOf<KeyHit>()

        fun run(): List<JsonPart> {
            value()
            // El valor de una clave declarada se reemplaza completo: lo que se encontró adentro ya no aplica.
            var last = 0
            val outer = declared.sortedWith(compareBy({ it.start }, { -it.end })).filter { hit -> (hit.start >= last).also { if (it) last = hit.end } }
            var next = 0
            return outer.map(JsonPart::Declared) + parts.filter { part ->
                while (next < outer.size && outer[next].end <= part.start) next++
                next == outer.size || part.start < outer[next].start
            }
        }

        private fun value(inArray: Boolean = false) {
            ws()
            when (text[pos]) {
                '{' -> obj()
                '[' -> array(inArray)
                '"' -> {
                    val start = pos
                    pos = stringEnd(pos)
                    parts += JsonPart.Text(start, pos, decode(start, pos), isKey = false)
                }
                else -> {
                    val start = pos
                    while (pos < text.length && text[pos] !in ",]} \t\r\n") pos++
                    val raw = text.substring(start, pos)
                    if (raw !in KeyValues.LITERALS) parts += JsonPart.Number(start, pos, raw)
                }
            }
        }

        private fun obj() {
            var name: Key? = null
            var field: Key? = null
            val values = mutableListOf<IntRange>()
            val texts = mutableListOf<IntRange>()
            val labels = mutableSetOf<String?>()
            pos++
            while (next('}')) {
                val start = pos
                pos = stringEnd(pos)
                val key = decode(start, pos)
                parts += JsonPart.Text(start, pos, key, isKey = true)
                ws()
                pos++ // ':'
                val value = read()
                rules.keyOf(key)?.let { declare(Key(key, it), value) }
                when (RedactRules.normalize(key)) {
                    in NAMES -> name = name ?: string(value)?.let(::key)
                    in LABELS -> string(value)?.let { label ->
                        labels += label
                        field = field ?: rules.keyOfField(label)?.let { Key(label, it) }
                    }
                    in TEXTS -> texts += value
                    "value" -> values += value
                }
            }
            // `{"name": "token", "value": "abc"}`: así van los headers y la query de un HAR, y muchos formularios.
            name?.let { key -> values.forEach { declare(key, it) } }
            // `{"resource-id": "…:id/password", "hintText": "Contraseña", "text": "abc"}`: un campo vacío muestra su ayuda en `text`.
            field?.let { key -> texts.filter { string(it) !in labels }.forEach { declare(key, it) } }
        }

        private fun array(inArray: Boolean) {
            val items = mutableListOf<IntRange>()
            pos++
            while (next(']')) items += read(inArray = true)
            // `[["password", "abc"], …]`: el FormData de React Native y lo que sale de `Object.entries`.
            if (inArray && items.size == 2) string(items[0])?.let(::key)?.let { declare(it, items[1]) }
        }

        /** Avanza hasta el elemento siguiente. false si con [closing] ya terminó. */
        private fun next(closing: Char): Boolean {
            ws()
            if (text[pos] == closing) {
                pos++
                return false
            }
            if (text[pos] == ',') pos++
            ws()
            return true
        }

        private fun read(inArray: Boolean = false): IntRange {
            ws()
            val start = pos
            value(inArray)
            return start until pos
        }

        private fun key(name: String): Key? = rules.keyOf(KeyValues.field(name))?.let { Key(name, it) }

        private fun string(range: IntRange): String? = if (text[range.first] == '"') decode(range.first, range.last + 1) else null

        private fun declare(key: Key, range: IntRange) {
            val raw = text.substring(range)
            val value = when (raw.first()) {
                '"' -> decode(range.first, range.last + 1)
                '{', '[' -> if (raw.count { !it.isWhitespace() } == 2) "" else raw
                else -> if (raw in KeyValues.LITERALS) return else raw
            }
            if (value.isEmpty()) return
            val replacement = Json.quote(KeyValues.mask(key.normalized, value, rules))
            declared += KeyHit(range.first, range.last + 1, key.written, replacement, KeyValues.isMasked(value))
        }

        private fun decode(start: Int, end: Int): String {
            val raw = text.substring(start, end)
            return if ('\\' in raw) Json.parse(raw) as String else raw.substring(1, raw.length - 1)
        }

        private fun stringEnd(from: Int): Int {
            var i = from + 1
            while (text[i] != '"') i += if (text[i] == '\\') 2 else 1
            return i + 1
        }

        private fun ws() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }
    }
}
