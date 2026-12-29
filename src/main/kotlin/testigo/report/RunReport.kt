package testigo.report

import testigo.BuildInfo
import testigo.android.DeviceInfo
import testigo.artifact.ArtifactInfo
import testigo.logs.CrashLog
import testigo.maestro.FlowExecutor
import testigo.maestro.FlowResult
import testigo.maestro.FlowStatus
import testigo.maestro.RunResult
import testigo.network.NetworkSummary
import testigo.redact.EvidenceStatus
import testigo.redact.Leak
import testigo.redact.Redactor
import testigo.util.Json
import testigo.util.displayFrom
import java.nio.file.Path
import java.time.format.DateTimeFormatter
import kotlin.io.path.writeText

/** Lo que el resumen necesita además del resultado de los flows. */
data class RunContext(
    val profile: String,
    val device: DeviceInfo,
    val app: ArtifactInfo,
    val maestroVersion: String?,
    val git: GitInfo?,
    /** Opciones resueltas, tal como van a `metadata.json` (sin valores de variables). */
    val options: Map<String, Any?>,
    /** Con `--ci` se escribe además `junit.xml`. */
    val ci: Boolean,
)

data class RunReportFiles(val summary: Path, val metadata: Path, val junit: Path?)

/**
 * Cierre de la corrida, en su carpeta: `summary.md` (para pegar en el PR o el ticket), `metadata.json` y, con
 * `--ci`, `junit.xml`. Pasan por el mismo [Redactor] que la evidencia: con `--redact` también salen sanitizados.
 * `summary.md` no lleva bodies ni query strings.
 */
object RunReport {
    private const val MAX_ALERTS_PER_FLOW = 20
    private const val MAX_RUNS_PER_NOTE = 5
    private const val MAX_ALERTS_IN_CELL = 2
    private const val MAX_POSSIBLE = 5

    /** `login #2`: en GitHub, `#2` es un enlace a otro issue. */
    private val ROUND = Regex(""" #(\d+)$""")

    fun write(result: RunResult, context: RunContext, cwd: Path, redactor: Redactor): RunReportFiles {
        val summary = result.dir.resolve("summary.md").also { it.writeText(summary(result, context, cwd, redactor)) }
        val metadata = result.dir.resolve("metadata.json")
            .also { it.writeText(redactor.document(Json.write(metadata(result, context, cwd)))) }
        val junit = if (context.ci) result.dir.resolve("junit.xml").also { it.writeText(junit(result, redactor)) } else null
        return RunReportFiles(summary, metadata, junit)
    }

