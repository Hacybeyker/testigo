package testigo.logs

/**
 * Lee los ANR (la app dejó de responder) del buffer `system` de logcat. No están en el de crashes ni entre los logs de la
 * app: los escribe el sistema, en un solo mensaje de varias líneas que empieza con `ANR in <proceso>`.
 */
internal object AnrLog {
    private val HEADER = Regex("""^ANR in (\S+?)(?: \((\S+?)/\S+\))?$""")

    /** `  43% 566/system_server: 25% user + 18% kernel`: una fila de lo que gastaba cada proceso del dispositivo. */
    private val CPU_ROW = Regex("""^\s*\+?[\d.]+% \d+/""")
    private const val REASON = "Reason: "

    /**
     * Las líneas de los ANR de [packageName], también los de un proceso suyo con otro nombre. null si no hubo. Se quitan las
     * filas de otros procesos: dirían qué más hay instalado en el dispositivo.
     */
    fun extract(buffer: String, packageName: String): String? {
        val messages = mutableListOf<MutableList<Pair<LogLine, String>>>()
        for (raw in buffer.lines()) {
            val line = LogLine.parse(raw) ?: continue
            val current = messages.lastOrNull()
            if (current != null && current.last().first.stamp == line.stamp && !HEADER.matches(line.message)) {
                current += line to raw
            } else {
                messages += mutableListOf(line to raw)
            }
        }
        return messages.filter { message -> isOf(message.map { it.first.message }, packageName) }
            .flatten()
            .filter { (line, _) -> !CPU_ROW.containsMatchIn(line.message) || packageName in line.message }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { it.second }
    }

    private fun isOf(message: List<String>, packageName: String): Boolean {
        val (process, component) = HEADER.find(message.first())?.destructured ?: return false
        return process == packageName || process.startsWith("$packageName:") || component == packageName ||
            message.any { it.startsWith(REASON) && " $packageName/" in it }
    }

    /** `Input dispatching timed out (… is not responding. Waited 5003ms for MotionEvent)`, sin el detalle del evento. */
    fun summary(anr: String): String =
        anr.lineSequence().mapNotNull { LogLine.parse(it)?.message }.firstOrNull { it.startsWith(REASON) }
            ?.removePrefix(REASON)?.replace(Regex("""(Waited \w+ for \w+)\(.*"""), "$1)")
            ?: "Android no dijo por qué"
}
