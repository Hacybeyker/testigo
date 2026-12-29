package testigo.video

import kotlin.concurrent.thread
import testigo.process.Cleanup
import testigo.TestigoException
import testigo.maestro.FlowFile
import testigo.maestro.FlowHeader
import testigo.policy.FlowLinter
import testigo.process.CommandResult
import testigo.process.CommandRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@DisabledOnOs(OS.WINDOWS)
class VideoTest {

    @TempDir
    lateinit var tmp: Path

    /** adb simulado: `pull` crea el archivo local; `pkill` ejecuta [onPkill]. */
    private class FakeAdb(private val onPkill: () -> Unit = {}) : CommandRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            synchronized(commands) { commands += command }
            val args = command.drop(3)
            if (args.first() == "pull") Path.of(args[2]).writeText("mp4")
            if (args.getOrNull(1) == "pkill") onPkill()
            return CommandResult(0, "", "")
        }
    }

    private class FakeRecorder : Recorder {
        val calls = mutableListOf<String>()
        override fun start() = synchronized(calls) { calls += "start" }
        override fun stop() = synchronized(calls) { calls += "stop" }
        override fun pull(dir: Path): List<Path> = emptyList()
    }

    @Test
    fun `graba en segmentos y los trae como video-1, video-2…`() {
        val adb = FakeAdb()
        val launched = mutableListOf<List<String>>()
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "emulator-5554",
            bitrateMbps = 4,
            runner = adb,
            minSegment = 200.milliseconds,
            tail = Duration.ZERO,
            settle = Duration.ZERO,
            startProcess = { command ->
                synchronized(launched) { launched += command }
                ProcessBuilder("sleep", "0.5").start()
            },
        )

        recorder.start()
        Thread.sleep(1_300)
        recorder.stop()
        val videos = recorder.pull(tmp)

        assertTrue(launched.size >= 2, launched.toString())
        assertEquals((1..launched.size).map { "video-$it.mp4" }, videos.map { it.fileName.toString() })
        assertTrue(launched.first().containsAll(listOf("screenrecord", "--bit-rate", "4000000", "--time-limit", "170")), launched.first().toString())
        assertTrue(adb.commands.last().containsAll(listOf("shell", "rm", "-f")), "borra los videos del dispositivo")
    }

    @Test
    fun `borra la grabacion que dejo otra corrida, y solo si el nombre es de testigo`() {
        val commands = mutableListOf<String>()
        var answer = "borrado\n"
        val adb = object : CommandRunner {
            override fun run(command: List<String>, timeout: Duration) = CommandResult(if (answer.isEmpty()) 1 else 0, answer, "").also { commands += command.last() }
        }
        fun delete(remote: String) = ScreenRecorder.deleteLeftover(Path.of("adb"), "emulator-5554", adb, remote)

        assertEquals(true, delete("/sdcard/testigo-video-1a2b3c4d"))
        val (kill, remove) = commands.toList()
        assertTrue(kill.startsWith("pkill -INT -f") && "testigo-video-1a2b3c4d" !in kill, "si no, pkill -f cierra también su propio shell: $kill")
        assertTrue("rm -f /sdcard/testigo-video-1a2b3c4d-*.mp4 " in remove, remove)
        assertEquals(listOf(false, false), listOf(delete("/sdcard/DCIM/fiesta"), delete("/sdcard/testigo-video-; rm -rf /sdcard")))
        assertEquals(2, commands.size)
        answer = "nada\n"
        assertEquals(false, delete("/sdcard/testigo-video-1a2b3c4d"))
        answer = ""
        assertEquals(null, delete("/sdcard/testigo-video-1a2b3c4d"), "adb no contestó: puede seguir ahí")
    }

    @Test
    fun `dice si quedo en el dispositivo un video que no se pudo borrar`() {
        Cleanup.runAll()
        for (deletes in listOf(true, false)) {
            val adb = object : CommandRunner {
                override fun run(command: List<String>, timeout: Duration) = CommandResult(if ("rm" in command && !deletes) 1 else 0, "", "")
            }
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "5").start() }
            assertFalse(recorder.leftover)
            recorder.start()
            assertTrue(recorder.leftover)

            Cleanup.runAll()

            assertEquals(!deletes, recorder.leftover)
        }
    }

    @Test
    fun `una grabacion corta es un solo video mp4 y se detiene con SIGINT`() {
        var process: Process? = null
        val adb = FakeAdb(onPkill = { process?.destroy() })
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "emulator-5554",
            bitrateMbps = 8,
            runner = adb,
            tail = Duration.ZERO,
            settle = Duration.ZERO,
            startProcess = { ProcessBuilder("sleep", "30").start().also { process = it } },
        )

        recorder.start()
        recorder.stop()
        recorder.stop()

        assertEquals(listOf("video.mp4"), recorder.pull(tmp).map { it.fileName.toString() })
        assertEquals(1, adb.commands.count { "pkill" in it }, "stop se puede llamar dos veces")
        assertTrue(adb.commands.any { it.containsAll(listOf("pkill", "-INT", "screenrecord")) })
    }

    @Test
    fun `antes de parar sigue grabando y cambia la pantalla para que entren los ultimos cuadros`() {
        var process: Process? = null
        val adb = FakeAdb(onPkill = { process?.destroy() })
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "emulator-5554",
            bitrateMbps = 4,
            runner = adb,
            tail = 300.milliseconds,
            settle = Duration.ZERO,
            startProcess = { ProcessBuilder("sleep", "30").start().also { process = it } },
        )

        recorder.start()
        val asked = System.nanoTime()
        recorder.stop()
        val waited = (System.nanoTime() - asked) / 1_000_000

        val commands = adb.commands.map { it.drop(3).joinToString(" ") }
        val toggles = commands.indexOfFirst { "settings put system pointer_location 1" in it }
        val pkill = commands.indexOfFirst { it.startsWith("shell pkill -INT screenrecord") }
        assertTrue(waited >= 300, "graba la cola antes de parar: $waited ms")
        assertTrue(toggles in 0 until pkill, commands.toString())
        assertTrue(commands[toggles].endsWith("settings put system pointer_location 0; sleep 0.12"), "la barra queda como estaba: ${commands[toggles]}")
        assertEquals(3, Regex("pointer_location 1").findAll(commands[toggles]).count(), "3 ciclos, 6 cambios de pantalla")
        recorder.pull(tmp)
    }

    @Test
    fun `si screenrecord no arranca, no reintenta y avisa`() {
        val launched = mutableListOf<List<String>>()
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "emulator-5554",
            bitrateMbps = 4,
            runner = FakeAdb(),
            startProcess = { command ->
                launched += command
                ProcessBuilder("sh", "-c", "exit 1").start().also { it.waitFor() }
            },
        )

        assertThrows(TestigoException::class.java) { recorder.start() }
        assertEquals(1, launched.size)
    }

    @Test
    fun `el wrapper llama a los hooks, corre el flow real y respeta la politica`() {
        val flow = tmp.resolve("abrir_app.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val yaml = VideoWrapper.content(
            appId = "com.empresa.app",
            name = "abrir \"app\"",
            flowFile = flow.fileName.toString(),
            startUrl = "http://127.0.0.1:41234/start?token=abc",
            stopUrl = "http://127.0.0.1:41234/stop?token=abc",
        )
        val wrapper = tmp.resolve(".testigo-video-abrir_app.yaml").also { it.writeText(yaml) }

        assertTrue(yaml.contains("appId: \"com.empresa.app\""), yaml)
        assertTrue(yaml.contains("name: \"abrir \\\"app\\\"\""), yaml)
        assertTrue(yaml.contains("onFlowStart:\n  - evalScript: \${http.get('http://127.0.0.1:41234/start?token=abc')}"), yaml)
        assertTrue(yaml.contains("onFlowComplete:\n  - evalScript: \${http.get('http://127.0.0.1:41234/stop?token=abc')}"), yaml)
        assertTrue(yaml.endsWith("---\n- runFlow: \"abrir_app.yaml\"\n"), yaml)
        assertTrue(FlowLinter().lint(listOf(wrapper)).passed, "los hooks solo van a localhost")
    }

    @Test
    fun `los hooks exigen el token y el wrapper se borra al cerrar`() {
        val flow = tmp.resolve("abrir_app.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val recorder = FakeRecorder()
        val session = VideoSession(recorder, FlowFile(flow, FlowHeader(appId = "com.empresa.app")), "com.empresa.app")
        val startUrl = Regex("http://127\\.0\\.0\\.1:\\d+/start\\?token=[0-9a-f]+").find(session.wrapper.readText())!!.value

        assertEquals(403, status(startUrl.substringBefore("?token=") + "?token=otro"))
        assertEquals(200, status(startUrl))
        assertEquals(listOf("start"), recorder.calls)

        session.close()
        assertFalse(session.wrapper.exists())
    }

    private fun status(url: String): Int {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        return try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    /** adb que no puede traer el segmento [failing]; los demás, sí. */
    private class PartialAdb(private val failing: Int) : CommandRunner {
        val removed = mutableListOf<String>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            val args = command.drop(3)
            if (args.first() == "pull") {
                if (args[1].endsWith("-$failing.mp4")) return CommandResult(1, "", "adb: error: failed to copy")
                Path.of(args[2]).writeText("mp4")
            }
            if (args.take(2) == listOf("shell", "rm")) removed += args.drop(3)
            return CommandResult(0, "", "")
        }
    }

    @Test
    fun `una parte que no se pudo traer se avisa y no se borra del dispositivo`() {
        val adb = PartialAdb(failing = 2)
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"), serial = "emulator-5554", bitrateMbps = 4, runner = adb,
            minSegment = 100.milliseconds, tail = Duration.ZERO, settle = Duration.ZERO,
            startProcess = { ProcessBuilder("sleep", "0.3").start() },
        )
        recorder.start()
        Thread.sleep(800)
        recorder.stop()
        val videos = recorder.pull(tmp).map { it.fileName.toString() }

        assertTrue("video-1.mp4" in videos && "video-2.mp4" !in videos, videos.toString())
        assertTrue(recorder.problem!!.contains("no se pudo traer video-2.mp4: sigue en el dispositivo, en /sdcard/testigo-video-"), recorder.problem)
        assertEquals(videos.size, adb.removed.size)
        assertFalse(adb.removed.any { it.endsWith("-2.mp4") }, adb.removed.toString())
    }

    @Test
    fun `si la misma senal que cierra testigo mata a adb al traer o borrar el video, lo borra el cierre`() {
        for (killed in listOf("pull", "rm")) {
            Cleanup.runAll()
            val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
            val adb = object : CommandRunner {
                override fun run(command: List<String>, timeout: Duration): CommandResult {
                    if (killed in command && !Cleanup.closing) {
                        thread { Thread.sleep(100); Cleanup.closing = true }
                        return CommandResult(130, "", "")
                    }
                    if ("pull" in command) Path.of(command.last()).writeText("mp4")
                    if ("rm" in command) removed += command.last()
                    return CommandResult(0, "", "")
                }
            }
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "5").start() }
            recorder.start()
            val run = thread { recorder.pull(tmp) }
            try {
                Thread.sleep(600)
                assertTrue(run.isAlive && recorder.leftover, "$killed: no sigue como si fuera un fallo común")
                Cleanup.runAll()
                assertEquals(1, removed.size, killed)
                assertFalse(recorder.leftover)
            } finally {
                Cleanup.closing = false
                run.join(5_000)
            }
        }
    }

    @Test
    fun `si el video no se pudo borrar del dispositivo despues de traerlo, lo dice`() {
        val adb = object : CommandRunner {
            override fun run(command: List<String>, timeout: Duration): CommandResult {
                if ("pull" in command) Path.of(command.last()).writeText("mp4")
                return CommandResult(if ("rm" in command) 1 else 0, "", "")
            }
        }
        val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "5").start() }
        recorder.start()
        recorder.stop()

        assertEquals(1, recorder.pull(tmp).size)
        assertTrue(recorder.problem!!.contains("no se pudo borrar del dispositivo: sigue en ${recorder.remote}"), recorder.problem)
    }

    @Test
    fun `si screenrecord deja de grabar antes que el flow, el video queda marcado como incompleto`() {
        val recorder = ScreenRecorder(
            adb = Path.of("/sdk/platform-tools/adb"), serial = "emulator-5554", bitrateMbps = 4, runner = FakeAdb(),
            tail = Duration.ZERO, settle = Duration.ZERO, startProcess = { ProcessBuilder("sleep", "0.2").start() },
        )
        recorder.start()
        assertNull(recorder.problem)
        Thread.sleep(600)
        recorder.stop()

        assertEquals(listOf("video.mp4"), recorder.pull(tmp).map { it.fileName.toString() })
        assertTrue(recorder.problem!!.contains("el video está incompleto"), recorder.problem)
    }

    @Test
    fun `cada corrida tiene su wrapper y borra solo los de corridas que ya no existen`() {
        val flow = tmp.resolve("abrir_app.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
        val alive = ProcessHandle.current().parent().get().pid()
        val stale = tmp.resolve(".testigo-video-$dead-otro_flow.yaml").also { it.writeText("viejo") }
        val other = tmp.resolve(".testigo-video-$alive-abrir_app.yaml").also { it.writeText("de otra corrida en marcha") }

        VideoSession(FakeRecorder(), FlowFile(flow, FlowHeader()), "com.empresa.app").use { session ->
            assertFalse(stale.exists())
            assertEquals("de otra corrida en marcha", other.readText())
            assertEquals(".testigo-video-${ProcessHandle.current().pid()}-abrir_app.yaml", session.wrapper.fileName.toString())
        }
        assertTrue(other.exists())
    }
}