    /** Se enmascara cada valor y no el texto ya armado: una variable `COD=404` no es el status de una alerta. */
    internal fun summary(result: RunResult, context: RunContext, cwd: Path, redactor: Redactor = Redactor.NONE): String = buildString {
        fun text(value: String) = Markdown.text(redactor.text(value))
        fun cell(value: String) = Markdown.cell(redactor.text(value))
        fun label(flow: FlowResult) = if (result.repeat > 1) "${text(flow.title)} (ronda ${flow.attempt})" else text(flow.title)
        val git = context.git
        val app = context.app.let { a ->
            listOfNotNull(a.packageName, a.versionName, a.versionCode?.let { "($it)" }).joinToString(" ")
        }
        val title = listOfNotNull("E2E") + listOfNotNull(git?.ticket, git?.commit, app).map(::text) + context.app.artifact.format.label
        appendLine("## ${title.joinToString(" · ")}")
        val device = context.device.let { d -> "${text(d.model.orEmpty())} · Android ${d.androidRelease}" + (d.sdk?.let { " (API $it)" } ?: "") }
        appendLine((listOf(device, "perfil ${context.profile}") + outcome(result) + FlowExecutor.format(result.duration)).joinToString(" · "))
        appendLine()
        result.aborted?.let { reason ->
            appendLine("**Corrida interrumpida:** ${text(reason)}" + if (result.notRun > 0) " ${if (result.notRun == 1) "No corrió" else "No corrieron"} ${quantity(result.notRun, "corrida", "corridas")}." else "")
            appendLine()
        }
        result.interrupted?.let { flow ->
            val folder = result.dir.relativize(flow.dir).toString().replace('\\', '/')
            appendLine("**Quedó a medias:** ${label(flow)}, a los ${FlowExecutor.format(flow.duration)}" + (flow.reason?.let { ": ${text(it.lines().first())}" } ?: "") + ". Lo que se pudo guardar está en `$folder/`.")
            appendLine()
        }
        if (result.repeat > 1) {
            appendLine("| Flow | Corridas | Resultado | Duración media | Alertas |")
            appendLine("| --- | --- | --- | --- | --- |")
            result.stability.forEach { flow ->
                val runs = flow.runs.joinToString(" ") { if (it.status == FlowStatus.PASSED) "✅" else "❌" }
                val alerts = alertsCell(flow.runs.flatMap { run -> alertItems(run, redactor).map { "ronda ${run.attempt}: $it" } })
                appendLine(
                    "| ${cell(flow.title)} | $runs | ${flow.passed}/${flow.runs.size} ${flow.label} | " +
                        "${FlowExecutor.format(flow.meanDuration)} | $alerts |",
                )
            }
        } else {
            appendLine("| Flow | Resultado | Duración | Requests | Alertas |")
            appendLine("| --- | --- | --- | --- | --- |")
            result.flows.forEach { flow ->
                val status = if (flow.status == FlowStatus.PASSED) "✅" else "❌"
                val requests = flow.network?.summary?.requests?.toString() ?: "—"
                appendLine("| ${cell(flow.title)} | $status | ${FlowExecutor.format(flow.duration)} | $requests | ${alertsCell(alertItems(flow, redactor))} |")
            }
        }

        val failed = result.flows.filter { it.status == FlowStatus.FAILED && it.reason != null }
        if (failed.isNotEmpty()) {
            appendLine()
            appendLine("### Por qué falló")
            failed.forEach { flow -> appendLine("- **${label(flow)}**: ${text(flow.reason!!.lines().first())}") }
        }

        val withDeviceNote = result.flows.filter { it.deviceNote != null }
        if (withDeviceNote.isNotEmpty()) {
            appendLine()
            appendLine("### Dispositivo")
            withDeviceNote.forEach { flow -> appendLine("- **${label(flow)}**: ${text(flow.deviceNote!!)}") }
        }

        if (result.missing.isNotEmpty()) {
            appendLine()
            appendLine("### Evidencia que falta")
            result.missing.forEach { missing ->
                val names = missing.runs.map { text(it.replace(ROUND, " (ronda $1)")) }
                val others = missing.runs.size - MAX_RUNS_PER_NOTE
                val runs = when {
                    missing.runs.size == result.saved.size && result.saved.size > 1 ->
                        if (result.notRun > 0) "en todos los que corrieron" else "en todos"
                    others > 0 -> names.take(MAX_RUNS_PER_NOTE).joinToString() + " y $others más"
                    else -> names.joinToString()
                }
                appendLine("- **${missing.what}** ($runs): ${text(missing.reason.lines().first())}")
            }
        }

        result.flows.forEach { flow ->
            val alerts = flow.network?.summary?.alerts.orEmpty()
            if (alerts.isEmpty()) return@forEach
            appendLine()
            appendLine("### Alertas de red · ${label(flow)}")
            appendLine("| Método | Endpoint | Status | Veces | Tiempo máx |")
            appendLine("| --- | --- | --- | --- | --- |")
            val groups = groups(alerts)
            groups.take(MAX_ALERTS_PER_FLOW).forEach { group ->
                val time = group.maxMs?.let { "$it ms" + if (group.slow) " (lenta)" else "" } ?: "—"
                appendLine("| ${cell(group.method)} | ${cell(group.endpoint)} | ${group.status} | ${group.count} | $time |")
            }
            if (groups.size > MAX_ALERTS_PER_FLOW) {
                appendLine()
                // Con --network-format har no hay network.txt.
                val name = (flow.network?.text ?: flow.network?.har)?.fileName?.toString() ?: "network.txt"
                val network = result.dir.relativize(flow.dir.resolve(name)).toString().replace('\\', '/')
                appendLine("… y ${groups.size - MAX_ALERTS_PER_FLOW} más en `$network`.")
            }
        }

        appendLine()
        appendLine(
            when (result.evidenceStatus) {
                EvidenceStatus.OK -> "Evidencia sanitizada (`--redact`), sin hallazgos ${if (possible(result).isEmpty()) "" else "seguros "}en el leak scan." + when (val count = result.unscanned) {
                    0 -> ""
                    1 -> " Trae 1 imagen o video, que no se puede enmascarar: míralo antes de compartirla."
                    else -> " Trae $count imágenes o videos, que no se pueden enmascarar: míralos antes de compartirla."
                } + possibleNote(result)
                EvidenceStatus.NO_APTA ->
                    "**Evidencia NO APTA:** el leak scan encontró ${quantity(result.leaks.size, "dato", "datos")} sin enmascarar. No la compartas." +
                        result.leakAdvice.let { advice -> advice.line?.let { " Para enmascarar ${advice.missing.joinToString()}: `$it` en `redact`, en `testigo.yaml`." } }.orEmpty() +
                        possibleNote(result)
                EvidenceStatus.SIN_SANITIZAR ->
                    "Evidencia sin sanitizar: trae tokens y datos tal cual. Para compartirla fuera del equipo, corre con `--redact`."
            },
        )
        appendLine("Carpeta: ${Markdown.code(redactor.text(result.dir.displayFrom(cwd)))}")
    }

