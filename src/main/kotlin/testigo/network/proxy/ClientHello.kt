package testigo.network.proxy

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/** Lo primero que manda un cliente TLS, sin cifrar: a qué dominio va y qué protocolos habla. [bytes]: lo leído, para devolverlo. */
internal class ClientHello(val bytes: ByteArray, val host: String?, val protocols: List<String>) {
    /** gRPC y otros hablan solo HTTP/2: el proxy, solo HTTP/1.1. */
    val onlyHttp2: Boolean get() = protocols.isNotEmpty() && "http/1.1" !in protocols && "h2" in protocols

    companion object {
        const val HANDSHAKE = 0x16
        private const val MAX_RECORDS = 4

        /** Lee el saludo, que puede venir en más de un registro. Si no se entiende, sin dominio ni protocolos. */
        fun read(input: InputStream): ClientHello {
            val raw = ByteArrayOutputStream()
            val message = ByteArrayOutputStream()
            for (record in 1..MAX_RECORDS) {
                val header = input.readNBytes(5).also(raw::write)
                if (header.size < 5 || header[0].toInt() != HANDSHAKE) break
                message.write(input.readNBytes(unsigned(header, 3)).also(raw::write))
                val sofar = message.toByteArray()
                if (sofar.size >= 4 && sofar.size - 4 >= (unsigned(sofar, 1) shl 8 or (sofar[3].toInt() and 0xFF))) break
            }
            val (host, protocols) = try {
                extensions(ByteBuffer.wrap(message.toByteArray()))
            } catch (_: BufferUnderflowException) {
                null to emptyList()
            } catch (_: IllegalArgumentException) {
                null to emptyList()
            }
            return ClientHello(raw.toByteArray(), host, protocols)
        }

        private fun extensions(hello: ByteBuffer): Pair<String?, List<String>> {
            var host: String? = null
            var protocols = emptyList<String>()
            hello.skip(4 + 2 + 32) // tipo y largo, versión, aleatorio
            hello.skip(hello.byte()) // sesión
            hello.skip(hello.short16()) // cifrados
            hello.skip(hello.byte()) // compresión
            var left = hello.short16()
            while (left >= 4) {
                val type = hello.short16()
                val size = hello.short16()
                val content = hello.slice().limit(size)
                when (type) {
                    0 -> { content.skip(3); host = content.text(content.short16()) }
                    16 -> { content.skip(2); protocols = buildList { while (content.hasRemaining()) add(content.text(content.byte())) } }
                }
                hello.skip(size)
                left -= 4 + size
            }
            return host to protocols
        }

        private fun unsigned(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF shl 8) or (bytes[at + 1].toInt() and 0xFF)
        private fun ByteBuffer.byte(): Int = get().toInt() and 0xFF
        private fun ByteBuffer.short16(): Int = short.toInt() and 0xFFFF
        private fun ByteBuffer.skip(count: Int) { position(position() + count) }
        private fun ByteBuffer.text(size: Int): String = ByteArray(size).also(::get).toString(Charsets.US_ASCII)
    }
}
