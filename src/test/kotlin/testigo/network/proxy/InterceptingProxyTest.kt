package testigo.network.proxy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import testigo.network.NetworkTransaction
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/** El proxy entre un cliente HTTP y un servidor de verdad, los dos en esta máquina. `api.test` y los demás son el servidor local. */
@Timeout(20)
class InterceptingProxyTest {

    @TempDir
    lateinit var tmp: Path

    private val open = mutableListOf<AutoCloseable>()

    @AfterEach
    fun close() = open.asReversed().forEach { it.close() }

    private val testigo by lazy { CertificateAuthority.load(tmp.resolve("testigo")) }

    /** La que firma el certificado del servidor: la que conocería un teléfono de fábrica. */
    private val public by lazy { CertificateAuthority.load(tmp.resolve("publica")) }

    private fun trust(vararg authorities: CertificateAuthority): Array<TrustManager> {
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        authorities.forEachIndexed { index, it -> store.setCertificateEntry("ca$index", it.certificate) }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
    }

    private fun backend(tls: Boolean = true, needsClientCertificate: Boolean = false, handle: (HttpExchange) -> Unit): Int {
        val address = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)
        val server = if (tls) {
            HttpsServer.create(address, 0).apply {
                httpsConfigurator = object : HttpsConfigurator(public.contextFor("api.test")) {
                    override fun configure(parameters: HttpsParameters) {
                        parameters.setSSLParameters(sslContext.defaultSSLParameters.apply { needClientAuth = needsClientCertificate })
                    }
                }
            }
        } else {
            HttpServer.create(address, 0)
        }
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.executor = executor
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        open.add { server.stop(0); executor.shutdownNow() }
        return server.address.port
    }

    private fun HttpExchange.answer(status: Int, body: String, vararg headers: Pair<String, String>) = answer(status, body.toByteArray(), *headers)
    private fun HttpExchange.answer(status: Int, body: ByteArray, vararg headers: Pair<String, String>) {
        headers.forEach { (name, value) -> responseHeaders.add(name, value) }
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.write(body)
    }

    private fun proxy(
        backend: Int,
        reads: (String) -> Boolean = { true },
        trust: Array<TrustManager> = trust(public),
        environment: Map<String, String> = emptyMap(),
        sealed: Unread? = null,
        rejectionMs: Long = 3_000,
        memory: ProxyMemory = ProxyMemory(),
    ): InterceptingProxy {
        val upstream = Upstream(environment, { host, _ -> if (host.endsWith(".test")) InetSocketAddress(InetAddress.getLoopbackAddress(), backend) else null }, trust)
        return InterceptingProxy(testigo, upstream, reads, sealed, rejectionMs = rejectionMs, memory = memory).also { it.start(); open.add(it) }
    }

    private fun client(proxy: InterceptingProxy, vararg trusted: CertificateAuthority = arrayOf(testigo)): HttpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .sslContext(SSLContext.getInstance("TLS").apply { init(null, trust(*trusted), null) }).build()

    /** Un servidor sin HTTP propio: [handle] recibe cada conexión. */
    private fun raw(tls: Boolean = false, certificate: String = "api.test", alpn: String? = null, handle: (Socket) -> Unit): Int {
        val loopback = InetAddress.getLoopbackAddress()
        val server = if (tls) public.contextFor(certificate).serverSocketFactory.createServerSocket(0, 50, loopback) else ServerSocket(0, 50, loopback)
        open.add(server)
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                if (alpn != null && socket is SSLSocket) socket.sslParameters = socket.sslParameters.apply { applicationProtocols = arrayOf(alpn) }
                thread(isDaemon = true) { runCatching { socket.use(handle) } }
            }
        }
        return server.localPort
    }

    private fun Socket.reply(text: String) = getOutputStream().run { write(text.toByteArray()); flush() }

    /** Un request escrito a mano, como lo mandaría una app por el proxy del dispositivo. */
    private fun InterceptingProxy.connect(text: String): Socket = Socket().also { open.add(it); it.receiveBufferSize = 4096; it.connect(InetSocketAddress("127.0.0.1", port)); it.reply(text) }

    /** La app dentro de un túnel, con el TLS ya abierto. */
    private fun InterceptingProxy.tunnel(vararg protocols: String = arrayOf("http/1.1"), trusted: CertificateAuthority = testigo): Pair<Socket, SSLSocket> {
        val socket = connect("CONNECT api.test:443 HTTP/1.1\r\nHost: api.test:443\r\n\r\n")
        HttpHead.read(socket.getInputStream())
        val secure = SSLContext.getInstance("TLS").apply { init(null, trust(trusted), null) }.socketFactory.createSocket(socket, "api.test", 443, true) as SSLSocket
        secure.sslParameters = secure.sslParameters.apply { applicationProtocols = arrayOf(*protocols) }
        secure.startHandshake()
        return socket to secure
    }

    private fun eventually(condition: () -> Boolean) {
        repeat(300) { if (condition()) return else Thread.sleep(10) }
    }

    private fun HttpClient.get(url: String): HttpResponse<String> = send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString())

    /** Lo que quedó anotado, cuando ya no falta nada por anotar. */
    private fun InterceptingProxy.calls(count: Int): List<NetworkTransaction> {
        repeat(200) {
            if (exchanges.size == count && exchanges.all { it.endedAt != null }) return exchanges.map { it.toTransaction() }
            Thread.sleep(10)
        }
        return exchanges.map { it.toTransaction() }
    }

    @Test
    fun `lee una llamada HTTPS completa sin que la app note la diferencia`() {
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write("""{"nombre":"Añá"}""".toByteArray()) } }.toByteArray()
        var received = ""
        val port = backend {
            received = it.requestBody.readBytes().decodeToString()
            it.answer(201, gzip, "Content-Type" to "application/json; charset=utf-8", "Content-Encoding" to "gzip", "X-Uno" to "1")
        }
        val proxy = proxy(port)

        val request = HttpRequest.newBuilder(URI("https://api.test/v1/perfil%20nuevo?q=a%2Bb&vacio=")).header("Authorization", "Bearer abc")
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""{"edad":30}""")).build()
        val response = client(proxy).send(request, HttpResponse.BodyHandlers.ofByteArray())

        assertEquals(201, response.statusCode())
        assertArrayEquals(gzip, response.body(), "a la app le llega comprimido, como lo mandó el servidor")
        assertEquals("""{"edad":30}""", received)

        val call = proxy.calls(1).single()
        assertEquals(listOf("POST", "https://api.test/v1/perfil%20nuevo?q=a%2Bb&vacio=", "api.test", "/v1/perfil%20nuevo?q=a%2Bb&vacio="), listOf(call.method, call.url, call.host, call.path))
        assertEquals(call.url, call.sentUrl, "ya viene codificada")
        assertEquals(listOf("q" to "a+b", "vacio" to ""), call.parameters)
        assertEquals(201, call.responseCode)
        assertEquals("""{"edad":30}""", call.requestBody)
        assertEquals("""{"nombre":"Añá"}""", call.responseBody)
        assertEquals("application/json; charset=utf-8", call.responseContentType)
        assertEquals("Bearer abc", call.requestHeaders.single { it.name == "Authorization" }.value)
        assertEquals("1", call.responseHeaders.single { it.name.equals("X-Uno", ignoreCase = true) }.value)
        assertEquals(gzip.size.toLong(), call.responsePayloadSize)
        assertTrue(!call.failed && !call.pending && call.durationMs != null)
        assertTrue(proxy.unread.isEmpty())
    }

    @Test
    fun `varias llamadas por la misma conexion, con y sin body, quedan separadas y en orden`() {
        val port = backend { exchange ->
            val body = exchange.requestBody.readBytes()
            when (exchange.requestURI.path) {
                "/vacio" -> exchange.answer(204, "")
                "/partes" -> {
                    exchange.sendResponseHeaders(200, 0) // chunked
                    repeat(3) { exchange.responseBody.write("parte$it;".toByteArray()); exchange.responseBody.flush() }
                }
                else -> exchange.answer(500, "eco:" + body.decodeToString())
            }
        }
        val proxy = proxy(port)
        val client = client(proxy)

        client.get("https://api.test/vacio")
        assertEquals("parte0;parte1;parte2;", client.get("https://api.test/partes").body())
        val chunked = HttpRequest.newBuilder(URI("https://api.test/eco")).POST(HttpRequest.BodyPublishers.ofInputStream { "hola".byteInputStream() }).build()
        assertEquals("eco:hola", client.send(chunked, HttpResponse.BodyHandlers.ofString()).body())

        val calls = proxy.calls(3)
        assertEquals(listOf("/vacio 204", "/partes 200", "/eco 500"), calls.map { "${it.path} ${it.responseCode}" })
        assertEquals(listOf(null, "parte0;parte1;parte2;", "eco:hola"), calls.map { it.responseBody })
        assertEquals("hola", calls[2].requestBody)
        assertEquals(listOf(false, false, true), calls.map { it.failed })
    }

    @Test
    fun `HTTP sin cifrar tambien se lee, y el body binario no se guarda como texto`() {
        val image = byteArrayOf(-1, -40, 0, 1, 2, 3)
        val port = backend(tls = false) { it.answer(200, image, "Content-Type" to if ("png" in it.requestURI.path) "image/png" else "application/octet-stream") }
        val proxy = proxy(port)
        val client = client(proxy)

        client.get("http://api.test/a.png?x=1")
        client.get("http://api.test/datos")

        val (picture, data) = proxy.calls(2)
        assertEquals("http://api.test/a.png?x=1", picture.url)
        assertEquals(listOf(true, false, null), listOf(picture.responseHasImage, picture.responseBodyEncoded, picture.responseBody))
        assertEquals(listOf(false, true, null), listOf(data.responseHasImage, data.responseBodyEncoded, data.responseBody))
    }

    @Test
    fun `un body largo, uno comprimido con br y un formulario con una foto dicen lo que les falta`() {
        var asked: String? = null
        val port = backend(tls = false) {
            asked = it.requestHeaders.getFirst("Accept-Encoding")
            it.requestBody.readBytes()
            when (it.requestURI.path) {
                "/largo" -> it.answer(200, "a".repeat(300_000), "Content-Type" to "text/plain")
                "/gzip" -> it.answer(200, ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { zip -> zip.write("b".repeat(300_000).toByteArray()) } }.toByteArray(), "Content-Encoding" to "gzip")
                else -> it.answer(200, "no es br de verdad", "Content-Encoding" to "br")
            }
        }
        val proxy = proxy(port)
        val client = client(proxy)
        fun send(path: String, accept: String, body: ByteArray = ByteArray(0), type: String = "text/plain") = client.send(
            HttpRequest.newBuilder(URI("http://api.test$path")).header("Accept-Encoding", accept).header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )

        send("/largo", "br, gzip;q=0.8, zstd")
        assertEquals("gzip;q=0.8", asked, "el servidor elige un formato que se puede leer")
        send("/gzip", "gzip, deflate")
        assertEquals("gzip, deflate", asked)
        send("/br", "br")
        assertEquals("br", asked, "si la app solo entiende ese, no se toca")
        val photo = byteArrayOf(-1, -40, 0, 1)
        val form = "--X\r\nContent-Disposition: form-data; name=\"nombre\"\r\n\r\nÑandú\r\n--X\r\nContent-Disposition: form-data; name=\"foto\"\r\n\r\n".toByteArray() + photo + "\r\n--X--\r\n".toByteArray()
        send("/br", "br", form, "multipart/form-data; boundary=\"X\"")

        val (long, zipped, br, sent) = proxy.calls(4)
        assertEquals(listOf(250_000, "testigo guardó 250000 de 300000 bytes"), listOf(long.responseBody!!.length, long.responseGap))
        assertEquals("br, gzip;q=0.8, zstd", long.requestHeaders.single { it.name == "Accept-Encoding" }.value, "en la evidencia, lo que mandó la app")
        assertEquals(listOf(250_000, "testigo guardó solo los primeros 250000 bytes"), listOf(zipped.responseBody!!.length, zipped.responseGap))
        assertEquals(listOf(null, true, "comprimido con br"), listOf(br.responseBody, br.responseBodyEncoded, br.responseGap))
        assertEquals("--X\r\nContent-Disposition: form-data; name=\"nombre\"\r\n\r\nÑandú\r\n--X\r\nContent-Disposition: form-data; name=\"foto\"\r\n\r\n(binario)\r\n--X--\r\n", sent.requestBody)
    }

    @Test
    fun `un dominio que no se pidio pasa entero, con el certificado del servidor, y no se anota`() {
        val proxy = proxy(backend { it.answer(200, "ok") }, reads = { it != "ajena.test" && it != "api.test" })

        assertEquals("ok", client(proxy, public).get("https://api.test/privado").body())
        assertTrue(proxy.exchanges.isEmpty() && proxy.unread.isEmpty())
    }

    @Test
    fun `si la app no acepta el certificado, falla solo la primera vez y despues pasa sin leerse`() {
        val memory = ProxyMemory()
        val proxy = proxy(backend { it.answer(200, "ok") }, memory = memory)

        assertThrows(IOException::class.java) { proxy.tunnel(trusted = public) } // no confía en testigo
        eventually { memory.opaque.isNotEmpty() }
        assertEquals("ok", client(proxy, public).get("https://api.test/dos").body())

        assertTrue(proxy.exchanges.isEmpty())
        assertEquals(setOf("api.test" to Unread.REJECTED), proxy.unread.keys)
    }

    @Test
    fun `si otro cliente de la app no lo acepta en un dominio que ya se leyo, a la tercera se deja de intentar`() {
        val proxy = proxy(backend { it.answer(200, "ok") })
        client(proxy).get("https://api.test/uno")
        // Uno nuevo cada vez: una conexión reusada no vuelve a mirar el certificado.
        repeat(3) { assertThrows(IOException::class.java) { client(proxy, public).get("https://api.test/dos") } }
        assertEquals("ok", client(proxy, public).get("https://api.test/dos").body())

        assertEquals(1, proxy.exchanges.size)
        assertEquals(setOf("api.test" to Unread.REJECTED), proxy.unread.keys)
    }

    @Test
    fun `una conexion que se abre y no se usa, como hace un WebView, no es un rechazo`() {
        val proxy = proxy(backend { it.answer(200, "ok") }, rejectionMs = 50)
        Socket("127.0.0.1", proxy.port).use { socket ->
            socket.getOutputStream().write("CONNECT api.test:443 HTTP/1.1\r\n\r\n".toByteArray())
            HttpHead.read(socket.getInputStream())
            val secure = SSLContext.getInstance("TLS").apply { init(null, trust(testigo), null) }.socketFactory.createSocket(socket, "api.test", 443, true) as javax.net.ssl.SSLSocket
            secure.startHandshake()
            Thread.sleep(150)
            secure.close()
        }

        assertEquals("ok", client(proxy).get("https://api.test/").body())
        assertEquals(1, proxy.calls(1).size)
        assertTrue(proxy.unread.isEmpty())
    }

    @Test
    fun `si el build no lo va a aceptar no se intenta leer nada - la app no pierde ni una llamada`() {
        val proxy = proxy(backend { it.answer(200, "ok") }, sealed = Unread.BUILD)

        assertEquals("ok", client(proxy, public).get("https://api.test/uno").body())
        assertEquals(mapOf(("api.test" to Unread.BUILD) to 1L), proxy.unread)
    }

    @Test
    fun `un servidor con un certificado que Java no conoce lo valida la app, no testigo`() {
        val proxy = proxy(backend { it.answer(200, "ok") }, trust = trust(testigo))

        assertEquals("ok", client(proxy, public).get("https://api.test/").body())
        assertEquals(setOf("api.test" to Unread.SERVER), proxy.unread.keys)
    }

    @Test
    fun `un servidor que pide certificado de cliente se deja a la app`() {
        val proxy = proxy(backend(needsClientCertificate = true) { it.answer(200, "ok") })

        // Este cliente tampoco tiene uno: lo que importa es que habló con el servidor y no con testigo.
        assertThrows(IOException::class.java) { client(proxy, public).get("https://api.test/") }
        assertEquals(setOf("api.test" to Unread.CLIENT_CERTIFICATE), proxy.unread.keys)
        assertTrue(proxy.exchanges.isEmpty())
    }

    @Test
    fun `una app que habla solo HTTP2 pasa sin leerse`() {
        val proxy = proxy(backend { it.answer(200, "ok") })
        Socket("127.0.0.1", proxy.port).use { socket ->
            socket.getOutputStream().write("CONNECT api.test:443 HTTP/1.1\r\nHost: api.test:443\r\n\r\n".toByteArray())
            assertEquals("HTTP/1.1 200 Connection Established", HttpHead.read(socket.getInputStream())!!.start)
            val context = SSLContext.getInstance("TLS").apply { init(null, trust(public), null) }
            (context.socketFactory.createSocket(socket, "api.test", 443, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { applicationProtocols = arrayOf("h2") }
                runCatching { tls.startHandshake() } // el servidor de prueba no habla h2: basta con a quién le llegó
            }
        }
        repeat(100) { if (proxy.unread.isEmpty()) Thread.sleep(10) }
        assertEquals(setOf("api.test" to Unread.HTTP2), proxy.unread.keys)
    }

    @Test
    fun `una llamada que no llega al servidor queda con su error, y a la app le falla`() {
        val free = ServerSocket(0).use { it.localPort }
        val proxy = proxy(free)

        assertThrows(IOException::class.java) { client(proxy).get("http://api.test/caido") }
        assertThrows(IOException::class.java) { client(proxy).get("https://api.test/caido") }

        val calls = proxy.calls(2) // el cliente reintenta el GET
        val plain = calls.first()
        val secure = calls.last()
        assertEquals(listOf("GET", "http://api.test/caido", null), listOf(plain.method, plain.url, plain.responseCode))
        assertTrue(plain.error!!.startsWith("java.net.ConnectException"), plain.error)
        assertEquals(listOf<Any?>("CONNECT", "https://api.test/", true), listOf(secure.method, secure.url, secure.failed))
    }

    @Test
    fun `lo que el servidor manda de a poco le llega a la app de a poco`() {
        val release = CountDownLatch(1)
        val port = backend { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("uno\n".toByteArray())
            exchange.responseBody.flush()
            release.await(10, TimeUnit.SECONDS)
            exchange.responseBody.write("dos\n".toByteArray())
        }
        val proxy = proxy(port)
        val lines = client(proxy).send(HttpRequest.newBuilder(URI("https://api.test/eventos")).build(), HttpResponse.BodyHandlers.ofLines()).body().iterator()

        assertEquals("uno", lines.next(), "llega antes de que el servidor termine")
        release.countDown()
        assertEquals("dos", lines.next())
    }

    @Test
    fun `una llamada que la app dejo de esperar no es una en curso ni un error`() {
        for (tls in listOf(true, false)) {
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            val proxy = proxy(backend(tls) { arrived.countDown(); release.await(10, TimeUnit.SECONDS) })
            val call = client(proxy).sendAsync(HttpRequest.newBuilder(URI("${if (tls) "https" else "http"}://api.test/lento")).build(), HttpResponse.BodyHandlers.ofString())
            arrived.await(10, TimeUnit.SECONDS)
            call.cancel(true)
            Thread.sleep(200)

            proxy.close()

            val seen = proxy.exchanges.single().toTransaction()
            assertTrue(seen.cancelled && !seen.pending && !seen.failed, "tls=$tls ${seen.error}")
            assertNull(seen.durationMs, "no se sabe cuándo se fue")
            release.countDown()
        }
    }

    @Test
    fun `una respuesta que se corta a la mitad queda incompleta y con lo que llego`() {
        val answers = listOf(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 1000\r\n\r\nhola" to "la app leyó 4 de 1000 bytes",
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nhola\r\n" to null,
        )
        for ((answer, gap) in answers) {
            val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress()).also(open::add)
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    while (input.readLine().isNotEmpty()) Unit
                    socket.getOutputStream().apply { write(answer.toByteArray()); flush() }
                }
            }
            val proxy = proxy(server.localPort)
            assertThrows(IOException::class.java) { client(proxy).get("http://api.test/cortada") }

            val call = proxy.calls(1).single()
            assertTrue(call.incomplete && !call.failed, "${call.error}")
            assertEquals(listOf(200, "hola", gap), listOf(call.responseCode, call.responseBody, call.responseGap))
        }
    }

    @Test
    fun `una llamada que sigue en curso al cerrar el proxy queda sin terminar, no con error`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val proxy = proxy(backend { arrived.countDown(); release.await(10, TimeUnit.SECONDS) })
        val app = thread { runCatching { client(proxy).get("https://api.test/lento") } }
        arrived.await(10, TimeUnit.SECONDS)

        proxy.close()

        val call = proxy.exchanges.single().toTransaction()
        assertTrue(call.pending && !call.failed, "${call.error} ${call.responseCode}")
        assertNull(call.durationMs)
        release.countDown()
        app.join(5_000)
    }

    @Test
    fun `espera a que el servidor acepte un body con Expect, y abre un WebSocket`() {
        val proxy = proxy(backend { it.answer(200, "eco:" + it.requestBody.readBytes().decodeToString()) })
        val request = HttpRequest.newBuilder(URI("https://api.test/grande")).expectContinue(true).POST(HttpRequest.BodyPublishers.ofString("cuerpo")).build()
        assertEquals("eco:cuerpo", client(proxy).send(request, HttpResponse.BodyHandlers.ofString()).body())

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    HttpHead.read(socket.getInputStream())
                    socket.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray())
                    val message = socket.getInputStream().readNBytes(4)
                    socket.getOutputStream().write(message.reversedArray())
                }
            }
            val sockets = proxy(server.localPort)
            Socket("127.0.0.1", sockets.port).use { socket ->
                socket.getOutputStream().write("GET http://api.test/chat HTTP/1.1\r\nHost: api.test\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 101 Switching Protocols", HttpHead.read(socket.getInputStream())!!.start)
                socket.getOutputStream().write("hola".toByteArray())
                assertEquals("aloh", socket.getInputStream().readNBytes(4).decodeToString())
            }
            assertEquals(101, sockets.calls(1).single().responseCode)
        }
    }

    @Test
    fun `una URL dentro de la query no cambia a donde va la llamada`() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val urls = listOf("/oauth/authorize?redirect_uri=https://app.example.com/callback&state=9", "/img?src=http://cdn.example.com", "/a?b=1")
        for (tls in listOf(true, false)) {
            asked.clear()
            val proxy = proxy(backend(tls) { asked += it.requestURI.toString(); it.answer(200, "ok") })
            val base = "${if (tls) "https" else "http"}://api.test"
            urls.forEach { assertEquals(200, client(proxy).get(base + it).statusCode()) }

            assertEquals(urls, asked.toList(), "tls=$tls")
            assertEquals(urls.map { base + it }, proxy.calls(3).map { it.url })
        }
    }

    @Test
    fun `cierra enseguida aunque la app haya dejado una respuesta a medio leer`() {
        val port = raw(tls = true) { socket ->
            HttpHead.read(socket.getInputStream())
            socket.reply("HTTP/1.1 200 OK\r\nContent-Length: 999999999\r\n\r\n")
            while (true) socket.getOutputStream().write(ByteArray(64 * 1024))
        }
        // El orden en que se cierran las conexiones cambia de un proxy a otro.
        val proxies = List(8) { proxy(port).also { it.tunnel().second.reply("GET /video HTTP/1.1\r\nHost: api.test\r\n\r\n") } }
        // Hasta que no cabe nada más en el camino, y cada hilo se queda escribiéndole a la app.
        fun sizes() = proxies.map { it.exchanges.firstOrNull()?.responseBody?.size ?: 0 }
        var before = listOf<Long>()
        while (sizes().let { it != before || 0L in it }) { before = sizes(); Thread.sleep(1_500) }

        val closers = proxies.map { proxy -> thread(isDaemon = true) { proxy.close() } }
        Thread.sleep(1_500) // sin bloqueo son milisegundos; con él, más de dos segundos
        assertEquals(0, closers.count { it.isAlive })
    }

    @Test
    fun `un request al propio proxy no da vueltas`() {
        lateinit var proxy: InterceptingProxy
        proxy = InterceptingProxy(testigo, Upstream(emptyMap(), { _, port -> InetSocketAddress(InetAddress.getLoopbackAddress(), port) }), { true }).also { it.start(); open.add(it) }

        assertNull(HttpHead.read(proxy.connect("GET http://10.0.2.2:${proxy.port}/ HTTP/1.1\r\nHost: x\r\n\r\n").getInputStream()))
        assertEquals("HTTP/1.1 502 Bad Gateway", HttpHead.read(proxy.connect("CONNECT 10.0.2.2:${proxy.port} HTTP/1.1\r\n\r\n").getInputStream())!!.start)
        assertEquals(listOf("java.io.IOException: 10.0.2.2:${proxy.port} es el proxy de testigo"), proxy.calls(2).map { it.error }.distinct())
    }

    @Test
    fun `solo escucha en esta maquina`() = assertTrue(proxy(1).address.isLoopbackAddress)

    @Test
    fun `un servidor con el certificado de otro nombre lo ve la app, no testigo`() {
        val proxy = proxy(raw(tls = true, certificate = "otro.test") { it.getInputStream().read() })

        assertThrows(IOException::class.java) { proxy.tunnel(trusted = public).second.session.let { client(proxy, public).get("https://api.test/") } }
        eventually { proxy.unread.isNotEmpty() }
        assertEquals(setOf("api.test" to Unread.SERVER), proxy.unread.keys)
        assertTrue(proxy.exchanges.isEmpty())
    }

    @Test
    fun `si el TLS con el servidor falla por otra cosa, la app se entiende con el y queda dicho`() {
        val proxy = proxy(raw(tls = true, alpn = "h2") { (it as SSLSocket).startHandshake(); it.getInputStream().read() })

        assertEquals("h2", proxy.tunnel("h2", "http/1.1", trusted = public).second.applicationProtocol)
        assertEquals(mapOf(("api.test" to Unread.TLS) to 1L), proxy.unread)
    }

    @Test
    fun `lo que un servidor no deja leer se recuerda, y no se vuelve a intentar`() {
        val memory = ProxyMemory()
        val port = backend { it.answer(200, "ok") }
        val upstream = Upstream(emptyMap(), { _, _ -> InetSocketAddress(InetAddress.getLoopbackAddress(), port) }, trust(testigo))
        val proxy = InterceptingProxy(testigo, upstream, { true }, memory = memory).also { it.start(); open.add(it) }
        client(proxy, public).get("https://api.test/")

        assertEquals(mapOf("api.test" to Unread.SERVER), memory.opaque.toMap())
    }

    @Test
    fun `una app que se cierra al empezar no deja el dominio sin leer, y una que mira el certificado y se va, si`() {
        val proxy = proxy(backend { it.answer(200, "ok") })
        val hello = java.util.HexFormat.of().parseHex("1603010005010000010303") // un ClientHello cortado
        proxy.connect("CONNECT api.test:443 HTTP/1.1\r\n\r\n").use { HttpHead.read(it.getInputStream()); it.getOutputStream().write(hello); Thread.sleep(100) }
        assertEquals("ok", client(proxy).get("https://api.test/").body())
        assertTrue(proxy.unread.isEmpty(), proxy.unread.toString())

        val memory = ProxyMemory()
        assertEquals(listOf(false, true), List(2) { memory.rejected("a", looked = false) })
        assertTrue(memory.rejected("b", looked = true))
        memory.read += "c"
        assertEquals(listOf(false, false, true), List(3) { memory.rejected("c", looked = true) })
    }

    @Test
    fun `una respuesta antes de leer todo el body, como un 413, le llega a la app`() {
        val port = raw { socket ->
            HttpHead.read(socket.getInputStream())
            socket.reply("HTTP/1.1 413 Payload Too Large\r\nContent-Length: 5\r\nConnection: close\r\n\r\nmucho")
            socket.shutdownOutput()
            Thread.sleep(100)
        }
        val proxy = proxy(port)
        val app = proxy.connect("POST http://api.test/foto HTTP/1.1\r\nHost: api.test\r\nContent-Length: 20000000\r\n\r\n")
        repeat(20_000_000 / 65_536) { app.getOutputStream().write(ByteArray(65_536)) }

        assertEquals("HTTP/1.1 413 Payload Too Large", HttpHead.read(app.getInputStream())!!.start)
        val call = proxy.calls(1).single()
        assertEquals(listOf(413, "mucho", null), listOf(call.responseCode, call.responseBody, call.error))
    }

    @Test
    fun `un WebSocket que se corta no es una respuesta incompleta`() {
        val port = raw { socket ->
            HttpHead.read(socket.getInputStream())
            socket.reply("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")
            while (true) { socket.getOutputStream().write(ByteArray(100)); Thread.sleep(5) }
        }
        val proxy = proxy(port)
        val app = proxy.connect("GET http://api.test/chat HTTP/1.1\r\nHost: api.test\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n")
        HttpHead.read(app.getInputStream())
        val opened = proxy.calls(1).single().durationMs
        app.setSoLinger(true, 0)
        app.close()
        Thread.sleep(200)

        val call = proxy.exchanges.single().toTransaction()
        assertEquals(listOf(101, false, false, opened), listOf(call.responseCode, call.incomplete, call.failed, call.durationMs))
    }

    @Test
    fun `una subida que la app deja a medias es una cancelada, con largo o por partes`() {
        val proxy = proxy(raw { it.getInputStream().readAllBytes() })
        for (body in listOf("Transfer-Encoding: chunked\r\n\r\n5\r\nhola,\r\n", "Transfer-Encoding: chunked\r\n\r\n5\r\nho", "Content-Length: 100\r\n\r\nhola,")) {
            proxy.connect("POST http://api.test/subir HTTP/1.1\r\nHost: api.test\r\n$body").use { Thread.sleep(50) }
        }

        assertEquals(listOf(true, true, true), proxy.calls(3).map { it.cancelled && !it.failed })
    }

    @Test
    fun `un puerto que no existe y unos headers sin fin no llegan a ningun lado`() {
        val reached = CountDownLatch(1)
        val proxy = proxy(raw { reached.countDown() })
        assertNull(HttpHead.read(proxy.connect("GET http://api.test:99999/x HTTP/1.1\r\n\r\n").getInputStream()))
        assertEquals("HTTP/1.1 502 Bad Gateway", HttpHead.read(proxy.connect("CONNECT api.test:99999 HTTP/1.1\r\n\r\n").getInputStream())!!.start)
        assertEquals(listOf(true, true), proxy.calls(2).map { it.error == "java.io.IOException: 99999 no es un puerto" })

        runCatching { proxy.connect("GET http://api.test/ HTTP/1.1\r\nX: " + "a".repeat(600 * 1024) + "\r\n\r\n").getInputStream().read() }
        assertEquals(1L, reached.count)
        assertEquals(2, proxy.exchanges.size)
    }

    @Test
    fun `si el servidor cerro la conexion entre dos llamadas, abre otra`() {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        val proxy = proxy(raw { connections.incrementAndGet(); HttpHead.read(it.getInputStream()); it.reply("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") })
        val app = proxy.connect("GET http://api.test/1 HTTP/1.1\r\nHost: api.test\r\n\r\n")
        repeat(2) {
            if (it == 1) { Thread.sleep(100); app.reply("GET http://api.test/2 HTTP/1.1\r\nHost: api.test\r\n\r\n") }
            assertEquals("HTTP/1.1 200 OK", HttpHead.read(app.getInputStream())!!.start)
            assertEquals("ok", app.getInputStream().readNBytes(2).decodeToString())
        }

        assertEquals(2, connections.get())
        assertEquals(listOf(200, 200), proxy.calls(2).map { it.responseCode })
    }

    @Test
    fun `con largo y por partes a la vez, mandan las partes`() {
        val proxy = proxy(raw { HttpHead.read(it.getInputStream()); it.reply("HTTP/1.1 200 OK\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nhola\r\n0\r\n\r\n") })
        val app = proxy.connect("GET http://api.test/ HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n")

        assertTrue(app.getInputStream().readAllBytes().decodeToString().endsWith("4\r\nhola\r\n0\r\n\r\n"))
        assertEquals("hola", proxy.calls(1).single().responseBody)
    }

    @Test
    fun `el proxy de la red recibe el usuario y la clave, en HTTPS y en HTTP`() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val port = raw { socket ->
            HttpHead.read(socket.getInputStream())?.let { seen += it.start + " · " + it.value("Proxy-Authorization") }
            socket.reply("HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        }
        val environment = listOf("HTTP_PROXY", "HTTPS_PROXY").associateWith { "http://ana:clave@127.0.0.1:$port" }
        val upstream = Upstream(environment, trust = trust(public), resolve = { throw java.net.UnknownHostException(it) })
        val proxy = InterceptingProxy(testigo, upstream, { true }).also { it.start(); open.add(it) }
        for (request in listOf("GET http://api.test/x HTTP/1.1\r\nHost: api.test\r\nProxy-Authorization: Basic otra\r\n\r\n", "CONNECT api.test:443 HTTP/1.1\r\n\r\n")) {
            HttpHead.read(proxy.connect(request).getInputStream())
        }

        assertEquals(listOf("GET http://api.test/x HTTP/1.1 · Basic YW5hOmNsYXZl", "CONNECT api.test:443 HTTP/1.1 · Basic YW5hOmNsYXZl"), seen.toList())
        assertTrue(proxy.exchanges.none { call -> call.requestHeaders.any { it.name == "Proxy-Authorization" } }, "la clave no llega a la evidencia")
    }

    @Test
    fun `los bodies tienen un tope entre todos, y de una imagen se guarda solo el principio`() {
        val room = java.util.concurrent.atomic.AtomicLong(10)
        val first = BodyCopy(100, room).apply { add(ByteArray(8), 8) }
        val second = BodyCopy(100, room).apply { add(ByteArray(8), 8); add(ByteArray(1), 1) }
        assertEquals(listOf(8, false, 0, true, 9L), listOf(first.bytes.size, first.truncated, second.bytes.size, second.truncated, second.size))

        val proxy = proxy(backend(tls = false) { it.answer(200, ByteArray(200_000) { -1 }, "Content-Type" to "image/png") })
        client(proxy).get("http://api.test/a.png")
        proxy.calls(1)
        assertEquals(listOf<Any>(4096, 200_000L), proxy.exchanges.single().responseBody.let { listOf(it.bytes.size, it.size) })
    }

    @Test
    fun `sale por el proxy de la red si la terminal tiene uno, salvo lo de NO_PROXY`() {
        val port = backend { it.answer(200, "ok") }
        val network = proxy(port, reads = { it == "marca.test" }, sealed = Unread.BUILD) // hace de proxy corporativo
        val environment = mapOf("https_proxy" to "http://ana:clave@127.0.0.1:${network.port}", "NO_PROXY" to "localhost,.interno.example")
        val upstream = Upstream(environment, trust = trust(public))
        val proxy = InterceptingProxy(testigo, upstream, { true }).also { it.start(); open.add(it) }

        assertEquals("ok", client(proxy).get("https://api.test/").body(), "api.test solo existe para el proxy de la red")
        assertEquals("YW5hOmNsYXZl", upstream.proxyFor("api.test", tls = true)!!.credentials)
        assertNull(upstream.proxyFor("a.interno.example", tls = true))
        assertNull(upstream.proxyFor("api.test", tls = false), "https_proxy no vale para HTTP")
    }
}