    /**
     * `3 flows`, `todos pasaron`; con `--repeat`, `5 flows × 3`, `14 de 15 pasaron` y cuántos son intermitentes. Una corrida
     * interrumpida no puede decir «todos pasaron» de los que no llegaron a correr: `interrumpida`, cuántos de los que corrieron
     * pasaron y cuántos quedaron sin correr.
     */
    private fun outcome(result: RunResult): List<String> {
        if (result.aborted != null) {
            return listOfNotNull(
                "interrumpida",
                "${result.passed} de ${result.flows.size} pasaron".takeIf { result.flows.isNotEmpty() },
                "${result.notRun} sin correr".takeIf { result.notRun > 0 },
            )
        }
        if (result.repeat > 1) {
            val flaky = result.flaky.size
            return listOfNotNull(
                "${quantity(result.stability.size, "flow", "flows")} × ${result.repeat}",
                "${result.passed} de ${result.flows.size} pasaron",
                if (flaky > 0) quantity(flaky, "intermitente", "intermitentes") else null,
            )
        }
        val outcome = when (result.failed) {
            0 -> if (result.flows.size == 1) "pasó" else "todos pasaron"
            1 -> "1 falló"
            else -> "${result.failed} fallaron"
        }
        return listOf(quantity(result.flows.size, "flow", "flows"), outcome)
    }

    internal fun metadata(result: RunResult, context: RunContext, cwd: Path): Map<String, Any?> = linkedMapOf<String, Any?>(
        "run_id" to result.id,
        "started_at" to result.startedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        "duration_s" to seconds(result.duration.inWholeMilliseconds),
        "git" to context.git?.let {
            linkedMapOf("repo" to it.repo, "branch" to it.branch, "commit" to it.commit, "dirty" to it.dirty, "ticket" to it.ticket)
        },
        "app" to context.app.let {
            linkedMapOf(
                "package" to it.packageName,
                "version_name" to it.versionName,
                "version_code" to it.versionCode,
                "format" to it.artifact.format.label,
                "sha256" to it.sha256,
                "debuggable" to it.debuggable,
                "artifact" to it.artifact.path.displayFrom(cwd),
            )
        },
        "device" to context.device.let {
            linkedMapOf("serial" to it.serial, "model" to it.model, "android" to it.androidRelease, "sdk" to it.sdk, "user" to it.user)
        },
        "tools" to linkedMapOf(
            "runner" to BuildInfo.VERSION,
            "maestro" to context.maestroVersion,
            "java" to System.getProperty("java.version"),
        ),
        "options" to context.options,
        "flows" to result.flows.map { flow(it, result, cwd) },
        "passed" to result.passed,
        "failed" to result.failed,
        "exit_code" to result.exitCode.code,
        "evidence_status" to result.evidenceStatus.name,
    ).apply {
        if (result.repeat > 1) {
            put("repeat", result.repeat)
            put("flaky", result.flaky)
        }
        if (result.aborted != null) {
            put("aborted", result.aborted)
            put("not_run", result.notRun)
            put("interrupted", result.interrupted?.let { flow(it, result, cwd) + ("status" to "interrupted") })
        }
    }

