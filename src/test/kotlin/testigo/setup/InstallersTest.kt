package testigo.setup

import testigo.TestigoException
import testigo.process.Cleanup
import testigo.util.sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

class InstallersTest {

    @TempDir
    lateinit var tmp: Path

    private fun maestroZip(version: String) = zipWith(
        tmp.resolve("descargas/maestro-$version.zip"),
        mapOf(
            "maestro/bin/maestro" to ("#!/bin/sh\necho $version\n" to "rwxr-xr-x"),
            "maestro/bin/maestro.bat" to ("@echo off\n" to "rw-r--r--"),
            "maestro/lib/maestro-cli-$version.jar" to ("jar" to "rw-r--r--"),
        ),
    )

    @Test
    fun `descomprime conservando los ejecutables y sin salir de la carpeta`() {
        val zip = maestroZip("2.11.0")
        val out = tmp.resolve("out")

        Unzip.extract(zip, out)

        assertTrue(out.resolve("maestro/bin/maestro").isExecutable(), "bin/maestro sigue siendo ejecutable")
        assertEquals("jar", out.resolve("maestro/lib/maestro-cli-2.11.0.jar").readText())

        val evil = tmp.resolve("evil.zip")
        ZipOutputStream(Files.newOutputStream(evil)).use { stream ->
            stream.putNextEntry(ZipEntry("../../fuera.txt"))
            stream.write("x".toByteArray())
            stream.closeEntry()
        }
        val _ = runCatching { Unzip.extract(evil, tmp.resolve("evil-out")) }
        assertFalse(tmp.resolve("fuera.txt").exists() || tmp.parent.resolve("fuera.txt").exists(), "nada se escribe fuera de la carpeta")
    }

    @Test
    fun `curl descarga y el SHA-256 decide si el archivo se usa`() {
        val content = "contenido"
        val expected = tmp.resolve("ref").also { it.writeText(content) }.sha256()
        val shell = FakeSetupShell(curl = { command -> Path.of(command[command.indexOf("-o") + 1]).writeText(content); 0 })
        val fetcher = CurlFetcher(shell, pause = {})

        fetcher.fetch(Download("https://example.com/a.zip", expected, "1 KB"), tmp.resolve("ok/a.zip"))
        assertEquals(content, tmp.resolve("ok/a.zip").readText())
        val curl = shell.interactive.first().first
        assertEquals(listOf("curl", "-fL", "--progress-bar", "--proto", "=https", "--tlsv1.2"), curl.take(6))
        assertTrue(listOf("--connect-timeout", "--speed-time").all { it in curl }, "una red que no responde no la deja esperando: $curl")

        val error = assertThrows<TestigoException> { fetcher.fetch(Download("https://example.com/b.zip", "0".repeat(64), "1 KB"), tmp.resolve("mal/b.zip")) }
        assertTrue("no coincide" in error.message.orEmpty())
        assertEquals(emptyList<Path>(), tmp.resolve("mal").listDirectoryEntries(), "ni el archivo ni el .part quedan")

    }

    @Test
    fun `una descarga cortada se reintenta, y si no se puede dice por que`() {
        val expected = tmp.resolve("ref").also { it.writeText("contenido") }.sha256()
        val download = Download("https://example.com/c.zip", expected, "1 KB")
        /** Baja con un curl que termina con [codes], uno por intento: cuántos hubo y el error. */
        fun fetch(vararg codes: Int): Pair<Int, String?> {
            var calls = 0
            val shell = FakeSetupShell(curl = { command -> Path.of(command[command.indexOf("-o") + 1]).writeText("contenido"); codes[calls++] })
            val error = runCatching { CurlFetcher(shell, pause = {}).fetch(download, tmp.resolve("d/c.zip")) }.exceptionOrNull()
            return shell.interactive.size to error?.message
        }

        assertEquals(3 to null, fetch(18, 56, 0))
        val (tries, offline) = fetch(6, 6, 6)
        assertEquals(3, tries)
        assertTrue("HTTPS_PROXY" in offline.orEmpty(), offline)
        mapOf(23 to "espacio", 60 to "CURL_CA_BUNDLE").forEach { (code, reason) ->
            val (once, message) = fetch(code)
            assertEquals(1, once, "con el código $code no sirve reintentar")
            assertTrue(reason in message.orEmpty(), message)
        }
        assertTrue("dejó de responder" in fetch(28, 28, 28).second.orEmpty())
    }

