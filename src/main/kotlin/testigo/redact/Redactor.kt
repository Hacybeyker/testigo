package testigo.redact

import testigo.BuildInfo
import testigo.util.Json
import java.net.URLEncoder

/** Un hallazgo del leak scan dentro de un texto. Nunca incluye el valor encontrado. */
data class Finding(val line: Int, val rule: String)

/**
 * Sanitiza la evidencia de texto antes de escribirla en `evidence/` (solo con `--redact` o `redact.enabled`):
 * 1. Los valores de las variables de los flows pasan a `****`.
 * 2. Los valores de las claves y headers declarados (presets y `testigo.yaml`) pasan a `***`.
 * 3. Los patrones activos (jwt, bearer, email, tarjeta…) pasan a `***`; de una tarjeta quedan los últimos 4 dígitos.
 * [leaks] vuelve a revisar un texto ya escrito: es el leak scan.
 *
 * Un JSON se sanitiza string por string: sigue siendo JSON válido, y lo que no cambia queda byte a byte.
 */
class Redactor(val rules: RedactRules, env: Map<String, String> = emptyMap()) {
    private val env = EnvValues(env)

    /** false: no enmascara nada, la evidencia queda tal cual. */
    val active: Boolean get() = rules != RedactRules.NONE || env.variables.isNotEmpty()

    /** Un texto de la app: un body, un log, un mensaje de error. */
    fun text(value: String): String = redact(value, ownNumbers = false)

    /**
     * Un archivo que arma `testigo` o Maestro (`metadata.json`, `commands.json`). Sus números son duraciones, tamaños y
     * códigos, no datos de la app: una variable `CANTIDAD=600` no los cambia.
     */
    fun document(value: String): String = redact(value, ownNumbers = true)

    /** Una URL, o su path: cada parte se revisa decodificada (`qa%40test.com`, `?variables=%7B%22password%22…`). */
    fun url(value: String): String {
        if (!active) return value
        val masked = text(value)
        val path = masked.substringBefore('?').split('/').joinToString("/") { part -> changed(decoded(part, plus = false))?.let(::encode) ?: part }
        if ('?' !in masked) return path
        val fragment = masked.substringAfter('?').indexOf('#').let { if (it < 0) "" else masked.substringAfter('?').substring(it) }
        return path + "?" + masked.substringAfter('?').removeSuffix(fragment).split('&').joinToString("&", transform = ::parameter) + fragment
    }

    private fun parameter(pair: String): String {
        val name = pair.substringBefore('=')
        val value = decoded(pair.substringAfter('=', ""), plus = true)
        val key = rules.keyOf(KeyValues.field(decoded(name, plus = true)))
        return when {
            key != null && !KeyValues.isMasked(value) && value !in KeyValues.LITERALS -> "$name=" + KeyValues.mask(key, value, rules)
            else -> changed(value)?.let { "$name=" + encode(it) } ?: pair
        }
    }

    /**
     * Cada `clave=valor` de una URL o de un formulario que lleva un `%`, con su posición: hay que mirarlo decodificado. Un `;`
     * o una `,` seguidos de otra `clave=` separan: juntos, un espacio decodificado cortaría el valor de la segunda.
     */
    private fun encodedParameters(text: String, all: Boolean = false): List<Pair<Int, String>> {
        if ('%' !in text) return emptyList()
        val found = mutableListOf<Pair<Int, String>>()
        var from = 0
        while (true) {
            val name = PARAMETER_NAME.find(text, from) ?: return found
            var end = name.range.last + 1
            while (end < text.length && !text[end].isWhitespace() && text[end] !in "&\"<>#") {
                if (text[end] in ";," && PARAMETER_NAME.matchesAt(text, end + 1)) break
                end++
            }
            val pair = text.substring(name.range.first, end)
            if (all || '%' in pair) found += name.range.first to pair
            from = end
        }
    }

