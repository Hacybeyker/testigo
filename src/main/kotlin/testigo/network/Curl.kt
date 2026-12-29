package testigo.network

/**
 * Un comando para repetir una llamada. [missing]: por qué no lleva el body, si la app mandó uno; null si está completo.
 * [hidden]: los headers que la app le pidió a Chucker que no guarde.
 */
data class CurlCommand(val command: String, val missing: String?, val hidden: List<String> = emptyList())

/**
 * El `curl` de una llamada, para pegarlo en una terminal. Recibe la transacción ya sanitizada y no ejecuta nada.
 *
 * Todo lo de la app va entre comillas simples, donde ningún shell cambia nada, y en su propia línea con sangría: la primera
 * es solo de testigo, y así el leak scan no la confunde con el valor de una variable `METODO=POST`.
 */
object Curl {
    private val TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val METHOD = Regex("[A-Za-z]+")

    /** Los pone curl o son de la conexión, y se guarda el body ya descomprimido: repetidos, el request saldría mal. */
    private val OWN_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding", "accept-encoding", "content-encoding")
    private val WITH_BODY = setOf("POST", "PUT", "PATCH")

    /** Linux no acepta un argumento de más de 128 KB, y Chucker guarda hasta 250 000 caracteres. */
    private const val MAX_BODY = 100_000

    /** Lo que deja `redactHeaders` de Chucker en lugar del valor. */
    const val HIDDEN = "**"

    /** null si no hay con qué armarlo: sin URL, o con un método que no es de HTTP. */
    fun of(t: NetworkTransaction): CurlCommand? {
        if (t.url.isNullOrEmpty() || !printable(t.url)) return null
        val method = (t.method ?: "GET").uppercase()
        if (!METHOD.matches(method)) return null

        val sent = t.requestBody.orEmpty()
        val missing = missing(t, sent)
        val body = sent.takeIf { missing == null && (it.isNotEmpty() || method in WITH_BODY) }
        val headers = t.requestHeaders.filter { TOKEN.matches(it.name) && printable(it.value) }

        val options = buildList {
            add("curl")
            when (method) {
                "GET" -> if (body != null) add("-X GET")
                "HEAD" -> add("-I")
                else -> add("-X $method")
            }
            if (headers.any { it.name.equals("Accept-Encoding", ignoreCase = true) }) add("--compressed")
        }
        val arguments = buildList {
            add(quote(t.sentUrl))
            headers.filter { it.name.lowercase() !in OWN_HEADERS }.forEach { add("-H " + quote(header(it))) }
            // OkHttp guarda el tipo con el body, no entre los headers. Sin ninguno, curl diría que es un formulario.
            if (headers.none { it.name.equals("Content-Type", ignoreCase = true) }) {
                val type = t.requestContentType?.takeIf { it.isNotBlank() && printable(it) }
                if (type != null) add("-H " + quote("Content-Type: $type")) else if (body != null) add("-H 'Content-Type:'")
            }
            // `-d @archivo` leería un archivo de quien lo pega.
            if (body != null) add((if (body.startsWith("@")) "--data-raw " else "-d ") + quote(body))
        }
        val hidden = headers.filter { it.value == HIDDEN && it.name.lowercase() !in OWN_HEADERS }.map { it.name }.distinct()
        return CurlCommand(options.joinToString(" ") + arguments.joinToString("") { " \\\n  $it" }, missing, hidden)
    }

    private fun missing(t: NetworkTransaction, body: String): String? = when {
        t.requestBodyEncoded -> BodyGap.notText(null)
        t.requestGap != null -> t.requestGap
        body.length > MAX_BODY -> "es muy largo para pegarlo"
        // Un multipart separa sus líneas con CRLF, y al pegarlo la terminal lo cambia.
        body.any { it.isISOControl() && it != '\n' && it != '\t' } -> "tiene caracteres que la terminal cambia"
        else -> null
    }

    /** Con `Nombre:` a secas, curl quita el header en vez de mandarlo vacío. */
    private fun header(header: Header): String = if (header.value.isBlank()) "${header.name};" else "${header.name}: ${header.value}"

    private fun printable(text: String): Boolean = text.none { it.isISOControl() }

    private fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
}
