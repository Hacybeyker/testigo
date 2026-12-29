package testigo.setup

import testigo.TestigoException
import testigo.android.VersionOrder
import testigo.process.Cleanup
import testigo.util.deleteTree
import testigo.util.ensureDirectory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.Duration.Companion.minutes

/** Una carpeta de trabajo para una descarga: se borra al terminar, también si la corrida se corta con Ctrl+C. */
internal inline fun <T> withWorkDir(parent: Path, block: (Path) -> T): T {
    parent.ensureDirectory()
    val work = Files.createTempDirectory(parent, ".testigo-download-")
    Cleanup.register(work) { work.deleteTree() }
    try {
        return block(work)
    } finally {
        val _ = runCatching { work.deleteTree() }
        Cleanup.unregister(work)
    }
}

/**
 * Instala Maestro como lo hace su instalador oficial: `bin/` y `lib/` del zip quedan en [dir] (por defecto
 * `~/.maestro`). Sin root y sin tocar el perfil de la terminal: de eso se encarga [ShellEnv].
 */
class MaestroInstaller(private val downloader: Fetcher, private val progress: (String) -> Unit = {}) {

    /** El SHA-256 de maestro.zip para [version]: el fijado en testigo o el que publica el release. */
    fun sha256(version: String): String =
        MaestroRelease.pinnedSha256(version)
            ?: MaestroRelease.sha256From(downloader.text(MaestroRelease.checksumsUrl(version)))
            ?: throw TestigoException("El release cli-$version de Maestro no publica el SHA-256 de maestro.zip: no lo instalo.")

    /**
     * Devuelve el ejecutable instalado. [dir] puede ser una carpeta con otras cosas (`MAESTRO_DIR=~/.local`): reemplaza solo
     * los archivos de un Maestro anterior y, si alguno del mismo nombre no es suyo, no instala nada.
     */
    fun install(version: String, dir: Path): Path {
        val previous = jars(dir).any { it.name.startsWith("maestro-") }
        // bin/maestro carga todos los .jar de lib/: con otros ahí podría no arrancar.
        if (!previous && jars(dir).isNotEmpty()) throw TestigoException(foreign(dir, "lib/${jars(dir).first().name}"))
        val download = Download(MaestroRelease.zipUrl(version), sha256(version), MaestroRelease.size(version), MaestroRelease.DISK)
        return withWorkDir(dir) { work ->
            progress("Descargando ${download.url}")
            val zip = work.resolve("maestro.zip")
            downloader.fetch(download, zip)
            progress("SHA-256 verificado. Descomprimiendo…")
            val extracted = work.resolve("zip")
            Unzip.extract(zip, extracted)
            val source = extracted.resolve("maestro")
            if (!source.resolve("bin/maestro").isRegularFile()) throw TestigoException("maestro.zip no trae maestro/bin/maestro: no instalé nada.")
            // Igual que el instalador oficial (cp -rf maestro/* ~/.maestro), pero sin dejar jars de otra versión en lib/.
            val files = Files.walk(source).use { paths -> paths.filter { it.isRegularFile() }.map { source.relativize(it) }.toList() }
            if (!previous) files.firstOrNull { dir.resolve(it).exists() }?.let { throw TestigoException(foreign(dir, it.toString())) }
            Cleanup.uninterrupted { replace(dir, source, files, aside = work.resolve("anterior")) }
            dir.resolve("bin/maestro")
        }
    }

    /** Pone [files] de [source] en [dir]. Lo que había va a [aside] y, si algo falla a la mitad, vuelve a su lugar. */
    private fun replace(dir: Path, source: Path, files: List<Path>, aside: Path) {
        val old = (jars(dir).map { dir.relativize(it) } + files).distinct().filter { dir.resolve(it).exists(LinkOption.NOFOLLOW_LINKS) }
        val placed = mutableListOf<Path>()
        val moved = mutableListOf<Path>()
        try {
            old.forEach { file ->
                aside.resolve(file).parent.ensureDirectory()
                Files.move(dir.resolve(file), aside.resolve(file))
                moved.add(file)
            }
            files.forEach { file ->
                dir.resolve(file).parent.ensureDirectory()
                Files.move(source.resolve(file), dir.resolve(file))
                placed.add(file)
            }
        } catch (e: IOException) {
            placed.forEach { file -> runCatching { Files.delete(dir.resolve(file)) }.onFailure(e::addSuppressed) }
            moved.forEach { file -> runCatching { Files.move(aside.resolve(file), dir.resolve(file)) }.onFailure(e::addSuppressed) }
            throw e
        }
    }

