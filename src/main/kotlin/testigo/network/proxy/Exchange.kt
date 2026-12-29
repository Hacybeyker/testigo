package testigo.network.proxy

import testigo.network.BodyGap
import testigo.network.GraphQl
import testigo.network.Header
import testigo.network.NetworkTransaction
import testigo.network.ReadableBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Una llamada que pasa por el proxy. La escribe el hilo de su conexión y la lee, quizás a medias, el que cierra el flow. */
internal class Exchange(
    val id: Long,
    val startedAt: Long,
    val method: String,
    val url: String,
    val host: String,
    val requestHeaders: List<Header> = emptyList(),
    room: AtomicLong = AtomicLong(Long.MAX_VALUE),
) {
    val requestBody = BodyCopy(MAX_BODY, room)
    val responseBody = BodyCopy(MAX_BODY, room)

    @Volatile var response: HttpHead? = null
    @Volatile var endedAt: Long? = null
    @Volatile var error: String? = null

    /** La respuesta empezó a llegar y se cortó. */
    @Volatile var cut = false

    /** Mientras espera la respuesta, dice si la app sigue ahí. */
    @Volatile var abandoned: (() -> Boolean)? = null

    fun toTransaction(): NetworkTransaction {
        val head = response
        val end = endedAt
        val status = head?.start?.split(' ')?.getOrNull(1)?.toIntOrNull()
        val requestType = type(requestHeaders)
        val responseType = head?.let { type(it.headers) }
        val sent = Text.of(requestBody, requestHeaders)
        val received = head?.let { Text.of(responseBody, it.headers) }
        val operation = requestHeaders.firstOrNull { it.name.equals("X-APOLLO-OPERATION-NAME", ignoreCase = true) }?.value ?: GraphQl.operation(sent.text)
        return NetworkTransaction(
            id = id,
            requestDate = startedAt,
            responseDate = end,
            tookMs = end?.let { it - startedAt },
            protocol = "http/1.1",
            method = method,
            url = url,
            urlEncoded = true,
            host = host,
            path = url.substringAfter("://").let { rest -> rest.indexOf('/').let { if (it < 0) "/" else rest.substring(it) } },
            requestHeaders = requestHeaders,
            requestHeadersSize = null,
            requestContentType = requestType,
            requestBody = sent.text,
            requestBodyEncoded = sent.binary,
            requestPayloadSize = requestBody.size,
            responseCode = status,
            responseMessage = head?.start?.split(' ', limit = 3)?.getOrNull(2),
            error = error,
            responseHeaders = head?.headers.orEmpty(),
            responseHeadersSize = null,
            responseContentType = responseType,
            responseBody = received?.text,
            responseBodyEncoded = received?.binary == true && responseType?.startsWith("image/") != true,
            responsePayloadSize = head?.let { responseBody.size },
            responseHasImage = received?.binary == true && responseType?.startsWith("image/") == true,
            graphQlOperationName = operation,
            requestGap = sent.gap,
            responseGap = head?.length?.takeIf { cut }?.let { BodyGap.unread(responseBody.size, it) } ?: received?.gap,
            incomplete = cut,
            graphQlErrors = operation != null && GraphQl.failed(received?.text),
        )
    }

    private fun type(headers: List<Header>) = headers.firstOrNull { it.name.equals("Content-Type", ignoreCase = true) }?.value

    /** Un body listo para mostrar: descomprimido y como texto, o marcado como binario. [gap]: lo que le falta. */
    private class Text(val text: String?, val binary: Boolean, val gap: String? = null) {
        companion object {
            fun of(body: BodyCopy, headers: List<Header>): Text {
                val raw = body.bytes
                if (raw.isEmpty()) return Text(null, binary = false, body.size.takeIf { it > 0 }?.let { BodyGap.cut("testigo", 0, it) })
                val encoding = headers.firstOrNull { it.name.equals("Content-Encoding", ignoreCase = true) }?.value?.trim()?.lowercase()
                val plain = when (encoding) {
                    null, "", "identity" -> raw
                    "gzip", "x-gzip" -> unpack { GZIPInputStream(it) }(raw)
                    "deflate" -> unpack { InflaterInputStream(it) }(raw) ?: unpack { InflaterInputStream(it, Inflater(true)) }(raw)
                    else -> null // br, zstd: el JDK no los lee
                } ?: return Text(null, binary = true, BodyGap.compressed(encoding))
                val cut = body.truncated || plain.size > MAX_BODY
                val charset = charset(headers)
                val type = headers.firstOrNull { it.name.equals("Content-Type", ignoreCase = true) }?.value
                val text = decode(plain, charset, cut)
                    ?: ReadableBody.multipart(String(plain, Charsets.ISO_8859_1), type) { decode(it.toByteArray(Charsets.ISO_8859_1), charset, cut = false) }
                    ?: return Text(null, binary = true)
                val total = body.size.takeIf { plain === raw }
                val stored = if (plain === raw) raw.size else minOf(plain.size, MAX_BODY)
                return if (cut) Text(text.take(MAX_BODY), binary = false, BodyGap.cut("testigo", stored.toLong(), total)) else Text(text, binary = false)
            }

            /** Lo que se pueda sacar: un body cortado termina a la mitad de su compresión. */
            private fun unpack(open: (InputStream) -> InputStream): (ByteArray) -> ByteArray? = { raw ->
                val output = ByteArrayOutputStream()
                try {
                    open(ByteArrayInputStream(raw)).use { input ->
                        val buffer = ByteArray(8 * 1024)
                        while (output.size() <= MAX_BODY) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                } catch (_: IOException) {
                    // Lo que salió hasta aquí sirve.
                }
                output.toByteArray().takeIf { it.isNotEmpty() }
            }

            private fun charset(headers: List<Header>): Charset {
                val type = headers.firstOrNull { it.name.equals("Content-Type", ignoreCase = true) }?.value.orEmpty()
                val name = CHARSET.find(type)?.groupValues?.get(1) ?: return Charsets.UTF_8
                return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
            }

            private fun decode(bytes: ByteArray, charset: Charset, cut: Boolean): String? {
                // El último carácter puede estar cortado: hasta tres bytes menos.
                for (missing in 0..if (cut) 3 else 0) {
                    val text = try {
                        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes, 0, bytes.size - missing)).toString()
                    } catch (_: CharacterCodingException) {
                        continue
                    }
                    return text.takeIf(ReadableBody::readable)
                }
                return null
            }
        }
    }

    companion object {
        /** El mismo máximo que Chucker. */
        const val MAX_BODY = 250_000
        private val CHARSET = Regex("""charset\s*=\s*"?([\w.:-]+)""", RegexOption.IGNORE_CASE)
    }
}
