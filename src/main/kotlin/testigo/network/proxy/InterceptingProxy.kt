package testigo.network.proxy

import testigo.network.NetworkTransaction
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/** Por qué una conexión pasó sin leerse. */
internal enum class Unread(val reason: String, val remedy: String? = null) {
    REJECTED(
        "la app no aceptó el certificado de testigo",
        "falta instalarlo en el dispositivo, o la app usa certificate pinning; la primera llamada a cada dominio falló por esto, no por la app",
    ),
    HTTP2("la app habla solo HTTP/2, como gRPC"),
    SERVER("el servidor tiene un certificado que esta máquina no reconoce"),
    CLIENT_CERTIFICATE("el servidor pide un certificado de cliente"),
    NOT_HTTP("no es HTTP"),
    BUILD("el build no acepta certificados instalados por el usuario", "docs/USO.md, «Red sin Chucker»"),
    TLS("testigo no pudo abrir una conexión segura con el servidor"),
}

/**
 * Un proxy HTTP que solo escucha en esta máquina, por el que pasa el tráfico del dispositivo durante un flow. Los dominios
 * que [reads] acepta se leen y se anotan en [exchanges]; los demás pasan como están, sin mirar ni anotar nada.
 *
 * De lo que la app manda cambia dos cosas, y nada de lo que recibe: la versión (lee HTTP/1.1) y los formatos de compresión
 * que pide, para que la respuesta se pueda leer ([HttpHead.withReadableEncodings]). Y ante la duda no lee: si la app o el
 * servidor no aceptan el paso intermedio, las conexiones siguientes a ese dominio pasan enteras y queda en [unread].
 */
