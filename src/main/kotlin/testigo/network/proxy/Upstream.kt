package testigo.network.proxy

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager

/** El servidor pide un certificado de cliente, que solo tiene la app: la llamada no puede pasar por aquí. */
internal class ClientCertificateRequested : IOException("el servidor pide un certificado de cliente")

/**
 * Una conexión hacia el servidor. [absolute]: va por un proxy de la red, y cada request tiene que llevar la URL completa y
 * [authorization], el header con el que ese proxy lo deja pasar. [raw]: el socket de abajo, si [socket] es TLS.
 */
internal class Route(val socket: Socket, val absolute: Boolean = false, val authorization: String? = null, val raw: Socket = socket)

/**
 * La salida hacia los servidores de la app. Los certificados se validan siempre, con las autoridades de Java: si uno no
 * pasa, testigo no lee esa conexión y la app decide sola. Con `HTTPS_PROXY` o `HTTP_PROXY` en el entorno sale por ese proxy.
 */
internal class Upstream(
    private val environment: Map<String, String>,
    /** A dónde ir de verdad: `10.0.2.2` de un emulador es esta máquina. */
    private val redirect: (String, Int) -> InetSocketAddress? = { _, _ -> null },
    private val trust: Array<TrustManager> = systemTrust(),
    /** Cómo se llega a un puerto del `127.0.0.1` del dispositivo. */
    private val deviceLoopback: (Int) -> InetSocketAddress = { throw IOException("127.0.0.1 es el dispositivo, y no hay cómo llegar") },
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    fun connect(host: String, port: Int, tls: Boolean): Route {
        if (port !in 1..65_535) throw IOException("$port no es un puerto")
        // `0177.0.0.1` es 127.0.0.1 para unos programas y 177.0.0.1 para otros: ninguna app lo necesita.
        if (NUMERIC.matches(host.trimEnd('.')) && !IPV4.matches(host)) throw UnknownHostException("$host no es una dirección IP completa")
        val network = proxyFor(host, tls)
        val local = redirect(host, port) ?: if (isLoopback(host) || (network != null && loopsBack(network, host))) deviceLoopback(port) else null
        val proxy = if (local == null) network else null
        val socket = open(local ?: proxy?.address ?: resolved(host, port), host)
        if (proxy == null) return Route(socket)
        val authorization = proxy.credentials?.let { "Proxy-Authorization: Basic $it" }
        if (!tls) return Route(socket, absolute = true, authorization)
        try {
            socket.getOutputStream().write("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n${authorization?.plus("\r\n").orEmpty()}\r\n".toByteArray())
            val answer = HttpHead.read(socket.getInputStream()) ?: throw IOException("el proxy de tu red cerró la conexión")
            if (answer.start.split(' ').getOrNull(1) != "200") throw IOException("el proxy de tu red respondió: ${answer.start}")
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return Route(socket)
    }

    /**
     * Un nombre cualquiera puede apuntar a `127.0.0.1`. Se decide con la dirección a la que se va a conectar, y no con el
     * nombre: si no, una app llegaría a lo que esta máquina solo escucha para sí misma.
     */
    private fun resolved(host: String, port: Int): InetSocketAddress {
        val addresses = resolve(host)
        return if (addresses.any(::isThisMachine)) deviceLoopback(port) else InetSocketAddress(addresses.first(), port)
    }

    /**
     * Con un proxy de la red, el nombre lo resuelve él. Si corre en esta máquina (Charles, cntlm), uno que apunta a `127.0.0.1`
     * volvería a entrar por ahí. El que aquí no se puede resolver se le deja: puede que solo él tenga DNS. Y se le manda el
     * nombre, no la dirección: muchos deciden con él qué dejan pasar.
     */
    private fun loopsBack(proxy: NetworkProxy, host: String): Boolean {
        val address = proxy.address.address ?: return false
        if (!isThisMachine(address) && NetworkInterface.getByInetAddress(address) == null) return false
        return try {
            resolve(host).any(::isThisMachine)
        } catch (_: UnknownHostException) {
            false
        }
    }

    private fun isThisMachine(address: InetAddress): Boolean = address.isLoopbackAddress || address.isAnyLocalAddress

    /** Lo que ya dice que es `127.0.0.1` sin preguntarle a un DNS: `localhost`, `127.0.0.2` o `::1`. */
    private fun isLoopback(host: String): Boolean {
        val name = host.trimEnd('.')
        if (name.equals("localhost", ignoreCase = true) || name.endsWith(".localhost", ignoreCase = true)) return true
        // Java lee una dirección escrita con números sin salir a la red.
        return (IPV4.matches(name) || ':' in name) && runCatching { isThisMachine(InetAddress.getByName(name)) }.getOrDefault(false)
    }

    fun tls(socket: Socket, host: String, port: Int): SSLSocket {
        val asked = AtomicBoolean()
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(NoClientKey(asked)), trust, null) }
        val secure = context.socketFactory.createSocket(socket, host, port, true) as SSLSocket
        secure.sslParameters = secure.sslParameters.apply {
            endpointIdentificationAlgorithm = "HTTPS"
            applicationProtocols = arrayOf("http/1.1")
            runCatching { SNIHostName(host) }.getOrNull()?.takeIf { host.any(Char::isLetter) && ':' !in host }?.let { serverNames = listOf(it) }
        }
        try {
            secure.startHandshake()
            if (asked.get()) throw ClientCertificateRequested()
        } catch (e: IOException) {
            secure.close()
            throw if (asked.get()) ClientCertificateRequested() else e
        }
        return secure
    }

    private fun open(address: InetSocketAddress, host: String): Socket {
        if (address.isUnresolved) throw UnknownHostException(host)
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(address, CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return socket
    }

    internal class NetworkProxy(val address: InetSocketAddress, val credentials: String?)

    internal fun proxyFor(host: String, tls: Boolean): NetworkProxy? {
        fun variable(name: String) = (environment[name.lowercase()] ?: environment[name])?.trim()?.takeIf { it.isNotEmpty() }
        val value = variable(if (tls) "HTTPS_PROXY" else "HTTP_PROXY") ?: variable("ALL_PROXY") ?: return null
        val skipped = variable("NO_PROXY").orEmpty().split(',').map { it.trim().removePrefix("*").removePrefix(".") }.filter { it.isNotEmpty() }
        if (skipped.any { host.equals(it, ignoreCase = true) || host.endsWith(".$it", ignoreCase = true) } || variable("NO_PROXY") == "*") return null
        val uri = runCatching { URI(if ("://" in value) value else "http://$value") }.getOrNull()
        if (uri?.host == null || uri.scheme != "http") return null
        return NetworkProxy(
            InetSocketAddress(uri.host, if (uri.port > 0) uri.port else 80),
            uri.userInfo?.let { Base64.getEncoder().encodeToString(it.toByteArray()) },
        )
    }

    /** No tiene ningún certificado; solo anota si el servidor lo pidió. */
    private class NoClientKey(private val asked: AtomicBoolean) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null.also { asked.set(true) }
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = null
        override fun getPrivateKey(alias: String?): PrivateKey? = null
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000

        private val NUMERIC = Regex("""(?:0[xX][0-9A-Fa-f]*|\d+)(?:\.(?:0[xX][0-9A-Fa-f]*|\d+))*""")
        private val IPV4 = Regex("""(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}""")

        private fun systemTrust(): Array<TrustManager> =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }.trustManagers
    }
}
