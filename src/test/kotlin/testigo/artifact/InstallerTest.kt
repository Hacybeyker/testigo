package testigo.artifact

import testigo.TestigoException
import testigo.android.Adb
import testigo.android.DeviceInfo
import testigo.process.CommandResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setLastModifiedTime

class InstallerTest {

    @TempDir
    lateinit var tmp: Path

    private val device = DeviceInfo("emulator-5554", "Pixel 10", "16", 36)

    private val tools by lazy { FakeAndroidTools(tmp.resolve("sdk/adb"), tmp.resolve("jdk/bin/java")) }

    private fun installer(
        signing: AabSigning? = null,
        confirm: (String) -> Boolean = { false },
        cache: ApkCache = ApkCache(tmp.resolve("home/cache/apks")),
    ) = Installer(
        adb = Adb(tools.adb, tools),
        bundletool = Bundletool(tools, jar = { tmp.resolve("bundletool-all.jar") }, java = tools.java),
        aapt2 = { tmp.resolve("sdk/aapt2") },
        cacheDir = tmp.resolve("home/cache"),
        state = InstallState(tmp.resolve("home/installs.properties")),
        signing = signing,
        confirm = confirm,
        cache = cache,
        // La debug key de la máquina; la crea la primera vez, como Android Studio.
        debugKeystore = {
            tmp.resolve("home/.android/debug.keystore").also {
                if (!it.exists()) {
                    it.parent.createDirectories()
                    it.writeText("debug")
                }
            }
        },
    )

    private fun app(format: ArtifactFormat, sha256: String = "a".repeat(64)) = ArtifactInfo(
        artifact = Artifact(tmp.resolve(if (format == ArtifactFormat.APK) "app.apk" else "app.aab"), format),
        packageName = "com.empresa.app",
        versionCode = 1,
        versionName = "1.0",
        debuggable = true,
        sha256 = sha256,
    )

    @Test
    fun `un APK se instala la primera vez y no se reinstala si no cambio`() {
        val installer = installer()

        assertEquals(InstallOutcome.INSTALLED, installer.ensureInstalled(device, app(ArtifactFormat.APK)))
        assertEquals(InstallOutcome.UNCHANGED, installer.ensureInstalled(device, app(ArtifactFormat.APK)))
        assertEquals(1, tools.count("adb", "install"))
    }

    @Test
    fun `se reinstala si cambio el build aunque tenga el mismo versionCode`() {
        val installer = installer()
        installer.ensureInstalled(device, app(ArtifactFormat.APK))

        assertEquals(InstallOutcome.UPDATED, installer.ensureInstalled(device, app(ArtifactFormat.APK, sha256 = "b".repeat(64))))
        assertEquals(2, tools.count("adb", "install"))
    }

    @Test
    fun `se reinstala si alguien instalo otra cosa a mano`() {
        val installer = installer()
        installer.ensureInstalled(device, app(ArtifactFormat.APK))
        tools.installed["com.empresa.app"] = "2026-10-16 11:30:00"

        assertEquals(InstallOutcome.UPDATED, installer.ensureInstalled(device, app(ArtifactFormat.APK)))
    }

    @Test
    fun `con otra firma no desinstala sin confirmacion`() {
        tools.installed["com.empresa.app"] = "2026-10-01 09:00:00"
        tools.signatures["com.empresa.app"] = "release"

        val error = assertThrows(TestigoException::class.java) { installer().ensureInstalled(device, app(ArtifactFormat.APK)) }

        assertTrue(error.message!!.contains("adb -s emulator-5554 uninstall com.empresa.app"), error.message)
        assertEquals(0, tools.count("adb", "uninstall"))
    }

    @Test
    fun `si el telefono no deja instalar por USB dice que activar`() {
        tools.userRestricted = true

        val error = assertThrows(TestigoException::class.java) { installer().ensureInstalled(device, app(ArtifactFormat.APK)) }

        assertTrue(error.message!!.contains("INSTALL_FAILED_USER_RESTRICTED"), error.message)
        assertTrue(error.message!!.contains("«Instalar vía USB»"), error.message)
    }

