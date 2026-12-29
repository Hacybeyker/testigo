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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
            if (args.getOrNull(1).orEmpty().startsWith("pkill")) onPkill()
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
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "1").start() }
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
        val kills = adb.commands.map { it.last() }.filter { "pkill" in it }
        assertEquals(listOf("pkill -INT -f '[t]${recorder.remote.removePrefix("/sdcard/t")}'"), kills, "una vez, y solo a la suya: puede haber otra grabación")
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
        val pkill = commands.indexOfFirst { it.startsWith("shell pkill -INT -f") }
        assertTrue(waited >= 300, "graba la cola antes de parar: $waited ms")
        assertTrue(toggles in 0 until pkill, commands.toString())
        assertTrue(commands[toggles].endsWith("settings put system pointer_location 0; sleep 0.12; settings get system pointer_location"), "la barra queda como estaba: ${commands[toggles]}")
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
    fun `si screenrecord falla, dice lo ultimo que escribio`() {
        val failure = "echo 'Display info'; echo \"Unable to open '/sdcard/x.mp4': No space left on device\"; echo"
        fun recorder(script: String, ended: Boolean) = ScreenRecorder(Path.of("adb"), "NJ4", 4, FakeAdb(), tail = Duration.ZERO, settle = Duration.ZERO) {
            ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start().also { if (ended) it.waitFor() }
        }

        val error = assertThrows(TestigoException::class.java) { recorder("$failure; exit 1", ended = true).start() }
        assertEquals("screenrecord terminó antes de empezar a grabar (Unable to open '/sdcard/x.mp4': No space left on device).", error.message)

        val later = recorder("sleep 0.3; $failure; exit 1", ended = false)
        later.start()
        Thread.sleep(800)
        later.stop()
        assertTrue("(Unable to open '/sdcard/x.mp4': No space left on device)" in later.problem!!, later.problem)
        Cleanup.runAll()
    }

    /** adb con la barra del puntero de un dispositivo: [answer] decide qué pasa con cada comando que la toca. */
    private class PointerAdb(var bar: String, private val answer: (command: String, adb: PointerAdb) -> CommandResult?) : CommandRunner {
        val asked = CopyOnWriteArrayList<String>()
        var recording: Process? = null

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            val text = command.drop(4).joinToString(" ")
            if ("pkill" in text) recording?.destroy()
            if ("pointer_location" !in text) return CommandResult(0, "", "")
            asked += text
            answer(text, this)?.let { return it }
            Regex("settings put system pointer_location (\\d)").findAll(text).lastOrNull()?.let { bar = it.groupValues[1] }
            return CommandResult(0, "$bar\n", "")
        }
    }

    private fun recordOnce(adb: PointerAdb, remember: (String?) -> Unit = {}) =
        ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO, rememberPointer = remember) {
            ProcessBuilder("sleep", "20").start().also { adb.recording = it }
        }.also { it.start() }.also { it.stop() }

    @Test
    fun `la barra del puntero queda como estaba, tambien si ya estaba encendida o si adb se corta a la mitad`() {
        Cleanup.runAll()
        for (original in listOf("0", "1", "null")) {
            for (cut in listOf(false, true)) {
                val adb = PointerAdb(original) { text, adb ->
                    if (!cut || "sleep" !in text) null else CommandResult(1, "", "adb: device offline").also { adb.bar = if (original == "1") "0" else "1" }
                }
                val remembered = mutableListOf<String?>()
                val recorder = recordOnce(adb) { remembered += it }

                assertEquals(original == "1", adb.bar == "1", "$original, cortado: $cut")
                assertNull(recorder.problem)
                assertEquals(listOf(if (original == "1") "1" else "0", null), remembered, "para la corrida siguiente, si a esta la matan")
                val asked = adb.asked.size
                recorder.pull(tmp)
                Cleanup.runAll()
                assertEquals(asked, adb.asked.size, "al cerrar ya no hay nada que devolver")
            }
        }
    }

    @Test
    fun `si no se pudo devolver la barra del puntero lo dice, y lo vuelve a intentar al cerrarse`() {
        Cleanup.runAll()
        var offline = true
        val adb = PointerAdb("0") { text, adb -> if (offline && "put" in text) CommandResult(1, "", "adb: device offline").also { adb.bar = "1" } else null }
        val remembered = mutableListOf<String?>()
        val recorder = recordOnce(adb) { remembered += it }

        assertTrue("la barra «Ubicación del puntero» puede haber quedado encendida" in recorder.problem!!, recorder.problem)
        offline = false
        Cleanup.runAll()
        assertEquals("0", adb.bar)
        assertEquals(listOf("0", null), remembered)
    }

    @Test
    fun `con adb colgado no insiste en devolver la barra del puntero en cada flow`() {
        Cleanup.runAll()
        val adb = PointerAdb("0") { text, _ -> if ("put" in text) throw TestigoException("adb shell no terminó en 10s.") else null }
        val recorder = recordOnce(adb)

        assertEquals(3, adb.asked.size, "leer cómo estaba, cambiarla y un intento de devolverla: ${adb.asked}")
        assertTrue("Ubicación del puntero" in recorder.problem.orEmpty(), recorder.problem)
        Cleanup.runAll()
    }

    @Test
    fun `si no se sabe como estaba la barra del puntero, no la toca`() {
        val adb = PointerAdb("1") { _, _ -> CommandResult(1, "", "adb: device offline") }
        recordOnce(adb)

        assertEquals(1, adb.asked.size, adb.asked.toString())
        Cleanup.runAll()
    }

    @Test
    fun `con el dispositivo lento graba igual, y si no empezo nunca no la deja corriendo`() {
        Cleanup.runAll()
        for (answers in listOf(false, true)) {
            val commands = CopyOnWriteArrayList<String>()
            val process = ProcessBuilder("sleep", "20").start()
            val adb = CommandRunner { command, _ ->
                commands += command.drop(3).joinToString(" ")
                if ("pkill" in command.last()) process.destroy()
                if ("ls" !in command) CommandResult(0, "", "")
                else if (answers) CommandResult(1, "", "No such file or directory")
                else Thread.sleep(1_000).let { throw TestigoException("adb shell no terminó en 1s.") }
            }
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO, finishing = Duration.ZERO, startLimit = 1.seconds) { process }
            try {
                if (answers) {
                    assertEquals("screenrecord no empezó a grabar en 1 s.", assertThrows(TestigoException::class.java) { recorder.start() }.message)
                    assertFalse(process.isAlive)
                    assertTrue(commands.any { "pkill" in it } && commands.any { it.startsWith("shell rm -f /sdcard/testigo-video-") }, commands.toString())
                    assertFalse(recorder.leftover)
                    assertEquals(0, Cleanup.pending())
                } else {
                    recorder.start()
                    assertTrue(process.isAlive && recorder.problem == null, recorder.problem)
                }
            } finally {
                process.destroy()
                Cleanup.runAll()
            }
        }
    }

    @Test
    fun `si no se le puede pedir que pare, cierra su adb y avisa que puede faltar el final`() {
        for (hangs in listOf(true, false)) {
            val process = ProcessBuilder("sleep", "30").start()
            val adb = CommandRunner { command, _ ->
                if ("pkill" !in command.last()) CommandResult(0, "", "").also { if ("pull" in command) Path.of(command.last()).writeText("mp4") }
                else if (hangs) throw TestigoException("adb shell no terminó en 15s.")
                else CommandResult(1, "", "")
            }
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO, finishing = Duration.ZERO) { process }
            recorder.start()
            recorder.stop()

            assertFalse(process.isAlive)
            assertEquals(1, recorder.pull(tmp).size)
            assertTrue("al video le puede faltar el final" in recorder.problem!!, recorder.problem)
        }
    }

    @Test
    fun `el video se trae despues de terminar de cerrarlo, y si no arranco se dice por que`() {
        val flow = FlowFile(tmp.resolve("abrir_app.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }, FlowHeader())
        fun url(session: VideoSession, action: String) = Regex("http://127\\.0\\.0\\.1:\\d+/$action\\?token=[0-9a-f]+").find(session.wrapper!!.readText())!!.value
        val calls = CopyOnWriteArrayList<String>()
        val slow = object : Recorder {
            override fun start() = Unit

            override fun stop() {
                if (calls.isEmpty()) {
                    calls += "cerrando"
                    Thread.sleep(400)
                    calls += "cerrado"
                }
            }

            override fun pull(dir: Path): List<Path> = listOf(dir.resolve("video.mp4")).also { calls += "traer" }
        }
        VideoSession(slow, flow, "com.empresa.app").use { session ->
            assertEquals(200, status(url(session, "start")))
            assertEquals(200, status(url(session, "stop")))
            while (calls.isEmpty()) Thread.sleep(5)
            assertNull(session.finish(tmp).note)
        }
        assertEquals(listOf("cerrando", "cerrado", "traer"), calls)

        val broken = object : Recorder {
            override fun start() = throw TestigoException("screenrecord terminó antes de empezar a grabar (sin espacio).")
            override fun stop() = Unit
            override fun pull(dir: Path): List<Path> = error("no hay nada que traer")
        }
        VideoSession(broken, flow, "com.empresa.app").use { session ->
            assertEquals(500, status(url(session, "start")))
            assertEquals(VideoOutcome(emptyList(), "no se grabó video: screenrecord terminó antes de empezar a grabar (sin espacio)."), session.finish(tmp))
        }
        VideoSession(broken, flow, "com.empresa.app").use { assertEquals("no se grabó video: el flow no llegó a empezar", it.finish(tmp).note) }
    }

    @Test
    fun `la copia para grabar respeta la politica`() {
        val yaml = VideoFlow.copy("appId: a\n---\n- launchApp\n", "abrir", "a", "http://127.0.0.1:41234/start?token=abc", "http://127.0.0.1:41234/stop?token=abc")
        val copy = tmp.resolve(".testigo-video-1-abrir.yaml").also { it.writeText(yaml!!) }

        assertTrue(FlowLinter().lint(listOf(copy)).passed, "los hooks solo van a localhost")
    }

    @Test
    fun `si no se puede armar la copia el flow corre sin video y se dice por que`() {
        val flow = tmp.resolve("raro.yaml").also { it.writeText("{ appId: com.empresa.app }\n---\n- launchApp\n") }
        val recorder = FakeRecorder()

        val session = VideoSession(recorder, FlowFile(flow, FlowHeader(appId = "com.empresa.app")), "com.empresa.app")
        val outcome = session.use { it.finish(tmp) }

        assertEquals(null, session.wrapper)
        assertEquals(emptyList<String>(), recorder.calls)
        assertTrue("no pude agregar los avisos de la grabación" in outcome.note.orEmpty(), outcome.toString())
    }

    @Test
    fun `los hooks exigen el token y el wrapper se borra al cerrar`() {
        val flow = tmp.resolve("abrir_app.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val recorder = FakeRecorder()
        val session = VideoSession(recorder, FlowFile(flow, FlowHeader(appId = "com.empresa.app")), "com.empresa.app")
        val startUrl = Regex("http://127\\.0\\.0\\.1:\\d+/start\\?token=[0-9a-f]+").find(session.wrapper!!.readText())!!.value

        assertEquals(403, status(startUrl.substringBefore("?token=") + "?token=otro"))
        assertEquals(200, status(startUrl))
        assertEquals(listOf("start"), recorder.calls)

        session.close()
        assertFalse(session.wrapper!!.exists())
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
        var listed = CommandResult(0, "", "")

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            val args = command.drop(3)
            if (args.first() == "pull") {
                if (args[1].endsWith("-$failing.mp4")) return CommandResult(1, "", "adb: error: failed to copy")
                Path.of(args[2]).writeText("mp4")
            }
            if (args.take(2) == listOf("shell", "rm")) removed += args.drop(3)
            return if (args.take(2) == listOf("shell", "ls")) listed else CommandResult(0, "", "")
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
    fun `de una parte que no se pudo traer solo dice que sigue en el dispositivo si la ve`() {
        val answers = mapOf(
            "tampoco está ya en el dispositivo" to CommandResult(1, "", "ls: /sdcard/x.mp4: No such file or directory"),
            "puede seguir en el dispositivo, en /sdcard/testigo-video-" to CommandResult(1, "", "adb: device offline"),
        )
        for ((expected, answer) in answers) {
            val adb = PartialAdb(failing = 0)
            val recorder = ScreenRecorder(
                adb = Path.of("adb"), serial = "NJ4", bitrateMbps = 4, runner = { command, timeout -> if ("pull" in command) CommandResult(1, "", "adb: error") else adb.run(command, timeout) },
                tail = Duration.ZERO, settle = Duration.ZERO, startProcess = { ProcessBuilder("sleep", "0.3").start() },
            )
            recorder.start()
            recorder.stop()
            adb.listed = answer
            recorder.pull(tmp)

            assertTrue("no se pudo traer video.mp4: $expected" in recorder.problem!!, recorder.problem)
        }
    }

    @Test
    fun `si la misma senal que cierra testigo mata a adb al traer o borrar el video, lo borra el cierre`() {
        for (killed in listOf("pull", "rm")) {
            Cleanup.runAll()
            val removed = CopyOnWriteArrayList<String>()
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
            val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "1").start() }
            recorder.start()
            val run = thread { recorder.pull(tmp) }
            try {
                run.join(5_000)
                assertTrue(!run.isAlive && recorder.leftover, "$killed: queda para el cierre, que lo borra")
                assertFalse("sigue en" in recorder.problem.orEmpty(), recorder.problem)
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
        val recorder = ScreenRecorder(Path.of("adb"), "NJ4", 4, adb, tail = Duration.ZERO, settle = Duration.ZERO) { ProcessBuilder("sleep", "1").start() }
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
            assertEquals(".testigo-video-${ProcessHandle.current().pid()}-abrir_app.yaml", session.wrapper!!.fileName.toString())
        }
        assertTrue(other.exists())
    }
}
