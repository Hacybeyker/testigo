package testigo.android

import testigo.TestigoException
import testigo.process.CommandResult
import testigo.process.CommandRunner
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Un dispositivo según `adb devices -l`. [state] es `device` cuando está listo. */
data class AdbDevice(val serial: String, val state: String, val model: String?) {
    val ready: Boolean get() = state == "device"
}

/**
 * [user] es el usuario de Android que está en pantalla, donde Maestro abre la app. Casi siempre 0; otro si se cambió de usuario
 * en el dispositivo, o si es uno donde el 0 solo es del sistema (Android Automotive, algunas tablets).
 */
data class DeviceInfo(val serial: String, val model: String, val androidRelease: String, val sdk: Int?, val user: Int = MAIN_USER) {
    /** `emulator-5554 · Pixel 10 Pro · Android 16 (API 36)` y, si no es el principal, ` · usuario 10`. */
    val label: String
        get() = listOfNotNull(
            serial, model, "Android $androidRelease" + (sdk?.let { " (API $it)" } ?: ""), "usuario $user".takeIf { user != MAIN_USER },
        ).joinToString(" · ")
}

/** El usuario principal de Android. */
const val MAIN_USER = 0

/** Lo que el dispositivo dice de una app instalada. [uid] permite filtrar logcat a la app. */
data class InstalledPackage(val versionCode: Long?, val versionName: String?, val lastUpdateTime: String?, val uid: Int? = null)

/** Las operaciones de adb que necesita el runner, siempre contra un serial concreto (`-s`). */
class Adb(private val adb: Path, private val runner: CommandRunner) {

    val path: Path get() = adb

    fun devices(): List<AdbDevice> {
        val result = try {
            run(listOf("devices", "-l"), 30.seconds)
        } catch (e: TestigoException) {
            // Solo si se colgó: que adb no se pueda ejecutar no lo arregla reiniciar su servidor.
            throw if ("no terminó" in e.message.orEmpty()) TestigoException("${e.message} $RESTART_SERVER") else e
        }
        if (!result.ok) throw TestigoException("adb devices falló: ${result.output}\n$RESTART_SERVER")
        return AdbParsers.devices(result.stdout)
    }

    fun deviceInfo(serial: String): DeviceInfo {
        val result = shell(serial, "getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; $CURRENT_USER")
        val lines = result.stdout.lines().map { it.trim() }
        return DeviceInfo(
            serial = serial,
            model = lines.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: "modelo desconocido",
            androidRelease = lines.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: "?",
            sdk = lines.getOrNull(2)?.toIntOrNull(),
            user = lines.getOrNull(3)?.toIntOrNull() ?: MAIN_USER,
        )
    }

    /** null si la app no está instalada para [user], el que está en pantalla (ver [DeviceInfo.user]): ahí corren los flows. */
    fun installedPackage(serial: String, packageName: String, user: Int = MAIN_USER): InstalledPackage? {
        val dump = shell(serial, "dumpsys package $packageName")
        // De una app que no está también contesta con 0: un error no quiere decir que falte.
        if (!dump.ok) throw TestigoException("$serial no contestó si tiene instalada $packageName: ${dump.reason}")
        return AdbParsers.installedPackage(dump.stdout, packageName, user)
    }

    /** `-r` reemplaza, `-t` acepta builds de prueba y `-d` permite bajar de versión, algo común entre builds de QA. */
    fun install(serial: String, apk: Path): CommandResult =
        run(listOf("-s", serial, "install", "-r", "-t", "-d", apk.toString()), 5.minutes)

    fun uninstall(serial: String, packageName: String): CommandResult =
        run(listOf("-s", serial, "uninstall", packageName), 2.minutes)

    fun shell(serial: String, command: String, timeout: Duration = 30.seconds): CommandResult =
        run(listOf("-s", serial, "shell", command), timeout)

    private fun run(args: List<String>, timeout: Duration): CommandResult = runner.run(listOf(adb.toString()) + args, timeout)

    companion object {
        /** Contesta el número del usuario que está en pantalla. */
        internal const val CURRENT_USER = "am get-current-user"

        private const val RESTART_SERVER = "El servidor de adb no responde: ciérralo con `adb kill-server` (corta otras corridas en marcha) y vuelve a correr."
    }
}

internal object AdbParsers {
    fun devices(output: String): List<AdbDevice> =
        output.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("List of devices") && !it.startsWith("*") }
            .mapNotNull { line ->
                val (serial, state, details) = (DEVICE_LINE.find(line) ?: OTHER_STATE.find(line))?.destructured ?: return@mapNotNull null
                val model = details.split(Regex("\\s+")).firstOrNull { it.startsWith("model:") }?.removePrefix("model:")?.replace('_', ' ')
                AdbDevice(serial, state, model)
            }

    /**
     * Serial, estado y detalles. Se busca un estado conocido porque los dos pueden llevar espacios: el serial de la depuración
     * inalámbrica (`adb-1A2B3C (2)._adb-tls-connect._tcp`) y el estado `no permissions (missing udev rules?…)`.
     */
    private val DEVICE_LINE = Regex(
        "^(.+?)\\s+(device|offline|unauthorized|authorizing|connecting|no permissions|recovery|rescue|sideload|bootloader|host)(?:\\s+(.*))?$",
    )
    private val OTHER_STATE = Regex("^(\\S+)\\s+(\\S+)(?:\\s+(.*))?$")

    /** Cada usuario de Android tiene su propio uid para la misma app: `1010207` es la app 10207 en el usuario 10. */
    private const val UIDS_PER_USER = 100_000

    fun installedPackage(dumpsys: String, packageName: String, user: Int = MAIN_USER): InstalledPackage? {
        val start = dumpsys.indexOf("Package [$packageName]")
        if (start < 0) return null
        val section = dumpsys.substring(start)
        // Instalada solo para otro usuario (un perfil de trabajo, o la quitaron de este): está, pero no se puede abrir.
        if (Regex("(?m)^\\s*User $user:.*?\\binstalled=(true|false)").find(section)?.groupValues?.get(1) == "false") return null
        fun value(key: String): String? =
            Regex("(?m)^\\s*$key=([^\\n]*?)(\\s+\\w+=.*)?$").find(section)?.groupValues?.get(1)?.trim()
        return InstalledPackage(
            versionCode = value("versionCode")?.toLongOrNull(),
            versionName = value("versionName"),
            lastUpdateTime = value("lastUpdateTime"),
            uid = (value("userId") ?: value("appId"))?.toIntOrNull()?.let { user * UIDS_PER_USER + it },
        )
    }
}
