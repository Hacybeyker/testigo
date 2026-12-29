package testigo.network.proxy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import testigo.TestigoException
import testigo.android.Adb
import testigo.artifact.Artifact
import testigo.artifact.ArtifactFormat
import testigo.artifact.ArtifactInfo
import testigo.artifact.UserCertificates
import testigo.config.NetworkFormat
import testigo.process.Cleanup
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.util.Json
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration

/** El dispositivo de mentira guarda su ajuste `http_proxy` en un archivo, y un `adb` de shell corre de verdad el script que lo cambia. */
@Timeout(30)
class ProxyCaptureTest {

    @TempDir
    lateinit var tmp: Path

    private val setting get() = tmp.resolve("http_proxy")
    private val commands = mutableListOf<List<String>>()
    private var uid = "2000"
    private var qemu = ""

    /** Lo que hace el script en el dispositivo, con `settings` leyendo y escribiendo ese archivo. */
    private val adb: Path by lazy {
        val bin = tmp.resolve("bin").createDirectories()
        fun program(name: String, body: String) = bin.resolve(name).also {
            it.writeText("#!/bin/sh\n$body\n")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        program(
            "settings",
            """
            [ -f '${tmp.resolve("sin-permiso")}' ] && [ "$1" = put ] && { echo 'java.lang.SecurityException: Permission denial: writing to settings requires WRITE_SECURE_SETTINGS'; exit 0; }
            case "$1 $3" in
              "put http_proxy") if [ "$4" = :0 ]; then rm -f '$setting'; else printf '%s' "$4" > '$setting'; fi ;;
              "delete http_proxy") rm -f '$setting' ;;
              "get http_proxy") if [ -f '$setting' ]; then cat '$setting'; echo; else echo null; fi ;;
              "get global_http_proxy_host") cat '${tmp.resolve("global")}' 2>/dev/null || echo null ;;
              get*) echo null ;;
            esac
            """.trimIndent(),
        )
        // Con root: lo que se monta y se desmonta queda anotado, y las carpetas del sistema son otras.
        for (name in listOf("mount", "umount", "chcon", "nsenter")) program(name, "echo $name \"$@\" >> '$mounts'")
        program("pidof", "echo 77")
        program("adb", "shift 3\nPATH='$bin':/usr/bin:/bin exec sh -c \"$(printf '%s' \"$*\" | sed 's#/system/etc#$tmp/system#g; s#/apex/#$tmp/apex/#g; s#/data/local/tmp#$tmp#g; s#/system/bin/##g')\"") // adb -s <serial> shell <script>
    }

    private val mounts get() = tmp.resolve("montajes")

    private val runner = CommandRunner { command: List<String>, _: Duration ->
        val args = command.drop(3)
        synchronized(commands) { commands += args }
        when {
            args == listOf("reverse", "tcp:0", args.last()) -> CommandResult(0, args.last().removePrefix("tcp:") + "\n", "")
            args.first() == "forward" && args[1] == "tcp:0" -> CommandResult(0, args.last().removePrefix("tcp:") + "\n", "")
            args.last().startsWith("id -u;") -> CommandResult(0, "$uid\n\n$qemu\nqcom\n", "")
            args.first() == "shell" -> ProcessBuilder(command).start().let { CommandResult(it.waitFor(), it.inputStream.bufferedReader().readText(), "") }
            else -> CommandResult(0, "", "")
        }
    }

    private fun app(vararg entries: Pair<String, ByteArray>, debuggable: Boolean = true): ArtifactInfo {
        val apk = tmp.resolve("app.apk")
        ZipOutputStream(apk.outputStream()).use { zip -> entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() } }
        return ArtifactInfo(Artifact(apk, ArtifactFormat.APK), "com.example.app", 1, "1", debuggable = debuggable, sha256 = "a")
    }

    private val trusting = "network-security-config certificates \u0004user".toByteArray()