    private fun flow(flow: FlowResult, result: RunResult, cwd: Path): Map<String, Any?> {
        val summary = flow.network?.summary
        val runDir = result.dir
        return linkedMapOf<String, Any?>(
            "name" to flow.name,
            "file" to flow.flow.path.displayFrom(cwd),
            "status" to if (flow.status == FlowStatus.PASSED) "passed" else "failed",
            "duration_s" to seconds(flow.duration.inWholeMilliseconds),
            "reason" to flow.reason,
            "timed_out" to flow.timedOut,
            "timeout_screenshot" to flow.screenshot?.let { runDir.relativize(it).toString() },
            "device_note" to flow.deviceNote,
            "crash" to flow.crash,
            "anr" to flow.anr,
            "network" to summary?.let {
                linkedMapOf(
                    "requests" to it.requests,
                    "failed" to it.failed,
                    "slow" to it.slow,
                    "pending" to it.pending,
                    "cancelled" to it.cancelled,
                    "cached" to it.cached,
                    "alerts" to it.alerts.map { alert ->
                        linkedMapOf(
                            "method" to alert.method,
                            "host" to alert.host,
                            "path" to alert.path,
                            "operation" to alert.operation,
                            "status" to alert.status,
                            "duration_ms" to alert.durationMs,
                            "error" to alert.error,
                            "slow" to alert.slow,
                            "error_type" to alert.errorType,
                            "pending" to alert.pending,
                            "cancelled" to alert.cancelled,
                            "incomplete" to alert.incomplete,
                        )
                    },
                )
            },
            "evidence_note" to flow.evidenceNote,
            "network_note" to flow.network?.note,
            "logs_note" to flow.logsNote,
            "video_note" to flow.videoNote,
            "videos" to flow.videos.map { runDir.relativize(it).toString() },
            "leaks" to flow.leaks.map(::leak),
            "possible_leaks" to flow.possibleLeaks.map(::leak),
        ).apply {
            if (result.repeat > 1) {
                put("attempt", flow.attempt)
                put("dir", runDir.relativize(flow.dir).toString().replace('\\', '/'))
            }
        }
    }

    private fun leak(leak: Leak): Map<String, Any?> = linkedMapOf("file" to leak.file.toString(), "line" to leak.line, "rule" to leak.rule)

    /** Lo que parece un dato y no es seguro, con la carpeta de su flow: `login/logcat.txt:12`. */
    private fun possible(result: RunResult): List<String> = result.saved.flatMap { flow ->
        flow.possibleLeaks.map { result.dir.relativize(flow.dir).toString().replace('\\', '/') + "/" + it.place }
    }

    private fun possibleNote(result: RunResult): String {
        val places = possible(result).ifEmpty { return "" }
        val more = if (places.size > MAX_POSSIBLE) " y ${places.size - MAX_POSSIBLE} más" else ""
        return " Trae ${quantity(places.size, "dato posible", "datos posibles")}, sin confirmar: ${if (places.size == 1) "míralo" else "míralos"} antes de compartirla " +
            "(${places.take(MAX_POSSIBLE).joinToString { Markdown.code(it) }}$more)."
    }

