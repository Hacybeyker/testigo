package testigo.network

import testigo.redact.Redactor

data class Header(val name: String, val value: String)

/**
 * Una llamada HTTP de la app, venga de la base de Chucker o del proxy de testigo. Lo que la fuente no tenga queda en null.
 */
data class NetworkTransaction(
    val id: Long,
    val requestDate: Long?,
    val responseDate: Long?,
    val tookMs: Long?,
    val protocol: String?,
    val method: String?,
    val url: String?,
    val host: String?,
    val path: String?,
    val requestHeaders: List<Header>,
    val requestHeadersSize: Long?,
    val requestContentType: String?,
    val requestBody: String?,
    val requestBodyEncoded: Boolean,
    val requestPayloadSize: Long?,
    val responseCode: Int?,
    val responseMessage: String?,
    val error: String?,
    val responseHeaders: List<Header>,
    val responseHeadersSize: Long?,
    val responseContentType: String?,
    val responseBody: String?,
    val responseBodyEncoded: Boolean,
    val responsePayloadSize: Long?,
    val responseHasImage: Boolean,
    val graphQlOperationName: String?,
    /** [url] es la que viajó. Chucker la guarda decodificada: hay que volver a codificarla para repetir la llamada. */
    val urlEncoded: Boolean = false,
    /** Lo que le falta al body, con un texto de [BodyGap]; null si está entero. */
    val requestGap: String? = null,
    val responseGap: String? = null,
    /** La respuesta se cortó a la mitad: la app recibió menos de lo que anunció el servidor. */
    val incomplete: Boolean = false,
    /** La respondió la caché de la app: no salió a la red, y no se sabe a qué hora fue. */
    val cached: Boolean = false,
    val serverIp: String? = null,
    /** Respondió 200, pero con `errors` de GraphQL. */
    val graphQlErrors: Boolean = false,
) {
    /** La URL para otro cliente HTTP. */
    val sentUrl: String get() = if (urlEncoded) url.orEmpty() else ChuckerUrl.encoded(url.orEmpty())

    /** Los parámetros de la query con sus valores, en orden. */
    val parameters: List<Pair<String, String>> get() = ChuckerUrl.parameters(url.orEmpty(), decode = urlEncoded)

    /** Ni respuesta ni error: casi siempre, porque seguía en curso cuando terminó el flow. */
    val pending: Boolean get() = error == null && responseCode == null

    /** La app la dejó a medias, como al salir de una pantalla. No es un error del backend ni de la red. */
    val cancelled: Boolean get() = error != null && CANCELLED.containsMatchIn(error)

    /** Con error de red, con status de error o con errores de GraphQL. */
    val failed: Boolean get() = !cancelled && (error != null || (responseCode ?: 0) >= 400 || graphQlErrors)

    /** Duración en ms: la que midió Chucker o, si no, la diferencia entre request y response. */
    val durationMs: Long? get() = tookMs ?: responseDate?.let { end -> requestDate?.let { end - it } }

    /**
     * La transacción sanitizada: URL, headers, bodies y error. Todo lo que se escribe de la red (texto, HAR y
     * resumen) sale de aquí. Los bodies binarios no se escriben, así que se descartan.
     */
    fun redacted(redactor: Redactor): NetworkTransaction = copy(
        // Uno de verdad no puede ser un dato. Lo que mande un cliente mal hecho, sí.
        method = method?.let { if (METHOD.matches(it)) it else redactor.text(it) },
        url = url?.let(redactor::url),
        host = host?.let(redactor::text),
        path = path?.let(redactor::url),
        requestHeaders = requestHeaders.map { Header(redactor.text(it.name), redactor.header(it.name, it.value)) },
        requestContentType = requestContentType?.let(redactor::text),
        requestBody = if (requestBodyEncoded) null else requestBody?.let(redactor::text),
        responseMessage = responseMessage?.let(redactor::text),
        error = error?.let(redactor::text),
        responseHeaders = responseHeaders.map { Header(redactor.text(it.name), redactor.header(it.name, it.value)) },
        responseContentType = responseContentType?.let(redactor::text),
        responseBody = if (responseBodyEncoded) null else responseBody?.let(redactor::text),
        graphQlOperationName = graphQlOperationName?.let(redactor::text),
        serverIp = serverIp?.let(redactor::text),
    )

    companion object {
        /** El error que anota el proxy cuando el que se va es la app. */
        internal const val APP_LEFT = "java.io.IOException: la app cerró la conexión antes de terminar"

        private val METHOD = Regex("GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|CONNECT|TRACE")

        /** `Call.cancel()` de OkHttp, según dónde sorprenda a la llamada. Un servidor que corta da otros mensajes. */
        private val CANCELLED = Regex("^java\\.(?:io\\.IOException: Canceled|net\\.SocketException: Socket (?:is )?closed)|^" + Regex.escape(APP_LEFT))
    }
}
