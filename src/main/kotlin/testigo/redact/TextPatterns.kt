package testigo.redact

/** Algo que se reconoce por su forma. [start]..[end] es lo que se reemplaza por [replacement]. */
internal class PatternHit(val start: Int, val end: Int, val replacement: String = Redactor.MASK)

/**
 * Los patrones de [TextPattern] sobre todo el texto. Un logcat puede pesar 50 MB: cada expresión se prueba solo donde aparece
 * una marca suya (`eyJ`, `@`, un número que empieza), no en cada posición.
 */
internal object TextPatterns {

    fun redact(text: String, patterns: Set<TextPattern>): String =
        TextPattern.entries.filter { it in patterns }.fold(text) { acc, pattern ->
            Redactor.apply(acc, find(acc, pattern).map { Redactor.Edit(it.start, it.end, it.replacement) })
        }

    fun find(text: String, patterns: Set<TextPattern>): List<Pair<Int, TextPattern>> =
        TextPattern.entries.filter { it in patterns }.flatMap { pattern -> find(text, pattern).map { it.start to pattern } }

    fun find(text: String, pattern: TextPattern): List<PatternHit> = when (pattern) {
        TextPattern.PRIVATE_KEY -> privateKeys(text)
        TextPattern.BEARER -> starting(text, BEARER) { (text[it] == 'b' || text[it] == 'B') && text.startsWith("bearer", it, ignoreCase = true) }.map { hit(it.groups[1]!!.range) }
        TextPattern.JWT -> marked(text, "eyJ", JWT).map { hit(it.range) }
        TextPattern.CREDENTIAL -> CREDENTIALS.flatMap { (mark, regex) -> marked(text, mark, regex).map { hit(it.groups[1]!!.range) } } +
            deviceTokens(text)
        TextPattern.EMAIL -> listOf("@", "%40").flatMap { emails(text, it) }
        TextPattern.NATIONAL_ID ->
            starting(text, NUMERIC_ID) { text[it].isDigit() }.filter { validId(it) }.map { hit(it.range) } +
                starting(text, CURP) { isUpper(text, it) && isUpper(text, it + 1) }.map { hit(it.range) }
        TextPattern.IBAN -> starting(text, IBAN) { isUpper(text, it) && isUpper(text, it + 1) }.filter { mod97(it.value) == 1 }.map { hit(it.range) }
        TextPattern.CARD -> starting(text, CARD) { text[it].isDigit() }.mapNotNull { match ->
            val digits = match.value.filter { it.isDigit() }
            if (isCard(digits)) PatternHit(match.range.first, match.range.last + 1, Redactor.MASK + digits.takeLast(4)) else null
        }
    }

    private fun hit(range: IntRange) = PatternHit(range.first, range.last + 1)

    /** Lo que [regex] encuentra en cada [mark]. */
    private fun marked(text: String, mark: String, regex: Regex): List<MatchResult> {
        val found = mutableListOf<MatchResult>()
        var i = text.indexOf(mark)
        while (i >= 0) {
            val match = regex.matchAt(text, i)
            if (match != null) found += match
            i = text.indexOf(mark, maxOf(i + 1, match?.range?.last ?: 0))
        }
        return found
    }

    /** Lo que [regex] encuentra donde empieza una palabra o un número que cumple [candidate]. */
    inline fun starting(text: String, regex: Regex, candidate: (Int) -> Boolean): List<MatchResult> {
        val found = mutableListOf<MatchResult>()
        var i = 0
        while (i < text.length) {
            val match = if (candidate(i) && !(i > 0 && text[i - 1].isLetterOrDigit())) regex.matchAt(text, i) else null
            if (match != null) found += match
            i = (match?.range?.last ?: i) + 1
        }
        return found
    }

    private fun isUpper(text: String, index: Int) = index < text.length && text[index] in 'A'..'Z'

    /** org.json y PHP escriben `/` como `\/`. */
    private const val BEARER_CHAR = """(?:[A-Za-z0-9._~+/-]|\\{1,7}/)"""

    /** Uno de menos de 20 caracteres tiene que llevar un número: `bearer token` es solo una frase. */
    private val BEARER = Regex("""(?i)\bbearer[ \t]+((?=[A-Za-z0-9._~+/-]*[0-9])$BEARER_CHAR{6,}+=*|$BEARER_CHAR{20,}+=*)""")

    /** Entero, cortado antes de la firma, sin firma o cifrado (JWE: cinco partes, y la segunda vacía con `alg: dir`). */
    private val JWT = Regex(
        """(?<![\w-])eyJ[\w-]{8,}+\.(?:eyJ[\w-]*+(?:\.[\w-]*+)?|[\w-]{8,}+(?:(?:\.[\w-]++){1,3}|\.)|\.[\w-]++\.[\w-]++\.[\w-]++)""",
    )

