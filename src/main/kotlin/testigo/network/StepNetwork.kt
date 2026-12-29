package testigo.network

import testigo.maestro.Step
import kotlin.math.abs

/** Una llamada de red tal como la necesita la vista por paso: sin headers ni bodies, y con la hora del dispositivo. */
data class NetworkCall(
    /** Su número en `network.txt`, desde 1. */
    val number: Int,
    val method: String,
    /** Sin query string. */
    val path: String,
    val status: Int?,
    val durationMs: Long?,
    /** Hora en que salió el request, en milisegundos; con Chucker, la del dispositivo. null si no se sabe, como en una de la caché. */
    val requestMs: Long?,
    val failed: Boolean,
    /** Seguía en curso al terminar el flow. */
    val pending: Boolean = false,
    val cancelled: Boolean = false,
    val cached: Boolean = false,
    /** El nombre de la operación de GraphQL. */
    val operation: String? = null,
)

/**
 * Lo que el dispositivo marca de más (o de menos) respecto de esta máquina, medido al empezar el flow. Los pasos de
 * Maestro llevan la hora de la máquina y Chucker, la del dispositivo: para cruzarlas hay que restar [deviceMinusHostMs].
 * [uncertaintyMs] es lo que pudo tardar la medición (la mitad del viaje de ida y vuelta de adb).
 */
data class ClockOffset(val deviceMinusHostMs: Long, val uncertaintyMs: Long) {
    companion object {
        /** Las dos horas son de esta máquina, como con el proxy. */
        val NONE = ClockOffset(0, 0)
    }
}

/**
 * Atribuye cada llamada de red al paso del flow que estaba corriendo cuando salió, y lo escribe en `network-steps.txt`.
 * Sirve para contar las llamadas desde un toque concreto sin partir el flow: Maestro no corre comandos de shell a mitad de
 * camino, pero sí deja la hora de cada paso.
 *
 * - La llamada es del paso más profundo que la contiene (el del subflow, no su `runFlow`).
 * - Una llamada entre dos pasos, o pegada al borde por el error de los relojes, va al más cercano si está a menos de
 *   la incertidumbre más [SLACK_MS]; si no, a «Fuera de los pasos».
 * - Un toque que dispara un request lo hace durante el propio paso (Maestro espera a que la pantalla se asiente), así
 *   que la llamada queda en el paso que la provocó. Un request que sale mucho después cae en el paso que corra entonces.
 */
object StepNetwork {
    private const val SLACK_MS = 500L

    /** null si no hay pasos o llamadas que cruzar. */
    fun render(flow: String, steps: List<Step>, calls: List<NetworkCall>, clock: ClockOffset?): String? {
        if (steps.isEmpty() || calls.isEmpty()) return null
        val offset = clock?.deviceMinusHostMs ?: 0
        val slack = (clock?.uncertaintyMs ?: 0) + SLACK_MS
        val timed = calls.mapNotNull { call -> call.requestMs?.let { it - offset to call } }.sortedBy { it.first }
        val owned = timed.groupBy { (hostMs, _) -> owner(steps, hostMs, slack) }
        val untimed = calls.filter { it.requestMs == null }
        val origin = steps.minOf { it.startMs }

        return buildString {
            appendLine("# Llamadas de red por paso · $flow")
            appendLine("# Cada paso de Maestro (commands.json) con las llamadas de red que salieron mientras corría.")
            appendLine("# " + clockNote(clock))
            appendLine("# Para ubicar un paso en el flow, ponle `label` en el YAML: aparece aquí.")
            appendLine()
            steps.forEach { step ->
                val mine = owned[step].orEmpty()
                val title = listOfNotNull(step.command, step.detail, step.label?.let { "[$it]" }).joinToString(" ")
                val count = if (mine.isEmpty()) "sin llamadas" else "${mine.size} ${if (mine.size == 1) "llamada" else "llamadas"}"
                val outcome = when (step.status) {
                    "FAILED" -> " · FALLÓ"
                    "WARNED" -> " · falló, pero es opcional"
                    "SKIPPED" -> " · se saltó"
                    else -> ""
                }
                appendLine("${"  ".repeat(step.depth)}paso ${step.sequence} · $title · +${seconds(step.startMs - origin)} · ${seconds(step.durationMs)}$outcome · $count")
                mine.forEach { (hostMs, call) -> appendLine("${"  ".repeat(step.depth + 1)}${line(call, hostMs - step.startMs)}") }
            }
            val outside = owned[null].orEmpty()
            if (outside.isNotEmpty()) {
                appendLine()
                appendLine("Fuera de los pasos (${outside.size})")
                outside.forEach { (hostMs, call) -> appendLine("  ${line(call, hostMs - origin)}") }
            }
            if (untimed.isNotEmpty()) {
                appendLine()
                appendLine("Sin hora: no se sabe en qué paso (${untimed.size})")
                untimed.forEach { call -> appendLine("  ${line(call, null)}") }
            }
        }
    }

    /** El paso al que pertenece la llamada que salió en [hostMs] (hora de esta máquina); null si no es de ninguno. */
    internal fun owner(steps: List<Step>, hostMs: Long, slackMs: Long): Step? {
        steps.filter { hostMs in it.startMs..it.endMs }
            .maxWithOrNull(compareBy<Step>({ it.depth }, { it.sequence }))
            ?.let { return it }
        return steps.map { it to distance(it, hostMs) }
            .filter { (_, distance) -> distance <= slackMs }
            .minByOrNull { (_, distance) -> distance }
            ?.first
    }

    private fun distance(step: Step, hostMs: Long): Long = if (hostMs < step.startMs) step.startMs - hostMs else abs(hostMs - step.endMs)

    private fun line(call: NetworkCall, afterMs: Long?): String = listOfNotNull(
        "#${call.number} ${call.method} ${call.path.ifEmpty { "/" }}${call.operation?.let { " ($it)" }.orEmpty()} → ${NetworkSummary.label(call.status, call.pending, call.cancelled)}",
        call.durationMs?.let { "$it ms" },
        afterMs?.let { "${if (it >= 0) "+" else ""}$it ms" },
        "error".takeIf { call.failed },
        "desde la caché".takeIf { call.cached },
    ).joinToString(" · ")

    private fun clockNote(clock: ClockOffset?): String =
        if (clock == null) {
            "No se pudo medir el desfase entre el reloj del dispositivo y el de la máquina: se supone 0, y una llamada puede caer en un paso vecino."
        } else if (clock == ClockOffset.NONE) {
            "Los pasos y las llamadas llevan la hora de esta máquina. Una llamada pegada al borde de un paso puede caer en el vecino."
        } else {
            val sign = if (clock.deviceMinusHostMs >= 0) "+" else ""
            "Reloj del dispositivo: $sign${clock.deviceMinusHostMs} ms respecto del de la máquina (± ${clock.uncertaintyMs} ms). " +
                "Una llamada pegada al borde de un paso puede caer en el vecino."
        }

    private fun seconds(millis: Long): String = "%.1f s".format(java.util.Locale.ROOT, millis / 1000.0)
}