    /** Como [encodedParameters], para un JSON que no es el valor de ningún parámetro: su posición y cómo queda enmascarado. */
    private fun encodedJson(text: String): List<Edit> {
        if ('%' !in text) return emptyList()
        val edits = mutableListOf<Edit>()
        var start = ENCODED_JSON.find(text)?.range?.first
        while (start != null) {
            val end = encodedJsonEnd(text, start)
            val written = text.substring(start, end)
            // Primero los parámetros: después de decodificar, un `%26` o un `+` de su valor lo partiría.
            changed(decoded(withoutParameters(written, all = true), plus = true))?.let { masked ->
                val literals = LITERALS.filter { it in written }
                edits += Edit(start, end, literals.fold(encode(masked)) { encoded, c -> encoded.replace(encode(c.toString()), c.toString()) })
            }
            start = ENCODED_JSON.find(text, end)?.range?.first
        }
        return edits
    }

    /** Hasta dónde llega. `?`, `&`, `=` y `#` son suyos dentro de un string (una clave `a&b`); fuera, son de la URL. */
    private fun encodedJsonEnd(text: String, start: Int): Int {
        var depth = 0
        var quoted = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val code = if (text[i] == '%') text.substring(i + 1, minOf(i + 3, text.length)).takeIf { it.length == 2 }?.toIntOrNull(16) else null
            val c = code?.toChar() ?: text[i]
            if (code == null && !c.isLetterOrDigit() && c !in UNENCODED && !(quoted && c in URL_PARTS && !text.startsWith(MASKED_STRING, i - MASKED_STRING.length))) break
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> quoted = !quoted
                quoted -> Unit
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> depth--
            }
            i += if (code == null) 1 else 3
        }
        return i
    }

    private fun withoutParameters(text: String, all: Boolean = false): String =
        apply(text, encodedParameters(text, all).map { (start, pair) -> Edit(start, start + pair.length, parameter(pair)) })

    private fun changed(value: String): String? = text(value).takeIf { it != value }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    /** Un `%` suelto o cortado queda como está: el resto se decodifica igual. En el path, un `+` es un `+`. */
    private fun decoded(value: String, plus: Boolean): String =
        ENCODED.replace(if (plus) value.replace('+', ' ') else value) { match ->
            String(match.value.split('%').drop(1).map { it.toInt(16).toByte() }.toByteArray())
        }

    /** Un header con nombre de clave declarada (`Authorization`, `apikey`, `token`) se enmascara entero; los demás se revisan. */
    fun header(name: String, value: String): String = when {
        value.isEmpty() -> value
        rules.keyOf(name) != null -> MASK
        URL_START.containsMatchIn(value) -> url(value)
        else -> text(value)
    }

    private fun redact(value: String, ownNumbers: Boolean): String {
        if (!active) return value
        val parts = JsonParts.of(value, rules) ?: return if (HtmlTexts.isHtml(value)) html(value) else plain(value)
        return apply(value, parts.mapNotNull { edit(it, ownNumbers) })
    }

    private fun edit(part: JsonPart, ownNumbers: Boolean): Edit? = when (part) {
        is JsonPart.Declared -> part.hit.takeIf { !it.masked }?.let { Edit(it.start, it.end, it.replacement) }
        is JsonPart.Text -> {
            val masked = when {
                !part.isKey -> text(part.content)
                // Los campos de un archivo de testigo o de Maestro los nombra él, no la app: `TIPO=app` no cambia `"app"`.
                ownNumbers -> TextPatterns.redact(part.content, rules.patterns)
                else -> TextPatterns.redact(env.mask(part.content), rules.patterns)
            }
            if (masked == part.content) null else Edit(part.start, part.end, Json.quote(masked))
        }
        is JsonPart.Number -> {
            val variable = !ownNumbers && env.variables.any { it.value == part.raw }
            val masked = if (variable) ENV_MASK else TextPatterns.redact(part.raw, rules.patterns)
            if (masked == part.raw) null else Edit(part.start, part.end, Json.quote(masked))
        }
    }

    private fun html(value: String): String {
        val masked = apply(value, HtmlTexts.of(value).mapNotNull { part -> changed(part.content)?.let { Edit(part.start, part.end, part.written(it)) } })
        return apply(masked, TextKeys.xml(masked, rules).filterNot { it.masked }.map { Edit(it.start, it.end, it.replacement) })
    }

    private fun plain(value: String): String {
        // Las tarjetas antes que las claves: una clave podría llevarse solo el primer grupo, y lo que queda ya no es una tarjeta.
        val masked = TextPatterns.redact(env.mask(value), rules.patterns.intersect(CARDS))
        // Por separado: en `%7B…%7D=` los dos miran el mismo trozo, y de dos cambios encimados solo queda uno.
        val withoutParameters = withoutParameters(apply(masked, encodedJson(masked)))
        val withoutEnv = apply(withoutParameters, LogBlocks.find(withoutParameters, rules).map { Edit(it.start, it.end, it.replacement) })
        val hits = TextKeys.find(withoutEnv, rules).filterNot { it.masked }
        return TextPatterns.redact(apply(withoutEnv, hits.map { Edit(it.start, it.end, it.replacement) }), rules.patterns - CARDS)
    }

    /**
     * Lo que quedó sin enmascarar en [text], un archivo de la evidencia: valores de variables, claves declaradas con su valor
     * a la vista y los patrones activos más [RedactRules.ALWAYS_SCANNED].
     */
    fun leaks(text: String): List<Finding> {
        val lines = LineIndex(text)
        return scan(text, ownNumbers = true).map { (position, rule) -> Finding(lines.of(position), rule) }.distinct().sortedBy { it.line }
    }

    /** Dónde empieza cada hallazgo y su regla; el de un string de un JSON, donde empieza el string. */
    private fun scan(text: String, ownNumbers: Boolean): List<Pair<Int, String>> {
        val parts = JsonParts.of(text, rules) ?: return if (HtmlTexts.isHtml(text)) scanHtml(text) else scanPlain(text)
        return parts.flatMap { part ->
            when (part) {
                is JsonPart.Declared -> if (part.hit.masked) emptyList() else listOf(part.start to "clave ${part.hit.key}")
                is JsonPart.Text -> {
                    val own = ownNumbers && (part.isKey || part.content in OWN_WORDS || OWN_TEXT.matches(part.content))
                    (if (own) patterns(part.content) else scan(part.content, ownNumbers = false)).map { part.start to it.second }
                }
                is JsonPart.Number -> {
                    val variables = if (ownNumbers) emptyList() else env.variables.filter { it.value == part.raw }
                    variables.map { part.start to "variable ${it.name}" } + patterns(part.raw).map { part.start to it.second }
                }
            }
        }
    }

    private fun scanHtml(text: String): List<Pair<Int, String>> =
        HtmlTexts.of(text).flatMap { part -> scan(part.content, ownNumbers = false).map { part.start to it.second } } +
            TextKeys.xml(text, rules).filterNot { it.masked }.map { it.start to "clave ${it.key}" }

    private fun scanPlain(text: String): List<Pair<Int, String>> =
        env.variables.flatMap { variable ->
            variable.pattern.findAll(text).map { it.range.first }
                .filterNot { inOwnLine(text, it) }
                .map { it to "variable ${variable.name}" }.toList()
        } + encodedParameters(text).filter { (_, pair) -> parameter(pair) != pair }.map { (start, pair) -> start to "parámetro ${pair.substringBefore('=')}" } +
            encodedJson(text).map { it.start to "JSON codificado" } +
            TextKeys.find(text, rules).filterNot { it.masked }.map { it.start to "clave ${it.key}" } +
            LogBlocks.find(text, rules).filter { it.first }.map { it.start to "clave ${it.key}" } + patterns(text)

    /**
     * `#3  GET  200  114 ms` o `Response headers` de `network.txt`: eso lo escribió testigo, no es el valor de una variable
     * `CANTIDAD=200` o `PARTE=headers`. Lo de la app va con sangría o en la línea de la URL.
     */
    private fun inOwnLine(text: String, position: Int): Boolean {
        val line = text.lastIndexOf('\n', position - 1) + 1
        return OWN_LINE.matchesAt(text, line) || OWN_PREFIX.matchAt(text, line)?.let { position <= it.range.last } == true
    }

    private fun patterns(text: String): List<Pair<Int, String>> =
        TextPatterns.find(text, rules.patterns + RedactRules.ALWAYS_SCANNED).map { (start, pattern) -> start to pattern.label }

    private class Edit(val start: Int, val end: Int, val replacement: String)

    companion object {
        const val MASK = "***"
        const val ENV_MASK = "****"
        /** De estas líneas, solo el principio es de testigo. */
        private val OWN_PREFIX = Regex("Error: |Operación: ")

        /** Lo que `network.txt` y el HAR dicen de un body que no está entero. */
        private const val GAP = """(?:no se guardó como texto(?:: \d+ bytes?)?|(?:Chucker|testigo) (?:no lo guardó(?:: \d+ bytes?)?|guardó (?:\d+ de|solo los primeros) \d+ bytes?)|""" +
            """la app leyó \d+ de \d+ bytes?|comprimido con (?:br|zstd|compress|otro formato))"""
        internal val OWN_LINE = Regex("""─{20,}\n|#\d+  \S+  |\d+ llamadas? · |Resumen de |Hora (?:del dispositivo|de esta máquina)\. |Sin leer: |Sin respuesta registrada: |Desde la caché de la app: |Error: errores de GraphQL, en el body|(?:Request|Response) (?:headers|body)(?: \([^)\n]*\))?(?:\n|$)|""" +
            """  \((?:ninguno registrado|vacío|imagen: no se incluye|$GAP(?:; $GAP)*)\)(?:\n|$)|""" +
            """Para repetirla con curl(?: \([^)\n]*\))?(?:\n|$)|curl(?: (?:-X [A-Z]+|-I|--compressed))* \\\n""")

        /** Lo que testigo escribe como valor en `network.har` y `network-summary.json`. */
        private val OWN_WORDS = setOf(
            "testigo", "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "1.2", BuildInfo.VERSION,
            "imagen: no se incluye en el HAR", "disk", "sin hora propia: lleva la de la llamada anterior", "errores de GraphQL",
            "la app no aceptó el certificado de testigo", "la app habla solo HTTP/2, como gRPC",
            "el servidor tiene un certificado que esta máquina no reconoce", "el servidor pide un certificado de cliente",
            "no es HTTP", "el build no acepta certificados instalados por el usuario",
        )

        /** La hora de una llamada y su versión de HTTP. */
        private val OWN_TEXT = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?Z|HTTP/\d(?:\.\d)?|$GAP(?:; $GAP)*""")

        /** Dónde empieza un JSON codificado sin `clave=` delante: un body entero (`%7B%22password%22…`, o `{%22…` si solo se codificaron las comillas). */
        private val ENCODED_JSON = Regex("""(?<![\w=%.\-])(?:%(?:7[Bb]|5[Bb])|[{\[]%22)""")

        /** Lo que `encodeURI` y OkHttp pueden dejar sin codificar dentro de él, además de letras y números. */
        private const val UNENCODED = "_.~%+*!'()-:,;@/${'$'}{}[]|^`\\"
        private const val URL_PARTS = "?&=#"

        /** Un string cortado y ya enmascarado: lo que sigue es de la URL. */
        private const val MASKED_STRING = "%22$MASK"
        private val CARDS = setOf(TextPattern.CARD)

        /** De esos, los que `URLEncoder` sí codifica. */
        private const val LITERALS = ":,;@/${'$'}!'(){}[]|^`\\$URL_PARTS"
        private val PARAMETER_NAME = Regex("""(?<![\w%.\-\[\]])[\w.\-\[\]%]++=""")
        private val ENCODED = Regex("(?:%[0-9A-Fa-f]{2})++")
        private val URL_START = Regex("""^(?:https?:/)?/""")

        /** Sin sanitizar: todo queda tal como salió de la app, Maestro y Chucker. */
        val NONE = Redactor(RedactRules.NONE)

        private fun apply(text: String, edits: List<Edit>): String {
            if (edits.isEmpty()) return text
            val out = StringBuilder(text.length)
            var last = 0
            edits.sortedBy { it.start }.forEach { edit ->
                if (edit.start < last) return@forEach
                out.append(text, last, edit.start).append(edit.replacement)
                last = edit.end
            }
            return out.append(text, last, text.length).toString()
        }
    }
}

/** Número de línea (desde 1) de una posición del texto. */
private class LineIndex(text: String) {
    private val starts: IntArray = buildList {
        add(0)
        text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
    }.toIntArray()

    fun of(position: Int): Int {
        val index = starts.binarySearch(position)
        return if (index >= 0) index + 1 else -index - 1
    }
}

/** Los patrones de [TextPattern] sobre todo el texto. */
internal object TextPatterns {
    /** Entre los grupos de una tarjeta. El `+` es un espacio en una URL. */
    private const val GAP = """[ .+\-\u00a0\u202f]{1,2}"""

    /** Marcas de la región con un rango de 6 dígitos, todas de 16: Elo, Carnet, Naranja, Hipercard e Hiper. */
    private val REGIONAL = listOf(
        504175..504175, 506699..506778, 509000..509999, 627780..627780, 636297..636297, 636368..636368, 506199..506499,
        589562..589562, 606282..606282, 637095..637095, 637374..637374, 637433..637433, 637568..637568, 637599..637599, 637609..637612,
    )
    private val MAESTRO = setOf(5018, 5020, 5038, 5893, 6304)

    private val REGEX: Map<TextPattern, Regex> = mapOf(
        TextPattern.PRIVATE_KEY to Regex(
            """-----BEGIN [A-Z ]*PRIVATE KEY-----(?:[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----|[^\r\n"]*(?:\r?\n[ \t]*[A-Za-z0-9+/=]{16,}(?=[ \t]*(?:[\r\n"]|\z))){0,200})""",
        ),
        TextPattern.BEARER to Regex("""(?i)\b(bearer)([ \t]+)[A-Za-z0-9._~+/-]{20,}=*"""),
        TextPattern.JWT to Regex("""(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*"""),
        TextPattern.EMAIL to Regex(
            """(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+(?:@|%40)[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+){0,126}\.[A-Za-z]{2,}(?![A-Za-z0-9-])""",
        ),
        // No los decimales de un número. Seguidos (13 a 19 dígitos), en grupos de 4 (4111 1111 1111 1111, 4111.1111.1111.1111) o como Amex (3782 822463 10005).
        TextPattern.CARD to Regex(
            """(?<![0-9A-Za-z]|[0-9]\.)(?:[0-9]{13,19}|[0-9]{4}($GAP)[0-9]{4}\1[0-9]{4}\1[0-9]{4}(?:\1[0-9]{3})?|3[47][0-9]{2}($GAP)[0-9]{6}\2[0-9]{5})(?![0-9A-Za-z])""",
        ),
    )

    fun redact(text: String, patterns: Set<TextPattern>): String =
        TextPattern.entries.filter { it in patterns }.fold(text) { acc, pattern ->
            REGEX.getValue(pattern).replace(acc) { match ->
                if (!valid(pattern, match.value)) match.value else replacement(pattern, match)
            }
        }

    fun find(text: String, patterns: Set<TextPattern>): List<Pair<Int, TextPattern>> =
        TextPattern.entries.filter { it in patterns }.flatMap { pattern ->
            REGEX.getValue(pattern).findAll(text).filter { valid(pattern, it.value) }.map { it.range.first to pattern }.toList()
        }

    private fun replacement(pattern: TextPattern, match: MatchResult): String = when (pattern) {
        TextPattern.BEARER -> match.groupValues[1] + match.groupValues[2] + Redactor.MASK
        TextPattern.CARD -> Redactor.MASK + match.value.filter { it.isDigit() }.takeLast(4)
        else -> Redactor.MASK
    }

    private fun valid(pattern: TextPattern, value: String): Boolean = pattern != TextPattern.CARD || isCard(value.filter { it.isDigit() })

    /**
     * Prefijo y largo de una marca real, y Luhn. Así no pasan por tarjeta los timestamps en ms (empiezan con 1),
     * los de vsync en ns (15 dígitos) ni los IDs que caen en Luhn por azar.
     */
    internal fun isCard(digits: String): Boolean {
        val length = digits.length
        fun prefix(n: Int) = digits.take(n).toInt()
        val brand = when {
            digits[0] == '4' -> length == 13 || length == 16 || length == 19 // Visa
            prefix(2) in 51..55 || prefix(4) in 2221..2720 -> length == 16 // Mastercard
            prefix(2) == 34 || prefix(2) == 37 -> length == 15 // Amex
            prefix(4) == 6011 || prefix(2) == 65 || prefix(3) in 644..649 || prefix(2) == 62 -> length in 16..19 // Discover, UnionPay
            prefix(4) in 3528..3589 -> length in 16..19 // JCB
            prefix(2) == 36 || prefix(3) in 300..305 -> length == 14 // Diners
            prefix(2) == 67 || prefix(4) in MAESTRO -> length in 16..19 // Maestro
            REGIONAL.any { prefix(6) in it } -> length == 16
            else -> false
        }
        return brand && luhn(digits)
    }

    private fun luhn(digits: String): Boolean {
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
        }
        return sum % 10 == 0
    }
}