    private fun session(serial: String = "emulator-5554", hosts: List<String> = emptyList(), app: ArtifactInfo = app("res/a.xml" to trusting)) =
        ProxySession.prepare(Adb(adb, runner), serial, 35, app, hosts, tmp.resolve("home").createDirectories())

    private fun capture(session: ProxySession, hosts: List<String> = emptyList(), serial: String = "emulator-5554", keepRaw: Boolean = false) =
        ProxyCapture(adb, serial, hosts, 3_000, NetworkFormat.BOTH, session, runner, keepRaw, environment = emptyMap())

    /** Lo que haría la app: mira el ajuste del dispositivo y manda ahí su request. */
    private fun request(url: String, body: String? = null) {
        val (host, port) = setting.readText().split(':')
        Socket(host, port.toInt()).use { socket ->
            val content = body?.let { "Content-Type: application/json\r\nContent-Length: ${it.length}\r\n" }.orEmpty()
            socket.getOutputStream().write("${if (body == null) "GET" else "POST"} $url HTTP/1.1\r\nHost: x\r\nConnection: close\r\n$content\r\n${body.orEmpty()}".toByteArray())
            socket.getInputStream().readAllBytes()
        }
    }

    private fun server(answer: String): Int {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { HttpHead.read(it.getInputStream()); it.getOutputStream().write(answer.toByteArray()) }
            }
        }
        return server.localPort
    }

    @Test
    fun `durante el flow el trafico pasa por testigo, y al terminar el dispositivo queda como estaba`() {
        val port = server("HTTP/1.1 500 Error\r\nContent-Type: application/json\r\nContent-Length: 15\r\nConnection: close\r\n\r\n{\"token\":\"abc\"}")
        val dir = tmp.resolve("evidence/login").createDirectories()
        val capture = capture(session(), keepRaw = true)

        capture.start()
        request("http://10.0.2.2:$port/login?a=1", """{"password":"Secreto1"}""")
        val outcome = capture.finish(dir, Redactor(RedactRules.DEFAULT))

        assertTrue(!setting.exists(), "sin proxy, como antes")
        assertTrue(commands.any { it.take(2) == listOf("reverse", "--remove") })
        assertNull(outcome.note)
        assertEquals(listOf("POST 500 · 10.0.2.2/login"), outcome.highlights.map { it.replace(Regex(" · \\d+ ms"), "") })
        assertEquals(0L, outcome.clock!!.deviceMinusHostMs)
        val text = dir.resolve("network.txt").readText()
        assertTrue("Hora de esta máquina. Datos sensibles" in text && "\"password\": \"***\"" in text && "\"token\": \"***\"" in text, text)
        assertTrue("Secreto1" !in dir.resolve("network.har").readText())
        assertTrue("Secreto1" in dir.resolve("raw/network.har").readText(), "--keep-raw")
    }

    @Test
    fun `si ya tenia un proxy se lo devuelve, tambien cuando testigo muere y solo se cierra la entrada del script`() {
        setting.writeText("192.168.1.5:8888")
        val capture = capture(session())
        capture.start()
        assertTrue(setting.readText().startsWith("127.0.0.1:"))
        capture.finish(tmp.resolve("f").createDirectories(), Redactor.NONE)
        assertEquals("192.168.1.5:8888", setting.readText())

        var watcher: Process? = null
        DeviceProxy(adb, "emulator-5554", runner) { command -> ProcessBuilder(command).start().also { watcher = it } }.start(4321, null)
        assertEquals("127.0.0.1:4321", setting.readText())
        watcher!!.outputStream.close() // lo que pasa con kill -9 o al sacar el cable
        watcher!!.waitFor()
        assertEquals("192.168.1.5:8888", setting.readText())
    }

    @Test
    fun `127_0_0_1 de la app es el dispositivo, y se llega con adb forward`() {
        val port = server("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        val capture = capture(session())
        capture.start()
        request("http://127.0.0.1:$port/propio")
        val outcome = capture.finish(tmp.resolve("f").createDirectories(), Redactor.NONE)

        assertEquals(1, outcome.summary!!.requests)
        assertTrue(listOf("forward", "tcp:0", "tcp:$port") in commands && listOf("forward", "--remove", "tcp:$port") in commands, commands.toString())
    }

    @Test
    fun `en un telefono sin network hosts no toca nada, y lo dice antes y despues`() {
        val session = session(serial = "R58M")
        assertTrue(session.warnings.any { "network.hosts" in it }, session.warnings.toString())
        val capture = capture(session, serial = "R58M")
        capture.start()

        assertTrue(!setting.exists())
        assertTrue("network.hosts" in capture.finish(tmp, Redactor.NONE).note!!)
        assertTrue(session(serial = "R58M", hosts = listOf("a.com")).warnings.none { "network.hosts" in it })
        assertTrue(!session(serial = "localhost:5555").emulator, "un teléfono por un túnel local no es un emulador")
        qemu = "1"
        assertTrue(session(serial = "192.168.56.101:5555").emulator)
    }

    @Test
    fun `avisa lo que le falta a la app o al dispositivo, y con root no falta nada`() {
        val closed = session(app = app("res/a.xml" to "network-security-config certificates system".toByteArray()))
        assertTrue(closed.sealed && "no acepta certificados" in closed.warnings.single(), closed.warnings.toString())

        val first = session()
        assertTrue(!first.sealed && "push" in first.warnings.single(), first.warnings.toString())
        first.accepted()
        assertTrue(session().warnings.isEmpty(), "ya se leyó una vez en ese dispositivo")
        assertTrue(session(serial = "emulator-5556").warnings.isNotEmpty(), "en otro, todavía no")

        uid = "0"
        val root = session(serial = "emulator-5558", app = app())
        assertTrue(root.root && !root.sealed && root.warnings.isEmpty())
    }

    @Test
    fun `si no se puede poner el proxy, el flow corre igual y la nota dice por que`() {
        val broken = CommandRunner { command, timeout -> if ("reverse" in command) CommandResult(1, "", "error: closed") else runner.run(command, timeout) }
        val capture = ProxyCapture(adb, "emulator-5554", emptyList(), 3_000, NetworkFormat.TXT, session(), broken, environment = emptyMap())
        capture.start()
        assertEquals("adb reverse falló: error: closed", capture.finish(tmp, Redactor.NONE).note)

        val dead = DeviceProxy(adb, "emulator-5554", runner) { ProcessBuilder("sh", "-c", "echo 'error: device offline'").start() }
        assertTrue("device offline" in assertThrows(TestigoException::class.java) { dead.start(1, null) }.message!!)
    }

    @Test
    fun `lo que no se pudo leer queda escrito con su motivo, y no es una fuga`() {
        val dir = tmp.resolve("f").createDirectories()
        val words = Unread.entries.flatMap { it.reason.split(' ', ',') }.filter { it.isNotEmpty() }.distinct()
        val redactor = Redactor(RedactRules.DEFAULT, words.mapIndexed { index, word -> "V$index" to word }.toMap() + ("CASA" to "acme"))
        val unread = Unread.entries.map { testigo.network.UnreadHost("api.acme.com", 2, it.reason) }
        testigo.network.NetworkFiles(emptyList(), 3_000, NetworkFormat.BOTH).write(dir, emptyList(), redactor, testigo.network.NetworkSource.PROXY, null, null, unread)

        assertTrue("Sin leer: 2 conexiones a api.****.com · la app no aceptó" in dir.resolve("network.txt").readText(), dir.resolve("network.txt").readText())
        val json = Json.parse(dir.resolve("network-summary.json").readText()) as Map<*, *>
        assertEquals(2L, ((json["unread"] as List<*>).first() as Map<*, *>)["connections"])
        assertEquals(emptyList<Any>(), testigo.redact.LeakScanner.scan(dir, redactor).leaks)
    }

    @Test
    fun `reconoce un build que acepta certificados del usuario, en APK y en AAB`() {
        fun utf16(vararg words: String) = words.map { byteArrayOf(it.length.toByte(), 0) + it.toByteArray(Charsets.UTF_16LE) }.reduce(ByteArray::plus)
        assertTrue(UserCertificates.trusts(trusting))
        assertTrue(UserCertificates.trusts(utf16("network-security-config", "certificates", "user")))
        assertTrue(!UserCertificates.trusts("network-security-config certificates \u0009user-name".toByteArray()))
        assertEquals(false, UserCertificates.accepted(app("res/a.xml" to "layout".toByteArray(), "assets/b.xml" to trusting).artifact.path, debuggable = true))
        assertNull(UserCertificates.accepted(tmp.resolve("http_proxy").also { it.writeText("no es un zip") }, debuggable = true))
    }

    @Test
    fun `Android no mira debug-overrides en un build que no es debuggable`() {
        val overrides = "network-security-config debug-overrides certificates \u0004user".toByteArray()
        assertTrue(!session(app = app("res/a.xml" to overrides)).sealed)
        assertTrue(session(app = app("res/a.xml" to overrides, debuggable = false)).sealed)
        assertTrue(!session(app = app("res/a.xml" to trusting, debuggable = false)).sealed, "un release que los acepta siempre")
    }

    private val authorities get() = tmp.resolve("system/security/cacerts")

    @Test
    fun `con root suma su autoridad a las del sistema solo durante el flow, y a cada proceso que abre apps`() {
        uid = "0"
        authorities.createDirectories().resolve("abc.0").writeText("de fabrica")
        tmp.resolve("apex/com.android.conscrypt/cacerts").createDirectories().resolve("abc.0").writeText("de fabrica")
        val session = session(app = app())
        val capture = capture(session)
        capture.start()

        val added = authorities.resolve("${session.authority.androidName}.0").readText()
        assertEquals(session.authority.pem, added)
        assertEquals("de fabrica", authorities.resolve("abc.0").readText(), "las demás siguen")
        assertTrue(!mounts.readText().contains("umount"), mounts.readText())
        capture.finish(tmp.resolve("f").createDirectories(), Redactor.NONE)

        val done = mounts.readText().lines().filter { "mount" in it }
        assertEquals(
            listOf(
                "mount -t tmpfs tmpfs $authorities",
                "nsenter --mount=/proc/77/ns/mnt -- mount --bind $authorities $tmp/apex/com.android.conscrypt/cacerts",
                "nsenter --mount=/proc/77/ns/mnt -- umount $tmp/apex/com.android.conscrypt/cacerts",
                "umount $authorities",
            ),
            done,
        )
    }

    @Test
    fun `sin permiso para cambiar el proxy lo dice enseguida, y no deja nada montado`() {
        tmp.resolve("sin-permiso").writeText("")
        uid = "0"
        authorities.createDirectories().resolve("abc.0").writeText("de fabrica")
        val started = System.nanoTime()
        val capture = capture(session())
        capture.start()

        assertTrue(System.nanoTime() - started < 8_000_000_000, "sin esperar a que se acabe el tiempo")
        val note = capture.finish(tmp, Redactor.NONE).note!!
        assertTrue("el dispositivo no dejó cambiar su proxy: java.lang.SecurityException" in note && "Xiaomi" in note, note)
        assertTrue("umount $authorities" in mounts.readText().lines())
        assertTrue(listOf("reverse", "--remove") in commands.map { it.take(2) })
    }

    @Test
    fun `no toca el proxy de un administrador, ni empieza si no sabe cual habia`() {
        tmp.resolve("global").writeText("proxy.example.com\n")
        val managed = capture(session())
        managed.start()
        assertTrue(!setting.exists())
        assertTrue("ya usa otro proxy (proxy.example.com)" in managed.finish(tmp, Redactor.NONE).note!!)

        tmp.resolve("global").writeText("\n") // lo que queda después de un `:0`
        setting.writeText("192.168.1.5:8888")
        val deaf = CommandRunner { command, timeout -> if (command.last() == DeviceProxy.CURRENT) CommandResult(1, "", "error: device offline") else runner.run(command, timeout) }
        val error = assertThrows(TestigoException::class.java) { DeviceProxy(adb, "emulator-5554", deaf).start(4321, null) }
        assertTrue("no se pudo leer el proxy que tiene el dispositivo" in error.message!!, error.message)
        assertEquals("192.168.1.5:8888", setting.readText())
    }

    /** Un Android que no le avisa al script que su entrada se cerró: el proxy se queda puesto. */
    private fun forgetful(runner: CommandRunner) = DeviceProxy(adb, "emulator-5554", runner) {
        setting.writeText("127.0.0.1:4321")
        ProcessBuilder("sh", "-c", "echo ${DeviceProxy.READY}; cat >/dev/null").start()
    }

    @Test
    fun `si el dispositivo no devuelve el proxy solo, lo devuelve testigo, y si no puede dice como`() {
        setting.writeText("192.168.1.5:8888")
        forgetful(runner).also { it.start(4321, null) }.let { assertNull(it.stop()) }
        assertEquals("192.168.1.5:8888", setting.readText())

        var offline = false
        val cut = forgetful { command, timeout -> if (offline) CommandResult(1, "", "error: device offline") else runner.run(command, timeout) }
        cut.start(4321, null)
        offline = true
        val note = cut.stop()!!
        assertTrue("no se pudo comprobar" in note && note.endsWith("settings put global http_proxy 192.168.1.5:8888"), note)
    }

    @Test
    fun `si la corrida se corta quedan como estaban el proxy y el puerto`() {
        Cleanup.runAll()
        capture(session()).start()
        assertTrue(setting.exists())
        Cleanup.runAll()

        assertTrue(!setting.exists())
        assertEquals(1, commands.count { it.take(2) == listOf("reverse", "--remove") })
    }

    @Test
    fun `si adb se corta durante el flow, lo dice`() {
        var watcher: Process? = null
        val device = DeviceProxy(adb, "emulator-5554", runner) { command -> ProcessBuilder(command).start().also { watcher = it } }
        device.start(4321, null)
        assertTrue(!device.lost)
        watcher!!.destroy()
        watcher!!.waitFor()
        assertTrue(device.lost)
        Cleanup.closing = true
        try {
            assertTrue(!device.lost, "con Ctrl+C, la señal también cierra adb")
        } finally {
            Cleanup.closing = false
        }
        device.stop()
    }

    @Test
    fun `solo se leen los dominios de network hosts, y el puerto del dispositivo que trae al proxy no da vueltas`() {
        val port = server("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        val capture = capture(session(hosts = listOf("127.0.0.1")), hosts = listOf("127.0.0.1"))
        capture.start()
        request("http://10.0.2.2:$port/ajeno")
        request("http://127.0.0.1:$port/propio")
        val own = setting.readText().substringAfter(':')
        request("http://127.0.0.1:$own/vuelta")
        capture.finish(tmp.resolve("f").createDirectories(), Redactor.NONE)

        val text = tmp.resolve("f/network.txt").readText()
        assertTrue("/propio" in text && "/ajeno" !in text, text)
        assertTrue("127.0.0.1:$own es el proxy de testigo" in text, text)
    }

    @Test
    fun `los servicios de Google no se leen salvo que se pidan`() {
        assertTrue(ProxyCapture.isGoogle("firebaseinstallations.googleapis.com") && !ProxyCapture.isGoogle("migoogle.com"))
    }
}
