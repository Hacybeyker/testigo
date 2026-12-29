package testigo.maestro

import testigo.process.Cleanup
import testigo.TestigoException
import testigo.android.DeviceCheck
import testigo.android.DeviceGuard
import testigo.ExitCode
import testigo.config.RedactConfig
import testigo.config.RedactPreset
import testigo.logs.LogCollector
import testigo.logs.LogOutcome
import testigo.network.ClockOffset
import testigo.network.NetworkCall
import testigo.network.NetworkCollector
import testigo.network.NetworkOutcome
import testigo.redact.EvidenceStatus
import testigo.redact.Leak
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.video.Recorder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import org.junit.jupiter.api.assertThrows

/** Usa un `maestro` falso (un script de shell) que se comporta como Maestro 2.11.0 con `--format HTML-DETAILED`. */
@DisabledOnOs(OS.WINDOWS)
class FlowExecutorTest {

    @TempDir
    lateinit var tmp: Path

    private fun fakeMaestro(): Path {
        val script = tmp.resolve("bin").createDirectories().resolve("maestro")
        script.writeText(
            """
            #!/bin/sh
            log="${'$'}(dirname "${'$'}0")/calls.txt"
            echo "${'$'}* MAESTRO_API_URL=${'$'}MAESTRO_API_URL" >> "${'$'}log"
            if [ "${'$'}1" = "--version" ]; then echo "maestro"; echo "2.11.0"; exit 0; fi
            report=""; out=""; flow=""
            while [ ${'$'}# -gt 0 ]; do
              case "${'$'}1" in
                --output) report="${'$'}2"; shift 2;;
                --test-output-dir) out="${'$'}2"; shift 2;;
                --device|--format|--debug-output|-e) shift 2;;
                --no-reinstall-driver|test) shift;;
                *) flow="${'$'}1"; shift;;
              esac
            done
            name="${'$'}(basename "${'$'}flow" .yaml)"
            stop=""
            if grep -q "/start?token=" "${'$'}flow"; then
              name="${'$'}(sed -n 's/^ *MAESTRO_FILENAME: "\(.*\)"${'$'}/\1/p' "${'$'}flow")"
              stop="${'$'}(grep -o 'http://127.0.0.1:[0-9]*/stop?token=[0-9a-f]*' "${'$'}flow")"
              curl -s "${'$'}(grep -o 'http://127.0.0.1:[0-9]*/start?token=[0-9a-f]*' "${'$'}flow")" > /dev/null
            fi
            mkdir -p "${'$'}out/2026-10-16_143012/${'$'}name"
            echo "log" > "${'$'}out/2026-10-16_143012/maestro.log"
            echo "{}" > "${'$'}out/2026-10-16_143012/${'$'}name/commands.json"
            case "${'$'}name" in *captura*) mkdir -p "${'$'}out/2026-10-16_143012/${'$'}name/takeScreenshot/antes"; printf 'PNG' > "${'$'}out/2026-10-16_143012/${'$'}name/takeScreenshot/antes/paso1.png";; esac
            case "${'$'}name" in *pasos*) cp "${'$'}(dirname "${'$'}0")/commands-pasos.json" "${'$'}out/2026-10-16_143012/${'$'}name/commands.json";; esac
            printf 'a\377\376b' > "${'$'}out/2026-10-16_143012/bytes.txt"
            mkdir -p "${'$'}out/2026-10-16_143012/${'$'}name/logs"
            echo "logs de otras apps" > "${'$'}out/2026-10-16_143012/${'$'}name/logs/device-logcat.txt"
            echo "<html>reporte</html>" > "${'$'}report"
            status=0
            case "${'$'}name" in
              *sin_reporte*) rm "${'$'}report"; echo "[Passed] ${'$'}name (1s)";;
              *falla*) echo "Input text Secreto123"; echo "[Failed] ${'$'}name (2s) (Assertion is false: \"Hola\" is visible)"; status=1;;
              *jwt*)
                echo "Respuesta: $JWT"
                echo '{"session":"$JWT"}' > "${'$'}out/2026-10-16_143012/${'$'}name/commands.json"
                echo "[Passed] ${'$'}name (1s)";;
              *cuelga*)
                mkdir -p "${'$'}out/2026-10-16_143012/${'$'}name/logs"
                printf '%s\n' "x.onCommandStart: Input text s3cret-99 RUNNING" \
                  > "${'$'}out/2026-10-16_143012/${'$'}name/logs/maestro.log"
                sleep 30; echo "[Passed] ${'$'}name (1s)";;
              *intermitente*)
                # Falla la primera vez y pasa las siguientes.
                if [ -f "${'$'}(dirname "${'$'}0")/intermitente.ok" ]; then echo "[Passed] ${'$'}name (1s)"
                else touch "${'$'}(dirname "${'$'}0")/intermitente.ok"; echo "[Failed] ${'$'}name (2s) (Element not found: Guardar)"; status=1; fi;;
              *) echo "[Passed] ${'$'}name (1s)";;
            esac
            if [ -n "${'$'}stop" ]; then curl -s "${'$'}stop" > /dev/null; fi
            exit ${'$'}status
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return script
    }

    private fun flow(fileName: String, name: String?): FlowFile {
        val path = tmp.resolve("flows").createDirectories().resolve(fileName)
        path.writeText("appId: com.empresa.app\n---\n- launchApp\n")
        return FlowFile(path, FlowHeader(appId = "com.empresa.app", name = name))
    }

    @Test
    fun `cada flow tiene su carpeta con report y lo de Maestro, y un fallo da codigo 1`() {
        val maestro = MaestroCli(fakeMaestro())
        val executor = FlowExecutor(maestro, rules = RedactRules.DEFAULT, now = { ZonedDateTime.of(2026, 10, 16, 14, 30, 12, 0, ZoneId.systemDefault()) })

        val result = executor.run(
            flows = listOf(flow("ok.yaml", "abrir_app"), flow("falla.yaml", null)),
            device = "emulator-5554",
            env = mapOf("PASSWORD" to "Secreto123"),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
        assertEquals(tmp.resolve("evidence/20261016-143012"), result.dir)
        assertEquals(listOf("abrir_app", "falla"), result.flows.map { it.name })
        assertEquals(listOf(FlowStatus.PASSED, FlowStatus.FAILED), result.flows.map { it.status })

        val ok = result.dir.resolve("abrir_app")
        assertTrue(ok.resolve("report.html").exists())
        assertTrue(ok.resolve("maestro/maestro.log").exists())
        assertTrue(ok.resolve("maestro/ok/commands.json").exists())
        assertFalse(ok.resolve("maestro/ok/logs/device-logcat.txt").exists(), "el logcat de todo el dispositivo no queda")
        assertEquals(listOf("maestro", "report.html"), ok.listDirectoryEntries().map { it.fileName.toString() }.sorted())

        val failed = result.flows[1]
        assertTrue(failed.reason!!.contains("Assertion is false"), failed.reason)
        assertTrue(failed.report!!.exists(), "Maestro deja el reporte también cuando el flow falla")
        val console = failed.dir.resolve("maestro/console.txt").readText()
        assertTrue(console.contains("Input text ****"), console)
        assertFalse(console.contains("Secreto123"), console)
    }

    @Test
    fun `la carpeta de la corrida lleva ticket y commit despues de la fecha`() {
        val executor = FlowExecutor(MaestroCli(fakeMaestro()), now = { ZonedDateTime.of(2026, 10, 16, 14, 30, 12, 0, ZoneId.systemDefault()) })

        val result = executor.run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app", "_PROJ-123_a1b2c3d")

        assertEquals("20261016-143012_PROJ-123_a1b2c3d", result.id)
        assertEquals("2026-10-16T14:30:12", result.startedAt.toLocalDateTime().toString())
        assertEquals(FlowExecutor.GITIGNORE, tmp.resolve("evidence/.gitignore").readText(), "la evidencia nunca entra a un commit")
        assertEquals(FlowExecutor.GITIGNORE, result.dir.resolve(".gitignore").readText())
    }

    @Test
    fun `en una carpeta que no creo testigo, el gitignore va solo dentro de la corrida`() {
        val suite = tmp.resolve("suite").createDirectories()

        val result = FlowExecutor(MaestroCli(fakeMaestro())).run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), suite, "com.empresa.app")

        assertFalse(suite.resolve(".gitignore").exists(), "con --out . git ignoraría testigo.yaml y los flows")
        assertEquals(FlowExecutor.GITIGNORE, result.dir.resolve(".gitignore").readText())
    }

    @Test
    fun `si no se puede crear la carpeta de la evidencia, lo dice con codigo 2`() {
        val file = tmp.resolve("evidence").also { it.writeText("no es una carpeta") }

        val error = assertThrows(TestigoException::class.java) {
            FlowExecutor(MaestroCli(fakeMaestro())).run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), file, "com.empresa.app")
        }

        assertEquals(ExitCode.ENVIRONMENT, error.exitCode)
        assertTrue("No se pudo crear la carpeta de la evidencia" in error.message!! && "--out" in error.message!!, error.message)
    }

    /** No deja guardar lo de Maestro, como un disco que se llena: su carpeta ya es un archivo. */
    private class FullDisk : LogCollector {
        override fun start(dir: Path) = Unit

        override fun finish(dir: Path, redactor: Redactor) = LogOutcome(null, null, null).also { dir.resolve("maestro").writeText("") }
    }

    @Test
    fun `si no se puede guardar la evidencia, el flow conserva su resultado y la corrida se detiene con codigo 2`() {
        for (repeat in 1..2) {
            val progress = mutableListOf<String>()
            val result = FlowExecutor(
                MaestroCli(fakeMaestro()), logs = { FullDisk() }, rules = RedactRules.DEFAULT, progress = { progress += it },
            ).run(listOf(flow("ok.yaml", "abrir_app"), flow("dos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("e$repeat"), "com.empresa.app", repeat = repeat)

            val flow = result.flows.single()
            assertEquals(FlowStatus.PASSED, flow.status, "Maestro dijo que pasó: ${flow.reason}")
            assertTrue(flow.evidenceNote != null && "maestro)" in flow.evidenceNote, flow.evidenceNote)
            assertEquals("la evidencia de abrir_app no se pudo guardar: ${flow.evidenceNote}.", result.aborted)
            assertEquals(2 * repeat - 1, result.notRun, "el que ya corrió no cuenta, y con --repeat faltan todas las rondas")
            assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
            assertEquals(listOf("Maestro"), result.missing.map { it.what })
            assertTrue("  ✗ ${result.aborted}" in progress, progress.toString())
        }
    }

    @Test
    fun `si el disco no deja guardar los logs o la red, la corrida se detiene y un crash sigue siendo un fallo`() {
        val full = FileSystemException("logcat.txt", null, "No space left on device")
        val logs = object : LogCollector {
            override fun start(dir: Path) = Unit
            override fun finish(dir: Path, redactor: Redactor) = LogOutcome(null, null, crash = "a.b: boom", note = "no se guardó entero", unsaved = full)
        }
        val network = object : NetworkCollector {
            override fun start() = Unit
            override fun finish(dir: Path, redactor: Redactor): NetworkOutcome = throw full
        }
        fun run(name: String, logs: LogCollector?, network: NetworkCollector?) = FlowExecutor(MaestroCli(fakeMaestro()), logs = logs?.let { { _ -> it } }, network = network?.let { { _ -> it } })
            .run(listOf(flow("ok.yaml", null), flow("dos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve(name), "com.empresa.app")

        val crashed = run("logs", logs, null)
        assertEquals("crash de la app: a.b: boom", crashed.flows.single().reason)
        assertEquals("la evidencia de ok no se pudo guardar: no queda espacio en el disco (logcat.txt).", crashed.aborted)
        assertEquals(ExitCode.ENVIRONMENT, crashed.exitCode)
        assertEquals(listOf("Logs"), crashed.missing.map { it.what }, "lo de Maestro sí se guardó")

        val offline = run("red", null, network)
        assertEquals(FlowStatus.PASSED, offline.flows.single().status)
        assertEquals("no queda espacio en el disco", offline.flows.single().network!!.note)
        assertEquals(1, offline.notRun)
    }

    @Test
    fun `un fallo de Maestro conserva su motivo aunque no se pueda guardar la evidencia`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro()), logs = { FullDisk() })
            .run(listOf(flow("falla.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertTrue("Assertion is false" in result.flows.single().reason!!, result.flows.single().reason)
    }

    @Test
    fun `si un flow no se puede ni crear su carpeta, la corrida se detiene y conserva los anteriores`() {
        val guard = object : DeviceGuard {
            private var flows = 0

            override fun beforeFlow(): DeviceCheck {
                if (++flows == 2) tmp.resolve("evidence").listDirectoryEntries("2*").single().resolve("dos").writeText("")
                return DeviceCheck()
            }

            override fun restartedDuringFlow() = false
        }
        val result = FlowExecutor(MaestroCli(fakeMaestro()), guard = guard)
            .run(listOf(flow("uno.yaml", null), flow("dos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(listOf("uno"), result.flows.map { it.name })
        assertTrue(result.aborted!!.startsWith("dos no se pudo empezar: "), result.aborted)
        assertEquals(1, result.notRun)
    }

    @Test
    fun `algo que Maestro dejo escribiendo en su carpeta temporal no corta la corrida`() {
        val maestro = fakeMaestro()
        maestro.writeText(
            maestro.readText().replace(
                "name=\"${'$'}(basename",
                "( i=0; while [ ${'$'}i -lt 400 ]; do i=${'$'}((i+1)); mkdir -p \"${'$'}out\" && echo x >\"${'$'}out/${'$'}i\"; done ) >/dev/null 2>&1 &\nname=\"${'$'}(basename",
            ),
        )

        val result = FlowExecutor(MaestroCli(maestro)).run(List(3) { flow("f$it.yaml", null) }, "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(3, result.passed, "${result.aborted} ${result.flows.map { it.reason }}")
    }

    /** Corre y, cuando arranca el Maestro número [flows], hace lo que hace la JVM al recibir un Ctrl+C. Devuelve lo que se informó. */
    private fun interrupted(executor: FlowExecutor, script: Path, files: List<FlowFile>, flows: Int, repeat: Int = 1, seen: (RunResult) -> Unit = {}): List<RunResult> {
        val reported = CopyOnWriteArrayList<RunResult>()
        val calls = script.resolveSibling("calls.txt")
        val run = thread {
            Cleanup.watch()
            runCatching {
                executor.run(files, "emulator-5554", mapOf("PASSWORD" to "s3cret-99"), tmp.resolve("evidence"), "com.empresa.app", repeat = repeat, report = { seen(it); reported += it })
            }
        }
        try {
            while (!calls.exists() || calls.readLines().size < flows) Thread.sleep(10)
            // Lo que el flow alcanza a hacer antes de que lo corten.
            Thread.sleep(500)
            Cleanup.close()
        } finally {
            Cleanup.closing = false
            Cleanup.beforeClosing(null)
        }
        run.join(20_000)
        assertFalse(run.isAlive)
        return reported
    }

    @Test
    fun `al cortarse informa lo que ya corrio y guarda, sanitizado, lo que hay del flow en marcha`() {
        Cleanup.runAll()
        val script = fakeMaestro()
        val progress = CopyOnWriteArrayList<String>()
        val executor = FlowExecutor(MaestroCli(script), recorder = { FakeRecorder() }, rules = RedactRules.DEFAULT, progress = { progress += it })

        val result = interrupted(executor, script, listOf(flow("uno.yaml", null), flow("cuelga.yaml", null), flow("tres.yaml", null)), flows = 2).single()

        assertTrue(result.cancelled)
        assertEquals(ExitCode.CANCELLED, result.exitCode)
        assertEquals(listOf("uno"), result.flows.map { it.name }, "el que quedó a medias no cuenta como fallido")
        assertEquals(1, result.notRun, "solo tres quedó sin correr")
        assertTrue(result.aborted!!.startsWith("se cortó antes de terminar"), result.aborted)
        val cut = result.interrupted!!
        assertEquals("se quedó en el paso «Input text \${PASSWORD}»", cut.reason)
        assertEquals(listOf(cut.dir.resolve("video.mp4")), cut.videos)
        val log = cut.dir.resolve("maestro/cuelga/logs/maestro.log").readText()
        assertTrue("Input text ****" in log, log)
        assertEquals(2, result.unscanned, "los dos videos")
        assertTrue(progress.any { "guardo lo que hay de cuelga" in it }, progress.toString())
        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `con --repeat, al cortarse dice la ronda y cuenta las que faltaron`() {
        Cleanup.runAll()
        val script = fakeMaestro()
        val progress = CopyOnWriteArrayList<String>()

        val result = interrupted(FlowExecutor(MaestroCli(script), progress = { progress += it }), script, listOf(flow("ok.yaml", null), flow("cuelga.yaml", null)), flows = 2, repeat = 3).single()

        assertTrue(progress.any { "guardo lo que hay de cuelga/1 (" in it }, progress.toString())
        assertEquals("cuelga", result.interrupted!!.name)
        assertEquals(4, result.notRun, "6 en total: una corrió y otra quedó a medias")
    }

    @Test
    fun `si lo del flow cortado no se alcanza a sanitizar, no se guarda`() {
        Cleanup.runAll()
        val left = CopyOnWriteArrayList<Boolean>()
        for (redact in listOf(true, false)) {
            val script = fakeMaestro()
            script.resolveSibling("calls.txt").deleteIfExists()
            val slow = object : LogCollector {
                override fun start(dir: Path) = Unit

                override fun finish(dir: Path, redactor: Redactor): LogOutcome {
                    dir.resolve("logcat.txt").writeText("a medias")
                    Thread.sleep(2_000)
                    return LogOutcome(null, null, null)
                }
            }
            val executor = FlowExecutor(MaestroCli(script), logs = { slow }, rules = RedactRules.DEFAULT.takeIf { redact }, saveLimit = 500.milliseconds)

            val result = interrupted(executor, script, listOf(flow("cuelga.yaml", null)), flows = 1) { left += it.dir.resolve("cuelga/logcat.txt").exists() }.first()

            assertNull(result.interrupted)
            assertEquals(0, result.notRun, "sí corrió")
            assertTrue("No se alcanzó a guardar la evidencia de cuelga" in result.aborted!!, result.aborted)
        }
        assertEquals(false, left.first(), "con --redact, lo que no pasó por el leak scan no se queda")
        assertEquals(true, left.last(), "sin --redact queda lo que haya")
    }

    @Test
    fun `una violacion de la politica no se cuenta como un problema del dispositivo`() {
        val collector = object : LogCollector {
            override fun start(dir: Path) = throw TestigoException("Política local-only: maestro cloud está prohibido", ExitCode.POLICY)

            override fun finish(dir: Path, redactor: Redactor) = error("no se llega")
        }

        val error = assertThrows(TestigoException::class.java) {
            FlowExecutor(MaestroCli(fakeMaestro()), logs = { collector })
                .run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")
        }

        assertEquals(ExitCode.POLICY, error.exitCode)
    }

    @Test
    fun `sin el reporte de Maestro no hay flow en verde, aunque haya terminado con 0`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro()))
            .run(listOf(flow("sin_reporte.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals("Maestro terminó sin generar report.html", result.flows.single().reason)
        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
    }

    @Test
    fun `el codigo de salida dice primero lo mas grave`() {
        val clean = FlowExecutor(MaestroCli(fakeMaestro()))
            .run(listOf(flow("falla.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")
        val leaked = clean.copy(flows = clean.flows.map { it.copy(leaks = listOf(Leak(it.dir.resolve("logcat.txt"), 1, "jwt"))) })

        assertEquals(ExitCode.FLOW_FAILED, clean.exitCode)
        assertEquals(ExitCode.ENVIRONMENT, clean.copy(aborted = "adb no responde").exitCode)
        assertEquals(ExitCode.LEAK, leaked.copy(aborted = "adb no responde").exitCode, "la evidencia que ya quedó no es apta para compartir")
        assertEquals(ExitCode.CANCELLED, leaked.copy(aborted = "se cortó", cancelled = true).exitCode)
    }

    @Test
    fun `sin espacio para otro flow se detiene, con lo que ya corrio`() {
        val full = ArrayDeque(listOf(null, "Quedan 3 MB libres en el disco de la evidencia (/e). Libera espacio y vuelve a correr."))
        val result = FlowExecutor(MaestroCli(fakeMaestro()), space = { full.removeFirst() })
            .run(listOf(flow("ok.yaml", null), flow("dos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(listOf("ok"), result.flows.map { it.name })
        assertEquals(1, result.notRun)
        assertTrue(result.aborted!!.startsWith("Quedan 3 MB libres"), result.aborted)
        assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
    }

    @Test
    fun `al terminar bien informa una sola vez, y el cierre de la JVM ya no vuelve a hacerlo`() {
        Cleanup.runAll()
        val reported = mutableListOf<RunResult>()
        val result = FlowExecutor(MaestroCli(fakeMaestro()))
            .run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app", report = { reported += it })

        try {
            Cleanup.close()
        } finally {
            Cleanup.closing = false
        }

        assertEquals(listOf(result), reported)
        assertFalse(result.cancelled)
    }

    @Test
    fun `sin poder escribir junto al flow no hay video, pero el flow corre`() {
        val file = flow("ok.yaml", null)
        val folder = file.path.parent.toFile()
        folder.setWritable(false)
        try {
            val result = FlowExecutor(MaestroCli(fakeMaestro()), recorder = { FakeRecorder() })
                .run(listOf(file), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

            assertEquals(FlowStatus.PASSED, result.flows.single().status)
            assertTrue("no tienes permiso" in result.flows.single().videoNote!!, result.flows.single().videoNote)
        } finally {
            folder.setWritable(true)
        }
    }

    @Test
    fun `el driver se instala solo en el primer flow y Maestro corre con el entorno local-only`() {
        val script = fakeMaestro()
        FlowExecutor(MaestroCli(script)).run(
            flows = listOf(flow("uno.yaml", null), flow("dos.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        val calls = script.resolveSibling("calls.txt").readLines()
        assertEquals(2, calls.size)
        assertFalse(calls[0].contains("--no-reinstall-driver"), calls[0])
        assertTrue(calls[1].contains("--no-reinstall-driver"), calls[1])
        assertTrue(calls.all { "--device emulator-5554" in it && "--format HTML-DETAILED" in it }, calls.toString())
        assertTrue(calls.all { "--test-output-dir" in it }, "sin esto, takeScreenshot guardaría en ~/.maestro/tests: $calls")
        assertTrue(calls.all { "--debug-output" in it }, "sin esto, lo que escribe el flow quedaría en ~/.maestro/tests: $calls")
        assertTrue(calls.all { it.endsWith("MAESTRO_API_URL=http://127.0.0.1:9") }, calls.toString())
    }

    @Test
    fun `con repeat corre la lista en rondas, cada corrida en su carpeta, y distingue los intermitentes`() {
        val script = fakeMaestro()
        val progress = mutableListOf<String>()
        val executor = FlowExecutor(MaestroCli(script), now = { ZonedDateTime.of(2026, 10, 16, 14, 30, 12, 0, ZoneId.systemDefault()) }, progress = { progress += it })

        val result = executor.run(
            flows = listOf(flow("ok.yaml", "Abrir la app"), flow("intermitente.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
            repeat = 3,
        )

        assertEquals(listOf("Abrir_la_app", "intermitente", "Abrir_la_app", "intermitente", "Abrir_la_app", "intermitente"), result.flows.map { it.name })
        assertEquals(listOf(1, 1, 2, 2, 3, 3), result.flows.map { it.attempt })
        assertEquals(result.dir.resolve("intermitente/2"), result.flows[3].dir)
        assertTrue(result.dir.resolve("Abrir_la_app/3/report.html").exists())
        assertEquals(listOf("estable", "intermitente"), result.stability.map { it.label })
        assertEquals(listOf("intermitente"), result.flaky)
        assertEquals("intermitente #1", result.label(result.flows[1]))
        assertEquals("Abrir la app #2", result.label(result.flows[2]))
        assertTrue("▶ Abrir la app (1/6 · ronda 1 de 3)" in progress, progress.toString())
        assertEquals(5, result.passed)
        assertEquals(ExitCode.FLOW_FAILED, result.exitCode, "un intermitente es un fallo")
        assertTrue("▶ intermitente (4/6 · ronda 2 de 3)" in progress, progress.toString())

        val calls = script.resolveSibling("calls.txt").readLines()
        assertEquals(6, calls.size)
        assertFalse(calls[0].contains("--no-reinstall-driver"), "el driver se instala solo en la primera corrida")
        assertTrue(calls.drop(1).all { it.contains("--no-reinstall-driver") }, calls.toString())
    }

    private class FakeRecorder : Recorder {
        val calls = mutableListOf<String>()

        override fun start() {
            synchronized(calls) { calls += "start" }
        }

        override fun stop() {
            synchronized(calls) { calls += "stop" }
        }

        override fun pull(dir: Path): List<Path> {
            synchronized(calls) { calls += "pull" }
            return listOf(dir.resolve("video.mp4").also { it.writeText("mp4") })
        }
    }

    @Test
    fun `con video graba entre los hooks del flow, tambien si falla, y borra el wrapper`() {
        val recorders = mutableListOf<FakeRecorder>()
        val executor = FlowExecutor(MaestroCli(fakeMaestro()), recorder = { FakeRecorder().also { recorders += it } })

        val result = executor.run(
            flows = listOf(flow("ok.yaml", "abrir_app"), flow("falla.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        assertEquals(listOf(FlowStatus.PASSED, FlowStatus.FAILED), result.flows.map { it.status })
        result.flows.forEach { flow ->
            assertEquals(listOf(flow.dir.resolve("video.mp4")), flow.videos, flow.name)
            assertEquals(null, flow.videoNote, flow.name)
        }
        recorders.forEach { recorder ->
            assertEquals("start", recorder.calls.first())
            assertTrue("stop" in recorder.calls && recorder.calls.last() == "pull", recorder.calls.toString())
        }
        assertEquals(emptyList<String>(), tmp.resolve("flows").listDirectoryEntries(".testigo-video-*").map { it.fileName.toString() })
    }

    @Test
    fun `al grabar, el reporte dice el nombre del flow y no el de la copia`() {
        val flow = flow("ok.yaml", "abrir_app")
        val script = tmp.resolve("bin/maestro").also { it.parent.createDirectories() }
        script.writeText(
            """
            #!/bin/sh
            while [ "${'$'}#" -gt 0 ]; do case "${'$'}1" in --output) report="${'$'}2"; shift 2;; *) flow="${'$'}1"; shift;; esac; done
            echo "File Name: ${'$'}(basename "${'$'}flow" .yaml)<br>${'$'}(basename "${'$'}flow")<br>" > "${'$'}report"
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val result = FlowExecutor(MaestroCli(script), recorder = { FakeRecorder() })
            .run(listOf(flow), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertTrue("File Name: ok<br>ok.yaml<br>" in result.flows.single().dir.resolve("report.html").readText())
    }