    /** Por el comienzo que les pone cada servicio. El grupo 1 es el secreto: en una URL firmada o con usuario, solo una parte. */
    private val CREDENTIALS: List<Pair<String, Regex>> = buildList {
        fun starts(mark: String, rest: String) = add(mark to Regex("""(?<![\w-])(${Regex.escape(mark)}$rest)"""))
        starts("AIza", """[\w-]{35,}""") // Google
        listOf("AKIA", "ASIA").forEach { starts(it, "[A-Z2-7]{16}(?!\\w)") } // AWS
        listOf("sk_test_", "sk_live_", "rk_test_", "rk_live_").forEach { starts(it, """\w{10,}""") } // Stripe
        listOf("ghp_", "gho_", "ghs_", "ghu_", "github_pat_").forEach { starts(it, """\w{22,}""") } // GitHub
        listOf("xoxb-", "xoxp-", "xoxa-").forEach { starts(it, """[\w-]{10,}""") } // Slack
        starts("ya29.", """[\w-]{20,}""") // OAuth de Google
        listOf("v1", "v2", "v3", "v4").forEach { v -> listOf("local", "public").forEach { starts("$v.$it.", """[\w-]{20,}(?:\.[\w-]+)?""") } } // PASETO
        starts("SG.", """[\w-]{16,}\.[\w-]{16,}""") // SendGrid
        starts("APP_USR-", """[\w-]{20,}""") // Mercado Pago
        starts("sk-", """(?=[\w-]*\d)[\w-]{20,}""") // OpenAI y Anthropic
        add("://" to Regex("""://([^\s/@:"'<>]*+:[^\s/@"'<>]++)@"""))
        add("sig=" to Regex("""(?<=[?&])sig=([\w%+/=-]{20,})""")) // Azure
    }
    private val DEVICE_TOKEN = Regex(""":APA91[\w-]{50,}""")

