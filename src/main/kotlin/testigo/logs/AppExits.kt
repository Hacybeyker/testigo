package testigo.logs

/**
 * Lee `dumpsys activity exit-info <package>` (desde Android 11): por qué terminó cada proceso de la app. Sirve para los
 * cierres que no dejan un crash: `System.exit`, una señal del sistema o la falta de memoria.
 */
internal object AppExits {
    /** `dumpsys activity exit-info` existe desde Android 11. */
    const val MIN_SDK = 30

    /** Con esta importancia o menos, el proceso estaba a la vista: 100 al frente, 200 visible. */
    private const val VISIBLE = 200

    private val ENTRY = Regex(
        """timestamp=(\S+ \S+) pid=(\d+).*?reason=(\d+) \(.*?status=(-?\d+).*?importance=(\d+)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** [id] es la hora y el pid. */
    data class Exit(val id: String, val reason: Int, val status: Int, val importance: Int)

    /** Del más nuevo al más viejo, como lo dice Android. */
    fun parse(dump: String): List<Exit> = dump.split("ApplicationExitInfo #").drop(1).mapNotNull { entry ->
        val (time, pid, reason, status, importance) = ENTRY.find(entry)?.destructured ?: return@mapNotNull null
        Exit("$time $pid", reason.toInt(), status.toInt(), importance.toInt())
    }

    /**
     * Por qué se cerró la app durante el flow. null si no se cerró o si no dice nada nuevo: un crash y un ANR ya se
     * reconocen aparte, y «lo pidió el usuario» es Maestro al abrirla o cerrarla.
     */
    fun explain(exits: List<Exit>): String? = exits.filter { it.importance <= VISIBLE }.firstNotNullOfOrNull { exit ->
        when (exit.reason) {
            1 -> "la app se cerró sola, sin un crash (System.exit, código ${exit.status})"
            2 -> "la app terminó por la señal ${exit.status}, sin un crash: la cerró el sistema, casi siempre por falta de memoria, o ella misma"
            3 -> "Android cerró la app por falta de memoria en el dispositivo"
            7 -> "la app no llegó a arrancar"
            12 -> "Android cerró la app porque terminó otro proceso del que dependía"
            else -> null
        }
    }
}
