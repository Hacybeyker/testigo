package testigo.network.proxy

import testigo.network.Header
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/** Lo que falló fue el lado de la app: cerró la conexión o canceló la llamada. */
internal class ClientGone(cause: IOException) : IOException(cause)

/** La primera línea y los headers de un request o de una respuesta HTTP/1.x, sin cambiar un byte de lo que no se toca. */
internal class HttpHead(val start: String, private val lines: List<String>) {
    val headers: List<Header> = lines.map { Header(it.substringBefore(':').trim(), utf8(it.substringAfter(':', "").trim())) }

    fun value(name: String): String? = headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value
    fun has(name: String, token: String): Boolean =
        headers.any { header -> header.name.equals(name, ignoreCase = true) && header.value.split(',').any { it.trim().equals(token, ignoreCase = true) } }

    val chunked: Boolean get() = has("Transfer-Encoding", "chunked")
    val length: Long? get() = value("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }

    fun with(start: String = this.start, without: Set<String> = emptySet(), extra: List<String> = emptyList()): HttpHead =
        HttpHead(start, lines.filterNot { it.substringBefore(':').trim().lowercase() in without } + extra)

    /**
     * Sin los formatos de compresión que Java no sabe leer (`br`, `zstd`), si la app acepta también uno que sí: el servidor
     * elige ese, y la app lo entiende igual. Si solo acepta los otros, no se toca.
     */
    fun withReadableEncodings(): HttpHead = HttpHead(
        start,
        lines.map { line ->
            if (!line.substringBefore(':').trim().equals("Accept-Encoding", ignoreCase = true)) return@map line
            val formats = line.substringAfter(':', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val readable = formats.filter { it.substringBefore(';').trim().lowercase() in READABLE }
            if (readable.isEmpty() || readable.size == formats.size) line else "${line.substringBefore(':')}: ${readable.joinToString(", ")}"
        },
    )

    fun writeTo(output: OutputStream) {
        output.write((listOf(start) + lines).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    companion object {
        private const val MAX_BYTES = 512 * 1024
        private val READABLE = setOf("gzip", "x-gzip", "deflate")

        /** null si la conexión se cerró sin mandar nada. */
        fun read(input: InputStream): HttpHead? {
            var budget = MAX_BYTES
            fun line(): String? = readLine(input, budget)?.also { budget -= it.length + 2 }
            var start = line() ?: return null
            while (start.isEmpty()) start = line() ?: return null
            val lines = mutableListOf<String>()
            while (true) {
                val next = line() ?: throw EOFException("la conexión se cerró en medio de los headers")
                if (next.isEmpty()) return HttpHead(start, lines)
                // Una línea que sigue a la anterior: obsoleto, pero válido.
                if (next[0] in " \t" && lines.isNotEmpty()) lines[lines.lastIndex] += " " + next.trim() else lines.add(next)
            }
        }

        fun readLine(input: InputStream, max: Int): String? {
            val line = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (line.size() == 0) null else throw EOFException("la conexión se cerró en medio de una línea")
                if (byte == '\n'.code) return line.toString(Charsets.ISO_8859_1).removeSuffix("\r")
                line.write(byte)
                if (line.size() > max) throw IOException("headers de más de ${MAX_BYTES / 1024} KB")
            }
        }

        private fun utf8(text: String): String {
            val decoded = String(text.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            return if ('\uFFFD' in decoded) text else decoded
        }
    }
}

/**
 * Un body mientras pasa: [bytes] guarda solo el principio y [size] cuenta todo. [room]: lo que todavía cabe entre todos los
 * del flow, que se guardan en memoria hasta el final.
 */
internal class BodyCopy(private var limit: Int, private val room: AtomicLong = AtomicLong(Long.MAX_VALUE)) {
    private val kept = ByteArrayOutputStream()

    @Volatile
    var size: Long = 0
        private set

    val bytes: ByteArray @Synchronized get() = kept.toByteArray()
    val truncated: Boolean @Synchronized get() = size > kept.size()

    /** Una imagen no se escribe en ningún archivo: alcanza con lo justo para saber que no es texto. */
    @Synchronized
    fun onlyStart() {
        limit = START
    }

    @Synchronized
    fun add(buffer: ByteArray, count: Int) {
        val fits = minOf(limit - kept.size(), count).takeIf { it > 0 && room.addAndGet(-it.toLong()) >= 0 }
        if (fits != null) kept.write(buffer, 0, fits)
        size += count
    }

    private companion object {
        const val START = 4 * 1024
    }
}

/** Pasa un body de un lado al otro a medida que llega, sin esperar el final: una respuesta en streaming sigue siéndolo. */
internal object BodyRelay {
    fun chunked(input: InputStream, output: OutputStream, copy: BodyCopy) {
        while (true) {
            val line = HttpHead.readLine(input, 8 * 1024) ?: throw EOFException("la conexión se cerró en medio del body")
            val size = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("un bloque del body no dice su largo")
            output.write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
            if (size == 0L) break
            exactly(size, input, output, copy)
            HttpHead.readLine(input, 2)
            output.write(CRLF)
            output.flush()
        }
        // Headers al final del body: casi nunca hay.
        while (true) {
            val trailer = HttpHead.readLine(input, 64 * 1024) ?: throw EOFException("la conexión se cerró en medio del body")
            output.write("$trailer\r\n".toByteArray(Charsets.ISO_8859_1))
            if (trailer.isEmpty()) break
        }
        output.flush()
    }

    fun exactly(length: Long, input: InputStream, output: OutputStream, copy: BodyCopy) {
        val buffer = ByteArray(BUFFER)
        var left = length
        while (left > 0) {
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("la conexión se cerró en medio del body")
            output.write(buffer, 0, count)
            output.flush()
            copy.add(buffer, count)
            left -= count
        }
    }

    fun untilClosed(input: InputStream, output: OutputStream, copy: BodyCopy) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            output.flush()
            copy.add(buffer, count)
        }
    }

    private const val BUFFER = 16 * 1024
    private val CRLF = "\r\n".toByteArray()
}