    /** El token de un dispositivo en Firebase: `<instalación>:APA91…`. */
    private fun deviceTokens(text: String): List<PatternHit> = marked(text, ":APA91", DEVICE_TOKEN).map { match ->
        var start = match.range.first
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] in "_-")) start--
        PatternHit(start, match.range.last + 1)
    }

    private val DOMAIN = Regex("""[\p{L}\p{N}][\p{L}\p{N}-]*+(?:\.[\p{L}\p{N}-]++)++""")
    private val TOP_LEVEL = Regex("""[A-Za-z]{2,}""")

    /**
     * `AudioManager@fb0baaecom.empresa.MediaUtil`: un objeto de Java con su hash, pegado al nombre de una clase. Solo con las
     * mayúsculas no alcanza: en `ana@correo.miEmpresa.com` y en `ana@empresa.comEnviar` hay un email.
     */
    private val OBJECT = Regex("""(?=[a-f]*[0-9])[0-9a-f]{5,}.*\.[A-Z]?[a-z]+[A-Z].*""")

    /** `icono@2x.png`, `pkg@1.2.3.tgz`: un archivo, no un dominio. */
    private val FILES = setOf("png", "jpg", "jpeg", "webp", "gif", "svg", "txt", "gz", "tgz", "jar", "aar", "apk", "js", "css", "json", "xml", "html", "log")

    private fun emails(text: String, at: String): List<PatternHit> {
        val found = mutableListOf<PatternHit>()
        var from = 0
        while (true) {
            val index = text.indexOf(at, from).takeIf { it >= 0 } ?: return found
            var start = index
            while (start > from && (text[start - 1].isLetterOrDigit() || text[start - 1] in "._%+-")) start--
            // La `n` de un salto de línea escapado: `\nqa@test.com`.
            if (start in 1..<index - 1 && text[start - 1] == '\\' && text[start] in "nrt") start++
            from = index + at.length
            val written = if (start < index) DOMAIN.matchAt(text, from)?.value else null
            if (written == null || OBJECT.matches(written)) continue
            // `qa@empresa.com.2`, `qa@empresa.com.txt`: hasta donde es un dominio.
            val domain = written.split('.').dropLastWhile { !TOP_LEVEL.matches(it) || it.lowercase() in FILES }
            if (domain.size < 2) continue
            from += domain.joinToString(".").length
            found += PatternHit(start, from)
        }
    }

    private val KEY_BEGIN = Regex("""-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----""")
    private val KEY_EDGE = Regex("""-----(BEGIN|END) [A-Z ]{0,40}PRIVATE KEY-----""")

    /** Sin su cierre, las líneas que siguen con forma de clave. */
    private val KEY_LINES = Regex("""[^\r\n"]*(?:\r?\n[ \t]*[A-Za-z0-9+/=]{16,}(?=[ \t]*(?:[\r\n"]|\z))){0,200}""")

    private fun privateKeys(text: String): List<PatternHit> {
        val found = mutableListOf<PatternHit>()
        var begin = KEY_BEGIN.find(text)
        while (begin != null) {
            val inside = begin.range.last + 1
            val edge = KEY_EDGE.find(text, inside)?.takeIf { it.groupValues[1] == "END" }
            val end = (edge ?: KEY_LINES.matchAt(text, inside))?.range?.last?.plus(1) ?: inside
            found += PatternHit(begin.range.first, end)
            begin = KEY_BEGIN.find(text, end)
        }
        return found
    }

    /** RUT de Chile, CPF y CNPJ de Brasil, y CUIT y CUIL de Argentina. */
    private val NUMERIC_ID = Regex(
        """(?<![\w.\-])(?:(?<rut>\d{1,2}\.\d{3}\.\d{3}-[\dkK]|\d{7,8}-[\dkK])|(?<cpf>\d{3}\.\d{3}\.\d{3}-\d{2})|(?<cnpj>\d{2}\.\d{3}\.\d{3}/\d{4}-\d{2})|""" +
            """(?<cuit>(?:2[03-7]|3[034])-\d{8}-\d))(?![\w\-])""",
    )
    private val CURP = Regex("""[A-Z]{4}\d{6}[HMX][A-Z]{5}[0-9A-Z]\d(?!\w)""")
    private val IBAN = Regex("""[A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?(?![A-Za-z0-9])""")

    /** El dígito verificador corresponde: así no pasa por documento el número de un build. */
    private fun validId(match: MatchResult): Boolean {
        val digits = match.value.filter { it.isLetterOrDigit() }.uppercase()
        fun check(length: Int, weight: (Int) -> Int): Int = 11 - (0 until length).sumOf { (digits[it] - '0') * weight(length - 1 - it) } % 11
        // Los pesos, desde la derecha: 2, 3, 4… y en los de 2 a 7 o de 2 a 9 vuelven a empezar.
        fun verifies(length: Int, last: Int, ten: Char) =
            when (val digit = check(length) { it % (last - 1) + 2 }) { 11 -> '0'; 10 -> ten; else -> '0' + digit } == digits[length]
        return when {
            match.groups["rut"] != null -> verifies(digits.length - 1, last = 7, ten = 'K')
            match.groups["cpf"] != null -> digits.toSet().size > 1 && verifies(9, last = 11, ten = '0') && verifies(10, last = 12, ten = '0')
            match.groups["cnpj"] != null -> verifies(12, last = 9, ten = '0') && verifies(13, last = 9, ten = '0')
            else -> verifies(10, last = 7, ten = '9')
        }
    }

    private fun mod97(iban: String): Int = iban.filter { it != ' ' }.let { it.drop(4) + it.take(4) }
        .fold(0) { rest, c -> if (c.isDigit()) (rest * 10 + (c - '0')) % 97 else (rest * 100 + (c - 'A' + 10)) % 97 }

    /** Entre los grupos de una tarjeta. El `+` es un espacio en una URL. */
    private const val GAP = """[ .+\-\u00a0\u202f]{1,2}"""

    /**
     * Seguidos (13 a 19 dígitos), en grupos de 4 (4111 1111 1111 1111, 4111.1111.1111.1111) o como Amex (3782 822463 10005).
     * Seguidos y después de `1.` son los decimales de un número.
     */
    private val CARD = Regex(
        """(?:(?<![0-9]\.)[0-9]{13,19}|[0-9]{4}($GAP)[0-9]{4}\1[0-9]{4}\1[0-9]{4}(?:\1[0-9]{3})?|3[47][0-9]{2}($GAP)[0-9]{6}\2[0-9]{5})(?![0-9A-Za-z])""",
    )

    /** Marcas de la región con un rango de 6 dígitos, todas de 16: Elo, Carnet, Naranja, Hipercard e Hiper. */
    private val REGIONAL = listOf(
        504175..504175, 506699..506778, 509000..509999, 627780..627780, 636297..636297, 636368..636368, 506199..506499,
        589562..589562, 606282..606282, 637095..637095, 637374..637374, 637433..637433, 637568..637568, 637599..637599, 637609..637612,
    )
    private val MAESTRO = setOf(5018, 5020, 5038, 5893, 6304)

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
