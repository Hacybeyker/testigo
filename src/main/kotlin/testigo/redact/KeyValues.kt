package testigo.redact

import testigo.util.Json

/**
 * Valor de una clave declarada dentro de un texto. [start]..[end] es el valor tal como está escrito (con sus
 * comillas) y [replacement] lo que va en su lugar. [masked]: ya estaba enmascarado.
 */
internal data class KeyHit(val start: Int, val end: Int, val key: String, val replacement: String, val masked: Boolean)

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
    fun normalizeField(name: String): String =
        RedactRules.normalize(if (name.endsWith("]")) name.substringAfterLast('[').removeSuffix("]") else name)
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

    private class Walker(private val text: String, private val rules: RedactRules) {
        private var pos = 0
        private val parts = mutableListOf<JsonPart>()

        fun run(): List<JsonPart> {
            value()
            return parts
        }

        private fun value() {
            ws()
            when (text[pos]) {
                '{' -> obj()
                '[' -> array()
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
            pos++
            ws()
            if (text[pos] == '}') {
                pos++
                return
            }
            // `{"name": "token", "value": "abc"}`: así van los headers y la query de un HAR, y muchos formularios.
            var name: String? = null
            var paired: IntRange? = null
            var pairedParts = 0..<0
            while (true) {
                ws()
                val keyStart = pos
                pos = stringEnd(pos)
                val key = decode(keyStart, pos)
                parts += JsonPart.Text(keyStart, pos, key, isKey = true)
                ws()
                pos++ // ':'
                ws()
                val start = pos
                val first = parts.size
                value()
                val normalized = RedactRules.normalize(key)
                if (normalized in rules.keys) declare(key, normalized, start, pos, first..<parts.size)
                if (key == "name" && text[start] == '"') name = decode(start, pos)
                if (key == "value") {
                    paired = start until pos
                    pairedParts = first..<parts.size
                }
                ws()
                val last = text[pos] != ','
                pos++ // ',' o '}'
                if (last) break
            }
            val normalized = name?.let(KeyValues::normalizeField)
            if (normalized != null && paired != null && normalized in rules.keys) declare(name, normalized, paired.first, paired.last + 1, pairedParts)
        }

        private fun array() {
            pos++
            ws()
            if (text[pos] == ']') {
                pos++
                return
            }
            while (true) {
                value()
                ws()
                val last = text[pos] != ','
                pos++ // ',' o ']'
                if (last) return
            }
        }

        /** El valor de una clave declarada se reemplaza completo: lo que se encontró adentro ([inside], en [parts]) ya no aplica. */
        private fun declare(key: String, normalized: String, start: Int, end: Int, inside: IntRange) {
            parts.subList(inside.first, inside.last + 1).clear()
            val raw = text.substring(start, end)
            val value = when (raw.first()) {
                '"' -> decode(start, end)
                '{', '[' -> if (raw.count { !it.isWhitespace() } == 2) "" else raw
                else -> if (raw in KeyValues.LITERALS) return else raw
            }
            if (value.isEmpty()) return
            val replacement = Json.quote(KeyValues.mask(normalized, value, rules))
            parts += JsonPart.Declared(KeyHit(start, end, key, replacement, KeyValues.isMasked(value)))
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
