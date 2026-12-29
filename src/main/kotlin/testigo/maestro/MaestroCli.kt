package testigo.maestro

import testigo.TestigoException
import testigo.policy.MaestroProcess
import testigo.process.Cleanup
import testigo.util.userHome
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Una invocación de `maestro test` para un solo flow. */
data class MaestroTest(
    val flow: Path,
    val device: String,
    val env: Map<String, String>,
    /** Reporte HTML detallado del flow. */
    val report: Path,
    /** `--test-output-dir`: logs, comandos y screenshots de Maestro. */
    val outputDir: Path,
    /**
     * `--debug-output`: el registro de la sesión, con lo que el flow escribe en la app, también las contraseñas. Sin esto,
     * Maestro lo deja en `~/.maestro/tests`, fuera de la evidencia y sin enmascarar.
     */
    val sessionDir: Path,
    /** Salida de consola de Maestro. */
    val console: Path,
    /**
     * true en el primer flow de la corrida: Maestro instala su driver y lo quita al cerrarse. Con false lo instala si falta y lo
     * deja, así que se reutiliza desde el tercero.
     */
    val reinstallDriver: Boolean,
    val timeout: Duration,
) {
    override fun toString(): String = "MaestroTest(flow=$flow, device=$device, envKeys=${env.keys})"
}

/** [forced]: no se cerró cuando se le pidió y hubo que matarlo. Ver [MaestroCli.SESSION_TTL]. */
data class MaestroOutcome(val exitCode: Int, val timedOut: Boolean, val forced: Boolean = false)

/** Maestro está, pero no arranca: `maestro --version` terminó con error o no se pudo ejecutar. Reinstalarlo puede servir. */
class MaestroNotStarting(message: String) : TestigoException(message)

