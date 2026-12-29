package testigo.network.proxy

import testigo.android.Adb
import testigo.artifact.ArtifactInfo
import testigo.artifact.UserCertificates
import testigo.util.shellQuote
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/** Lo que se aprendió de cada dominio en esta corrida: un flow no repite el fallo que ya tuvo otro. */
internal class ProxyMemory {
    val opaque = ConcurrentHashMap<String, Unread>()
    val read: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val rejections = ConcurrentHashMap<String, Int>()

    /**
     * Anota un rechazo de [host]. true si ya no hay que intentarlo: al primero, si la app llegó a mirar el certificado
     * ([looked]). Si cortó sin decir nada, al segundo: uno suelto es la app que se cierra o cancela la llamada. Y si el dominio
     * ya se leyó, al tercero: ahí es otro cliente de la misma app que no acepta el certificado.
     */
    fun rejected(host: String, looked: Boolean): Boolean {
        val limit = if (host in read) 3 else if (looked) 1 else 2
        return rejections.merge(host, 1, Int::plus)!! >= limit
    }
}

/** Lo que decide cómo se puede leer su HTTPS y cuánto se mira. */
internal data class ProxyDevice(val root: Boolean, val emulator: Boolean) {
    companion object {
        /** El serial no alcanza: un teléfono también puede llegar por un túnel local, y un emulador, por la red. */
        fun of(adb: Adb, serial: String): ProxyDevice {
            val lines = adb.shell(serial, "id -u; getprop ro.kernel.qemu; getprop ro.boot.qemu; getprop ro.hardware").stdout.lines().map { it.trim() }
            val emulator = serial.startsWith("emulator-") || lines.drop(1).take(2).any { it == "1" } || lines.getOrNull(3) in EMULATED
            return ProxyDevice(root = lines.firstOrNull() == "0", emulator)
        }

        private val EMULATED = setOf("goldfish", "ranchu", "vbox86", "cutf_cvm")
    }
}

/**
 * Lo que vale para todos los flows de una corrida con `--network proxy`: la autoridad de esta máquina y si la app le va a creer.
 *
 * - Con adbd como root (un emulador sin Play Store, después de `adb root`), la autoridad se suma a las del sistema durante
 *   cada flow y vale para cualquier build.
 * - Si no, hace falta que alguien la haya instalado en el dispositivo y que el build acepte las del usuario. Si el build no
 *   las acepta, no se intenta leer HTTPS: la app perdería llamadas para nada.
 */
class ProxySession private constructor(
    internal val authority: CertificateAuthority,
    internal val root: Boolean,
    internal val sealed: Boolean,
    internal val emulator: Boolean,
    private val installed: Path,
    private val installation: String,
    val warnings: List<String>,
) {
    internal val memory = ProxyMemory()

    /** La app aceptó el certificado: en esta máquina ya no hace falta avisar cómo se instala. */
    internal fun accepted() {
        if (root || known(installed, installation)) return
        runCatching { installed.writeText((lines(installed) + installation).joinToString("\n", postfix = "\n")) }
    }

    companion object {
        const val FOLDER = "proxy"
        private const val INSTALLED = "dispositivos"

        fun prepare(adb: Adb, serial: String, sdk: Int?, app: ArtifactInfo, hosts: List<String>, home: Path): ProxySession {
            val dir = home.resolve(FOLDER)
            val authority = CertificateAuthority.load(dir)
            val device = runCatching { ProxyDevice.of(adb, serial) }.getOrDefault(ProxyDevice(root = false, emulator = serial.startsWith("emulator-")))
            val (root, emulator) = device
            // Antes de Android 7, todas las apps aceptan los certificados del usuario.
            val accepts = (sdk != null && sdk < 24) || UserCertificates.accepted(app.artifact.path, app.debuggable) != false
            val installed = dir.resolve(INSTALLED)
            val installation = "$serial ${authority.androidName}"
            val warnings = buildList {
                when {
                    root -> Unit
                    !accepts -> add(
                        "${app.packageName} no acepta certificados instalados por el usuario: de HTTPS solo se va a saber a qué dominios llamó. " +
                            (if (emulator) "Ejecuta adb -s ${shellQuote(serial)} root antes de la corrida (en un emulador sin Play Store) o agrega" else "Agrega") +
                            " network_security_config al build de debug: docs/USO.md, «Red sin Chucker».",
                    )
                    !known(installed, installation) -> add(
                        "si el certificado de testigo no está instalado en $serial, la primera llamada a cada dominio va a fallar. Se instala una vez: " +
                            "adb -s ${shellQuote(serial)} push ${shellQuote(dir.resolve(CertificateAuthority.CERTIFICATE_FILE).toString())} /sdcard/Download/ y sigue los pasos de docs/USO.md, «Red sin Chucker».",
                    )
                }
                if (!emulator && hosts.isEmpty()) add("en un teléfono, el proxy solo lee los dominios de network.hosts, para no tocar tus otras apps: agrégalos en testigo.yaml.")
            }
            return ProxySession(authority, root, sealed = !root && !accepts, emulator, installed, installation, warnings)
        }

        /** Para doctor: si ya se leyó HTTPS en ese dispositivo con la autoridad de esta máquina. null si todavía no hay una. */
        fun knownDevice(home: Path, serial: String): Boolean? =
            CertificateAuthority.existing(home.resolve(FOLDER))?.let { known(home.resolve(FOLDER).resolve(INSTALLED), "$serial ${it.androidName}") }

        fun certificate(home: Path): Path = home.resolve(FOLDER).resolve(CertificateAuthority.CERTIFICATE_FILE)

        private fun known(file: Path, installation: String) = installation in lines(file)
        private fun lines(file: Path): List<String> = if (file.isRegularFile() && Files.isReadable(file)) file.readLines().filter { it.isNotBlank() } else emptyList()
    }
}
