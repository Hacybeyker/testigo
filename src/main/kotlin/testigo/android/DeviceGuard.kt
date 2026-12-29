package testigo.android

import testigo.TestigoException
import testigo.process.CommandResult
import testigo.util.shellQuote
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Lo que testigo encontró en el dispositivo antes de un flow. */
data class DeviceCheck(
    /** null si el dispositivo está listo. Si no, por qué no se puede correr el flow: es del entorno, no de la app. */
    val problem: String? = null,
    /** El dispositivo se reinició desde la última revisión. */
    val restarted: Boolean = false,
    /** Lo que testigo hizo para dejarlo listo, como encender la pantalla. */
    val notes: List<String> = emptyList(),
)

/**
 * Cuida que el dispositivo esté en condiciones antes y después de cada flow, para que un fallo del entorno no se confunda con
 * un defecto de la app. Una interfaz para poder probar el ejecutor sin dispositivo.
 */
interface DeviceGuard {
    /** Espera a que el dispositivo esté listo y con la pantalla encendida y desbloqueada. */
    fun beforeFlow(): DeviceCheck

    /** Después del flow: true si el dispositivo se reinició, o dejó de responder, mientras corría. */
    fun restartedDuringFlow(): Boolean

    /** La pantalla está apagada: después de un flow que falló, puede ser la causa. */
    fun screenOff(): Boolean = false
}

/**
 * [DeviceGuard] con adb.
 * - Listo: `sys.boot_completed` en 1 y la app resuelta por el Package Manager. Tras un reinicio, `adb shell` falla un rato
 *   (`Can't find service: package`) y `am start` dice que la Activity no existe: sin esta espera, el primer flow tras el
 *   reinicio falla por culpa del entorno. `cmd package resolve-activity` existe desde Android 7 (API 24): con [sdk] menor
 *   solo se espera a que el Package Manager vea la app.
 * - Reinicio: compara el `boot_id` del kernel entre flows. Cambia solo si el dispositivo se reinició.
 * - Pantalla: la enciende si está apagada (o con el salvapantallas puesto) y descarta el keyguard de deslizar. Un bloqueo con
 *   PIN, patrón o contraseña no se puede saltar: se dice y se detiene la corrida.
 */
