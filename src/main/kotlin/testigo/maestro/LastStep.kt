package testigo.maestro

import testigo.redact.EnvValues
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readBytes

/**
 * En qué paso se quedó un flow que se cortó por el tiempo máximo. Maestro escribe `commands.json` y el reporte al terminar, así
 * que de un flow cortado solo queda su `maestro.log`, donde anota cada paso al empezar y al acabar.
 */
internal object LastStep {
    /** El nombre del archivo de Maestro, dentro de `--test-output-dir`. */
    private const val LOG = "maestro.log"
    private const val MAX_LENGTH = 120
    private const val WRAPPER_HOOK = "?token="

    /** Un valor más corto (`1`, `si`) no es un secreto y aparece en cualquier texto. */
    private const val MIN_VALUE = 3

    /** `23:48:23.113 [ INFO] …`. Con los milisegundos: la segunda línea de un texto puede empezar con una hora. */
    private val TIME = Regex("""^\d{2}:\d{2}:\d{2}\.\d{3} \[""")
    private val COMMAND = Regex("""(?s)\.onCommand\w+: (.+) (RUNNING|COMPLETED|FAILED|SKIPPED|WARNED)(?=\n|$)""")

    /**
     * Una frase para el motivo del fallo; null si el log no está o no se entiende. [flow] es el nombre del archivo del flow.
     * [redact] va antes de recortar y de juntar las líneas: un token partido, o un valor de varias líneas en una sola, ya no se
     * reconoce.
     */
    fun describe(output: Path, flow: String, env: Map<String, String> = emptyMap(), redact: (String) -> String = { it }): String? {
        val logs = try {
            Files.walk(output).use { files -> files.filter { it.name == LOG }.toList() }.map { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: IOException) {
            return null
        }
        if (logs.isEmpty()) return null
        val events = logs.flatMap(::entries).mapNotNull { COMMAND.find(it)?.destructured }
        if (events.isEmpty()) return "Maestro no llegó a ejecutar ningún paso"
        val running = mutableListOf<String>()
        events.forEach { (step, state) ->
            if (state == "RUNNING") running.add(step) else running.lastIndexOf(step).takeIf { it >= 0 }?.let { running.removeAt(it) }
        }
        // Al grabar video, el flow entero corre dentro del wrapper como un paso más, con los avisos al runner alrededor.
        val step = running.lastOrNull { it != "Run $flow" && WRAPPER_HOOK !in it } ?: return null
        return "se quedó en el paso «${short(oneLine(redact(withoutValues(step, env))))}»"
    }

    /** Las líneas del log. Un paso con saltos de línea en su texto ocupa varias: las que no empiezan con la hora siguen a la anterior. */
    private fun entries(log: String): List<String> = log.lines().fold(mutableListOf<StringBuilder>()) { entries, line ->
        if (entries.isEmpty() || TIME.containsMatchIn(line)) entries.add(StringBuilder(line)) else entries.last().append('\n').append(line)
        entries
    }.map { it.toString() }

    /** `Input text ${PASSWORD}` y no la contraseña: Maestro anota el valor, y este texto va a la consola y al resumen. */
    private fun withoutValues(step: String, env: Map<String, String>): String =
        env.entries.filter { it.value.length >= MIN_VALUE }.sortedByDescending { it.value.length }
            .fold(step) { text, (name, value) -> EnvValues.forms(value.replace("\r\n", "\n")).fold(text) { masked, form -> masked.replace(form, "\${$name}") } }

    private fun oneLine(step: String): String = step.lines().joinToString(" ") { it.trim() }

    private fun short(step: String): String = if (step.length <= MAX_LENGTH) step else step.take(MAX_LENGTH - 1) + "…"
}
