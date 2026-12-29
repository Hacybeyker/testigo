package testigo.redact

/**
 * Los valores de las variables de los flows, buscados en cualquier forma en que pueden quedar escritos: tal cual, escapados
 * en JSON (`\"`, `\u0026`), en HTML (`&amp;`) o en una URL (`%26`, `+`). Una contraseña con un `&` o un `+` no aparece igual
 * en `report.html`, en `commands.json` y en la query de un request.
 */
internal class EnvValues(env: Map<String, String>) {
    class Variable(val name: String, val value: String) {
        val pattern: Regex by lazy { Regex(value.map(::written).joinToString("")) }
        val numeric: Boolean get() = value.all { it.isDigit() }
    }

    /** De la más larga a la más corta: una puede ser parte de otra. */
    val variables: List<Variable> = env.entries
        // `true` o `null` no son secretos, y enmascararlos rompería cualquier JSON.
        .filter { (_, value) -> value.length >= MIN_LENGTH && value.any { it != '*' } && value !in KeyValues.LITERALS }
        .map { Variable(it.key, it.value) }
        .sortedByDescending { it.value.length }

    fun mask(text: String): String = variables.fold(text) { acc, variable -> variable.pattern.replace(acc, Redactor.ENV_MASK) }

    private companion object {
        const val MIN_LENGTH = 3

        val HTML = mapOf('&' to "amp", '<' to "lt", '>' to "gt", '"' to "quot", '\'' to "apos")
        val JSON = mapOf('\n' to "n", '\r' to "r", '\t' to "t", '"' to "\"", '/' to "/")

        fun written(c: Char): String {
            // Una letra o un número sin tilde nunca se escapa.
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9') return c.toString()
            val forms = mutableListOf<String>()
            HTML[c]?.let { forms += "&$it;" }
            forms += "&#0*${c.code};"
            forms += "&#[xX]0*${hex(c.code.toString(16))};"
            forms += "\\\\+u" + hex("%04x".format(c.code))
            JSON[c]?.let { forms += "\\\\+" + Regex.escape(it) }
            // Los dos caracteres de un emoji solo tienen bytes juntos: en una URL, esos quedan fuera.
            if (!c.isSurrogate()) forms += c.toString().toByteArray().joinToString("") { "%(?:25)*" + hex("%02x".format(it)) }
            if (c == ' ') forms += "\\+"
            forms += if (c == '\\') "\\\\+" else Regex.escape(c.toString())
            return forms.joinToString("|", "(?:", ")")
        }

        /** Los dígitos hexadecimales, en mayúscula o minúscula. */
        fun hex(digits: String): String = digits.map { if (it.isLetter()) "[${it.lowercase()}${it.uppercase()}]" else it.toString() }.joinToString("")
    }
}