    private fun foreign(dir: Path, file: String) =
        "$dir ya tiene $file, que no es de Maestro: no instalé nada. Define MAESTRO_DIR con otra carpeta, o quítala para usar ~/.maestro."

    companion object {
        /** La versión que hay en [dir], por el nombre de su jar: sirve también si Maestro no arranca. */
        fun installedVersion(dir: Path): String? =
            jars(dir).firstNotNullOfOrNull { it.name.removeSurrounding("maestro-cli-", ".jar").takeIf(MaestroRelease::isVersion) }

        private fun jars(dir: Path): List<Path> {
            val lib = dir.resolve("lib")
            return if (lib.isDirectory()) lib.listDirectoryEntries().filter { it.extension == "jar" && it.isRegularFile() } else emptyList()
        }
    }
}

/**
 * Lo mínimo del Android SDK que usa testigo, con las herramientas oficiales de Google: si falta `sdkmanager`, descarga
 * las command-line tools en `<sdk>/cmdline-tools/latest`; luego `sdkmanager` instala lo que falta y, antes, muestra
 * la licencia del SDK para que el usuario la acepte (testigo nunca la acepta por él).
 *
 * En las más nuevas (la 24.0; la 22.0 no), `sdkmanager` solo llama al Android CLI (`android`), que da la licencia por aceptada y
 * manda datos de uso a Google. Con esas, la pregunta la hace testigo, y llama directo a `android`: el envoltorio no acepta
 * `--no-metrics`.
 */
