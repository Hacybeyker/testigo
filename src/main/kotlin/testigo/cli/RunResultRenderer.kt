package testigo.cli

import testigo.maestro.FlowExecutor
import testigo.maestro.FlowResult
import testigo.maestro.FlowStatus
import testigo.maestro.FlowStability
import testigo.maestro.RunResult
import testigo.redact.EvidenceStatus
import testigo.redact.Leak
import testigo.redact.LeakAdvice
import testigo.util.displayFrom
import java.nio.file.Path

/**
 * Tabla final de `testigo run`: un renglón por flow, con su reporte y, si falló, el motivo. Con `--repeat`, un renglón por
 * flow con cuántas veces pasó, y el detalle solo de las corridas que fallaron.
 */
object RunResultRenderer {
    private const val MAX_HIGHLIGHTS = 5
    private const val MAX_LEAKS = 5

    /** [summary]: el `summary.md` de la corrida, para copiarlo al PR o al ticket. */
    fun render(result: RunResult, cwd: Path, summary: Path? = null): String = buildString {
        appendLine()
        aborted(result)
        if (result.repeat > 1) repeated(result, cwd) else single(result, cwd)
        interrupted(result, cwd)
        appendLine("Evidencia: ${result.dir.displayFrom(cwd)}")
        summary?.let { appendLine("Resumen:   ${it.displayFrom(cwd)}") }
        if (result.evidenceStatus == EvidenceStatus.NO_APTA) {
            appendLine("! Evidencia NO APTA: el leak scan encontró datos sin enmascarar. No la compartas.")
            advice(result.leakAdvice)
        }
        when (val count = result.unscanned) {
            0 -> Unit
            1 -> appendLine("! 1 imagen o video sin enmascarar: --redact no puede revisarlo. Míralo antes de compartir la evidencia.")
            else -> appendLine("! $count imágenes o videos sin enmascarar: --redact no puede revisarlos. Míralos antes de compartir la evidencia.")
        }
        when (val count = result.saved.sumOf { it.possibleLeaks.size }) {
            0 -> Unit
            1 -> appendLine("! 1 dato posible sin enmascarar: míralo antes de compartir la evidencia.")
            else -> appendLine("! $count datos posibles sin enmascarar: míralos antes de compartir la evidencia.")
        }
        if (result.keepRaw) appendLine("! raw/ de cada flow tiene datos sin sanitizar (--keep-raw): no compartas esas carpetas.")
    }.trimEnd()

    /** La corrida se detuvo porque el dispositivo dejó de estar listo: no es un fallo de los flows. */
    private fun StringBuilder.aborted(result: RunResult) {
        val reason = result.aborted ?: return
        appendLine("! Corrida interrumpida: $reason")
        if (result.notRun > 0) appendLine(if (result.notRun == 1) "  No corrió 1 corrida por eso." else "  No corrieron ${result.notRun} corridas por eso.")
        appendLine()
    }

    /** El flow que cortó el cierre de testigo: ni pasó ni falló. */
    private fun StringBuilder.interrupted(result: RunResult, cwd: Path) {
        val flow = result.interrupted ?: return
        appendLine("  – ${result.label(flow)} quedó a medias, a los ${FlowExecutor.format(flow.duration)}: ${flow.dir.displayFrom(cwd)}")
        flow.reason?.lines()?.forEach { appendLine("      $it") }
        flow.videos.forEach { appendLine("      video: ${it.displayFrom(cwd)}") }
        // Con --repeat ya va junto con lo que les falta a las demás corridas.
        if (result.repeat == 1) result.missing.filter { flow.title in it.runs }.forEach { appendLine("      ! ${it.what.lowercase()}: ${it.reason}") }
        leaks(flow, "      ")
    }

    private fun StringBuilder.single(result: RunResult, cwd: Path) {
        appendLine("Resultado: ${result.passed} de ${result.flows.size} flows pasaron · ${FlowExecutor.format(result.duration)}")
        val nameWidth = result.flows.maxOfOrNull { it.title.length } ?: 0
        result.flows.forEach { flow ->
            append("  ${flow.status.symbol} ${flow.title.padEnd(nameWidth)}  ${FlowExecutor.format(flow.duration).padStart(9)}")
            flow.report?.let { append("  ").append(it.displayFrom(cwd)) }
            appendLine()
            flow.reason?.lines()?.forEach { appendLine("      $it") }
            if (flow.reason == null) flow.deviceNote?.let { appendLine("      ! $it") }
            flow.crashFile?.let { appendLine("      crash: ${it.displayFrom(cwd)}") }
            flow.anrFile?.let { appendLine("      anr: ${it.displayFrom(cwd)}") }
            flow.screenshot?.let { appendLine("      captura: ${it.displayFrom(cwd)}") }
            flow.network?.let { network ->
                network.summary?.let { s ->
                    appendLine("      red: ${s.headline()}")
                    network.highlights.take(MAX_HIGHLIGHTS).forEach { appendLine("        ! $it") }
                    if (network.highlights.size > MAX_HIGHLIGHTS) {
                        appendLine("        … y ${network.highlights.size - MAX_HIGHLIGHTS} más")
                    }
                    listOfNotNull(network.text, network.har, network.steps).forEach { appendLine("        ${it.displayFrom(cwd)}") }
                }
                network.note?.let { appendLine("      ! red: $it") }
            }
            flow.evidenceNote?.let { appendLine("      ! lo de Maestro no se guardó entero: $it") }
            flow.videos.forEach { appendLine("      video: ${it.displayFrom(cwd)}") }
            flow.videoNote?.let { appendLine("      ! video: $it") }
            flow.logsNote?.let { appendLine("      ! logs: $it") }
            leaks(flow, "      ")
        }
    }

