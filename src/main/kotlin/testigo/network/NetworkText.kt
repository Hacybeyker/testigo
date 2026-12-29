package testigo.network

import testigo.redact.Redactor
import testigo.util.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * `network.txt`: cada llamada del flow en texto plano, para leerla sin Chrome ni otra herramienta.
 * Los bodies JSON van re-indentados, sin cambiar ningún valor. Una llamada fallida termina con su `curl` ([Curl]).
 * Recibe las transacciones ya sanitizadas.
 */
object NetworkText {
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    internal const val PENDING = "Sin respuesta registrada: seguía en curso al terminar el flow, o la app no leyó la respuesta."
    internal const val CACHED = "Desde la caché de la app: no salió a la red."
    private const val SEPARATOR = "────────────────────────────────────────────────────────────"

    fun render(
        transactions: List<NetworkTransaction>,
        summary: NetworkSummary,
        /** El que sanitizó [transactions]. */
        redactor: Redactor,
        zone: ZoneId = ZoneId.systemDefault(),
        source: NetworkSource = NetworkSource.CHUCKER,
    ): String = buildString {
        // Se listan todas; el resumen y las alertas cuentan solo las de network.hosts.
        appendLine(NetworkSummary.of(transactions, emptyList(), summary.slowMs).headline())
        if (summary.hosts.isNotEmpty()) appendLine("Resumen de ${summary.hosts.joinToString(", ")}: ${summary.headline()}")
        appendLine(
            if (redactor.active) {
                "${source.clock} Datos sensibles como *** y valores de las variables de los flows como ****."
            } else {
                "${source.clock} Sin sanitizar: headers y bodies ${source.raw}."
            },
        )
        transactions.forEachIndexed { index, t ->
            appendLine()
            appendLine(SEPARATOR)
            val status = NetworkSummary.label(t.responseCode, t.pending, t.cancelled)
            val time = t.requestDate?.let { TIME.format(Instant.ofEpochMilli(it).atZone(zone)) } ?: "--:--:--"
            val flags = listOfNotNull(
                "ERROR".takeIf { t.failed },
                "LENTA".takeIf { (t.durationMs ?: 0) >= summary.slowMs },
                "CANCELADA".takeIf { t.cancelled && t.responseCode != null },
                "INCOMPLETA".takeIf { t.incomplete },
                "CACHÉ".takeIf { t.cached },
            ).joinToString(" ")
            appendLine("#${index + 1}  ${t.method ?: "GET"}  $status  ${t.durationMs?.let { "$it ms" } ?: "-"}  $time  $flags".trimEnd())
            appendLine(t.url.orEmpty())
            t.graphQlOperationName?.let { appendLine("Operación: $it") }
            t.error?.let { appendLine("Error: $it") }
            if (t.graphQlErrors) appendLine("Error: ${GraphQl.FAILED}, en el body de la respuesta")
            if (t.pending) appendLine(PENDING)
            if (t.cached) appendLine(CACHED)
            section("Request headers", headers(t.requestHeaders))
            section("Request body", body(t.requestBody, t.requestContentType, t.requestBodyEncoded, image = false, t.requestPayloadSize, t.requestGap))
            section("Response headers", headers(t.responseHeaders))
            section(
                "Response body" + (t.responseContentType?.let { " ($it)" } ?: ""),
                body(t.responseBody, t.responseContentType, t.responseBodyEncoded, t.responseHasImage, t.responsePayloadSize, t.responseGap),
            )
            // Con un body raro, el leak scan puede ver algo en el curl que arriba no: un extra no debe dejar la evidencia no apta.
            if (t.failed || t.pending || t.cancelled) Curl.of(t)?.takeIf { !redactor.active || redactor.leaks(it.command).isEmpty() }?.let { curl(it, redactor.active) }
        }
        if (summary.unread.isNotEmpty()) {
            appendLine()
            appendLine(SEPARATOR)
            summary.unread.forEach { appendLine("Sin leer: ${it.connections} ${if (it.connections == 1L) "conexión" else "conexiones"} a ${it.host} · ${it.reason}") }
        }
    }.trimEnd() + "\n"

    private fun StringBuilder.section(title: String, lines: List<String>) {
        appendLine()
        appendLine(title)
        lines.forEach { appendLine("  $it") }
    }

    /** Sin sangría, para copiarlo tal cual: dentro de un body de varias líneas, los espacios serían parte de él. */
    private fun StringBuilder.curl(curl: CurlCommand, redacted: Boolean) {
        val notes = listOfNotNull(
            curl.missing?.let { "falta el body: $it" },
            curl.hidden.takeIf { it.isNotEmpty() }?.let { "Chucker ocultó ${it.joinToString(" y ")}: escribe su valor en lugar de ${Curl.HIDDEN}" },
            "cambia cada *** y **** por su valor".takeIf { redacted && Redactor.MASK in curl.command },
        )
        appendLine()
        appendLine("Para repetirla con curl" + if (notes.isEmpty()) "" else notes.joinToString("; ", " (", ")"))
        appendLine(curl.command)
    }

    private fun headers(headers: List<Header>): List<String> =
        if (headers.isEmpty()) listOf("(ninguno registrado)") else headers.map { "${it.name}: ${it.value}" }

    private fun body(text: String?, contentType: String?, encoded: Boolean, image: Boolean, size: Long?, gap: String?): List<String> =
        when {
            image -> listOf("(imagen: no se incluye)")
            encoded -> listOf("(${BodyGap.notText(size)})")
            text.isNullOrEmpty() -> if (gap == null) listOf("(vacío)") else emptyList()
            else -> {
                val looksJson = contentType?.contains("json", ignoreCase = true) == true || text.trimStart().firstOrNull() in setOf('{', '[')
                ((if (looksJson) Json.prettyPrint(text) else null) ?: text).lines()
            }
        } + listOfNotNull(gap?.let { "($it)" })
}
