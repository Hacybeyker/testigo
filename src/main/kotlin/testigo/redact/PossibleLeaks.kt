package testigo.redact

import java.util.Base64

/**
 * La segunda pasada del leak scan: lo que parece un dato, sin la certeza para enmascararlo ni para dar la evidencia por no apta.
 * Un sanitizador y un leak scan con las mismas reglas no ven lo mismo: esto avisa de lo que se les escapa a los dos.
 */
internal object PossibleLeaks {
    /** `password Secreta1`, `"password", "Secreta1"`, `pin es 4321`. Solo claves que casi nunca van seguidas de un número por otra razón. */
    private val KEY = Regex(
        """(?:(password|passwd|contrase[ñn]a|clave|senha)|(pin|otp|cvv|cvc))(?:(?:[ \t]?(?:->|→|[|(,;"'\[])){1,4}[ \t]?|[ \t]{1,2})(?:(?:es|is|era|was)[ \t]+)?""" +
            """(?:(?<number>\d{3,8})(?![\w.:*-])|(?=[^\s"'()<>|,;\[\]*]*\d)(?<text>[^\s"'()<>|,;\[\]*]{4,64})(?!\*))""",
        RegexOption.IGNORE_CASE,
    )

    /** Con guion bajo, raya o lo que sea entre los grupos: el patrón de tarjeta solo admite espacios, puntos y guiones. */
    private val CARD = Regex("""(?:\d{4}([^\p{L}\p{N}\r\n]{1,3})\d{4}\1\d{4}\1\d{1,7}|\d{4}([^\p{L}\p{N}\r\n]{1,3})\d{6}\2\d{5})(?!\p{N})""")

    private const val MIN_BASE64 = 16
    private val BASIC = Regex("""(?i)\bbasic[ \t]+$""")
    private val USER_AND_PASSWORD = Regex("""[^\s:]{2,}:\S{4,}""")

    /** Con estos ya se sabe si es texto: una imagen de varios MB no se decodifica entera. */
    private const val SAMPLE = 16

    /** Dónde empieza cada uno y qué parece. [scan]: las reglas del leak scan, para lo que va dentro de un base64. */
    fun find(text: String, rules: RedactRules, scan: (String) -> List<Finding>): List<Pair<Int, String>> =
        keys(text, rules) + encoded(text, scan) + if (TextPattern.CARD in rules.patterns) cards(text) else emptyList()

    private fun keys(text: String, rules: RedactRules): List<Pair<Int, String>> = TextPatterns.starting(text, KEY) { text[it] in "pcsoPCSO" }.mapNotNull { match ->
        val name = match.groups[1] ?: match.groups[2]!!
        // De un PIN o de un código, solo un número: `pin v2.3` no lo es.
        if (match.groups[2] != null && match.groups["number"] == null) return@mapNotNull null
        rules.keyOf(name.value)?.let { match.range.first to "posible clave $it" }
    }

    private fun cards(text: String): List<Pair<Int, String>> =
        TextPatterns.starting(text, CARD) { text[it] in '0'..'9' }
            .filter { match -> TextPatterns.isCard(match.value.filter { it.isDigit() }) }
            .map { it.range.first to "posible tarjeta" }

    private fun encoded(text: String, scan: (String) -> List<Finding>): List<Pair<Int, String>> {
        val found = mutableListOf<Pair<Int, String>>()
        var end = 0
        while (end < text.length) {
            val start = end
            while (end < text.length && isBase64(text[end])) end++
            if (end - start >= MIN_BASE64) rule(text, start, end, scan)?.let { found += start to "base64 con $it" }
            end++
        }
        return found
    }

    private fun rule(text: String, start: Int, end: Int, scan: (String) -> List<Finding>): String? {
        val decoded = decode(text.substring(start, end)) ?: return null
        return scan(decoded).firstOrNull()?.rule
            ?: "usuario y clave".takeIf { USER_AND_PASSWORD.matches(decoded) && BASIC.containsMatchIn(text.substring(maxOf(0, start - SAMPLE), start)) }
    }

    private fun isBase64(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '/' || c == '-' || c == '_'

    /** null si no es base64 de un texto. */
    private fun decode(value: String): String? {
        val digits = value.replace('-', '+').replace('_', '/')
        if (digits.length % 4 == 1 || printable(digits.take(SAMPLE), cut = digits.length > SAMPLE) == null) return null
        return printable(digits, cut = false)
    }

    /** [cut]: el último carácter puede haber quedado a medias. */
    private fun printable(digits: String, cut: Boolean): String? {
        val text = String(Base64.getDecoder().decode(digits), Charsets.UTF_8)
        val checked = if (cut) text.trimEnd('\uFFFD') else text
        return text.takeIf { checked.none { it == '\uFFFD' || (it.isISOControl() && it !in "\n\r\t") } }
    }
}