    /** `--repeat`: estable, intermitente o falla siempre, y de cada corrida que falló, el motivo y dónde mirar. */
    private fun StringBuilder.repeated(result: RunResult, cwd: Path) {
        val stability = result.stability
        val flaky = stability.count { it.flaky }
        val header = listOfNotNull(
            "${result.passed} de ${result.flows.size} corridas pasaron",
            if (result.aborted == null) "${stability.size} ${if (stability.size == 1) "flow" else "flows"} × ${result.repeat}" else null,
            if (result.notRun > 0) "${result.notRun} sin correr" else null,
            if (flaky > 0) "$flaky ${if (flaky == 1) "intermitente" else "intermitentes"}" else null,
            FlowExecutor.format(result.duration),
        )
        appendLine("Resultado: ${header.joinToString(" · ")}")
        val nameWidth = stability.maxOfOrNull { it.title.length } ?: 0
        val labelWidth = stability.maxOfOrNull { it.label.length } ?: 0
        stability.forEach { flow ->
            val count = "${flow.passed}/${flow.runs.size}"
            val mean = "media ${FlowExecutor.format(flow.meanDuration)}"
            appendLine("  ${symbol(flow)} ${flow.title.padEnd(nameWidth)}  ${count.padStart(5)}  ${flow.label.padEnd(labelWidth)}  $mean")
            flow.runs.forEach { run -> attempt(run, cwd) }
        }
        result.missing.forEach { appendLine("  ! ${it.what.lowercase()}: ${it.reason} (${it.runs.size} de ${result.saved.size} corridas)") }
    }

    /** Lo de una corrida que vale mirar: si falló, el motivo, el reporte, el crash y el video; y siempre, los leaks. */
    private fun StringBuilder.attempt(run: FlowResult, cwd: Path) {
        val failed = run.status == FlowStatus.FAILED
        if (!failed && run.leaks.isEmpty() && run.possibleLeaks.isEmpty()) return
        appendLine("      #${run.attempt}  ${if (failed) run.status.label else "pasó"} · ${FlowExecutor.format(run.duration)}")
        if (failed) {
            run.reason?.lines()?.forEach { appendLine("          $it") }
            run.report?.let { appendLine("          ${it.displayFrom(cwd)}") }
            run.crashFile?.let { appendLine("          crash: ${it.displayFrom(cwd)}") }
            run.anrFile?.let { appendLine("          anr: ${it.displayFrom(cwd)}") }
            run.screenshot?.let { appendLine("          captura: ${it.displayFrom(cwd)}") }
            run.videos.forEach { appendLine("          video: ${it.displayFrom(cwd)}") }
        }
        leaks(run, "          ")
    }

    private fun StringBuilder.leaks(flow: FlowResult, indent: String) {
        val (leaks, possible) = flow.leaks.size to flow.possibleLeaks.size
        leaks("$indent! leak scan: $leaks ${if (leaks == 1) "dato" else "datos"} sin enmascarar", flow.leaks, indent)
        leaks("$indent? leak scan: $possible ${if (possible == 1) "dato posible" else "datos posibles"}, sin confirmar", flow.possibleLeaks, indent)
    }

    /** Solo dónde y qué regla: nunca el valor. */
    private fun StringBuilder.leaks(title: String, leaks: List<Leak>, indent: String) {
        if (leaks.isEmpty()) return
        appendLine(title)
        leaks.take(MAX_LEAKS).forEach { appendLine("$indent  ${it.place}  ${it.rule}") }
        if (leaks.size > MAX_LEAKS) appendLine("$indent  … y ${leaks.size - MAX_LEAKS} más")
    }

    private fun StringBuilder.advice(advice: LeakAdvice) {
        advice.line?.let {
            appendLine("  Para enmascarar ${and(advice.missing)}, deja así esta línea de redact en testigo.yaml:")
            appendLine("    $it")
        }
        if (advice.covered.isNotEmpty()) {
            appendLine("  redact ya cubre ${and(advice.covered)}, pero no lo reconoció ahí: bórralo a mano antes de compartir.")
        }
    }

    /** `jwt`, `jwt y bearer`, `jwt, bearer y clave privada`. */
    private fun and(items: List<String>): String =
        if (items.size < 2) items.joinToString() else items.dropLast(1).joinToString() + " y " + items.last()

    private fun symbol(flow: FlowStability): String = when {
        flow.stable -> FlowStatus.PASSED.symbol
        flow.flaky -> "!"
        else -> FlowStatus.FAILED.symbol
    }
}
