package testigo.android

import testigo.TestigoException
import testigo.util.userHome
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** Herramientas del Android SDK que usa el runner. [aapt2] es null si no hay build-tools instalados. */
data class AndroidSdk(val adb: Path, private val aapt2Path: Path?) {

    /** aapt2 del build-tools más nuevo, o null si no hay build-tools. */
    val aapt2OrNull: Path? get() = aapt2Path

    val aapt2: Path
        get() = aapt2Path ?: throw TestigoException(
            "No se encontró aapt2: instala Android SDK Build-Tools con testigo setup (o con el SDK Manager de Android Studio).",
        )

    companion object {
        /**
         * Busca el SDK en `ANDROID_HOME`, luego en `ANDROID_SDK_ROOT` y luego en la ruta por defecto de Android Studio.
         * adb también se acepta desde el PATH.
         */
        fun locate(
            env: Map<String, String> = System.getenv(),
            home: Path = userHome(env),
            osName: String = System.getProperty("os.name"),
            arch: String = System.getProperty("os.arch"),
        ): AndroidSdk {
            val (adb, aapt2) = tools(root(env, home, osName), env, osName, arch)
            return AndroidSdk(
                adb ?: throw TestigoException(
                    "No se encontró adb: instálalo con testigo setup, o define ANDROID_HOME si el Android SDK está en otra carpeta.",
                ),
                aapt2,
            )
        }

        /** El adb y el aapt2 del SDK [root] o, si no están, los del PATH. En Linux ARM, al revés: ver [publishedFor]. */
        fun tools(root: Path, env: Map<String, String>, osName: String, arch: String): Pair<Path?, Path?> {
            val exe = if (osName.startsWith("Windows", ignoreCase = true)) ".exe" else ""
            val inSdk = root.resolve("platform-tools/adb$exe").takeIf { it.isRegularFile() } to latestAapt2(root.resolve("build-tools"), exe)
            val onPath = fromPath("adb$exe", env) to fromPath("aapt2$exe", env)
            val (first, second) = if (publishedFor(osName, arch)) inSdk to onPath else onPath to inSdk
            return (first.first ?: second.first) to (first.second ?: second.second)
        }

        /** Google publica adb y aapt2 para Linux solo en x86-64: en ARM se usan los de la distribución. */
        fun publishedFor(osName: String, arch: String): Boolean = !(osName.startsWith("Linux", ignoreCase = true) && arch in setOf("aarch64", "arm64"))

        const val ARM_LINUX_FIX = "Google no publica adb ni aapt2 para Linux en ARM: instala los de tu distribución " +
            "(en Debian y Ubuntu, sudo apt install adb aapt). testigo usa los del PATH."

        /** `build-tools 36.0.0 · `, o nada si [aapt2] no es de un SDK. */
        fun buildToolsLabel(aapt2: Path): String = aapt2.parent?.takeIf { it.parent?.name == "build-tools" }?.let { "build-tools ${it.name} · " }.orEmpty()

        /**
         * La carpeta del SDK para todos los comandos: la primera que existe entre las variables y la ruta por defecto. Si no hay
         * ninguna, la que pide la variable, o la ruta por defecto: ahí lo instala `testigo setup`.
         */
        fun root(env: Map<String, String>, home: Path, osName: String): Path {
            val candidates = VARIABLES.mapNotNull { name -> env[name]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } } +
                listOf(defaultRoot(home, env, osName))
            return candidates.firstOrNull { it.isDirectory() } ?: candidates.first()
        }

        /** En orden. Una vacía cuenta como no definida: `Path.of("")` sería la carpeta actual. */
        val VARIABLES = listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")

        internal fun latestAapt2(buildTools: Path, exe: String = ""): Path? {
            if (!buildTools.isDirectory()) return null
            return buildTools.listDirectoryEntries()
                .map { it.resolve("aapt2$exe") }
                .filter { it.isRegularFile() }
                .maxWithOrNull(compareBy(VersionOrder) { it.parent.name })
        }

        /** Donde Android Studio deja el SDK, y donde lo instala `testigo setup`. */
        fun defaultRoot(home: Path, env: Map<String, String>, osName: String): Path = when {
            osName.startsWith("Mac", ignoreCase = true) -> home.resolve("Library/Android/sdk")
            osName.startsWith("Windows", ignoreCase = true) ->
                env["LOCALAPPDATA"]?.let { Path.of(it, "Android", "Sdk") } ?: home.resolve("AppData/Local/Android/Sdk")
            else -> home.resolve("Android/Sdk")
        }

        private fun fromPath(name: String, env: Map<String, String>): Path? =
            env["PATH"].orEmpty()
                .split(java.io.File.pathSeparatorChar)
                .filter { it.isNotBlank() }
                .map { Path.of(it, name) }
                .firstOrNull { it.isRegularFile() }
    }
}

/** Ordena versiones como `35.0.0`, `36.1.0` o `36.0.0-rc1` por sus números. */
internal object VersionOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        val left = numbers(a)
        val right = numbers(b)
        for (i in 0 until maxOf(left.size, right.size)) {
            val diff = left.getOrElse(i) { 0 }.compareTo(right.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    private fun numbers(version: String): List<Int> =
        version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
}
