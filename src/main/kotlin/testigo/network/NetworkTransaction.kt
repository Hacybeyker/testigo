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
) {
    /** La URL para otro cliente HTTP. */
    val sentUrl: String get() = if (urlEncoded) url.orEmpty() else ChuckerUrl.encoded(url.orEmpty())

    /** Los parámetros de la query con sus valores, en orden. */
    val parameters: List<Pair<String, String>> get() = ChuckerUrl.parameters(url.orEmpty(), decode = urlEncoded)

    /** Seguía en curso cuando terminó el flow: ni respuesta ni error. No se sabe cómo iba a terminar. */
    val pending: Boolean get() = error == null && responseCode == null

    /** Con error de red o con status de error. */
    val failed: Boolean get() = error != null || (responseCode ?: 0) >= 400

    /** Duración en ms: la que midió Chucker o, si no, la diferencia entre request y response. */
    val durationMs: Long? get() = tookMs ?: responseDate?.let { end -> requestDate?.let { end - it } }

    /**
     * La transacción sanitizada: URL, headers, bodies y error. Todo lo que se escribe de la red (texto, HAR y
     * resumen) sale de aquí. Los bodies binarios no se escriben, así que se descartan.
     */
    fun redacted(redactor: Redactor): NetworkTransaction = copy(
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
    )
}
