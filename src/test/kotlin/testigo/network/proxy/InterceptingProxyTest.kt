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
    ): InterceptingProxy {
        val upstream = Upstream(environment, { host, _ -> if (host.endsWith(".test")) InetSocketAddress(InetAddress.getLoopbackAddress(), backend) else null }, trust)
        return InterceptingProxy(testigo, upstream, reads, sealed, rejectionMs = rejectionMs).also { it.start(); open.add(it) }
    }

    private fun client(proxy: InterceptingProxy, vararg trusted: CertificateAuthority = arrayOf(testigo)): HttpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .sslContext(SSLContext.getInstance("TLS").apply { init(null, trust(*trusted), null) }).build()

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
        val proxy = proxy(backend { it.answer(200, "ok") })
        val app = client(proxy, public) // no confía en testigo

        assertThrows(IOException::class.java) { app.get("https://api.test/uno") }
        assertEquals("ok", app.get("https://api.test/dos").body())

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
