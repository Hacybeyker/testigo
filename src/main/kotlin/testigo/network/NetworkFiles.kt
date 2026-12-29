package testigo.network

import testigo.BuildInfo
import testigo.config.NetworkFormat
import testigo.redact.Redactor
import testigo.util.Json
import java.nio.file.Path
import kotlin.io.path.writeText

/** De dónde salieron las llamadas: cambia de quién es la hora y qué se le pudo escapar. */
enum class NetworkSource(val clock: String, val raw: String) {
    CHUCKER("Hora del dispositivo.", "tal como los guardó Chucker"),
    PROXY("Hora de esta máquina.", "tal como pasaron por el proxy de testigo"),
}

/** Conexiones a [host] que pasaron sin que se pudieran leer. */
data class UnreadHost(val host: String, val connections: Long, val reason: String)

/** Escribe la red de un flow, venga de donde venga: `network.txt`, `network.har` y `network-summary.json`. */
internal class NetworkFiles(private val hosts: List<String>, private val slowMs: Long, private val format: NetworkFormat) {

    /** Todo pasa antes por [redactor]. */
    fun write(
        dir: Path,
        calls: List<NetworkTransaction>,
        redactor: Redactor,
        source: NetworkSource,
        clock: ClockOffset?,
        note: String?,
        unread: List<UnreadHost> = emptyList(),
    ): NetworkOutcome {
        val transactions = calls.map { it.redacted(redactor) }
        val hidden = unread.map { it.copy(host = redactor.text(it.host)) }
        val summary = NetworkSummary.of(transactions, hosts.map(redactor::text), slowMs).copy(unread = hidden)
        val har = if (format.har) {
            dir.resolve("network.har").also { it.writeText(Json.write(Har.build(transactions, BuildInfo.VERSION))) }
        } else {
            null
        }
        val text = if (format.text) {
            dir.resolve("network.txt").also { it.writeText(NetworkText.render(transactions, summary, redactor, source = source)) }
        } else {
            null
        }
        val summaryFile = dir.resolve("network-summary.json").also { it.writeText(Json.write(summary.toJson())) }
        val byStep = transactions.mapIndexedNotNull { index, t ->
            t.requestDate?.let { NetworkCall(index + 1, t.method ?: "?", (t.path ?: "").substringBefore('?'), t.responseCode, t.durationMs, it, t.failed, t.pending) }
        }
        return NetworkOutcome(har, text, summaryFile, summary, note, summary.alertLines(), calls = byStep, clock = clock)
    }
}