class AndroidSdkInstaller(
    private val downloader: Fetcher,
    private val shell: SetupShell,
    private val terminal: Map<String, String> = System.getenv(),
    private val progress: (String) -> Unit = {},
) {
    /** [acceptLicense] pregunta por la licencia cuando `sdkmanager` no lo hace. Sin nadie a quien preguntar, es que no. */
    fun install(root: Path, packages: List<String>, cmdlineTools: Download?, javaHome: Path, acceptLicense: () -> Boolean = { false }) {
        val created = !root.exists()
        val sdkmanager = sdkmanager(root) ?: try {
            val download = cmdlineTools ?: throw TestigoException("No hay command-line tools del Android SDK para este sistema: instálalo con Android Studio.")
            installCommandLineTools(root, download)
        } catch (e: TestigoException) {
            // No dejar una carpeta del SDK vacía que parezca un SDK instalado.
            if (created) {
                val _ = runCatching { if (root.isDirectory() && root.listDirectoryEntries().isEmpty()) root.deleteTree() }
            }
            throw e
        }
        if (packages.isEmpty()) return
        val androidCli = androidCli(sdkmanager)
        if (androidCli != null && !acceptLicense()) {
            throw TestigoException(
                "No instalé nada en $root: tu sdkmanager ya no muestra la licencia del Android SDK, y aceptarla te toca a ti. " +
                    "Léela en $SDK_LICENSE. Ejecuta testigo setup en una terminal para aceptarla, o instala lo que falta desde Android Studio.",
            )
        }
        val command = if (androidCli != null) {
            progress("El Android CLI de tu SDK instala ${packages.joinToString(" y ")} en $root, sin mandar datos de uso a Google")
            listOf(androidCli.toString(), "--no-metrics", "--sdk=$root", "sdk", "install") + packages.map { it.replace(';', '/') }
        } else {
            progress("sdkmanager instala ${packages.joinToString(" y ")} en $root. Si avisa que está obsoleto, es normal.")
            listOf(sdkmanager.toString(), "--sdk_root=$root") + packages
        }
        val code = shell.interactive(command, mapOf("JAVA_HOME" to javaHome.toString()) + proxy())
        if (code != 0 && androidCli != null) {
            throw TestigoException("El Android CLI terminó con código $code: revisa lo que dijo arriba. También puedes instalar lo que falta desde Android Studio.")
        }
        if (code != 0) {
            throw TestigoException(
                "sdkmanager terminó con código $code. Si no aceptaste la licencia, vuelve a ejecutar testigo setup y acéptala: " +
                    "sin ella sdkmanager no instala nada.",
            )
        }
        val missing = packages.filterNot { installed(root, it) }
        if (missing.isNotEmpty()) {
            throw TestigoException(
                "sdkmanager terminó sin instalar ${missing.joinToString(" y ")}: revisa lo que dijo arriba. Si no aceptaste la licencia, " +
                    "vuelve a ejecutar testigo setup y acéptala.",
            )
        }
    }

    /** curl también lee el proxy en minúsculas; sdkmanager no, y sin él no llega a dl.google.com. */
    private fun proxy(): Map<String, String> = listOf("HTTPS_PROXY", "HTTP_PROXY")
        .filter { it !in terminal }
        .mapNotNull { name -> terminal[name.lowercase()]?.let { name to it } }
        .toMap()

    private fun installed(root: Path, name: String): Boolean {
        val dir = root.resolve(name.replace(';', '/'))
        return when {
            name == CommandLineTools.PLATFORM_TOOLS_PACKAGE -> dir.resolve("adb").isRegularFile()
            name.startsWith("build-tools;") -> dir.resolve("aapt2").isRegularFile()
            else -> dir.isDirectory()
        }
    }

    private fun installCommandLineTools(root: Path, download: Download): Path = withWorkDir(root) { work ->
        progress("Descargando ${download.url}")
        val zip = work.resolve(download.fileName)
        downloader.fetch(download, zip)
        progress("SHA-256 verificado. Descomprimiendo…")
        val extracted = work.resolve("zip")
        Unzip.extract(zip, extracted)
        val bin = Files.walk(extracted, 4).use { paths ->
            paths.filter { it.name == "sdkmanager" && it.parent?.name == "bin" && it.isRegularFile() }.findFirst().orElse(null)
        } ?: throw TestigoException("${download.fileName} no trae sdkmanager: no instalé nada.")
        val tools = bin.parent.parent
        val latest = root.resolve("cmdline-tools/latest")
        latest.deleteTree()
        latest.parent.ensureDirectory()
        Files.move(tools, latest)
        latest.resolve("bin/sdkmanager")
    }

    companion object {
        /** El `android` que llama [sdkmanager], o null si es el de siempre, que pide aceptar la licencia. */
        fun androidCli(sdkmanager: Path): Path? =
            sdkmanager.resolveSibling("android").takeIf { it.isRegularFile() && "LEGACY_SDKMANAGER" in sdkmanager.readText() }

        /** `cmdline-tools/latest/bin/sdkmanager` o el de la versión más nueva de `cmdline-tools/`. */
        fun sdkmanager(root: Path, windows: Boolean = false): Path? {
            val name = if (windows) "sdkmanager.bat" else "sdkmanager"
            val dir = root.resolve("cmdline-tools")
            if (!dir.isDirectory()) return null
            dir.resolve("latest/bin/$name").takeIf { it.isRegularFile() }?.let { return it }
            return dir.listDirectoryEntries()
                .map { it.resolve("bin/$name") }
                .filter { it.isRegularFile() }
                .maxWithOrNull(compareBy(VersionOrder) { it.parent.parent.name })
        }
    }
}

/**
 * La debug key de Android en `~/.android/debug.keystore`, igual a la que crea Android Studio la primera vez que
 * compila: bundletool firma con ella los APKs que genera desde un AAB. Es local: no descarga nada.
 */
class DebugKeystoreCreator(private val shell: SetupShell) {
    fun create(file: Path, javaHome: Path) {
        file.parent.ensureDirectory()
        val keytool = javaHome.resolve("bin/keytool")
        val result = shell.capture(
            listOf(
                keytool.toString(), "-genkeypair", "-keystore", file.toString(), "-alias", "androiddebugkey",
                "-storepass", "android", "-keypass", "android", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "10000", "-dname", "CN=Android Debug,O=Android,C=US",
            ),
            1.minutes,
        )
        if (!result.ok || !file.isRegularFile()) throw TestigoException("keytool no pudo crear $file: ${result.reason}")
        // Solo para el usuario, como cualquier keystore.
        val _ = runCatching { file.setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
    }
}