    @Test
    fun `una instalacion incremental que falla y sigue con la normal no es un fallo`() {
        // Salida real de adb 37 con un app.apk.idsig de otro build al lado del APK.
        tools.incrementalFailure = "Serving...\nPerforming Incremental Install\nFailure [INSTALL_PARSE_FAILED_NOT_APK: Failed to parse app.apk]\n"

        assertEquals(InstallOutcome.INSTALLED, installer().ensureInstalled(device, app(ArtifactFormat.APK)))

        tools.userRestricted = true
        val error = assertThrows(TestigoException::class.java) { installer().ensureInstalled(device, app(ArtifactFormat.APK, "b".repeat(64))) }
        assertTrue("INSTALL_FAILED_USER_RESTRICTED" in error.message!! && "dañado" !in error.message!!, "el motivo es el del último intento: ${error.message}")
    }

    @Test
    fun `un adb que devuelve 0 aunque falle no cuenta como instalada`() {
        val old = Installer(
            adb = Adb(tools.adb) { command, _ ->
                CommandResult(0, if ("install" in command) "Failure [INSTALL_FAILED_OLDER_SDK]" else "Unable to find package", "")
            },
            bundletool = Bundletool(tools, jar = { tmp.resolve("x.jar") }, java = tools.java),
            aapt2 = { tmp }, cacheDir = tmp, state = InstallState(tmp.resolve("i.properties")), signing = null, confirm = { false },
        )

        val error = assertThrows(TestigoException::class.java) { old.ensureInstalled(device, app(ArtifactFormat.APK)) }
        assertTrue("INSTALL_FAILED_OLDER_SDK" in error.message!!, error.message)
    }

    @Test
    fun `dos corridas a la vez no se borran lo anotado`() {
        val file = tmp.resolve("home/installs.properties")
        // Procesos de verdad: el candado es entre ellos, no entre hilos.
        val java = Path.of(System.getProperty("java.home"), "bin/java").toString()
        val runs = listOf("NJ4", "FA7").map { serial ->
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "testigo.artifact.InstallerTestKt", file.toString(), serial).inheritIO().start()
        }
        runs.forEach { assertEquals(0, it.waitFor()) }

