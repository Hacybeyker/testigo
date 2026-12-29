package testigo.preflight

import testigo.TestigoException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * Lo que hay que saber del lugar de la evidencia antes de correr: que haya espacio, ahí y en la carpeta temporal, por donde pasa
 * todo; y que no sea una carpeta que se sincroniza con internet.
 */
class EvidencePlace(
    private val evidence: Path,
    private val temp: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val home: Path = Path.of(System.getProperty("user.home")),
    /** Bytes libres en el disco de una carpeta que existe; null si no se sabe. */
    private val free: (Path) -> Long? = ::usable,
) {
    /**
     * Por qué no se puede correr un flow, o null. Con la carpeta temporal llena, lo que contesta adb llega cortado, y parece que
     * el dispositivo falló.
     */
    fun problem(): String? = lowest()?.takeIf { it.bytes < MIN_FREE }?.let { "${it.says()}. Libera espacio y vuelve a correr." }

    /** Lo que conviene saber, sin detener la corrida. */
    fun warnings(): List<String> = listOfNotNull(
        lowest()?.takeIf { it.bytes < LOW_FREE }?.let { "${it.says()}: puede no alcanzar, sobre todo con video." },
        cloud()?.let { "La evidencia va a una carpeta que $it sube a internet, y trae datos de la app: elige otra con --out o evidence.dir." },
    )

    /** @throws TestigoException si hay un [problem]. */
    fun check() {
        problem()?.let { throw TestigoException(it) }
    }

    private class Space(val name: String, val folder: Path, val bytes: Long) {
        fun says() = "Quedan ${bytes / MEGA} MB libres en el disco de $name ($folder)"
    }

    private fun lowest(): Space? = listOf("la evidencia" to evidence, "la carpeta temporal" to temp)
        .mapNotNull { (name, folder) -> free(existing(folder))?.let { Space(name, folder, it) } }
        .minByOrNull { it.bytes }

    /** El servicio que sincroniza la carpeta de la evidencia, por su ruta de verdad y por la que se pidió; null si ninguno. */
    private fun cloud(): String? {
        val real = runCatching { existing(evidence).toRealPath() }.getOrNull()
        return listOfNotNull(evidence.toAbsolutePath().normalize(), real).firstNotNullOfOrNull { path ->
            val inside = listOf(home, runCatching { home.toRealPath() }.getOrDefault(home)).firstOrNull(path::startsWith)?.relativize(path) ?: return@firstNotNullOfOrNull null
            val names = inside.map { it.toString() }
            when {
                names.take(2) == listOf("Library", "Mobile Documents") -> "iCloud"
                names.take(2) == listOf("Library", "CloudStorage") -> names.getOrNull(2)?.let(::service) ?: "la nube"
                else -> names.firstOrNull()?.takeIf { it == "Dropbox" || it == "Google Drive" || it.startsWith("OneDrive") }?.let(::service)
            }
        }
    }

    /** `GoogleDrive-qa@empresa.com` → `Google Drive`: el nombre de la carpeta lleva la cuenta. */
    private fun service(folder: String): String = when {
        folder.startsWith("GoogleDrive") || folder.startsWith("Google Drive") -> "Google Drive"
        folder.startsWith("OneDrive") -> "OneDrive"
        folder.startsWith("Dropbox") -> "Dropbox"
        else -> folder.substringBefore('-')
    }

    companion object {
        private const val MEGA = 1024L * 1024

        /** Un flow sin video deja unos pocos MB. */
        private const val MIN_FREE = 50 * MEGA

        /** Diez minutos de video a 4 Mbps son 300 MB. */
        private const val LOW_FREE = 500 * MEGA

        private fun existing(folder: Path): Path = generateSequence(folder.toAbsolutePath()) { it.parent }.first { it.exists() || it.parent == null }

        /** Un disco que dice tener 0 bytes en total no sabe contestar. */
        private fun usable(folder: Path): Long? = runCatching { Files.getFileStore(folder).takeIf { it.totalSpace > 0 }?.usableSpace }.getOrNull()
    }
}