    /** JUnit para CI: un testcase por flow; un flow que falló lleva su motivo. */
    /** Se enmascara cada valor antes de escaparlo: sobre el XML ya armado, `Authorization: …` se llevaría las etiquetas de su línea. */
    internal fun junit(result: RunResult, redactor: Redactor = Redactor.NONE): String = buildString {
        fun value(text: String) = xml(redactor.text(text))
        val aborted = if (result.aborted == null) 0 else 1
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        append("""<testsuite name="testigo" tests="${result.flows.size + aborted}" failures="${result.failed}" errors="$aborted"""")
        append(""" time="${seconds(result.duration.inWholeMilliseconds)}"""")
        appendLine(""" timestamp="${result.startedAt.toLocalDateTime().withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)}">""")
        result.flows.forEach { flow ->
            val classname = "testigo." + flow.flow.path.fileName.toString().substringBeforeLast('.')
            // El de la carpeta, que no cambia: así CI reconoce el mismo caso en cada corrida.
            val name = flow.name + if (result.repeat > 1) " #${flow.attempt}" else ""
            val open = """  <testcase name="${value(name)}" classname="${value(classname)}" time="${seconds(flow.duration.inWholeMilliseconds)}""""
            if (flow.status == FlowStatus.PASSED) {
                appendLine("$open/>")
            } else {
                val reason = flow.reason ?: "falló"
                appendLine("$open>")
                appendLine("""    <failure message="${value(reason.lines().first())}">${value(reason)}</failure>""")
                appendLine("  </testcase>")
            }
        }
        // Sin esto, quien solo lea este archivo vería en verde una corrida que se cortó.
        result.aborted?.let { reason ->
            appendLine("""  <testcase name="corrida interrumpida" classname="testigo" time="0.0">""")
            appendLine("""    <error message="${value(reason.lines().first())}">${value(reason)}</error>""")
            appendLine("  </testcase>")
        }
        appendLine("</testsuite>")
    }

    /** Alertas iguales (método, endpoint y status) juntas, en el orden en que aparecieron. */
    private data class AlertGroup(
        val method: String,
        val endpoint: String,
        val status: String,
        val count: Int,
        val maxMs: Long?,
        val slow: Boolean,
        /** Lo único que tienen es que tardaron. */
        val onlySlow: Boolean,
    )

    private fun groups(alerts: List<NetworkSummary.Alert>): List<AlertGroup> {
        val withHost = alerts.map { it.host }.distinct().size > 1
        return alerts.groupBy { Triple(it.method, endpoint(it, withHost), it.statusLabel) }.map { (key, calls) ->
            AlertGroup(
                method = key.first,
                endpoint = key.second,
                status = key.third,
                count = calls.size,
                maxMs = calls.mapNotNull { it.durationMs }.maxOrNull(),
                slow = calls.any { it.slow },
                onlySlow = calls.all { it.onlySlow },
            )
        }
    }

    /** `crash: IllegalStateException`, `ANR`, `GET /3/movie/0 → 404 ×3`. */
    private fun alertItems(flow: FlowResult, redactor: Redactor): List<String> = buildList {
        flow.crash?.let { add(Markdown.cell("crash: " + CrashLog.label(it))) }
        if (flow.anr != null) add("ANR")
        groups(flow.network?.summary?.alerts.orEmpty()).forEach { group ->
            val outcome = if (group.onlySlow) "${group.maxMs} ms" else group.status
            add(Markdown.cell("${group.method} ${redactor.text(group.endpoint)} → $outcome") + if (group.count > 1) " ×${group.count}" else "")
        }
    }

    /** Las primeras alertas y, si hay más, `+3 más`. */
    private fun alertsCell(items: List<String>): String {
        if (items.isEmpty()) return "—"
        val shown = items.take(MAX_ALERTS_IN_CELL).joinToString(", ")
        return if (items.size > MAX_ALERTS_IN_CELL) "$shown, +${items.size - MAX_ALERTS_IN_CELL} más" else shown
    }

    private fun endpoint(alert: NetworkSummary.Alert, withHost: Boolean): String =
        (if (withHost) alert.host else "") + alert.endpoint

    private fun xml(text: String): String = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        // Lo que XML 1.0 no admite ni escapado: los controles y los dos no caracteres del final.
        .filter { it == '\t' || it == '\n' || it in ' '..'\uFFFD' }

    private fun seconds(millis: Long): Double = Math.round(millis / 100.0) / 10.0

    private fun quantity(n: Int, singular: String, plural: String): String = "$n ${if (n == 1) singular else plural}"
}