        val lost = listOf("NJ4", "FA7").sumOf { serial -> (1..WRITES).count { InstallState(file).get(serial, "app$it") == null } }
        assertEquals(0, lost)
    }

    @Test
    fun `si no se puede abrir el candado, la instalacion se anota igual`() {
        val file = tmp.resolve("home/installs.properties")
        file.resolveSibling("installs.properties.lock").createDirectories()

        InstallState(file).put("NJ4", "com.empresa.app", InstallState.Record("sha", "hoy"))

        assertEquals("sha", InstallState(file).get("NJ4", "com.empresa.app")?.sha256)
    }

    @Test
    fun `si dumpsys falla no dice que la app no esta`() {
        val broken = Adb(Path.of("adb")) { _, _ -> CommandResult(20, "", "cmd: Can't find service: package") }

        val error = assertThrows(TestigoException::class.java) { broken.installedPackage("NJ4", "com.empresa.app") }
        assertTrue("Can't find service: package" in error.message!!, error.message)
    }

    @Test
    fun `con otra firma y confirmacion desinstala e instala`() {
        tools.installed["com.empresa.app"] = "2026-10-01 09:00:00"
        tools.signatures["com.empresa.app"] = "release"

        val outcome = installer(confirm = { true }).ensureInstalled(device, app(ArtifactFormat.APK))

        assertEquals(InstallOutcome.REINSTALLED, outcome)
        assertEquals(1, tools.count("adb", "uninstall"))
    }

    @Test
    fun `un AAB genera los APKs una sola vez`() {
        val installer = installer()

        assertEquals(InstallOutcome.INSTALLED, installer.ensureInstalled(device, app(ArtifactFormat.AAB)))
        assertEquals(InstallOutcome.UNCHANGED, installer.ensureInstalled(device, app(ArtifactFormat.AAB)))
        tools.installed["com.empresa.app"] = "2026-10-16 11:30:00"
        assertEquals(InstallOutcome.UPDATED, installer.ensureInstalled(device, app(ArtifactFormat.AAB)))

        assertEquals(1, tools.count("bundletool", "build-apks"), "el set de APKs sale de la caché")
        assertEquals(2, tools.count("bundletool", "install-apks"))
        assertEquals(1, tmp.resolve("home/cache/apks").listDirectoryEntries("*.apks").size)
    }

    @Test
    fun `al generar los de otro build borra los que sobran de la cache`() {
        val cache = ApkCache(tmp.resolve("home/cache/apks"), limit = 1)
        val installer = installer(cache = cache)
        installer.ensureInstalled(device, app(ArtifactFormat.AAB))
        val old = cache.files().single()
        old.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis() - 2 * 3_600_000))

        installer.ensureInstalled(device, app(ArtifactFormat.AAB, "b".repeat(64)))

        assertEquals(1, cache.files().size)
        assertFalse(old.exists())
    }

    @Test
    fun `cada corrida genera los APKs en su propio archivo, y borra lo que dejo una muerta`() {
        val apks = tmp.resolve("home/cache/apks").createDirectories()
        // El pid 1 siempre existe; el otro no llega a asignarse nunca.
        val old = apks.resolve("x.1.tmp.apks").also { it.writeText("a medias") }
        old.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis() - 2 * 3_600_000))
        val dead = apks.resolve("y.2147483000.tmp.apks").also { it.writeText("a medias") }
        dead.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis() - 11 * 60_000))
        // Recién escrito: puede ser de una corrida viva en otro contenedor, que no ve los mismos pids.
        val recent = apks.resolve("z.2147483000.tmp.apks").also { it.writeText("a medias") }
        val running = apks.resolve("y.1.tmp.apks").also { it.writeText("de otra corrida") }

        installer().ensureInstalled(device, app(ArtifactFormat.AAB))

        assertTrue(tools.commands.any { call -> call.any { it.startsWith("--output=") && it.endsWith(".${ProcessHandle.current().pid()}.tmp.apks") } }, tools.commands.toString())
        assertFalse(old.exists() || dead.exists())
        assertTrue(running.exists() && recent.exists())
    }

    @Test
    fun `un set de APKs danado se genera de nuevo`() {
        installer().ensureInstalled(device, app(ArtifactFormat.AAB))
        tmp.resolve("home/cache/apks").listDirectoryEntries("*.apks").single().writeText("a medias")
        tools.installed["com.empresa.app"] = "2026-10-16 11:30:00"

        assertEquals(InstallOutcome.UPDATED, installer().ensureInstalled(device, app(ArtifactFormat.AAB)))
        assertEquals(2, tools.count("bundletool", "build-apks"))
    }

    @Test
    fun `un AAB sin app signing ni debug key avisa antes de generar APKs sin firma`() {
        val installer = Installer(
            adb = Adb(tools.adb, tools),
            bundletool = Bundletool(tools, jar = { tmp.resolve("bundletool-all.jar") }, java = tools.java),
            aapt2 = { tmp.resolve("sdk/aapt2") },
            cacheDir = tmp.resolve("home/cache"),
            state = InstallState(tmp.resolve("home/installs.properties")),
            signing = null,
            confirm = { false },
            debugKeystore = { null },
        )

        val error = assertThrows(TestigoException::class.java) { installer.ensureInstalled(device, app(ArtifactFormat.AAB)) }

        assertTrue(error.message!!.contains("keytool -genkeypair -keystore ~/.android/debug.keystore"), error.message)
        assertEquals(0, tools.count("bundletool", "build-apks"), "no genera ni guarda en caché APKs sin firma")
    }

    @Test
    fun `si cambia la debug key se vuelven a generar los APKs`() {
        installer().ensureInstalled(device, app(ArtifactFormat.AAB))
        tmp.resolve("home/.android/debug.keystore").writeText("otra debug key")
        tools.installed["com.empresa.app"] = "2026-10-17 09:00:00"

        installer().ensureInstalled(device, app(ArtifactFormat.AAB))

        assertEquals(2, tools.count("bundletool", "build-apks"))
    }

    private fun keystore(content: String) = tmp.resolve("release.jks").also { it.writeText(content) }

    @Test
    fun `con el mismo AAB reinstala si cambia la llave o el idioma del dispositivo`() {
        fun run() = installer(signing = AabSigning(tmp.resolve("release.jks"), "upload", "x")).ensureInstalled(device, app(ArtifactFormat.AAB))
        keystore("llave de Ana")
        assertEquals(listOf(InstallOutcome.INSTALLED, InstallOutcome.UNCHANGED), listOf(run(), run()))

        keystore("llave del equipo")
        assertEquals(listOf(InstallOutcome.UPDATED, InstallOutcome.UNCHANGED), listOf(run(), run()), "otra llave en el mismo archivo")
        tools.locale = "es-PE"
        assertEquals(listOf(InstallOutcome.UPDATED, InstallOutcome.UNCHANGED), listOf(run(), run()), "el AAB trae textos por idioma")

        tools.sdkRuntime = ""
        assertEquals(InstallOutcome.UNCHANGED, run(), "es el mismo dispositivo, aunque bundletool esta vez no diga sdkRuntime")

        assertEquals(3, tools.count("bundletool", "build-apks"))
        assertTrue(tools.commands.filter { "install-apks" in it }.all { "--allow-test-only" in it }, "como adb install -t")
    }

    @Test
    fun `si bundletool falla dice la causa, no el final del stack trace`() {
        tools.buildApksError = """
            Picked up JAVA_TOOL_OPTIONS: -Dx=y
            [BT:1.18.3] Error: Incorrect keystore password.
            com.android.tools.build.bundletool.model.exceptions.CommandExecutionException: Incorrect keystore password.
            	at com.android.tools.build.bundletool.BundleToolMain.main(BundleToolMain.java:56)
            Caused by: java.security.UnrecoverableKeyException: failed to decrypt safe contents entry
            	... 9 more
        """.trimIndent()

        val error = assertThrows(TestigoException::class.java) { installer().ensureInstalled(device, app(ArtifactFormat.AAB)) }

        assertEquals("bundletool no pudo generar los APKs: Incorrect keystore password.", error.message)
        assertEquals(emptyList<Path>(), tmp.resolve("home/cache/apks").listDirectoryEntries())
    }

    @Test
    fun `la clave del keystore nunca va en la linea de comandos`() {
        val signing = AabSigning(keystore("llave"), "upload", "clave-super-secreta")

        installer(signing = signing).ensureInstalled(device, app(ArtifactFormat.AAB))

        val buildApks = tools.commands.single { it.getOrNull(3) == "build-apks" }
        assertFalse(buildApks.any { "clave-super-secreta" in it }, buildApks.toString())
        val passwordFile = Path.of(buildApks.first { it.startsWith("--ks-pass=file:") }.removePrefix("--ks-pass=file:"))
        assertFalse(passwordFile.exists(), "el archivo temporal con la clave se borra")

        // La de una corrida que murió, aunque el set ya esté en caché.
        assertTrue(passwordFile.fileName.toString().startsWith("testigo-ks-${ProcessHandle.current().pid()}-"), "$passwordFile")
        val dead = passwordFile.resolveSibling("testigo-ks-2147483000-1.txt").also { it.writeText("clave") }
        dead.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis() - 11 * 60_000))
        installer(signing = signing).ensureInstalled(device, app(ArtifactFormat.AAB))
        assertFalse(dead.exists())
        assertFalse(signing.toString().contains("clave-super-secreta"))
    }
}

private const val WRITES = 60

/** Una corrida que anota muchas instalaciones seguidas. */
fun main(args: Array<String>) {
    val state = InstallState(Path.of(args[0]))
    for (i in 1..WRITES) state.put(args[1], "app$i", InstallState.Record("sha", "$i"))
}
