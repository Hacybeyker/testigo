package testigo.policy

/**
 * Entorno que el runner fija en cada proceso de Maestro, sin depender del shell del dev.
 * Comprobado con un firewall de salida (LuLu) sobre Maestro 2.11.0: con estas variables, Maestro no sale de la máquina.
 * En 2.14.0, con un proxy que anota cada intento: sin ellas busca github.com y PostHog; con ellas, nada.
 */
object MaestroEnvironment {
    val REQUIRED: Map<String, String> = linkedMapOf(
        // Sin analytics (PostHog).
        "MAESTRO_CLI_NO_ANALYTICS" to "1",
        // Oculta el aviso de versión nueva. Por sí sola no evita la consulta.
        "MAESTRO_DISABLE_UPDATE_CHECK" to "true",
        // La consulta de versión llama igual a api.copilot.mobile.dev al iniciar.
        // Con una URL local falla sin salir de la máquina.
        "MAESTRO_API_URL" to "http://127.0.0.1:9",
        // Los comandos de IA usan la sesión de `maestro login` y esta URL, aunque no haya ninguna clave en el entorno.
        "MAESTRO_CLOUD_API_URL" to "http://127.0.0.1:9",
        // Oculta el aviso que invita a usar Maestro Cloud.
        "MAESTRO_CLI_ANALYSIS_NOTIFICATION_DISABLED" to "true",
    )

    private const val PREFIX = "MAESTRO_"
    private const val JVM_OPTIONS = "MAESTRO_OPTS"

    /** La JVM las aplica después de la línea de comandos: un proxy que venga aquí ganaría. */
    private const val LAST_OPTIONS = "_JAVA_OPTIONS"

    /** La lee la JVM, sin pasar por el script de arranque de Maestro. */
    private const val TOOL_OPTIONS = "JAVA_TOOL_OPTIONS"

    /**
     * Un proxy local donde no escucha nadie: lo que Maestro o el JavaScript de un flow pidan por HTTP o HTTPS a otra máquina
     * falla ahí, aunque la revisión de los flows no lo haya visto. Esta máquina va directo, y por ahí avisan los hooks del video:
     * a `localhost` la JVM le suma siempre `127.*` y `[::1]`, aunque `JAVA_OPTS` traiga otra lista. Un dominio que empiece con
     * `127.` también iría directo, y de ese se encarga la revisión, que exige la dirección exacta. Solo aquí, no en [REQUIRED]: `testigo setup` escribe esas
     * en el entorno de la terminal, y con este proxy el Maestro que se use a mano no podría descargar nada.
     */
    const val NO_NETWORK: String = "-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9 " +
        "-Dhttp.nonProxyHosts=localhost"

    /** Variables que habilitan envíos fuera de la máquina: la clave de los comandos de IA y la de Maestro Cloud. */
    private val REMOVED_PREFIXES = listOf("MAESTRO_CLI_AI_")
    private val REMOVED_NAMES = setOf("MAESTRO_CLOUD_API_KEY")

    /** Ajustes de Maestro y de su instalador: no son datos de un flow, y enmascarar un `60000` solo ensuciaría la evidencia. */
    private val SETTINGS = setOf(
        JVM_OPTIONS, "MAESTRO_DIR", "MAESTRO_VERSION", "MAESTRO_USE_GRAALJS", "MAESTRO_DRIVER_STARTUP_TIMEOUT", "MAESTRO_DEVICE_BOOT_TIMEOUT",
        "MAESTRO_CLI_LOG_PATTERN_CONSOLE", "MAESTRO_CLI_LOG_PATTERN_FILE",
    )

    fun isRemoved(name: String): Boolean = name in REMOVED_NAMES || REMOVED_PREFIXES.any { name.startsWith(it) }

    /** Modifica [env] en el lugar: quita las variables prohibidas y fija las obligatorias. */
    fun applyTo(env: MutableMap<String, String>) {
        env.keys.removeAll { isRemoved(it) }
        env.putAll(REQUIRED)
        // Al final: si se repite una propiedad, la JVM toma la última.
        env.append(JVM_OPTIONS)
        if (!env[LAST_OPTIONS].isNullOrBlank()) env.append(LAST_OPTIONS)
        // Con una comilla sin cerrar, el script de arranque pierde todas las opciones y abre Java igual. Solo entonces: con esta
        // variable la JVM agrega una línea a la salida.
        if (listOf("JAVA_OPTS", JVM_OPTIONS).any { name -> env[name].orEmpty().any { it in "'\"\\" } }) env.append(TOOL_OPTIONS)
    }

    private fun MutableMap<String, String>.append(name: String) {
        this[name] = listOfNotNull(this[name]?.takeIf { it.isNotBlank() }, NO_NETWORK).joinToString(" ")
    }

    /** Las variables de [current] que Maestro le pasa a cada flow: todas las `MAESTRO_*` (también `MAESTRO_OPTS`), salvo las que fija o quita el runner. */
    fun passedToFlows(current: Map<String, String>): Map<String, String> =
        current.filterKeys { it.startsWith(PREFIX) && it !in REQUIRED && !isRemoved(it) }

    /** Las de [passedToFlows] cuyo valor `--redact` enmascara: un flow las puede escribir en la app igual que las de `.env.testigo`. */
    fun toMask(current: Map<String, String>): Map<String, String> = passedToFlows(current) - SETTINGS

    /** Variables de [current] que el runner quitará. Solo nombres, para avisar en `--dry-run`. */
    fun removedFrom(current: Map<String, String>): List<String> = current.keys.filter { isRemoved(it) }.sorted()
}
