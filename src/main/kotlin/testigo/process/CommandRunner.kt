package testigo.process

import testigo.TestigoException
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0

    /** stdout y stderr juntos, para mensajes de error. */
    val output: String get() = listOf(stdout, stderr).filter { it.isNotBlank() }.joinToString("\n").trim()

    /**
     * Por qué falló, en una línea. Android la escribe como `Failure [INSTALL_…]`, bundletool como `[BT:1.18.3] Error: …` y keytool
     * como `keytool error: …`, seguidas de más líneas: la última solo sirve si no hay una de esas.
     */
    val reason: String
        get() {
            val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
            return lines.firstOrNull { "Failure [" in it || "INSTALL_" in it }
                ?: lines.firstNotNullOfOrNull { ERROR_LINE.find(it)?.groupValues?.get(1) }
                ?: lines.lastOrNull { line -> NOISE.none { line.startsWith(it) } }
                ?: "código $exitCode"
        }

    private companion object {
        val ERROR_LINE = Regex("""^(?:(?:\[BT:[^]]*] )?Error|keytool error): (.+)$""")

        /** Lo que Java agrega alrededor de la causa. */
        val NOISE = listOf("at ", "... ", "Caused by: ", "Picked up ", "WARNING: ")
    }
}

/** Ejecuta herramientas externas (adb, aapt2, bundletool). Una interfaz para poder probar sin dispositivo. */
fun interface CommandRunner {
    fun run(command: List<String>, timeout: Duration): CommandResult
}

/** Por qué [command] no corre en esta máquina, en una línea, o null si corre. Que el archivo exista no alcanza. */
fun CommandRunner.problem(vararg command: String): String? = try {
    run(command.toList(), 30.seconds).let { if (it.ok) null else it.reason }
} catch (e: TestigoException) {
    e.message
}

/** [withoutEnv]: variables de la terminal que el proceso no debe heredar. */
class ProcessCommandRunner(private val withoutEnv: Set<String> = emptySet()) : CommandRunner {
    override fun run(command: List<String>, timeout: Duration): CommandResult {
        // La salida va a archivos temporales: leer de pipes sin hilos puede bloquear el proceso si escribe mucho.
        val stdout = Files.createTempFile("testigo-", ".out")
        val stderr = Files.createTempFile("testigo-", ".err")
        // Si la corrida se corta aquí, el finally no llega a correr. No va en Cleanup: ahí también se ejecutan comandos.
        listOf(stdout, stderr).forEach { it.toFile().deleteOnExit() }
        try {
            val process = try {
                ProcessBuilder(command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
                    .also { it.environment().keys.removeAll(withoutEnv) }
                    .start()
            } catch (e: IOException) {
                throw TestigoException("No se pudo ejecutar ${describe(command)}: ${e.message}")
            }
            if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                throw TestigoException("${describe(command)} no terminó en $timeout.")
            }
            return CommandResult(process.exitValue(), stdout.readText(), stderr.readText())
        } finally {
            stdout.deleteIfExists()
            stderr.deleteIfExists()
        }
    }

    /** Programa y subcomando, sin el resto de argumentos (pueden ser rutas largas). */
    internal fun describe(command: List<String>): String {
        val program = command.first().substringAfterLast('/').substringAfterLast('\\')
        // `adb -s <serial> logcat`: el serial es el valor de -s, no el subcomando.
        val args = command.drop(1).let { if (it.firstOrNull() == "-s") it.drop(2) else it }
        val subcommand = args.firstOrNull { !it.startsWith("-") && !it.contains('/') }
        return listOfNotNull(program, subcommand).joinToString(" ")
    }
}
