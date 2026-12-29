package testigo.network

import java.time.Instant

/**
 * Convierte las llamadas de un flow a HAR 1.2, el formato que importan Chrome DevTools, Charles o Proxyman.
 * Recibe las transacciones ya sanitizadas ([NetworkTransaction.redacted]).
 */
object Har {

    fun build(transactions: List<NetworkTransaction>, creatorVersion: String): Map<String, Any?> =
        mapOf(
            "log" to mapOf(
                "version" to "1.2",
                "creator" to mapOf("name" to "testigo", "version" to creatorVersion),
                "entries" to entries(transactions),
            ),
        )

    /** HAR exige una hora: una llamada que no la tiene lleva la de la anterior, y lo dice. */
    private fun entries(transactions: List<NetworkTransaction>): List<Map<String, Any?>> {
        var last = transactions.firstNotNullOfOrNull { it.requestDate } ?: 0L
        return transactions.map { t ->
            last = t.requestDate ?: last
            entry(t, last)
        }
    }

    private fun entry(t: NetworkTransaction, startedAt: Long): Map<String, Any?> {
        val wait = (t.durationMs ?: 0).coerceAtLeast(0)
        val httpVersion = httpVersion(t.protocol)
        return buildMap {
            put("startedDateTime", Instant.ofEpochMilli(startedAt).toString())
            put("time", wait)
            put(
                "request",
                buildMap {
                    put("method", t.method ?: "GET")
                    put("url", t.sentUrl)
                    put("httpVersion", httpVersion)
                    put("cookies", t.requestHeaders.filter { it.name.equals("Cookie", ignoreCase = true) }.flatMap { it.value.split(';') }.mapNotNull(::cookie))
                    put("headers", headers(t.requestHeaders))
                    put("queryString", t.parameters.map { (name, value) -> mapOf("name" to name, "value" to value) })
                    if (t.requestBody != null || t.requestContentType != null || t.requestGap != null) {
                        put(
                            "postData",
                            buildMap {
                                put("mimeType", t.requestContentType.orEmpty())
                                put("text", if (t.requestBodyEncoded) "" else t.requestBody.orEmpty())
                                (if (t.requestBodyEncoded) BodyGap.notText(null) else t.requestGap)?.let { put("comment", it) }
                            },
                        )
                    }
                    put("headersSize", t.requestHeadersSize ?: -1)
                    put("bodySize", t.requestPayloadSize ?: if (t.requestBody == null && t.requestGap == null) 0 else -1)
                },
            )
            put(
                "response",
                mapOf(
                    "status" to (t.responseCode ?: 0),
                    "statusText" to t.responseMessage.orEmpty(),
                    "httpVersion" to httpVersion,
                    "cookies" to t.responseHeaders.filter { it.name.equals("Set-Cookie", ignoreCase = true) }.mapNotNull { setCookie(it.value) },
                    "headers" to headers(t.responseHeaders),
                    "content" to content(t),
                    "redirectURL" to t.responseHeaders.firstOrNull { it.name.equals("Location", ignoreCase = true) }?.value.orEmpty(),
                    "headersSize" to (t.responseHeadersSize ?: -1),
                    "bodySize" to (t.responsePayloadSize ?: -1),
                ) + listOfNotNull(t.error?.let { "_error" to it }), // aquí lo busca Chrome DevTools
            )
            put("cache", emptyMap<String, Any>())
            put("timings", mapOf("send" to 0, "wait" to wait, "receive" to 0))
            t.serverIp?.let { put("serverIPAddress", it) }
            if (t.cached) put("_fromCache", "disk")
            if (t.requestDate == null) put("comment", NO_TIME)
            t.error?.let { put("_error", it) }
            t.graphQlOperationName?.let { put("_graphQlOperation", it) }
        }
    }

    private fun content(t: NetworkTransaction): Map<String, Any?> = buildMap {
        // El tamaño descomprimido; el que viajó va en bodySize.
        put("size", t.responseBody?.takeIf { t.responseGap == null }?.toByteArray()?.size ?: t.responsePayloadSize ?: 0)
        put("mimeType", t.responseContentType.orEmpty())
        when {
            t.responseHasImage -> put("comment", "imagen: no se incluye en el HAR")
            t.responseBodyEncoded -> put("comment", BodyGap.notText(null))
            else -> {
                t.responseBody?.let { put("text", it) }
                t.responseGap?.let { put("comment", it) }
            }
        }
    }

    /** `nombre=valor`; null si no lo es, como un header ya enmascarado. */
    private fun cookie(text: String): Map<String, Any?>? =
        text.trim().takeIf { it.indexOf('=') > 0 }?.let { mapOf("name" to it.substringBefore('='), "value" to it.substringAfter('=')) }

    private fun setCookie(value: String): Map<String, Any?>? {
        val parts = value.split(';').map { it.trim() }
        fun attribute(name: String) = parts.drop(1).firstOrNull { it.substringBefore('=').equals(name, ignoreCase = true) }
        val cookie = cookie(parts.first()) ?: return null
        return cookie + buildMap {
            attribute("Path")?.let { put("path", it.substringAfter('=', "")) }
            attribute("Domain")?.let { put("domain", it.substringAfter('=', "")) }
            put("httpOnly", attribute("HttpOnly") != null)
            put("secure", attribute("Secure") != null)
        }
    }

    internal const val NO_TIME = "sin hora propia: lleva la de la llamada anterior"

    private fun headers(headers: List<Header>) = headers.map { mapOf("name" to it.name, "value" to it.value) }

    internal fun httpVersion(protocol: String?): String = when (protocol?.lowercase()) {
        null, "", "http/1.1" -> "HTTP/1.1"
        "http/1.0" -> "HTTP/1.0"
        "h2", "h2_prior_knowledge" -> "HTTP/2.0"
        "h3", "quic" -> "HTTP/3"
        else -> protocol.uppercase()
    }
}