    @Test
    fun `sin espacio en el disco lo dice antes de descargar`() {
        val shell = FakeSetupShell(curl = { error("no debía descargar") })
        val fetcher = CurlFetcher(shell, freeMegabytes = { 300 }, pause = {})

        val error = assertThrows<TestigoException> { fetcher.fetch(Download("https://example.com/a.zip", "0", "315 MB", disk = 800), tmp.resolve("m/a.zip")) }

        assertTrue("300 MB" in error.message.orEmpty() && "800 MB" in error.message.orEmpty(), error.message)
        // Un sistema de archivos que no sabe cuánto queda dice 0: no impide descargar.
        val unknown = CurlFetcher(FakeSetupShell(curl = { 23 }), freeMegabytes = { 0 }, pause = {})
        assertTrue("código 23" in assertThrows<TestigoException> { unknown.fetch(Download("https://example.com/a.zip", "0", "315 MB", disk = 800), tmp.resolve("m/a.zip")) }.message.orEmpty())
    }

    @Test
    fun `instala Maestro como el instalador oficial y reemplaza la versión anterior`() {
        val dir = tmp.resolve("home/.maestro")
        dir.resolve("lib").createDirectories().resolve("maestro-cli-2.10.0.jar").writeText("viejo")
        dir.resolve("tests").createDirectories().resolve("salida.txt").writeText("de Maestro")
        val fetcher = FakeFetcher(mapOf("cli-2.11.0/maestro.zip" to maestroZip("2.11.0")))

        val executable = MaestroInstaller(fetcher).install("2.11.0", dir)

        assertEquals(dir.resolve("bin/maestro"), executable)
        assertTrue(executable.isExecutable())
        assertEquals(listOf("maestro-cli-2.11.0.jar"), dir.resolve("lib").listDirectoryEntries().map { it.name }, "no quedan jars de otra versión")
        assertEquals("de Maestro", dir.resolve("tests/salida.txt").readText(), "lo demás de ~/.maestro no se toca")
        assertEquals(setOf("bin", "lib", "tests"), dir.listDirectoryEntries().map { it.name }.toSet(), "sin carpetas de descarga")
        assertEquals("5384593cb4e7a106489e75a821d157dd43f4e438df6bc308b72e82c685e1283a", fetcher.fetched.single().sha256)
        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `si el cambio de version falla a la mitad, el Maestro que habia sigue entero`() {
        val dir = tmp.resolve("home/.maestro")
        dir.resolve("lib").createDirectories().resolve("maestro-cli-2.10.0.jar").writeText("viejo")
        val bin = dir.resolve("bin").createDirectories()
        bin.resolve("maestro").writeText("viejo")
        assumeTrue(bin.toFile().setWritable(false) && !Files.isWritable(bin), "root escribe en cualquier carpeta")

        try {
            assertThrows<IOException> { MaestroInstaller(FakeFetcher(mapOf("cli-2.11.0/maestro.zip" to maestroZip("2.11.0")))).install("2.11.0", dir) }
        } finally {
            bin.toFile().setWritable(true)
        }

        assertEquals(listOf("maestro-cli-2.10.0.jar"), dir.resolve("lib").listDirectoryEntries().map { it.name })
        assertEquals("viejo", bin.resolve("maestro").readText())
    }

    @Test
    fun `instala Maestro donde quedo un enlace roto`() {
        val dir = tmp.resolve("home/.maestro")
        Files.createSymbolicLink(dir.resolve("bin").createDirectories().resolve("maestro"), tmp.resolve("ya-no-existe/maestro"))

        val bin = MaestroInstaller(FakeFetcher(mapOf("cli-2.11.0/maestro.zip" to maestroZip("2.11.0")))).install("2.11.0", dir)

        assertTrue(bin.isRegularFile() && bin.isExecutable())
    }

    @Test
    fun `en una carpeta con otras cosas no borra ni pisa lo que no es de Maestro`() {
        val fetcher = FakeFetcher(mapOf("cli-2.11.0/maestro.zip" to maestroZip("2.11.0")))
        val local = tmp.resolve("home/.local")
        val tool = local.resolve("bin").createDirectories().resolve("mi-herramienta").also { it.writeText("mía") }
        val library = local.resolve("lib/python3").createDirectories().resolve("x.py").also { it.writeText("mía") }

        repeat(2) { MaestroInstaller(fetcher).install("2.11.0", local) }

        assertTrue(local.resolve("bin/maestro").isExecutable())
        assertEquals(listOf("mía", "mía"), listOf(tool.readText(), library.readText()))

        val jars = tmp.resolve("home/jars")
        jars.resolve("lib").createDirectories().resolve("otro.jar").writeText("mío")
        val scripts = tmp.resolve("home/scripts")
        scripts.resolve("bin").createDirectories().resolve("maestro").writeText("mío")
        listOf(jars to "lib/otro.jar", scripts to "bin/maestro").forEach { (dir, file) ->
            val error = assertThrows<TestigoException> { MaestroInstaller(fetcher).install("2.11.0", dir) }
            assertTrue("$file, que no es de Maestro" in error.message.orEmpty() && "MAESTRO_DIR" in error.message.orEmpty(), error.message)
            assertEquals("mío", dir.resolve(file).readText())
        }
        assertEquals(listOf("bin"), scripts.listDirectoryEntries().map { it.name })
    }

    @Test
    fun `un sdkmanager que termina bien sin instalar es un error, y sin latest usa el más nuevo`() {
        val root = tmp.resolve("sdk")
        listOf("9.0", "16.0").forEach { root.resolve("cmdline-tools/$it/bin").createDirectories().resolve("sdkmanager").writeText("#!/bin/sh\n") }
        val shell = FakeSetupShell(sdkmanagerInstalls = false)

        val error = assertThrows<TestigoException> {
            AndroidSdkInstaller(FakeFetcher(emptyMap()), shell).install(root, listOf("platform-tools", "build-tools;36.0.0"), null, tmp.resolve("jdk"))
        }

        assertTrue("sin instalar platform-tools y build-tools;36.0.0" in error.message.orEmpty(), error.message)
        assertEquals(root.resolve("cmdline-tools/16.0/bin/sdkmanager").toString(), shell.interactive.single().first.first())
    }

    @Test
    fun `la versión por defecto y la 2_11_0 tienen su SHA-256 y su tamaño fijados`() {
        assertEquals("8ec4d45b57d8fe1cabac5063fba93fe8badd1b0768a01918be2c192b28b96500", MaestroRelease.pinnedSha256(MaestroRelease.DEFAULT_VERSION))
        assertEquals("350 MB", MaestroRelease.size(MaestroRelease.DEFAULT_VERSION))
        assertEquals("5384593cb4e7a106489e75a821d157dd43f4e438df6bc308b72e82c685e1283a", MaestroRelease.pinnedSha256("2.11.0"), "la usan las suites que ya la fijan")
        assertEquals("315 MB", MaestroRelease.size("2.11.0"))
    }

    @Test
    fun `otra versión usa el checksums del release, y sin él no instala`() {
        val checksums = "29b675e10cc12080e445e9bfb2e2b4e4dfb9c0f2e30d5884120d258b5e1cd991  maestro.zip\n"
        assertEquals("29b675e10cc12080e445e9bfb2e2b4e4dfb9c0f2e30d5884120d258b5e1cd991", MaestroRelease.sha256From(checksums))
        assertNull(MaestroRelease.sha256From("abc  otro.zip\n"))

        val fetcher = FakeFetcher(
            mapOf("cli-2.10.0/maestro.zip" to maestroZip("2.10.0")),
            mapOf(MaestroRelease.checksumsUrl("2.10.0") to checksums, MaestroRelease.checksumsUrl("9.9.9") to "nada\n"),
        )
        MaestroInstaller(fetcher).install("2.10.0", tmp.resolve("m"))
        assertEquals("29b675e10cc12080e445e9bfb2e2b4e4dfb9c0f2e30d5884120d258b5e1cd991", fetcher.fetched.single().sha256)

        assertThrows<TestigoException> { MaestroInstaller(fetcher).install("9.9.9", tmp.resolve("m2")) }
        assertFalse(tmp.resolve("m2").exists() && tmp.resolve("m2").listDirectoryEntries().isNotEmpty())
    }

    @Test
    fun `el Android SDK se instala con las herramientas de Google y la licencia la acepta el usuario`() {
        val root = tmp.resolve("home/Library/Android/sdk")
        val tools = zipWith(tmp.resolve("descargas/cmdline.zip"), mapOf("cmdline-tools/bin/sdkmanager" to ("#!/bin/sh\n" to "rwxr-xr-x"), "cmdline-tools/source.properties" to ("Pkg.Revision=22.0\n" to null)))
        val download = CommandLineTools.download("Mac OS X", "aarch64")!!
        val shell = FakeSetupShell()
        val jdk = tmp.resolve("jdk")

        AndroidSdkInstaller(FakeFetcher(mapOf(download.fileName to tools)), shell).install(root, listOf("platform-tools", "build-tools;36.0.0"), download, jdk)

        val sdkmanager = root.resolve("cmdline-tools/latest/bin/sdkmanager")
        assertTrue(sdkmanager.isExecutable())
        val (command, env) = shell.interactive.single()
        assertEquals(listOf(sdkmanager.toString(), "--sdk_root=$root", "platform-tools", "build-tools;36.0.0"), command)
        assertEquals(mapOf("JAVA_HOME" to jdk.toString()), env)
        assertTrue(root.resolve("platform-tools/adb").exists() && root.resolve("build-tools/36.0.0/aapt2").exists())
        assertEquals(setOf("cmdline-tools", "platform-tools", "build-tools"), root.listDirectoryEntries().map { it.name }.toSet())

        val declined = assertThrows<TestigoException> {
            AndroidSdkInstaller(FakeFetcher(emptyMap()), FakeSetupShell(sdkmanagerCode = 1)).install(root, listOf("platform-tools"), null, jdk)
        }
        assertTrue("licencia" in declined.message.orEmpty(), "con el sdkmanager que ya estaba, no descarga nada")
    }

    @Test
    fun `con el sdkmanager que ya no muestra la licencia, sin un sí no instala nada, y con él no manda datos de uso`() {
        val root = tmp.resolve("sdk")
        androidCliWrapper(root.resolve("cmdline-tools/latest/bin"))
        val shell = FakeSetupShell()
        val installer = AndroidSdkInstaller(FakeFetcher(emptyMap()), shell, emptyMap())
        val packages = listOf("platform-tools", "build-tools;36.0.0")

        val error = assertThrows<TestigoException> { installer.install(root, packages, null, tmp.resolve("jdk"), acceptLicense = { false }) }
        assertTrue(SDK_LICENSE in error.message.orEmpty() && "testigo setup" in error.message.orEmpty(), error.message)
        assertTrue(shell.interactive.isEmpty(), "sin el sí no ejecuta nada")

        installer.install(root, packages, null, tmp.resolve("jdk"), acceptLicense = { true })
        assertEquals(
            listOf(root.resolve("cmdline-tools/latest/bin/android").toString(), "--no-metrics", "--sdk=$root", "sdk", "install", "platform-tools", "build-tools/36.0.0"),
            shell.interactive.single().first,
        )
    }

    @Test
    fun `sdkmanager recibe el proxy de la terminal, que solo lee en mayusculas`() {
        val root = tmp.resolve("sdk")
        root.resolve("cmdline-tools/latest/bin").createDirectories().resolve("sdkmanager").writeText("#!/bin/sh\n")
        fun env(terminal: Map<String, String>): Map<String, String> {
            val shell = FakeSetupShell()
            AndroidSdkInstaller(FakeFetcher(emptyMap()), shell, terminal).install(root, listOf("platform-tools"), null, tmp.resolve("jdk"))
            return shell.interactive.single().second - "JAVA_HOME"
        }

        assertEquals(emptyMap<String, String>(), env(emptyMap()))
        assertEquals(mapOf("HTTPS_PROXY" to "http://p:1", "HTTP_PROXY" to "http://p:2"), env(mapOf("https_proxy" to "http://p:1", "http_proxy" to "http://p:2")))
        assertEquals(emptyMap<String, String>(), env(mapOf("https_proxy" to "http://p:1", "HTTPS_PROXY" to "http://p:9")), "la que ya está en mayúsculas manda")
    }

    @Test
    fun `solo dice el tamano de la version de Maestro que conoce`() {
        assertEquals("315 MB", MaestroRelease.size("2.11.0"))
        assertEquals("350 MB", MaestroRelease.size("2.14.0"))
        assertNull(MaestroRelease.size("2.13.0"))
    }

    @Test
    fun `la debug key se crea con keytool del Java de testigo, sin descargas`() {
        val shell = FakeSetupShell()
        val file = tmp.resolve("home/.android/debug.keystore")

        DebugKeystoreCreator(shell).create(file, tmp.resolve("jdk"))

        assertTrue(file.exists())
        val command = shell.captured.single()
        assertEquals(tmp.resolve("jdk/bin/keytool").toString(), command.first())
        assertTrue(listOf("-alias", "androiddebugkey", "-storepass", "android").all { it in command })
    }
}
