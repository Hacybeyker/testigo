package testigo.logs

/**
 * Una línea de `logcat -v threadtime`: `10-16 14:55:10.123  1234  1234 E AndroidRuntime: mensaje`. [stamp] (la hora, el
 * proceso y el hilo) es igual en todas las líneas de un mismo mensaje.
 */
internal data class LogLine(val stamp: String, val pid: String, val message: String) {
    companion object {
        private val FORMAT = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+(\d+)\s+\d+)\s+\w\s+.*?\s*:(?: (.*))?$""")

        fun parse(line: String): LogLine? = FORMAT.find(line)?.destructured?.let { (stamp, pid, message) -> LogLine(stamp, pid, message) }
    }
}

/** Lee el buffer de crashes de logcat (formato threadtime). */
internal object CrashLog {
    /** Entre la excepción que se lanzó y la que la causó, en el resumen. */
    const val CAUSE = " · causa: "

    private val EXCEPTION = Regex("""^[\w.$]+(Exception|Error|Throwable)\b.*""")

    /**
     * Solo las líneas del crash de [packageName]: las del proceso que dice `Process: <package>, PID` (Java/Kotlin)
     * o `>>> <package> <<<` (crash nativo). Un proceso propio de la app (`android:process=":push"`) lleva su nombre detrás:
     * `<package>:push`. Con otro nombre (`android:process="com.otro"`) no hay cómo reconocerlo por el texto: esos llegan en
     * [appPids]. null si la app no crasheó.
     */
    fun extract(buffer: String, packageName: String, appPids: Set<String> = emptySet()): String? {
        val lines = buffer.lines()
        val process = Regex.escape(packageName) + """(:[\w.]+)?"""
        val header = Regex("Process: $process,|>>> $process <<<")
        val pids = pids(lines.filter { header.containsMatchIn(it) }) + appPids
        return lines.filter { LogLine.parse(it)?.pid in pids }.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun pids(lines: List<String>): Set<String> = lines.mapNotNull { LogLine.parse(it)?.pid }.toSet()

    /**
     * La excepción del primer crash (`java.lang.IllegalStateException: …`) y, si es otra, la que la causó; o la señal de un
     * crash nativo y su mensaje. La excepción es la línea que sigue a `Process:`: en un build ofuscado su nombre no dice
     * que lo es (`b4.f: HTTP 500`).
     */
    fun summary(crash: String): String {
        val messages = crash.lines().mapNotNull { LogLine.parse(it)?.message?.trim() }
        val header = messages.indexOfFirst { it.startsWith("Process: ") }
        val trace = messages.drop(header + 1).takeWhile { !it.startsWith("FATAL EXCEPTION") }
        val exception = trace.firstOrNull()?.takeIf { header >= 0 && it.isNotEmpty() } ?: messages.firstOrNull { EXCEPTION.matches(it) }
        if (exception != null) {
            // Android suele repetir la causa en el mensaje (`Unable to start activity …: java.lang.IllegalStateException: …`).
            val cause = trace.lastOrNull { it.startsWith(CAUSED_BY) }?.removePrefix(CAUSED_BY)?.takeIf { it !in exception }
            return exception + cause?.let { CAUSE + it }.orEmpty()
        }
        val signal = messages.firstOrNull { it.startsWith("signal ") } ?: return "la app se cerró inesperadamente"
        return listOfNotNull(signal, messages.firstOrNull { it.startsWith("Abort message: ") }).joinToString(" · ")
    }

    /** Lo que cabe en una celda: `IllegalStateException`, la de la causa si se conoce, o `signal 6 (SIGABRT)`. */
    fun label(summary: String): String = when {
        summary.startsWith("signal ") -> summary.substringBefore(',')
        else -> summary.substringAfter(CAUSE).substringBefore(':').substringAfterLast('.')
    }

    private const val CAUSED_BY = "Caused by: "
}
