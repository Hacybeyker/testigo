package testigo.network.proxy

import testigo.TestigoException
import testigo.config.NetworkFormat
import testigo.network.ClockOffset
import testigo.network.Har
import testigo.network.HostFilter
import testigo.network.NetworkCollector
import testigo.network.NetworkFiles
import testigo.network.NetworkOutcome
import testigo.network.NetworkSource
import testigo.network.UnreadHost
import testigo.BuildInfo
import testigo.process.Cleanup
import testigo.process.CommandRunner
import testigo.redact.RawEvidence
import testigo.redact.Redactor
import testigo.util.Json
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Red del flow leída por testigo, sin ninguna librería en la app: durante el flow, el tráfico HTTP del dispositivo pasa por
 * un proxy de esta máquina ([InterceptingProxy]) y sigue hacia el mismo servidor. No hay nada más en medio: ni las llamadas
 * ni los certificados salen de aquí.
 *
 * El proxy del dispositivo es de todo el dispositivo, no de una app. Por eso solo se leen los dominios de `network.hosts`; sin
 * ellos, en un emulador se lee todo menos los servicios de Google, y en un teléfono, nada.
 */
class ProxyCapture(
    private val adb: Path,
    private val serial: String,
    private val hosts: List<String>,
    slowMs: Long,
    format: NetworkFormat,
    private val session: ProxySession,
    private val runner: CommandRunner,
    private val keepRaw: Boolean = false,
    private val environment: Map<String, String> = System.getenv(),
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : NetworkCollector {
    private val files = NetworkFiles(hosts, slowMs, format)
    private val filter = HostFilter(hosts)
    private var running: Running? = null
    private var problem: String? = null

    private class Running(val proxy: InterceptingProxy, val device: DeviceProxy, val loopback: DeviceLoopback)

    /** Un problema aquí deja al flow sin red, pero no le impide correr. */
    override fun start() {
        if (hosts.isEmpty() && !session.emulator) {
            problem = "en un teléfono, el proxy solo lee los dominios de network.hosts, y no hay ninguno"
            return
        }
        val loopback = DeviceLoopback(adb, serial, runner)
        val device = DeviceProxy(adb, serial, runner)
        // El puerto del dispositivo que trae a este proxy daría la vuelta sin fin.
        val local = { port: Int -> if (port == device.port) throw IOException("127.0.0.1:$port es el proxy de testigo") else loopback.address(port) }
        val proxy = InterceptingProxy(
            authority = session.authority,
            upstream = Upstream(environment, ::machine, deviceLoopback = local),
            reads = { host -> if (hosts.isEmpty()) !isGoogle(host) else filter.accepts(host) },
            sealed = Unread.BUILD.takeIf { session.sealed },
            memory = session.memory,
        )
        try {
            proxy.start()
            device.start(proxy.port, session.authority.takeIf { session.root })
            running = Running(proxy, device, loopback)
        } catch (e: TestigoException) {
            problem = e.message
        } catch (e: IOException) {
            problem = "no se pudo abrir el proxy: ${e.message}"
        } finally {
            if (running == null) {
                proxy.close()
                loopback.close()
            }
        }
    }

    override fun finish(dir: Path, redactor: Redactor): NetworkOutcome {
        val (proxy, device, loopback) = running?.let { Triple(it.proxy, it.device, it.loopback) } ?: return NetworkOutcome(note = problem ?: "el proxy no llegó a abrirse")
        running = null
        // Una respuesta que está llegando todavía cuenta: es lo mismo que esperar a que Chucker termine de escribir.
        var waited = 0L
        while (waited < SETTLE_MS && proxy.exchanges.any { it.endedAt == null }) {
            sleep(SETTLE_STEP_MS)
            waited += SETTLE_STEP_MS
        }
        val lost = LOST.takeIf { device.lost }
        val left = device.stop()
        proxy.close()
        loopback.close()

        val calls = proxy.exchanges.mapIndexed { index, call -> call.toTransaction().copy(id = index + 1L) }
        if (calls.any { it.url?.startsWith("https://") == true && it.method != "CONNECT" }) session.accepted()
        val unread = proxy.unread.entries.sortedWith(compareByDescending<Map.Entry<Pair<String, Unread>, Long>> { it.value }.thenBy { it.key.first })
            .map { (key, count) -> UnreadHost(key.first, count, key.second.reason) }
        if (keepRaw) {
            val raw = dir.resolve(RawEvidence.DIR).createDirectories()
            raw.resolve("network.har").writeText(Json.write(Har.build(calls, BuildInfo.VERSION)))
        }
        val notes = listOfNotNull(lost, left, unreadNote(proxy.unread.keys, redactor), NOTHING.takeIf { lost == null && calls.isEmpty() && unread.isEmpty() })
        return files.write(dir, calls, redactor, NetworkSource.PROXY, ClockOffset.NONE, notes.joinToString("; ").ifEmpty { null }, unread)
    }

    /** `no se pudo leer api.x.com ni pagos.x.com: la app no aceptó el certificado de testigo (…)`. */
    private fun unreadNote(unread: Set<Pair<String, Unread>>, redactor: Redactor): String? =
        unread.groupBy({ it.second }, { redactor.text(it.first) }).entries.sortedBy { it.key }.map { (reason, found) ->
            val names = found.sorted()
            val shown = names.take(MAX_HOSTS).joinToString(", ") + if (names.size > MAX_HOSTS) " y ${names.size - MAX_HOSTS} más" else ""
            "no se pudo leer $shown: ${reason.reason}" + reason.remedy?.let { " ($it)" }.orEmpty()
        }.joinToString("; ").ifEmpty { null }

    /** Los nombres con los que un emulador llama a la máquina donde corre. */
    private fun machine(host: String, port: Int): InetSocketAddress? =
        if (session.emulator && host in MACHINE) InetSocketAddress(InetAddress.getLoopbackAddress(), port) else null

    companion object {
        private const val SETTLE_MS = 2_000L
        private const val SETTLE_STEP_MS = 100L
        private const val MAX_HOSTS = 3
        private val MACHINE = setOf("10.0.2.2", "10.0.3.2")
        private const val LOST = "adb perdió la conexión con el dispositivo durante el flow: desde ahí, las llamadas no pasaron por el proxy y no están"
        private const val NOTHING = "ninguna llamada pasó por el proxy: o la app no llamó a nada, o no usa el proxy del sistema, como Flutter por defecto"

        /** Lo que el propio Android y Play Services llaman todo el tiempo. Para leer uno, escríbelo en `network.hosts`. */
        private val GOOGLE = HostFilter(listOf("google.com", "googleapis.com", "gstatic.com", "gvt1.com", "gvt2.com", "googleusercontent.com", "android.com", "app-measurement.com", "doubleclick.net"))

        internal fun isGoogle(host: String): Boolean = GOOGLE.accepts(host)
    }
}

/** `127.0.0.1` para la app es el dispositivo, no esta máquina: se llega con `adb forward`, un puerto por cada uno que use. */
internal class DeviceLoopback(private val adb: Path, private val serial: String, private val runner: CommandRunner) : AutoCloseable {
    private val ports = ConcurrentHashMap<Int, Int>()

    fun address(devicePort: Int): InetSocketAddress {
        val local = ports.computeIfAbsent(devicePort) {
            val result = try {
                runner.run(listOf(adb.toString(), "-s", serial, "forward", "tcp:0", "tcp:$devicePort"), 10.seconds)
            } catch (e: TestigoException) {
                throw IOException(e.message)
            }
            val port = result.stdout.trim().toIntOrNull() ?: throw IOException("adb forward falló: ${result.reason}")
            Cleanup.register("forward-$serial-$port") { remove(port) }
            port
        }
        return InetSocketAddress(InetAddress.getLoopbackAddress(), local)
    }

    override fun close() = ports.values.forEach { port ->
        remove(port)
        Cleanup.unregister("forward-$serial-$port")
    }

    private fun remove(port: Int) {
        runCatching { runner.run(listOf(adb.toString(), "-s", serial, "forward", "--remove", "tcp:$port"), 10.seconds) }
    }
}
