package testigo.setup

import testigo.TestigoException
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.process.ProcessCommandRunner
import testigo.util.sha256
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.moveTo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Los procesos de `testigo setup`. [interactive] comparte la terminal: el avance de curl y la licencia de sdkmanager
 * se ven y se responden ahí. Una interfaz para poder probar sin descargar nada.
 */
interface SetupShell {
    /** Devuelve el código de salida. */
    fun interactive(command: List<String>, env: Map<String, String> = emptyMap()): Int

    fun capture(command: List<String>, timeout: Duration = 2.minutes): CommandResult
}

class ProcessSetupShell(private val runner: CommandRunner = ProcessCommandRunner()) : SetupShell {
    override fun interactive(command: List<String>, env: Map<String, String>): Int {
        val process = try {
            ProcessBuilder(command).inheritIO().also { it.environment().putAll(env) }.start()
        } catch (e: IOException) {
            throw TestigoException("No se pudo ejecutar ${command.first().substringAfterLast('/')}: ${e.message}")
        }
        return process.waitFor()
    }

    override fun capture(command: List<String>, timeout: Duration): CommandResult = runner.run(command, timeout)
}

/** Un archivo para descargar, con el SHA-256 que tiene que tener. [disk]: los MB que hacen falta con lo que trae descomprimido. */
data class Download(val url: String, val sha256: String, val size: String?, val disk: Long = 0) {
    val fileName: String get() = url.substringAfterLast('/')
}

/** Descargas de `testigo setup`. Una interfaz para poder probar sin red. */
interface Fetcher {
    /** Deja [download] en [target] solo si su SHA-256 coincide. */
    fun fetch(download: Download, target: Path)

    /** Un archivo de texto chico, como la lista de SHA-256 de un release. */
    fun text(url: String): String
}

/**
 * Descarga con curl, que respeta el proxy de la terminal (`HTTPS_PROXY`), solo por HTTPS. El archivo se verifica
 * contra su SHA-256 antes de entregarlo: si no coincide, se borra sin usarlo.
 */
class CurlFetcher(
    private val shell: SetupShell,
    private val freeMegabytes: (Path) -> Long = { Files.getFileStore(it).usableSpace / 1_000_000 },
    private val pause: () -> Unit = { Thread.sleep(2_000) },
) : Fetcher {

    override fun fetch(download: Download, target: Path) {
        target.parent.createDirectories()
        requireSpace(target.parent, download.disk)
        val partial = target.resolveSibling(target.fileName.toString() + ".part")
        val command = listOf("curl", "-fL", "--progress-bar", "--proto", "=https", "--tlsv1.2") + TIME_LIMITS + listOf("-o", partial.toString(), download.url)
        val code = retrying { shell.interactive(command) }
        if (code != 0) {
            partial.deleteIfExists()
            throw TestigoException("No pude descargar ${download.url} (curl terminó con código $code). ${explain(code, target.parent)}")
        }
        val actual = partial.sha256()
        if (!actual.equals(download.sha256, ignoreCase = true)) {
            partial.deleteIfExists()
            throw TestigoException("El SHA-256 de ${download.fileName} no coincide: lo borré sin usarlo (llegó $actual, se esperaba ${download.sha256}).")
        }
        partial.moveTo(target, overwrite = true)
    }

    override fun text(url: String): String {
        var text = ""
        val code = retrying {
            val result = shell.capture(listOf("curl", "-fsSL", "--proto", "=https", "--tlsv1.2") + TIME_LIMITS + url)
            text = result.stdout
            result.exitCode
        }
        if (code != 0) throw TestigoException("No pude descargar $url (curl terminó con código $code). ${explain(code, null)}")
        return text
    }

    /** Un sistema de archivos que no sabe cuánto espacio queda dice 0, o falla: no por eso se deja de descargar. */
    private fun requireSpace(dir: Path, needed: Long) {
        val free = runCatching { freeMegabytes(dir) }.getOrDefault(0)
        if (free in 1 until needed) {
            throw TestigoException("Quedan $free MB en el disco de $dir y hacen falta unos $needed MB: libera espacio y vuelve a ejecutar testigo setup.")
        }
    }

    private fun retrying(attempt: () -> Int): Int {
        repeat(RETRIES) {
            val code = attempt()
            if (code == 0 || code == CANNOT_WRITE || code in UNKNOWN_CERTIFICATE) return code
            pause()
        }
        return attempt()
    }

    private fun explain(code: Int, dir: Path?): String = when (code) {
        CANNOT_WRITE -> "No pudo guardar el archivo: revisa si queda espacio en el disco y si puedes escribir en ${dir ?: "tu carpeta"}."
        in UNKNOWN_CERTIFICATE ->
            "No reconoce el certificado del servidor, y suele ser por el proxy de una empresa: pide el certificado a tu equipo de TI y apunta CURL_CA_BUNDLE a ese archivo."
        TIMEOUT -> "La red dejó de responder: revisa la conexión o el proxy (curl usa HTTPS_PROXY) y vuelve a intentarlo."
        else -> "Revisa la conexión o el proxy: curl usa HTTPS_PROXY."
    }

    private companion object {
        /** Sin esto, curl espera para siempre a una red que deja de responder. Una descarga lenta no se corta. */
        val TIME_LIMITS = listOf("--connect-timeout", "15", "--speed-limit", "1000", "--speed-time", "30")
        const val RETRIES = 2
        const val CANNOT_WRITE = 23
        const val TIMEOUT = 28
        val UNKNOWN_CERTIFICATE = setOf(60, 77)
    }
}

/**
 * Descomprime un zip con el sistema de archivos zip de Java, que conserva los permisos de cada archivo (los
 * ejecutables de `bin/` siguen siendo ejecutables). Rechaza rutas que salgan de [target].
 */
object Unzip {
    fun extract(zip: Path, target: Path) {
        val base = target.toAbsolutePath().normalize().createDirectories()
        FileSystems.newFileSystem(zip, mapOf("enablePosixFileAttributes" to "true")).use { fs ->
            val root = fs.getPath("/")
            Files.walk(root).use { entries ->
                entries.forEach { entry ->
                    val relative = root.relativize(entry).toString()
                    if (relative.isEmpty()) return@forEach
                    val out = base.resolve(relative).normalize()
                    if (!out.startsWith(base) || out == base) throw TestigoException("${zip.fileName} trae una ruta fuera de su carpeta: $relative")
                    if (Files.isDirectory(entry)) {
                        out.createDirectories()
                    } else {
                        out.parent.createDirectories()
                        Files.copy(entry, out, StandardCopyOption.REPLACE_EXISTING)
                        copyPermissions(entry, out)
                    }
                }
            }
        }
    }

    private fun copyPermissions(entry: Path, out: Path) {
        val _ = runCatching {
            val permissions = Files.getPosixFilePermissions(entry).toMutableSet()
            permissions += PosixFilePermission.OWNER_READ
            permissions += PosixFilePermission.OWNER_WRITE
            Files.setPosixFilePermissions(out, permissions)
        }
    }
}