internal class InterceptingProxy(
    private val authority: CertificateAuthority,
    private val upstream: Upstream,
    private val reads: (String) -> Boolean,
    /** Ningún HTTPS se puede leer: se deja pasar y se anota con este motivo. */
    private val sealed: Unread? = null,
    private val memory: ProxyMemory = ProxyMemory(),
    /** Hasta cuánto después de abrirse, una conexión que se cierra sin pedir nada es un rechazo. */
    private val rejectionMs: Long = 3_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val server = ServerSocket(0, 128, InetAddress.getLoopbackAddress())
    private val threads = Executors.newCachedThreadPool { Thread(it, "testigo-proxy").apply { isDaemon = true } }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val ids = AtomicLong()
    private val calls = ConcurrentLinkedQueue<Exchange>()
    private val passed = ConcurrentHashMap<Pair<String, Unread>, AtomicLong>()
    private val room = AtomicLong(MAX_BODIES)

    @Volatile private var closed = false

    val port: Int get() = server.localPort
    val address: InetAddress get() = server.inetAddress
    val exchanges: List<Exchange> get() = calls.sortedWith(compareBy({ it.startedAt }, { it.id }))

    /** Por dominio y motivo, cuántas conexiones de los dominios pedidos pasaron sin leerse. */
    val unread: Map<Pair<String, Unread>, Long> get() = passed.mapValues { it.value.get() }

    fun start() {
        threads.execute {
            while (!closed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                threads.execute { client.tracked { serve(client) } }
            }
        }
    }

    override fun close() {
        // Mientras espera al servidor nadie mira si la app se fue. Una que canceló, o a la que se le acabó el tiempo, no sigue en curso.
        calls.filter { it.endedAt == null && it.abandoned?.invoke() == true }.forEach { it.error = NetworkTransaction.APP_LEFT }
        closed = true
        runCatching { server.close() }
        threads.shutdownNow()
        // Solo los de abajo: cerrar uno TLS espera al hilo que le está escribiendo a una app que no lee, y podría no volver nunca.
        // Sin el suyo, ese hilo falla, y es él quien cierra el TLS.
        sockets.filter { it !is SSLSocket }.forEach { runCatching { it.close() } }
        threads.awaitTermination(2, TimeUnit.SECONDS)
    }

    private fun Socket.tracked(block: () -> Unit) {
        sockets.add(this)
        try {
            if (!closed) block()
        } catch (_: IOException) {
            // Una conexión cortada es asunto de esa conexión; lo que se sabía de la llamada ya está anotado.
        } catch (_: InterruptedException) {
            // El proxy se está cerrando.
        } catch (_: RejectedExecutionException) {
            // Igual: llegó justo al cerrar.
        } finally {
            runCatching { close() }
            sockets.remove(this)
        }
    }

    private fun serve(client: Socket) {
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream())
        val head = HttpHead.read(input) ?: return
        val target = head.start.split(' ').getOrNull(1) ?: return
        if (head.start.startsWith("CONNECT ")) {
            val host = target.substringBeforeLast(':').removeSurrounding("[", "]")
            tunnel(client, input, host, target.substringAfterLast(':').toIntOrNull() ?: 443)
        } else {
            Relay(client, input, tls = false).run(head)
        }
    }

    private fun tunnel(client: Socket, input: BufferedInputStream, host: String, port: Int) {
        val output = client.getOutputStream()
        val route = try {
            connect(host, port, tls = true)
        } catch (e: IOException) {
            if (reads(host)) failed("CONNECT", if (port == 443) "https://$host/" else "https://$host:$port/", host, e)
            output.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
            return
        }
        route.socket.tracked {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            output.flush()
            val first = firstByte(client, input)
            when {
                !reads(host) -> pipe(client, input, route.socket, ByteArray(0))
                first == ClientHello.HANDSHAKE -> secure(client, input, route.socket, host, port)
                first != null && first.toChar() in 'A'..'Z' -> Relay(client, input, tls = false, fixed = host to port).run(HttpHead.read(input) ?: return@tracked, route)
                else -> {
                    if (first != null) note(host, Unread.NOT_HTTP)
                    pipe(client, input, route.socket, ByteArray(0))
                }
            }
        }
    }

    /** Hacia el servidor. Un request a este mismo proxy volvería a entrar por aquí, sin fin. */
    private fun connect(host: String, port: Int, tls: Boolean): Route {
        val route = upstream.connect(host, port, tls)
        if (route.socket.port == this.port && route.socket.inetAddress?.isLoopbackAddress == true) {
            route.socket.close()
            throw IOException("$host:$port es el proxy de testigo")
        }
        return route
    }

    /** Lo primero que manda la app, sin sacarlo de [input]; null si espera a que hable el servidor. */
    private fun firstByte(client: Socket, input: BufferedInputStream): Int? {
        client.soTimeout = FIRST_BYTE_MS
        input.mark(1)
        return try {
            input.read().takeIf { it >= 0 }.also { input.reset() }
        } catch (_: SocketTimeoutException) {
            input.reset()
            null
        } finally {
            client.soTimeout = 0
        }
    }

    private fun secure(client: Socket, input: BufferedInputStream, server: Socket, host: String, port: Int) {
        val hello = ClientHello.read(input)
        val known = sealed ?: memory.opaque[host] ?: Unread.HTTP2.takeIf { hello.onlyHttp2 }
        if (known != null) {
            note(host, known)
            return pipe(client, input, server, hello.bytes)
        }
        val remote = try {
            upstream.tls(server, hello.host ?: host, port)
        } catch (e: IOException) {
            // Para la app no pasó nada: otra conexión al mismo servidor, y que ella decida.
            val reason = when {
                e is ClientCertificateRequested -> Unread.CLIENT_CERTIFICATE
                e is SSLException && generateSequence<Throwable>(e) { it.cause }.any { it is CertificateException } -> Unread.SERVER
                else -> Unread.TLS
            }
            // Un corte de la red también llega aquí como TLS: la próxima conexión puede salir bien.
            if (reason != Unread.TLS) memory.opaque[host] = reason
            if (!closed) note(host, reason)
            return connect(host, port, tls = true).socket.let { again -> again.tracked { pipe(client, input, again, hello.bytes) } }
        }
        remote.tracked {
            val seen = ByteArrayInputStream(hello.bytes + input.readNBytes(input.available()))
            val local = authority.contextFor(hello.host ?: host).socketFactory.createSocket(client, seen, true) as SSLSocket
            local.tracked {
                val opened = System.nanoTime()
                // Sin esto, que se haya ido no dice por qué: la app pudo cerrarse o cancelar la llamada.
                var looked = false
                val head = try {
                    local.sslParameters = local.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
                    local.startHandshake()
                    looked = true
                    BufferedInputStream(local.inputStream).let { it to HttpHead.read(it) }
                } catch (e: IOException) {
                    looked = looked || e is SSLException && "fatal alert" in e.message.orEmpty()
                    null
                }
                val request = head?.second
                if (request == null) {
                    // No aceptó el certificado, o lo miró y se fue sin pedir nada, como hace OkHttp con certificate pinning.
                    // Una que se cierra después de un rato es otra cosa: un WebView abre conexiones que no llega a usar.
                    val quick = System.nanoTime() - opened < TimeUnit.MILLISECONDS.toNanos(rejectionMs)
                    if (!closed && quick && memory.rejected(host, looked)) {
                        memory.opaque[host] = Unread.REJECTED
                        note(host, Unread.REJECTED)
                    }
                    return@tracked
                }
                memory.read.add(host)
                Relay(local, head.first, tls = true, fixed = host to port).run(request, Route(remote, absolute = false))
            }
        }
    }

    private fun note(host: String, reason: Unread) {
        passed.computeIfAbsent(host.lowercase() to reason) { AtomicLong() }.incrementAndGet()
    }

    private fun failed(method: String, url: String, host: String, error: IOException) {
        calls.add(Exchange(ids.incrementAndGet(), clock(), method, url, host).apply { this.error = error.toString(); endedAt = clock() })
    }

    /** Une los dos lados hasta que terminen, sin mirar lo que pasa. */
    private fun pipe(client: Socket, input: InputStream, server: Socket, first: ByteArray) {
        server.getOutputStream().apply { write(first); flush() }
        duplex(input, client, server.getInputStream(), server)
    }

    private fun duplex(fromClient: InputStream, client: Socket, fromServer: InputStream, server: Socket) {
        val up = threads.submit { copy(fromClient, server) }
        copy(fromServer, client)
        up.get()
    }

    private fun copy(from: InputStream, to: Socket) {
        try {
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = from.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                output.flush()
            }
            to.shutdownOutput()
        } catch (_: IOException) {
            runCatching { to.close() }
        }
    }

    /** Los requests de una conexión, uno tras otro. [fixed]: todos van a ese servidor; si no, cada uno dice a cuál. */
    private inner class Relay(private val app: Socket, private val input: InputStream, private val tls: Boolean, private val fixed: Pair<String, Int>? = null) {
        private val output = app.getOutputStream()
        private var server: Socket? = null
        private var route: Route? = null
        private var fromServer: InputStream? = null
        private var address: Pair<String, Int>? = null

        fun run(first: HttpHead, route: Route? = null) {
            if (route != null && fixed != null) use(route, fixed)
            try {
                var head: HttpHead? = first
                while (head != null && one(head)) head = HttpHead.read(input)
            } finally {
                leave()
            }
        }

        private fun use(route: Route, to: Pair<String, Int>) {
            this.route = route
            server = route.socket
            fromServer = BufferedInputStream(route.socket.getInputStream())
            address = to
        }

        private fun leave() {
            route?.let { runCatching { it.socket.close() }; sockets.remove(it.raw) }
            route = null
            server = null
            address = null
        }

        /** Otra conexión al servidor, que se puede cerrar desde fuera también mientras espera a que conteste. */
        private fun dial(to: Pair<String, Int>) {
            leave()
            val plain = connect(to.first, to.second, tls)
            sockets.add(plain.raw)
            if (closed) plain.raw.close()
            try {
                use(if (tls) Route(upstream.tls(plain.socket, to.first, to.second), raw = plain.raw) else plain, to)
            } catch (e: IOException) {
                sockets.remove(plain.raw)
                throw e
            }
        }

        /** Un request y su respuesta. true si la conexión sirve para otro. */
        private fun one(head: HttpHead): Boolean {
            val (method, target, version) = head.start.split(' ', limit = 3).takeIf { it.size == 3 } ?: return false
            val scheme = if (tls) "https" else "http"
            val port = if (tls) 443 else 80
            // Dentro de un túnel ya se sabe a dónde va, y lo que hay es una ruta: otra URL en su query no es el destino.
            val absolute = if (fixed == null) ABSOLUTE.find(target)?.groupValues else null
            val to = fixed ?: split(absolute?.get(1)?.substringAfterLast('@') ?: head.value("Host") ?: return false, port)
            val path = if (absolute == null) target else absolute[2].let { if (it.startsWith("/")) it else "/$it" }
            val host = if (':' in to.first) "[${to.first}]" else to.first
            val url = "$scheme://$host${if (to.second == port) "" else ":${to.second}"}$path"
            val exchange = Exchange(ids.incrementAndGet(), clock(), method, url, to.first, head.headers.filterNot { it.name.lowercase() in PROXY_ONLY }, room)
            if (reads(to.first)) calls.add(exchange)

            try {
                if (address != to || !alive()) dial(to)
                val socket = server ?: return false
                val from = fromServer ?: return false
                val wait = head.has("Expect", "100-continue")
                val network = route?.takeIf { it.absolute }
                val sent = head.with("$method ${if (network != null) url else path} $version", PROXY_ONLY + if (wait) setOf("expect") else emptySet(), listOfNotNull(network?.authorization))
                (if (reads(to.first)) sent.withReadableEncodings() else sent).writeTo(socket.getOutputStream())
                if (wait) client { output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); output.flush() }
                val source = ClientInput(input)
                val target = ServerOutput(socket.getOutputStream())
                // El servidor puede contestar sin leer todo el body, como con un 413, y cerrar.
                val refused = try {
                    when {
                        head.chunked -> BodyRelay.chunked(source, target, exchange.requestBody)
                        head.length != null -> BodyRelay.exactly(head.length ?: 0, source, target, exchange.requestBody)
                    }
                    null
                } catch (e: ServerGone) {
                    e.reason
                }
                exchange.abandoned = ::gone
                val answer = try {
                    answer(from)
                } catch (e: IOException) {
                    throw refused ?: e
                } ?: throw refused ?: IOException("el servidor cerró la conexión sin responder")
                exchange.abandoned = null
                if (answer.value("Content-Type").orEmpty().let { it.startsWith("image/") && "svg" !in it }) exchange.responseBody.onlyStart()
                exchange.response = answer
                client { answer.writeTo(output) }
                val status = answer.start.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                if (status == 101) {
                    exchange.endedAt = clock()
                    upgrade(from, socket)
                    return false
                }
                val sink = ClientOutput(output)
                val open = when {
                    method == "HEAD" || status == 204 || status == 304 -> true
                    answer.chunked -> true.also { BodyRelay.chunked(from, sink, exchange.responseBody) }
                    answer.length != null -> true.also { BodyRelay.exactly(answer.length ?: 0, from, sink, exchange.responseBody) }
                    else -> false.also { BodyRelay.untilClosed(from, sink, exchange.responseBody) }
                }
                exchange.endedAt = clock()
                if (refused != null) drain(source)
                return refused == null && open && listOf(head, answer).none { it.has("Connection", "close") } && !answer.start.startsWith("HTTP/1.0")
            } catch (e: ClientGone) {
                end(exchange, NetworkTransaction.APP_LEFT)
                throw e
            } catch (e: IOException) {
                if (exchange.response == null) end(exchange, e.toString()) else cut(exchange)
                throw e
            }
        }

        /** Si el proxy se está cerrando, la llamada sigue en curso: el que se fue es testigo. */
        private fun end(exchange: Exchange, error: String) {
            if (closed) return
            exchange.error = error
            exchange.endedAt = clock()
        }

        private fun cut(exchange: Exchange) {
            if (closed) return
            exchange.cut = true
            exchange.endedAt = clock()
        }

        /** Se usa al cerrar el proxy y con el request ya leído: si la app mandó algo más, no importa perderlo. */
        private fun gone(): Boolean = try {
            app.soTimeout = 1
            app.getInputStream().read() < 0
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        }

        /** Lo que la app siga mandando de un body que el servidor no quiso: si se cierra con eso sin leer, puede perder la respuesta. */
        private fun drain(source: InputStream) {
            val buffer = ByteArray(16 * 1024)
            app.soTimeout = DRAIN_MS
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DRAIN_LIMIT_S)
            try {
                while (System.nanoTime() < end) source.read(buffer)
            } catch (_: ClientGone) {
                // Ya no manda nada más.
            }
        }

        /** La respuesta final: las `1xx` de antes también le llegan a la app. */
        private fun answer(from: InputStream): HttpHead? {
            while (true) {
                val head = HttpHead.read(from) ?: return null
                val status = head.start.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("el servidor no respondió HTTP: ${head.start.take(60)}")
                if (status !in 100..199 || status == 101) return head
                client { head.writeTo(output) }
            }
        }

        /** Un WebSocket: se anota que se abrió, no sus mensajes. Cómo termine tampoco importa: la llamada ya tuvo su respuesta. */
        private fun upgrade(from: InputStream, socket: Socket) {
            threads.execute { copy(input, socket) }
            copy(from, app)
            runCatching { socket.close() }
        }

        /** El servidor pudo cerrar la conexión mientras no se usaba. */
        private fun alive(): Boolean {
            val socket = server ?: return false
            val from = fromServer ?: return false
            return try {
                socket.soTimeout = 1
                from.mark(1)
                (from.read() >= 0).also { from.reset() }
            } catch (_: SocketTimeoutException) {
                true
            } catch (_: IOException) {
                false
            } finally {
                runCatching { socket.soTimeout = 0 }
            }
        }

        private fun client(block: () -> Unit) = try {
            block()
        } catch (e: IOException) {
            throw ClientGone(e)
        }
    }

    /** Falló el lado del servidor, no el de la app. */
    private class ServerGone(val reason: IOException) : IOException(reason)

    private class ServerOutput(private val output: OutputStream) : OutputStream() {
        override fun write(byte: Int) = guarded { output.write(byte) }
        override fun write(bytes: ByteArray, from: Int, count: Int) = guarded { output.write(bytes, from, count) }
        override fun flush() = guarded { output.flush() }
        private fun guarded(block: () -> Unit) = try {
            block()
        } catch (e: IOException) {
            throw ServerGone(e)
        }
    }

    private class ClientOutput(private val output: OutputStream) : OutputStream() {
        override fun write(byte: Int) = guarded { output.write(byte) }
        override fun write(bytes: ByteArray, from: Int, count: Int) = guarded { output.write(bytes, from, count) }
        override fun flush() = guarded { output.flush() }
        private fun guarded(block: () -> Unit) = try {
            block()
        } catch (e: IOException) {
            throw ClientGone(e)
        }
    }

    private class ClientInput(private val input: InputStream) : InputStream() {
        override fun read(): Int = guarded { input.read() }
        override fun read(bytes: ByteArray, from: Int, count: Int): Int = guarded { input.read(bytes, from, count) }

        /** Que se termine aquí también es la app: el body todavía no estaba entero. */
        private fun guarded(block: () -> Int): Int = try {
            block()
        } catch (e: IOException) {
            throw ClientGone(e)
        }.also { if (it < 0) throw ClientGone(SocketException("cerrada")) }
    }

    private companion object {
        const val FIRST_BYTE_MS = 3_000
        const val DRAIN_MS = 500

        /** Lo que se guarda de los bodies de un flow, entre todos. */
        const val MAX_BODIES = 128L * 1024 * 1024
        const val DRAIN_LIMIT_S = 10L

        /** `http://api.x.com/ruta?a=1`, como se le pide a un proxy: el servidor y lo demás. */
        val ABSOLUTE = Regex("^https?://([^/?#]*)(.*)$", RegexOption.IGNORE_CASE)
        val PROXY_ONLY = setOf("proxy-connection", "proxy-authorization")

        fun split(authority: String, defaultPort: Int): Pair<String, Int> {
            val port = Regex(""":(\d+)$""").find(authority)
            val host = if (port == null) authority else authority.removeSuffix(port.value)
            return host.removeSurrounding("[", "]") to (port?.groupValues?.get(1)?.toIntOrNull() ?: defaultPort)
        }
    }
}
