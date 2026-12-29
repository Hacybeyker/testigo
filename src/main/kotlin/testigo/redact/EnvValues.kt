package testigo.redact

/**
 * Los valores de las variables de los flows, buscados en cualquier forma en que pueden quedar escritos: tal cual, escapados
 * en JSON (`\"`, `\u0026`), en HTML (`&amp;`) o en una URL (`%26`, `+`). Una contraseña con un `&` o un `+` no aparece igual
 * en `report.html`, en `commands.json` y en la query de un request.
 */
internal class EnvValues(env: Map<String, String>) {
    class Variable(val name: String, val value: String) {
        private val pattern: Regex by lazy {
            val long = value.length >= LONG
            // Un teléfono o un documento también se escriben en grupos: `987 654 321`, `45.678.912`.
            val gap = if (long && value.all { it.isDigit() }) "[ .\\-]?" else ""
            val written = forms(value).joinToString("|") { it.codePoints().toArray().joinToString(gap, transform = ::written) }
            if (long) return@lazy Regex(written, RegexOption.IGNORE_CASE)
            // Uno corto, solo suelto: `per` no está en `superior`, y si `123` estuviera en `51234` borraría media evidencia.
            // En `acmeLogin`, la mayúscula empieza otra palabra.
            Regex("""(?<![\p{L}\p{N}])(?:$written)(?![\p{Ll}\p{N}])""")
        }

        /** Dónde está su valor en [text], sin contar la hora, el proceso ni el hilo de cada línea de logcat. */
        fun find(text: String): List<IntRange> = pattern.findAll(text).map { it.range }.filterNot { LogBlocks.inPrefix(text, it.first) }.toList()
    }

    /** De la más larga a la más corta: una puede ser parte de otra. */
    val variables: List<Variable> = env.entries
        // `true` o `null` no son secretos, y enmascararlos rompería cualquier JSON.
        .filter { (_, value) -> value.length >= MIN_LENGTH && value.any { it != '*' } && value !in KeyValues.LITERALS }
        .map { Variable(it.key, it.value) }
        .sortedByDescending { it.value.length }

    fun mask(text: String): String = variables.fold(text) { acc, variable ->
        Redactor.apply(acc, variable.find(acc).map { Redactor.Edit(it.first, it.last + 1, Redactor.ENV_MASK) })
    }

    companion object {
        private const val MIN_LENGTH = 3

        /** Desde aquí, un valor no aparece por casualidad dentro de otra palabra. */
        private const val LONG = 6
        private val ESCAPED_EXPRESSION = Regex("""\\(\$\{[^$]*\})""")

        /** Cómo llega [value] al flow: si tiene un `\${…}`, Maestro le quita la barra. */
        fun forms(value: String): List<String> = listOf(value, ESCAPED_EXPRESSION.replace(value) { it.groupValues[1] }).distinct()

        private val HTML = mapOf("&" to "amp", "<" to "lt", ">" to "gt", "\"" to "quot", "'" to "apos")
        private val JSON = mapOf("\n" to "n", "\r" to "r", "\t" to "t", "\"" to "\"", "/" to "/")

        /** Por carácter Unicode y no por `Char`: un emoji son dos, y sueltos no significan nada en HTML ni en una URL. */
        private fun written(codePoint: Int): String {
            val c = String(Character.toChars(codePoint))
            // Una letra o un número sin tilde nunca se escapa.
            if (c[0] in 'a'..'z' || c[0] in 'A'..'Z' || c[0] in '0'..'9') return c
            val forms = mutableListOf<String>()
            HTML[c]?.let { forms += "&$it;" }
            forms += "&#0*$codePoint;"
            forms += "&#[xX]0*${hex(codePoint.toString(16))};"
            forms += c.map { "\\\\+u" + hex("%04x".format(it.code)) }.joinToString("")
            JSON[c]?.let { forms += "\\\\+" + Regex.escape(it) }
            forms += c.toByteArray().joinToString("") { "%(?:25)*" + hex("%02x".format(it)) }
            if (c == " ") forms += "\\+"
            // Un valor de varias líneas, donde se le puso sangría o CRLF.
            if (c == "\n") forms += "\\r?\\n[ \\t]*"
            forms += if (c == "\\") "\\\\+" else Regex.escape(c)
            return forms.joinToString("|", "(?:", ")")
        }

        /** Los dígitos hexadecimales, en mayúscula o minúscula. */
        private fun hex(digits: String): String = digits.map { if (it.isLetter()) "[${it.lowercase()}${it.uppercase()}]" else it.toString() }.joinToString("")
    }
}