class AdbDeviceGuard(
    private val adb: Adb,
    private val serial: String,
    private val packageName: String,
    /** Versión de Android del dispositivo (API); null si no se sabe. */
    private val sdk: Int? = null,
    /** El usuario de Android donde corren los flows (ver [DeviceInfo.user]). */
    private val user: Int = MAIN_USER,
    private val readyTimeout: Duration = 3.minutes,
    private val pollInterval: Duration = 2.seconds,
    /** Cuánto se insiste en que Android resuelva una Activity de la app antes de aceptar que no tiene ninguna. */
    private val activityGrace: Duration = 15.seconds,
    /** Se llama una vez por revisión, solo si hay que esperar, con el motivo: la espera puede durar [readyTimeout]. */
    private val onWait: (String) -> Unit = {},
    private val sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : DeviceGuard {
    private var knownBoot: String? = null

    override fun beforeFlow(): DeviceCheck {
        val start = now()
        var pathOkSince: Long? = null
        var waiting: String
        var boot: String?
        var opens = true
        var announced = false
        while (true) {
            boot = bootId()
            waiting = when {
                boot == null -> "adb no responde"
                !bootCompleted() -> "Android todavía está arrancando"
                !hasPackage() -> "Android todavía no ve $packageName (¿se desinstaló?)"
                else -> {
                    val since = pathOkSince ?: now().also { pathOkSince = it }
                    opens = resolvesActivity()
                    if (opens || now() - since >= activityGrace.inWholeMilliseconds) break else "Android todavía no resuelve $packageName"
                }
            }
            if (now() - start >= readyTimeout.inWholeMilliseconds) {
                return DeviceCheck(
                    problem = "$serial no estuvo listo en $readyTimeout: $waiting. No es un defecto de la app: " +
                        if (boot == null) {
                            "revisa el cable o la red, reinicia adb con `adb kill-server` y vuelve a correr."
                        } else {
                            "espera a que el dispositivo termine de arrancar, o reinícialo, y vuelve a correr."
                        },
                )
            }
            if (!announced) onWait(waiting)
            announced = true
            sleep(pollInterval)
        }
        val restarted = knownBoot != null && boot != knownBoot
        knownBoot = boot
        val notes = mutableListOf<String>()
        if (!opens) notes += "Android no encuentra qué pantalla de $packageName abrir: si el flow falla en launchApp, es por eso"
        val problem = prepareScreen(notes)
        return DeviceCheck(problem, restarted, notes)
    }

    override fun restartedDuringFlow(): Boolean {
        repeat(3) { attempt ->
            val boot = bootId()
            if (boot != null) {
                val changed = knownBoot != null && boot != knownBoot
                if (changed) knownBoot = boot
                return changed
            }
            if (attempt < 2) sleep(1.seconds)
        }
        // Sin respuesta de adb al terminar: casi siempre es un reinicio en curso, y ya se avisa aquí. El boot_id de ahora no se
        // conoce: la próxima revisión lo toma como referencia, y no vuelve a avisar del mismo reinicio como «antes de este flow».
        knownBoot = null
        return true
    }

    override fun screenOff(): Boolean = !awake()

    /** null si la pantalla quedó encendida y sin keyguard; si no, por qué no se puede seguir. */
    private fun prepareScreen(notes: MutableList<String>): String? {
        if (!awake()) {
            shell("input keyevent KEYCODE_WAKEUP")
            notes += "la pantalla estaba apagada: la encendí"
            sleep(1.seconds)
        }
        val keyguard = keyguard()
        if (keyguard.showing != true) return null
        // Con `secure=true` el keyguard es de PIN, patrón o contraseña: `wm dismiss-keyguard` no lo quita, no se intenta.
        if (keyguard.secure != true) {
            shell("wm dismiss-keyguard")
            // La animación puede tardar en un dispositivo lento o recién arrancado.
            repeat(DISMISS_CHECKS) {
                sleep(500.milliseconds)
                if (keyguard().showing != true) {
                    notes += "quité el bloqueo de pantalla (deslizar)"
                    return null
                }
            }
        }
        if (keyguard.secure == false) {
            return "$serial sigue con la pantalla bloqueada: no pude quitar el bloqueo de deslizar. Desbloquéalo a mano y vuelve a correr."
        }
        return "$serial tiene un bloqueo de pantalla con PIN, patrón o contraseña, y testigo no puede desbloquearlo. " +
            "Desbloquéalo, o quítalo en el dispositivo de pruebas (adb -s ${shellQuote(serial)} shell locksettings clear --old <PIN>) y vuelve a correr."
    }

    private fun shell(command: String): CommandResult? =
        try {
            adb.shell(serial, command, 20.seconds)
        } catch (e: TestigoException) {
            null
        }

    private fun bootId(): String? =
        shell("cat /proc/sys/kernel/random/boot_id")?.takeIf { it.ok }?.stdout?.trim()?.takeIf { it.isNotEmpty() }

    private fun bootCompleted(): Boolean = shell("getprop sys.boot_completed")?.stdout?.trim() == "1"

    private fun hasPackage(): Boolean = shell("pm path " + (if (user == MAIN_USER) "" else "--user $user ") + packageName)?.let { it.ok && "package:" in it.stdout } == true

    /** `resolve-activity` contesta `No activity found` con código 0 cuando no resuelve: se mira el contenido. */
    private fun resolvesActivity(): Boolean {
        if (sdk != null && sdk < RESOLVE_ACTIVITY_MIN_SDK) return true
        val result = shell("cmd package resolve-activity --brief $packageName") ?: return false
        return result.ok && result.stdout.lines().any { Regex("^[\\w.$]+/\\S+$").matches(it.trim()) }
    }

    /** Si no se puede saber, se asume despierto: no se le manda una tecla a un dispositivo que lo está. */
    private fun awake(): Boolean {
        val states = shell("dumpsys power | grep mWakefulness=")?.stdout.orEmpty()
        val values = Regex("mWakefulness=(\\w+)").findAll(states).map { it.groupValues[1] }.toList()
        return values.none { it in ASLEEP }
    }

    /** Lo que `dumpsys window policy` dice del keyguard; cada dato es null si esa versión de Android no lo imprime. */
    private data class Keyguard(val showing: Boolean?, val secure: Boolean?)

    /**
     * Del bloque `KeyguardServiceDelegate`. `secure=` está en versiones anteriores de Android; Android 17 ya no lo imprime
     * (solo `simSecure=`, que es el PIN de la SIM, y no cuenta). Se lee el volcado entero para sacar los dos datos de una
     * sola lectura.
     */
    private fun keyguard(): Keyguard {
        val policy = shell("dumpsys window policy")?.stdout.orEmpty()
        fun flag(name: String) = Regex("\\b$name=(true|false)").find(policy)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        return Keyguard(showing = flag("showing"), secure = flag("secure"))
    }

    private companion object {
        /** `cmd package resolve-activity` llegó con Android 7. */
        const val RESOLVE_ACTIVITY_MIN_SDK = 24

        /** Cada una, medio segundo después de la anterior. */
        const val DISMISS_CHECKS = 10

        /**
         * Lo que no es `Awake`. `mWakefulness` sale como nombre (`Asleep`) y como número (`0`) según la sección del dumpsys;
         * `Dreaming` (2) es el salvapantallas, que tapa la app: una tecla lo quita.
         */
        val ASLEEP = setOf("Asleep", "Dreaming", "Dozing", "0", "2", "3")
    }
}

/**
 * Antes de instalar, espera a que Android termine de arrancar: adb dice `device` bastante antes de que el Package Manager
 * responda, y con un emulador recién abierto la instalación falla con `Can't find service: package`.
 */
class BootWait(
    private val adb: Adb,
    private val serial: String,
    private val timeout: Duration = 3.minutes,
    private val pollInterval: Duration = 2.seconds,
    private val sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** [onWait] se llama una vez, solo si hay que esperar. */
    fun await(onWait: () -> Unit) {
        val start = now()
        if (booted()) return
        onWait()
        while (!booted()) {
            if (now() - start >= timeout.inWholeMilliseconds) {
                throw TestigoException("$serial no terminó de arrancar en $timeout. Espera a ver su pantalla de inicio, o reinícialo, y vuelve a correr.")
            }
            sleep(pollInterval)
        }
    }

    private fun booted(): Boolean {
        val lines = try {
            adb.shell(serial, "getprop sys.boot_completed; pm path android").stdout.lines().map { it.trim() }
        } catch (_: TestigoException) {
            // Mientras arranca puede no contestar: todavía no.
            return false
        }
        return lines.firstOrNull() == "1" && lines.any { it.startsWith("package:") }
    }
}
