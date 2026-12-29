package testigo.redact

/**
 * Una línea decodificada que recuerda de dónde salió cada carácter: `token\u003dabc`, `qa&#64;test.com` o `%3Ftoken%253Dabc` se
 * revisan como se leen y se enmascaran donde están escritos, sin volver a codificar el resto.
 */
internal class Decoded private constructor(val text: String, private val origins: IntArray) {

    /** Dónde está escrito, en la línea original, lo que va de [start] a [end]. */
    fun written(start: Int, end: Int): IntRange = origins[start] until origins[end]

    companion object {
        const val MARKS = "\\%&"

        /** Un dato puede venir codificado más de una vez: una URL dentro de otra, dentro de un JSON. */
        private const val MAX_ROUNDS = 3

        /** `\"` no: las comillas escapadas ya las entiende [TextKeys], y sin su barra cerrarían el string de afuera. */
        private val UNIT = Regex(
            """(?<!\\)\\++(?:u(?<unicode>[0-9A-Fa-f]{4})|(?<control>[nrt])|(?<slash>/))|(?<entity>&(?:#\d{1,7}|#[xX][0-9A-Fa-f]{1,6}|amp|lt|gt|quot|apos|nbsp);)|(?<bytes>(?:%(?:25)*[0-9A-Fa-f]{2})++)""",
        )
        private val BYTE = Regex("""%(?:25)*([0-9A-Fa-f]{2})""")

        /** null si [line] no tiene nada que decodificar. */
        fun of(line: String): Decoded? {
            var decoded: Decoded? = null
            repeat(MAX_ROUNDS) {
                val current = decoded?.text ?: line
                val next = round(current) ?: return decoded
                val before = decoded
                decoded = if (before == null) next else Decoded(next.text, IntArray(next.origins.size) { before.origins[next.origins[it]] })
            }
            return decoded
        }

        private fun round(text: String): Decoded? {
            val units = UNIT.findAll(text).toList().ifEmpty { return null }
            val out = StringBuilder(text.length)
            val origins = IntArray(text.length + 1)
            fun add(written: String, origin: Int) {
                for (i in written.indices) origins[out.length + i] = origin
                out.append(written)
            }
            fun copy(from: Int, to: Int) {
                for (i in from until to) origins[out.length + i - from] = i
                out.append(text, from, to)
            }
            var last = 0
            units.forEach { unit ->
                copy(last, unit.range.first)
                val start = unit.range.first
                when {
                    unit.groups["bytes"] != null -> bytes(unit.value) { char, at -> add(char, start + at) }
                    unit.groups["unicode"] != null -> add(unit.groups["unicode"]!!.value.toInt(16).toChar().toString(), start)
                    unit.groups["control"] != null -> add(CONTROLS.getValue(unit.groups["control"]!!.value), start)
                    unit.groups["slash"] != null -> add("/", start)
                    else -> add(HtmlTexts.unescape(unit.value), start)
                }
                last = unit.range.last + 1
            }
            copy(last, text.length)
            origins[out.length] = text.length
            return Decoded(out.toString(), origins.copyOf(out.length + 1))
        }

        private val CONTROLS = mapOf("n" to "\n", "r" to "\r", "t" to "\t")

        /** Cada carácter de `%C3%B1%20…`, que en UTF-8 son uno o más bytes, y dónde empieza. */
        private fun bytes(written: String, each: (String, Int) -> Unit) {
            val units = BYTE.findAll(written).toList()
            val bytes = ByteArray(units.size) { units[it].groupValues[1].toInt(16).toByte() }
            var i = 0
            while (i < bytes.size) {
                val lead = bytes[i].toInt() and 0xFF
                val length = (if (lead >= 0xF0) 4 else if (lead >= 0xE0) 3 else if (lead >= 0xC0) 2 else 1).coerceAtMost(bytes.size - i)
                each(String(bytes, i, length, Charsets.UTF_8), units[i].range.first)
                i += length
            }
        }
    }
}