/** El CLI de Maestro. Siempre se lanza con [MaestroProcess]: entorno local-only y solo `test` o `--version`. */
class MaestroCli(
    val executable: Path,
    /** Lo que se espera a que se cierre por las buenas, antes de matarlo. */
    private val closeGrace: Duration = CLOSE_GRACE,
) {

    /** [onStart] recibe el proceso apenas arranca. [onTimeout], si se agotó el tiempo, corre antes de cerrarlo. */
    fun test(test: MaestroTest, onStart: (ProcessHandle) -> Unit = {}, onTimeout: () -> Unit = {}): MaestroOutcome {
        val args = buildList {
            add("test")
            add("--device")
            add(test.device)
            add("--format")
            add("HTML-DETAILED")
            add("--output")
            add(test.report.toString())
            add("--test-output-dir")
            add(test.outputDir.toString())
            add("--debug-output")
            add(test.sessionDir.toString())
            if (!test.reinstallDriver) add("--no-reinstall-driver")
            test.env.forEach { (key, value) ->
                add("-e")
                add("$key=$value")
            }
            add(test.flow.toString())
        }
        val builder = MaestroProcess.builder(executable.toString(), args)
            .directory(test.flow.parent.toFile())
            .redirectErrorStream(true)
            .redirectOutput(test.console.toFile())
        // Un kill a testigo no le llega a Maestro (Ctrl+C en la terminal, sí): sin esto seguiría tocando el dispositivo.
        val process = try {
            Cleanup.start(builder::start) { close(it.toHandle(), closeGrace) }
        } catch (e: IOException) {
            throw TestigoException("No se pudo ejecutar Maestro: ${e.message}. Revísalo con testigo doctor.")
        }
        onStart(process.toHandle())
        try {
            if (!process.waitFor(test.timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                onTimeout()
                return MaestroOutcome(exitCode = -1, timedOut = true, forced = !close(process.toHandle(), closeGrace))
            }
            return MaestroOutcome(process.exitValue(), timedOut = false)
        } finally {
            Cleanup.unregister(process)
        }
    }

    /** Versión instalada, por ejemplo `2.11.0`; null si no se pudo leer. */
    fun version(timeout: Duration = 1.minutes): String? = try {
        checkedVersion(timeout)
    } catch (e: TestigoException) {
        null
    }

    /** Como [version], pero si no se pudo leer lanza el motivo: un [MaestroNotStarting] si Maestro no arranca. */
    fun checkedVersion(timeout: Duration = 1.minutes): String {
        val output = Files.createTempFile("testigo-maestro-", ".txt")
        try {
            val process = try {
                MaestroProcess.builder(executable.toString(), listOf("--version"))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start()
            } catch (e: IOException) {
                throw MaestroNotStarting(e.message ?: "no se pudo ejecutar")
            }
            if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                throw TestigoException("no respondió en ${timeout.inWholeSeconds} s")
            }
            val text = output.readText()
            if (process.exitValue() != 0) {
                // La primera línea es la causa: las que siguen son consejos o un stack trace.
                val cause = text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("Picked up ") && !it.startsWith("WARNING: ") }
                throw MaestroNotStarting("terminó con código ${process.exitValue()}" + (cause?.let { ": $it" } ?: ", sin decir por qué"))
            }
            return Regex("\\d+\\.\\d+\\.\\d+").findAll(text).lastOrNull()?.value ?: throw TestigoException("no dijo su versión")
        } finally {
            output.deleteIfExists()
        }
    }

    companion object {
        /**
         * Maestro anota una sesión por dispositivo en `~/.maestro/sessions`, la renueva cada 5 s y la da por viva 21 s. Mientras
         * haya una viva, otro Maestro no abre su driver: supone que ya está abierto, y falla con `Device server died`.
         */
        val SESSION_TTL = 22.seconds

        val CLOSE_GRACE = 10.seconds

        /**
         * Le pide a Maestro que se cierre: al hacerlo, suelta su driver y borra su sesión del dispositivo. Si se mata sin más,
         * la sesión queda anotada y el Maestro siguiente falla ([SESSION_TTL]). false si no se cerró y hubo que matarlo.
         */
        internal fun close(maestro: ProcessHandle, grace: Duration): Boolean {
            // El script hace exec de la JVM, pero si algún día lanza procesos hijos no deben quedar huérfanos. La lista se
            // toma antes: cuando el padre termina ya no se sabe cuáles eran.
            val children = maestro.descendants().toList()
            maestro.destroy()
            val closed = exits(maestro, grace)
            if (!closed) maestro.destroyForcibly()
            children.forEach { it.destroyForcibly() }
            val _ = exits(maestro, 10.seconds)
            return closed
        }

        private fun exits(process: ProcessHandle, limit: Duration): Boolean =
            runCatching { process.onExit().get(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS) }.isSuccess

        /**
         * Busca `maestro` en el PATH y, si no, donde lo dejan `testigo setup` y el instalador oficial: `MAESTRO_DIR/bin`
         * o `~/.maestro/bin`.
         */
        fun locate(
            env: Map<String, String> = System.getenv(),
            home: Path = userHome(env),
            osName: String = System.getProperty("os.name"),
        ): MaestroCli {
            val names = if (osName.startsWith("Windows", ignoreCase = true)) {
                listOf("maestro.bat", "maestro.cmd", "maestro")
            } else {
                listOf("maestro")
            }
            // listOf(...): un Path también es Iterable<Path>, y `lista + path` agregaría sus partes, no la ruta.
            val dirs = env["PATH"].orEmpty().split(java.io.File.pathSeparatorChar).filter { it.isNotBlank() }.map { Path.of(it) } +
                listOfNotNull(env["MAESTRO_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it, "bin") }, home.resolve(".maestro/bin"))
            val executable = dirs.asSequence()
                .flatMap { dir -> names.asSequence().map { dir.resolve(it) } }
                .firstOrNull { it.isRegularFile() }
                ?: throw TestigoException(
                    "No se encontró maestro: instálalo con testigo setup. testigo doctor revisa el resto.",
                )
            return MaestroCli(executable)
        }

        /** Los flows duran menos de 3 minutos; esto cubre además el arranque del driver. Cambia con `--flow-timeout`. */
        val DEFAULT_TIMEOUT: Duration = 10.minutes
    }
}