    @Test
    fun `si Maestro falla antes de empezar el flow, la evidencia trae el registro de la sesion enmascarado`() {
        val script = tmp.resolve("bin").createDirectories().resolve("maestro")
        script.writeText(
            """
            #!/bin/sh
            while [ "${'$'}#" -gt 0 ]; do case "${'$'}1" in --debug-output) session="${'$'}2"; shift 2;; *) shift;; esac; done
            mkdir -p "${'$'}session/.maestro/tests/2026-12-29_101500"
            echo "Device server died: Secreto123" > "${'$'}session/.maestro/tests/2026-12-29_101500/maestro.log"
            exit 1
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val result = FlowExecutor(MaestroCli(script), rules = RedactRules.DEFAULT)
            .run(listOf(flow("ok.yaml", null)), "emulator-5554", mapOf("PASSWORD" to "Secreto123"), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals("Device server died: ****\n", result.flows.single().dir.resolve("maestro/maestro.log").readText())
    }

    @Test
    fun `si Maestro termina bien sin ejecutar los comandos del flow, el flow falla y dice por que`() {
        fakeMaestro()
        tmp.resolve("bin/commands-pasos.json").writeText(CommandsFixture.JSON.lineSequence().filterNot { "\"depth\":1" in it || Regex("sequenceNumber\":[2-9]") in it }.joinToString("\n").replace("}},\n]", "}}\n]"))

        val result = FlowExecutor(MaestroCli(tmp.resolve("bin/maestro")))
            .run(listOf(flow("pasos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
        assertTrue("no ejecutó los comandos del flow" in result.flows.single().reason.orEmpty(), result.flows.single().reason)
    }

    private class CrashingLogs : LogCollector {
        override fun start(dir: Path) = Unit

        override fun finish(dir: Path, redactor: Redactor): LogOutcome {
            val crash = dir.resolve("crash.txt").also { it.writeText("FATAL EXCEPTION") }
            return LogOutcome(logcat = null, crashFile = crash, crash = "java.lang.IllegalStateException: boom")
        }
    }

    @Test
    fun `un crash de la app hace fallar el flow aunque Maestro haya pasado`() {
        val executor = FlowExecutor(MaestroCli(fakeMaestro()), logs = { CrashingLogs() })

        val result = executor.run(listOf(flow("ok.yaml", "abrir_app")), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        val flow = result.flows.single()
        assertEquals(FlowStatus.FAILED, flow.status)
        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
        assertEquals("crash de la app: java.lang.IllegalStateException: boom", flow.reason)
        assertEquals(flow.dir.resolve("crash.txt"), flow.crashFile)
    }

    /** Logs de un flow que terminó con [outcome]. */
    private class FixedLogs(private val outcome: LogOutcome) : LogCollector {
        override fun start(dir: Path) = Unit

        override fun finish(dir: Path, redactor: Redactor) = outcome
    }

    private fun runWith(logs: LogOutcome, file: String = "falla.yaml", guard: DeviceGuard? = null): FlowResult =
        FlowExecutor(MaestroCli(fakeMaestro()), logs = { FixedLogs(logs) }, guard = guard)
            .run(listOf(flow(file, null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app").flows.single()

    @Test
    fun `un ANR hace fallar el flow aunque Maestro haya pasado`() {
        val flow = runWith(LogOutcome(null, null, null, anr = "Input dispatching timed out", anrFile = tmp.resolve("anr.txt")), file = "ok.yaml")

        assertEquals(FlowStatus.FAILED, flow.status)
        assertEquals("la app dejó de responder (ANR): Input dispatching timed out", flow.reason)
        assertEquals(tmp.resolve("anr.txt"), flow.anrFile)
    }

    @Test
    fun `una app que se cierra sin crash explica el fallo, pero no hace fallar un flow que paso`() {
        val closed = LogOutcome(null, null, null, exit = "la app se cerró sola")

        assertEquals("la app se cerró sola", runWith(closed).reason!!.lines().first())
        assertNull(runWith(closed, file = "ok.yaml").reason, "puede ser lo que el flow prueba")
        assertFalse(runWith(closed.copy(crash = "java.lang.Error: x")).reason!!.contains("se cerró sola"))
    }

    @Test
    fun `si adb pierde el dispositivo a mitad, el fallo no se toma como de la app`() {
        val cut = LogOutcome(null, null, null, note = "adb perdió la conexión", disconnected = true)

        val failed = runWith(cut)
        assertEquals("adb perdió la conexión con el dispositivo durante este flow", failed.deviceNote)
        assertTrue(failed.reason!!.lines().first().contains("no lo tomes como un defecto de la app"), failed.reason)

        assertNull(runWith(cut, file = "ok.yaml").deviceNote, "si pasó, no hay nada que explicar")
        assertNull(runWith(cut.copy(crash = "java.lang.Error: x")).deviceNote, "un crash ya explica el fallo, y es de la app")
    }

    @Test
    fun `si la pantalla quedo apagada, el fallo lo dice, y si el flow paso no`() {
        val clean = LogOutcome(null, null, null)
        fun off() = FakeGuard(listOf(DeviceCheck()), off = true)

        val failed = runWith(clean, guard = off())
        assertEquals("la pantalla estaba apagada al terminar este flow", failed.deviceNote)
        assertTrue(failed.reason!!.startsWith("la pantalla estaba apagada"), failed.reason)
        assertNull(runWith(clean, file = "ok.yaml", guard = off()).deviceNote)
    }

    @Test
    fun `sin sanitizar la evidencia queda tal cual y no hay leak scan`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro()))
            .run(listOf(flow("con_jwt.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("e0"), "com.empresa.app")

        assertEquals(ExitCode.OK, result.exitCode)
        assertEquals(EvidenceStatus.SIN_SANITIZAR, result.evidenceStatus)
        assertTrue(result.flows.single().dir.resolve("maestro/console.txt").readText().contains("Respuesta: $JWT"))
        // Byte a byte: lo que no es UTF-8 no se cambia por un signo de reemplazo.
        val bytes = result.flows.single().dir.resolve("maestro/bytes.txt").readBytes()
        assertEquals(listOf<Byte>(97, -1, -2, 98), bytes.toList())
    }

    @Test
    fun `un JWT en la evidencia queda enmascarado y, sin el preset base, la corrida termina con codigo 4`() {
        val flows = listOf(flow("con_jwt.yaml", null))

        val masked = FlowExecutor(MaestroCli(fakeMaestro()), rules = RedactRules.DEFAULT)
            .run(flows, "emulator-5554", emptyMap(), tmp.resolve("e1"), "com.empresa.app")

        val flow = masked.flows.single()
        assertEquals(ExitCode.OK, masked.exitCode)
        assertEquals(EvidenceStatus.OK, masked.evidenceStatus)
        assertTrue(flow.dir.resolve("maestro/console.txt").readText().contains("Respuesta: ***"))
        assertEquals("{\"session\":\"***\"}\n", flow.dir.resolve("maestro/con_jwt/commands.json").readText())

        val withoutBase = FlowExecutor(MaestroCli(fakeMaestro()), rules = RedactRules.of(RedactConfig(presets = listOf(RedactPreset.PII))))
            .run(flows, "emulator-5554", emptyMap(), tmp.resolve("e2"), "com.empresa.app")

        assertEquals(ExitCode.LEAK, withoutBase.exitCode)
        assertEquals(EvidenceStatus.NO_APTA, withoutBase.evidenceStatus)
        assertEquals(
            listOf(Leak(Path.of("maestro/con_jwt/commands.json"), 1, "jwt"), Leak(Path.of("maestro/console.txt"), 1, "jwt")),
            withoutBase.leaks,
        )
    }

    @Test
    fun `un dato posible de la evidencia llega al resultado sin cambiar el codigo de salida`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro()), rules = RedactRules.DEFAULT)
            .run(listOf(flow("clave Secreta1.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(listOf(Leak(Path.of("maestro/console.txt"), 1, "posible clave clave")), result.flows.single().possibleLeaks)
        assertEquals(ExitCode.OK, result.exitCode)
    }

    @Test
    fun `con keep-raw los crudos de Maestro quedan en raw y el leak scan no los cuenta`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro()), rules = RedactRules.DEFAULT, keepRaw = true)
            .run(listOf(flow("con_jwt.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        val dir = result.flows.single().dir
        assertTrue(dir.resolve("raw/maestro/console.txt").readText().contains("eyJ"))
        assertTrue(dir.resolve("raw/maestro/report.html").exists())
        assertEquals(ExitCode.OK, result.exitCode)
        assertTrue(result.keepRaw)
    }

    @Test
    fun `lee la version instalada`() {
        assertEquals("2.11.0", MaestroCli(fakeMaestro()).version())
    }

    @Test
    fun `un Maestro que no arranca dice por que, y no es lo mismo que uno que tarda`() {
        fun problem(script: String, timeout: Duration = 1.minutes): TestigoException {
            val maestro = tmp.resolve("roto/maestro").also { it.parent.createDirectories(); it.writeText("#!/bin/sh\n$script\n"); it.toFile().setExecutable(true) }
            assertNull(MaestroCli(maestro).version(timeout))
            return assertThrows<TestigoException> { MaestroCli(maestro).checkedVersion(timeout) }
        }

        val java = problem("echo 'Picked up JAVA_TOOL_OPTIONS: -Dx=1.2.3'; echo; echo 'ERROR: JAVA_HOME is set to an invalid directory: /x'; echo 'Please set it.'; exit 1")
        assertEquals("terminó con código 1: ERROR: JAVA_HOME is set to an invalid directory: /x", java.message)
        assertTrue(java is MaestroNotStarting)
        assertEquals("terminó con código 3, sin decir por qué", problem("exit 3").message)

        val slow = problem("exec sleep 30", timeout = 300.milliseconds)
        assertTrue(slow !is MaestroNotStarting && "no respondió" in slow.message.orEmpty(), slow.message)

        val notExecutable = tmp.resolve("sin-permiso/maestro").also { it.parent.createDirectories(); it.writeText("#!/bin/sh\n") }
        assertTrue(assertThrows<TestigoException> { MaestroCli(notExecutable).checkedVersion() } is MaestroNotStarting)
        assertNull(MaestroCli(notExecutable).version())
    }

    @Test
    fun `busca maestro en el PATH y luego en el directorio del instalador`() {
        val script = fakeMaestro()
        val home = tmp.resolve("home")
        val installed = home.resolve(".maestro/bin").createDirectories().resolve("maestro")
        installed.writeText("#!/bin/sh\n")

        assertEquals(script, MaestroCli.locate(mapOf("PATH" to script.parent.toString()), home, "Mac OS X").executable)
        assertEquals(installed, MaestroCli.locate(mapOf("PATH" to "/no/existe"), home, "Mac OS X").executable)
        assertThrows(TestigoException::class.java) { MaestroCli.locate(mapOf("PATH" to "/no/existe"), tmp.resolve("otro"), "Linux") }
    }

    @Test
    fun `nombres de carpeta unicos y sin caracteres raros`() {
        val flows = listOf(flow("a.yaml", "Actualizar datos"), flow("b.yaml", "Actualizar datos"), flow("perfil.yaml", null))

        assertEquals(listOf("Actualizar_datos", "Actualizar_datos-2", "perfil"), FlowExecutor.uniqueNames(flows))
        val long = "a".repeat(300)
        assertEquals(listOf("a".repeat(80), "a".repeat(80) + "-2"), FlowExecutor.uniqueNames(listOf(flow("c.yaml", long), flow("d.yaml", long + "b"))))
    }

    @Test
    fun `la carpeta pierde las tildes, no las letras`() {
        val flows = listOf(flow("a.yaml", "Iniciar sesión"), flow("b.yaml", "Año nuevo: ¿qué pasó?"), flow("c.yaml", "登录"))

        assertEquals(listOf("Iniciar_sesion", "Ano_nuevo_que_paso", "flow"), FlowExecutor.uniqueNames(flows))
    }

    @Test
    fun `cada flow se muestra con su name tal cual, salvo que se repita`() {
        val flows = listOf(flow("a.yaml", "Iniciar sesión"), flow("b.yaml", "Pagar"), flow("c.yaml", "Pagar"), flow("mi perfil.yaml", null), flow("d.yaml", " dos\n líneas "))

        assertEquals(listOf("Iniciar sesión", "Pagar", "Pagar-2", "mi perfil", "dos líneas"), FlowExecutor.titles(flows, FlowExecutor.uniqueNames(flows)))
    }

    @Test
    fun `si algo cerro a Maestro, el motivo es ese y no un paso que nombra un error`() {
        val console = "Running on emulator-5554\n\nAssert that \"Error de red\" is visible... COMPLETED\nTap on \"Entrar\"... RUNNING\n"

        assertEquals(
            "algo cerró a Maestro antes de que terminara el flow (código 137, quizá porque a esta máquina se le acabó la memoria); se quedó en el paso «Tap on Entrar»",
            FlowExecutor.maestroFailure(137, console, "se quedó en el paso «Tap on Entrar»"),
        )
        assertEquals("algo cerró a Maestro antes de que terminara el flow (código 143)", FlowExecutor.maestroFailure(143, console, null))
        assertEquals(
            "Maestro terminó con código 1. Lo último que mostró:\nRunning on emulator-5554\nAssert that \"Error de red\" is visible... COMPLETED\nTap on \"Entrar\"... RUNNING",
            FlowExecutor.maestroFailure(1, console, null),
        )
        assertEquals("Maestro terminó con código 1, sin decir por qué", FlowExecutor.maestroFailure(1, "\n", null))
        assertEquals("[Failed] entrar (2s) (Error)", FlowExecutor.maestroFailure(1, console + "[Failed] entrar (2s) (Error)", null))
    }

    @Test
    fun `resume el motivo del fallo desde la consola`() {
        val console = """
            Running on emulator-5554
            ║  ✅ Launch app "com.empresa.app"
            [Failed] registro (5s) (Element not found: Text matching regex: Crear cuenta)

            1/1 Flow Failed
            ==== Debug output (logs & screenshots) ====
            /Users/qa/.maestro/tests/2026-10-16_143012
        """.trimIndent()

        assertEquals("[Failed] registro (5s) (Element not found: Text matching regex: Crear cuenta)", FlowExecutor.lastLines(console))
        assertEquals("12.3 s", FlowExecutor.format(kotlin.time.Duration.parse("12.34s")))
        assertEquals("1 min 12 s", FlowExecutor.format(kotlin.time.Duration.parse("72s")))
    }

    @Test
    fun `un flow colgado se corta por el tiempo maximo y el siguiente reinstala el driver`() {
        val script = fakeMaestro()
        val progress = mutableListOf<String>()
        val executor = FlowExecutor(MaestroCli(script), timeout = 1.seconds, progress = { progress += it })

        val result = executor.run(
            flows = listOf(flow("uno.yaml", null), flow("cuelga.yaml", null), flow("tres.yaml", null)),
            device = "emulator-5554",
            env = mapOf("PASSWORD" to "s3cret-99"),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        assertEquals(listOf(FlowStatus.PASSED, FlowStatus.FAILED, FlowStatus.PASSED), result.flows.map { it.status })
        val hung = result.flows[1]
        assertTrue(hung.timedOut)
        assertTrue(hung.reason!!.contains("superó el tiempo máximo") && hung.reason.contains("--flow-timeout"), hung.reason)
        assertTrue("se quedó en el paso «Input text \${PASSWORD}»" in hung.reason, hung.reason)
        assertTrue(progress.any { "cortado por el tiempo máximo" in it }, progress.toString())
        val calls = script.resolveSibling("calls.txt").readLines()
        assertTrue(calls[1].contains("--no-reinstall-driver"), "tras un flow que pasó se reutiliza el driver")
        assertFalse(calls[2].contains("--no-reinstall-driver"), "tras un timeout el driver puede estar a medias: se reinstala")
    }

    @Test
    fun `un flow cortado por el tiempo maximo deja una captura de la pantalla, tomada antes de cerrar Maestro`() {
        val alive = mutableListOf<Boolean>()
        val executor = FlowExecutor(
            MaestroCli(fakeMaestro()),
            timeout = 1.seconds,
            screenshot = { target ->
                alive += ProcessHandle.current().descendants().anyMatch { "cuelga.yaml" in it.info().arguments().orElse(emptyArray()).joinToString(" ") }
                target.writeText("PNG")
                true
            },
        )

        val result = executor.run(listOf(flow("uno.yaml", null), flow("cuelga.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertNull(result.flows[0].screenshot, "solo si se agotó el tiempo")
        assertEquals(result.flows[1].dir.resolve("timeout.png"), result.flows[1].screenshot)
        assertEquals("PNG", result.flows[1].screenshot!!.readText())
        assertEquals(listOf(true), alive, "después de cerrar Maestro la pantalla puede ser otra")
    }

    @Test
    fun `si la captura falla, el flow se corta igual y lo dice`() {
        val progress = mutableListOf<String>()
        fun run(screenshot: (Path) -> Boolean, root: String) = FlowExecutor(MaestroCli(fakeMaestro()), timeout = 1.seconds, screenshot = screenshot, progress = { progress += it })
            .run(listOf(flow("cuelga.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve(root), "com.empresa.app").flows.single()

        val broken = run({ throw TestigoException("adb no contesta") }, "e1")
        val empty = run({ it.writeText("a medias"); false }, "e2")

        listOf(broken, empty).forEach { flow ->
            assertTrue(flow.timedOut)
            assertNull(flow.screenshot)
            assertFalse(flow.dir.resolve("timeout.png").exists())
        }
        assertEquals(2, progress.count { "no se pudo tomar la captura de la pantalla" in it }, progress.toString())
    }

    /** Un guardián con respuestas fijas, una por flow. */
    private class FakeGuard(private val checks: List<DeviceCheck>, private val restartedDuring: List<Boolean> = emptyList(), private val off: Boolean = false) : DeviceGuard {
        private var before = 0
        private var during = 0

        override fun beforeFlow(): DeviceCheck = checks[before++]

        override fun restartedDuringFlow(): Boolean = restartedDuring.getOrElse(during++) { false }

        override fun screenOff(): Boolean = off
    }

    @Test
    fun `si el dispositivo deja de estar listo la corrida se detiene con codigo 2 y dice cuantas no corrieron`() {
        val progress = mutableListOf<String>()
        val guard = FakeGuard(listOf(DeviceCheck(), DeviceCheck(problem = "emulator-5554 no estuvo listo en 3m: Android todavía está arrancando.")))
        val executor = FlowExecutor(MaestroCli(fakeMaestro()), guard = guard, progress = { progress += it })

        val result = executor.run(
            flows = listOf(flow("uno.yaml", null), flow("dos.yaml", null), flow("tres.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        assertEquals(listOf("uno"), result.flows.map { it.name })
        assertTrue(result.aborted!!.contains("no estuvo listo"), result.aborted)
        assertEquals(2, result.notRun)
        assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
        assertTrue(progress.any { it.startsWith("  ✗ emulator-5554 no estuvo listo") }, progress.toString())
        assertFalse(result.dir.resolve("dos").exists(), "un flow que no corrió no deja carpeta")
    }

    @Test
    fun `un reinicio del dispositivo queda anotado, reinstala el driver y no se toma como un defecto de la app`() {
        val script = fakeMaestro()
        val guard = FakeGuard(
            checks = listOf(DeviceCheck(), DeviceCheck(restarted = true), DeviceCheck()),
            restartedDuring = listOf(false, false, true),
        )
        val executor = FlowExecutor(MaestroCli(script), guard = guard)

        val result = executor.run(
            flows = listOf(flow("uno.yaml", null), flow("dos.yaml", null), flow("falla.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        assertNull(result.flows[0].deviceNote)
        assertEquals(FlowStatus.PASSED, result.flows[1].status)
        assertEquals("el dispositivo se reinició antes de este flow", result.flows[1].deviceNote, "pasó, pero queda anotado")
        val failed = result.flows[2]
        assertTrue(failed.deviceNote!!.contains("durante este flow"), failed.deviceNote)
        assertTrue(failed.reason!!.lines().first().contains("no lo tomes como un defecto de la app"), failed.reason)
        val calls = script.resolveSibling("calls.txt").readLines()
        assertFalse(calls[1].contains("--no-reinstall-driver"), "tras un reinicio se reinstala el driver")
        assertFalse(calls[2].contains("--no-reinstall-driver"), "y también tras un flow que lo anotó")
        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
    }

    @Test
    fun `con red y pasos de Maestro deja network-steps con cada llamada bajo su paso`() {
        val script = fakeMaestro()
        script.resolveSibling("commands-pasos.json").writeText(CommandsFixture.JSON)
        val calls = listOf(
            NetworkCall(1, "GET", "/config", 200, 80, requestMs = 1_600, failed = false),
            NetworkCall(2, "POST", "/auth/login", 200, 432, requestMs = 3_600, failed = false),
        )
        val network = object : NetworkCollector {
            override fun start() = Unit

            override fun finish(dir: Path, redactor: Redactor) = NetworkOutcome(calls = calls, clock = ClockOffset(100, 40))
        }
        val executor = FlowExecutor(MaestroCli(script), network = { network }, rules = RedactRules.DEFAULT)

        val result = executor.run(listOf(flow("pasos.yaml", null)), "emulator-5554", mapOf("PASSWORD" to "Secreto123"), tmp.resolve("evidence"), "com.empresa.app")

        val steps = result.flows.single().network!!.steps!!
        assertEquals(result.dir.resolve("pasos/network-steps.txt"), steps)
        val text = steps.readText()
        assertTrue("paso 2 · launchApp · +0.0 s · 2.0 s · 1 llamada\n  #1 GET /config" in text.replace("\n    #1", "\n  #1"), text)
        assertTrue("    #2 POST /auth/login → 200 · 432 ms · +100 ms" in text, text)
        assertFalse(text.contains("Secreto123"), text)
    }

    @Test
    fun `sin commands json de Maestro 2 o sin llamadas no hay network-steps`() {
        val script = fakeMaestro()
        val withCalls = object : NetworkCollector {
            override fun start() = Unit

            override fun finish(dir: Path, redactor: Redactor) =
                NetworkOutcome(calls = listOf(NetworkCall(1, "GET", "/a", 200, 5, requestMs = 10, failed = false)))
        }
        val noCalls = object : NetworkCollector {
            override fun start() = Unit

            override fun finish(dir: Path, redactor: Redactor) = NetworkOutcome()
        }

        val first = FlowExecutor(MaestroCli(script), network = { withCalls }).run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("e1"), "com.empresa.app")
        val second = FlowExecutor(MaestroCli(script), network = { noCalls }).run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("e2"), "com.empresa.app")

        assertNull(first.flows.single().network!!.steps, "el commands.json de la prueba es {}")
        assertNull(second.flows.single().network!!.steps)
    }

    @Test
    fun `las capturas de takeScreenshot llegan a la evidencia del flow, con su subcarpeta y sin tocar ~ maestro`() {
        val result = FlowExecutor(MaestroCli(fakeMaestro())).run(
            flows = listOf(flow("captura.yaml", null)),
            device = "emulator-5554",
            env = emptyMap(),
            evidenceRoot = tmp.resolve("evidence"),
            appId = "com.empresa.app",
        )

        val shot = result.flows.single().dir.resolve("maestro/captura/takeScreenshot/antes/paso1.png")
        assertTrue(shot.exists(), "la captura queda en <flow>/maestro/<flow>/takeScreenshot/: ${result.flows.single().dir.toFile().walk().toList()}")
        assertEquals("PNG", shot.readText(), "los binarios se copian tal cual")
    }

    companion object {
        /** Un JWT de prueba (header, payload y firma inventados). */
        private const val JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJxYS11c2VyIn0.c2lnbmF0dXJhLWZhbHNh"
    }

    /** Falla como adb cuando el dispositivo se desconecta: sin respuesta en su tiempo máximo. */
    private class DisconnectedLogs(private val onStart: Boolean = false) : LogCollector {
        var aborted = 0

        override fun start(dir: Path) {
            if (onStart) throw TestigoException("adb logcat no terminó en 30s.")
        }

        override fun finish(dir: Path, redactor: Redactor): LogOutcome = throw TestigoException("adb logcat no terminó en 30s.")

        override fun abort() {
            aborted++
        }
    }

    private class DisconnectedRecorder : Recorder {
        override fun start() = Unit

        override fun stop() = throw TestigoException("adb shell no terminó en 15s.")

        override fun pull(dir: Path): List<Path> = emptyList()
    }

    @Test
    fun `si adb deja de responder al cerrar un flow, sus resultados y los de los anteriores no se pierden`() {
        val logs = DisconnectedLogs()
        val notes = mutableListOf<String>()
        val network = object : NetworkCollector {
            override fun start() = Unit

            override fun finish(dir: Path, redactor: Redactor): NetworkOutcome = throw TestigoException("adb pull no terminó en 5m.")
        }
        val result = FlowExecutor(
            MaestroCli(fakeMaestro()),
            recorder = { DisconnectedRecorder() },
            logs = { logs },
            network = { network },
            progress = { notes += it },
        ).run(listOf(flow("ok.yaml", "abrir_app"), flow("falla.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(listOf(FlowStatus.PASSED, FlowStatus.FAILED), result.flows.map { it.status })
        assertNull(result.aborted)
        assertEquals(2, logs.aborted, "el dispositivo queda como estaba, si se puede")
        assertTrue(result.flows[0].videoNote!!.contains("adb shell no terminó"), result.flows[0].videoNote)
        assertTrue(result.flows[0].network!!.note!!.contains("adb pull no terminó"), result.flows[0].network!!.note)
        assertTrue(notes.any { "logcat" in it && "no terminó en 30s" in it }, notes.toString())
        assertTrue(result.flows[0].report!!.exists(), "lo de Maestro sí queda")
    }

    @Test
    fun `si un flow no se puede ni empezar, la corrida se detiene con codigo 2 y conserva lo ya corrido`() {
        var calls = 0
        val result = FlowExecutor(
            MaestroCli(fakeMaestro()),
            logs = { if (++calls == 1) CrashingLogs() else DisconnectedLogs(onStart = true) },
        ).run(
            listOf(flow("ok.yaml", "abrir_app"), flow("otro.yaml", null), flow("tercero.yaml", null)),
            "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app",
        )

        assertEquals(1, result.flows.size)
        assertEquals(2, result.notRun)
        assertTrue(result.aborted!!.contains("adb logcat no terminó en 30s"), result.aborted)
        assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
    }

    @Test
    fun `dos flows nunca comparten carpeta, aunque el disco no distinga mayusculas o un nombre ya traiga el sufijo`() {
        fun names(vararg names: String) = FlowExecutor.uniqueNames(names.map { FlowFile(Path.of("$it.yaml"), FlowHeader(name = it)) })

        assertEquals(listOf("Login", "login-2"), names("Login", "login"))
        assertEquals(listOf("a", "a-2", "a-2-2"), names("a", "a", "a-2"))
        assertEquals(listOf("a-2", "a", "a-3"), names("a-2", "a", "a"))
        assertEquals(listOf("a", "a-2", "a-3"), names("a", "a", "a"))
        assertEquals(listOf("flow", "summary.md-2", ".gitignore-2"), names("..", "summary.md", ".gitignore"), "ni salen de la carpeta de la corrida ni pisan sus archivos")
    }

    @Test
    fun `con keep-raw tambien hay network-steps`() {
        val maestro = fakeMaestro()
        tmp.resolve("bin/commands-pasos.json").writeText(CommandsFixture.JSON)
        val network = object : NetworkCollector {
            override fun start() = Unit

            override fun finish(dir: Path, redactor: Redactor) = NetworkOutcome(calls = listOf(NetworkCall(1, "GET", "/config", 200, 80, requestMs = 1_600, failed = false)), clock = ClockOffset(0, 0))
        }
        val result = FlowExecutor(MaestroCli(maestro), network = { network }, keepRaw = true)
            .run(listOf(flow("pasos.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        val dir = result.flows.single().dir
        assertTrue(dir.resolve("network-steps.txt").exists(), dir.listDirectoryEntries().toString())
        assertTrue(dir.resolve("raw/maestro").exists())
    }

    @Test
    fun `anota lo que habria que limpiar antes de abrir Maestro, y al cortarse lo conserva si el video quedo en el dispositivo`() {
        Cleanup.runAll()
        for (leftover in listOf(true, false)) {
            val state = tmp.resolve("estado-$leftover")
            val events = mutableListOf<String>()
            fun records() = if (state.exists()) state.listDirectoryEntries("*/*.maestro").ifEmpty { state.listDirectoryEntries().flatMap { it.listDirectoryEntries() } } else emptyList()
            val recorder = object : Recorder by FakeRecorder() {
                override val remote = "/sdcard/testigo-video-1a2b3c4d"
                override val leftover = leftover
                override fun start() {
                    events += "maestro " + records().single().readText().lines().map { it.substringBefore('=') }.filter { it in setOf("maestro", "wrapper", "video") }
                    // Lo que corre el cierre de la JVM.
                    Cleanup.runAll()
                    events += "quedan ${records().size}"
                }
            }
            val logs = object : LogCollector {
                override fun start(dir: Path) { events += "logs " + records().single().readText().lines().map { it.substringBefore('=') }.filter { it in setOf("maestro", "wrapper", "video") } }
                override fun finish(dir: Path, redactor: Redactor) = LogOutcome(null, null, null)
            }

            val executor = FlowExecutor(
                MaestroCli(fakeMaestro()), recorder = { recorder }, logs = { logs }, stale = StaleMaestro.of(state, "emulator-5554", home = tmp),
                staleLogs = { events += "capturas viejas"; emptyList() },
            )
            // Con la carpeta temporal ya borrada no puede terminar; testigo tampoco llega: se está cerrando.
            val _ = runCatching { executor.run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app") }

            assertEquals(listOf("capturas viejas", "logs [video, wrapper]", "maestro [maestro, video, wrapper]", "quedan ${if (leftover) 1 else 0}"), events)
        }
    }

    @Test
    fun `si al terminar el flow el video no se pudo borrar del dispositivo, la anotacion se queda`() {
        for (leftover in listOf(true, false)) {
            val state = tmp.resolve("estado-$leftover")
            val recorder = object : Recorder by FakeRecorder() {
                override val leftover = leftover
            }
            val executor = FlowExecutor(MaestroCli(fakeMaestro()), recorder = { recorder }, stale = StaleMaestro.of(state, "emulator-5554", home = tmp))

            val result = executor.run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

            assertEquals(ExitCode.OK, result.exitCode)
            assertEquals(if (leftover) 1 else 0, state.listDirectoryEntries().sumOf { it.listDirectoryEntries().size })
        }
    }

    @Test
    fun `si Maestro no se puede abrir, la anotacion se queda solo si el video quedo en el dispositivo`() {
        for (leftover in listOf(true, false)) {
            val state = tmp.resolve("estado-$leftover")
            val recorder = object : Recorder by FakeRecorder() {
                override val leftover = leftover
            }
            val executor = FlowExecutor(MaestroCli(tmp.resolve("no-existe")), recorder = { recorder }, stale = StaleMaestro.of(state, "emulator-5554", home = tmp))

            val result = executor.run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

            assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
            assertEquals(1, result.notRun)
            assertEquals(if (leftover) 1 else 0, state.listDirectoryEntries().sumOf { it.listDirectoryEntries().size })
        }
    }

    @Test
    fun `dos corridas que empiezan en el mismo segundo no comparten carpeta`() {
        val executor = FlowExecutor(MaestroCli(fakeMaestro()), now = { ZonedDateTime.of(2026, 10, 16, 14, 30, 12, 0, ZoneId.systemDefault()) })
        val dirs = List(2) { executor.run(listOf(flow("ok.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app").dir.fileName.toString() }

        assertEquals(listOf("20261016-143012", "20261016-143012-2"), dirs)
    }

    @Test
    fun `si a Maestro hubo que matarlo, espera a que suelte el dispositivo antes del flow siguiente`() {
        val maestro = fakeMaestro()
        maestro.writeText(maestro.readText().replaceFirst("#!/bin/sh\n", "#!/bin/sh\ntrap '' TERM\n"))
        val notes = mutableListOf<String>()
        val result = FlowExecutor(
            MaestroCli(maestro, closeGrace = 200.milliseconds), timeout = 2.seconds, sessionTtl = 700.milliseconds, progress = { notes += it },
        ).run(listOf(flow("cuelga.yaml", null), flow("ok.yaml", null), flow("fin.yaml", null)), "emulator-5554", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertEquals(listOf(FlowStatus.FAILED, FlowStatus.PASSED, FlowStatus.PASSED), result.flows.map { it.status })
        assertEquals(1, notes.count { "espero 0.7 s" in it }, notes.toString())
        assertTrue(result.duration >= 2_700.milliseconds, "${result.duration}")
    }
}
