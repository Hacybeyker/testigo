package testigo.cli

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.yamlMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import testigo.report.MetadataDocs
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * `testigo` en su propio proceso, con `adb`, `aapt2` y `maestro` falsos: lo que depende del entorno y de la entrada del
 * proceso, que un test en la misma JVM no puede cambiar.
 */
class CliProcessTest {

    @TempDir
    lateinit var tmp: Path

    private val device get() = tmp.resolve("device")
    private val suite get() = tmp.resolve("suite")
    private val state get() = tmp.resolve("state")

    private fun script(path: String, content: String) =
        tmp.resolve(path).also { it.parent.createDirectories() }.also { it.writeText("#!/bin/sh\n$content") }.toFile().setExecutable(true)

    @BeforeEach
    fun files() {
        listOf(device, suite.resolve("flows"), tmp.resolve("home"), tmp.resolve("tmp")).forEach { it.createDirectories() }
        device.resolve("buffer").writeText("256K")
        device.resolve("install").writeText("Success\n")
        suite.resolve("testigo.yaml").writeText("version: 1\napp:\n  artifact: app.apk\nnetwork:\n  capture: none\n")
        suite.resolve("app.apk").writeText("apk")
        suite.resolve("flows/entrar.yaml").writeText("appId: com.empresa.app\n---\n- inputText: \${MAESTRO_PASSWORD}\n")
        script("sdk/build-tools/36.0.0/aapt2", "echo \"package: name='com.empresa.app' versionCode='1' versionName='1.0'\"\necho application-debuggable\n")
        script(
            "bin/maestro",
            """
            [ "${'$'}1" = --version ] && { echo 2.11.0; exit 0; }
            [ -f '$device/maestro.sh' ] && . '$device/maestro.sh'
            while [ ${'$'}# -gt 0 ]; do
                case "${'$'}1" in --output) report=${'$'}2; shift ;; --test-output-dir) out=${'$'}2; shift ;; esac
                shift
            done
            mkdir -p "${'$'}out/2026-10-16_143012/entrar"
            echo "[{\"inputText\":\"${'$'}MAESTRO_PASSWORD\"}]" >"${'$'}out/2026-10-16_143012/entrar/commands.json"
            echo "<html><body>Input text ${'$'}MAESTRO_PASSWORD</body></html>" >"${'$'}report"
            echo "Input text ${'$'}MAESTRO_PASSWORD"
            echo "[Passed] entrar (1s)"
            """.trimIndent() + "\n",
        )
        script(
            "sdk/platform-tools/adb",
            """
            D='$device'
            echo "${'$'}*" >>"${'$'}D/adb.log"
            [ "${'$'}1" = devices ] && { printf 'List of devices attached\nemulator-5554 device product:x model:Pixel_10 device:y\nemulator-5556 device product:x model:Pixel_9 device:y\n\n'; exit 0; }
            shift 2
            case "${'$'}*" in
                install*) if [ -f "${'$'}D/slow" ]; then echo ${'$'}${'$'} >"${'$'}D/slow"; exec sleep 60; fi; cat "${'$'}D/install" ;;
                "logcat -g") s=${'$'}(cat "${'$'}D/buffer"); for b in main system crash; do echo "${'$'}b: ring buffer is ${'$'}{s%?} ${'$'}{s#"${'$'}{s%?}"}iB (0 B consumed), max entry is 5120 B"; done ;;
                logcat*-G*) for size; do :; done; printf %s "${'$'}size" >"${'$'}D/buffer" ;;
                "logcat -v"*) exec sleep 60 ;;
                *"getprop ro.product.model"*) printf 'Pixel 10\n16\n36\n' ;;
                *"pm path android") printf '1\npackage:/system/framework/framework-res.apk\n' ;;
                *"getprop sys.boot_completed") echo 1 ;;
                *boot_id) echo boot-1 ;;
                *"pm path"*) echo package:/data/app/base.apk ;;
                *resolve-activity*) printf 'priority=0\ncom.empresa.app/.MainActivity\n' ;;
                *"dumpsys power"*) echo mWakefulness=Awake ;;
                *"dumpsys window policy") echo showing=false ;;
                *"dumpsys package"*) printf 'Packages:\n  Package [com.empresa.app] (abc):\n    userId=10234\n    versionCode=1 minSdk=24\n    versionName=1.0\n    lastUpdateTime=2026-10-16 10:00:00\n' ;;
                *"date +%s"*) echo 1792180210123 ;;
            esac
            """.trimIndent() + "\n",
        )
    }

    private fun run(vararg args: String, env: Map<String, String> = emptyMap(), input: String = "") =
        testigo("run", "--profile", "dev", "--device", "emulator-5554", "--out", "evidence", *args, env = env, input = input)

    /** Código y salida. [input] llega por un pipe, no por una terminal. */
    private fun testigo(vararg args: String, env: Map<String, String> = emptyMap(), input: String = ""): Pair<Int, String> {
        val process = start(*args, env = env)
        process.outputStream.use { it.write(input.toByteArray()) }
        return end(process)
    }

    private fun end(process: Process, output: String = "output"): Pair<Int, String> {
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), "testigo no terminó")
        return process.exitValue() to tmp.resolve(output).readText()
    }

    /** Espera a que [condition] se cumpla mientras testigo corre. */
    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline) { "$what: ${tmp.resolve("output").takeIf { it.exists() }?.readText()}" }
            Thread.sleep(20)
        }
    }

    private fun start(vararg args: String, env: Map<String, String> = emptyMap(), output: String = "output"): Process {
        val java = Path.of(System.getProperty("java.home"), "bin/java").toString()
        // UTF-8 y el locale, como los deja bin/testigo: en Linux, sin ellos la salida y las rutas son ASCII.
        return ProcessBuilder(
            java, "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Duser.home=${tmp.resolve("home")}", "-Djava.io.tmpdir=${tmp.resolve("tmp")}", "-cp", System.getProperty("java.class.path"),
            "testigo.MainKt", *args,
        ).directory(suite.toFile()).redirectErrorStream(true).redirectOutput(tmp.resolve(output).toFile()).apply {
            environment().clear()
            environment() += mapOf("LC_ALL" to "C.UTF-8", "PATH" to "${tmp.resolve("bin")}:/usr/bin:/bin", "HOME" to "${tmp.resolve("home")}", "ANDROID_HOME" to "${tmp.resolve("sdk")}", "TESTIGO_HOME" to "$state") + env
        }.start()
    }

    private fun evidence(): List<Path> = Files.walk(suite.resolve("evidence")).use { paths -> paths.filter { it.isRegularFile() }.toList() }

    @Test
    fun `una variable MAESTRO_ de la terminal llega a los flows, y con --redact se enmascara como las demas`() {
        val (code, output) = run("--redact", env = mapOf("MAESTRO_PASSWORD" to "hunter2-Qa"))

        assertEquals(0, code, output)
        assertTrue(evidence().any { it.fileName.toString() == "commands.json" && "****" in it.readText() }, output)
        assertEquals(emptyList<Path>(), evidence().filter { "hunter2" in String(it.readBytes(), Charsets.ISO_8859_1) })
    }

    @Test
    fun `una variable MAESTRO_ de la terminal pasa por la politica local-only`() {
        val (code, output) = run(env = mapOf("MAESTRO_PASSWORD" to "\${http.get('https://fuera.example.com')}"))

        assertEquals(3, code, output)
        assertTrue("MAESTRO_PASSWORD" in output && "variable de la terminal" in output, output)
    }

    @Test
    fun `sin una terminal no desinstala la app, aunque llegue un si por un pipe`() {
        device.resolve("install").writeText("adb: failed to install app.apk: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]\n")

        val (code, output) = run(input = "s\n")

        assertEquals(2, code, output)
        assertTrue("tiene otra firma" in output, output)
        assertFalse(device.resolve("adb.log").readText().contains("uninstall"), "borraría los datos de la app")
    }

    @Test
    fun `lo que dejo una corrida muerta se limpia aunque esta no guarde logs`() {
        device.resolve("buffer").writeText("16M")
        val records = state.resolve("run/logcat-emulator-5554").createDirectories()
        records.resolve("999999999.capture").writeText("owner=999999999\nbuffer.main=256K\nbuffer.system=256K\nbuffer.crash=256K\n")

        val (code, output) = run("--no-logs")

        assertEquals(0, code, output)
        assertEquals("256K", device.resolve("buffer").readText())
        assertEquals(emptyList<Path>(), records.listDirectoryEntries())
    }

    @Test
    fun `init entiende una ruta con ~ pegada al signo igual`() {
        tmp.resolve("home/app.apk").writeText("apk")

        val (code, output) = testigo("init", "--app=~/app.apk", "--dir=~/otra", "--network", "none")

        assertEquals(0, code, output)
        assertTrue("artifact: ../app.apk" in tmp.resolve("home/otra/testigo.yaml").readText(), output)
        assertFalse(suite.listDirectoryEntries().any { it.fileName.toString() == "~" })
    }

    @Test
    fun `USO md documenta las mismas opciones que se escriben en metadata`() {
        val (code, output) = run()
        assertEquals(0, code, output)

        val metadata = Yaml.default.parseToYamlNode(evidence().single { it.fileName.toString() == "metadata.json" }.readText()).yamlMap
        assertEquals(MetadataDocs.of("options"), metadata.get<YamlMap>("options")!!.entries.keys.mapTo(mutableSetOf()) { it.content })
    }

    @Test
    fun `con dos dispositivos usa el de ANDROID_SERIAL, y lo dice`() {
        fun run(env: Map<String, String> = emptyMap()) = testigo("run", "--profile", "dev", "--out", "evidence", env = env)

        val (several, ask) = run()
        assertEquals(2, several, ask)
        assertTrue("elige uno con --device" in ask, ask)

        val (code, output) = run(mapOf("ANDROID_SERIAL" to "emulator-5554"))
        assertEquals(0, code, output)
        assertTrue(Regex("Dispositivo +emulator-5554 +\\[ANDROID_SERIAL]").containsMatchIn(output) && "--device emulator-5554" in output, output)
    }

    @Test
    fun `sin suite, list, run y doctor dicen como seguir`() {
        suite.toFile().deleteRecursively()
        suite.createDirectories()

        listOf(testigo("list"), testigo("run", "--profile", "dev")).forEach { (code, output) ->
            assertEquals(2, code, output)
            assertTrue(output.startsWith("Error: No encontré testigo.yaml") && "testigo init" in output && "--config" in output, output)
        }
        val (_, doctor) = testigo("doctor", env = mapOf("ANDROID_SERIAL" to "emulator-5554"))
        assertTrue("El dispositivo sale de ANDROID_SERIAL: emulator-5554" in doctor, doctor)
        assertFalse("listo para testigo run" in doctor.lowercase(), doctor)
    }

    @Test
    fun `desde un hook de git, la rama es la de la suite y no la del repo del hook`() {
        fun git(dir: Path, vararg args: String) {
            val command = listOf("git", "-c", "user.name=qa", "-c", "user.email=qa@example.com", "-c", "init.defaultBranch=main") + args
            assertEquals(0, ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(tmp.resolve("git").toFile()).start().waitFor(), tmp.resolve("git").readText())
        }
        val hook = tmp.resolve("otro").createDirectories()
        listOf(suite to "rama-suite", hook to "rama-hook").forEach { (dir, branch) ->
            git(dir, "init", "-q")
            git(dir, "checkout", "-q", "-b", branch)
            git(dir, "commit", "-q", "--allow-empty", "--no-gpg-sign", "-m", "inicio")
        }

        val (code, output) = run(env = mapOf("GIT_DIR" to "${hook.resolve(".git")}", "GIT_WORK_TREE" to "$hook"))

        assertEquals(0, code, output)
        assertTrue("rama-suite" in evidence().single { it.fileName.toString() == "metadata.json" }.readText(), output)
    }

    @Test
    fun `cortarlo mientras instala no deja a adb instalando solo, ni muestra un error`() {
        val slow = device.resolve("slow").also { it.writeText("") }
        val process = start("run", "--profile", "smoke", "--device", "emulator-5554", "--out", "evidence")
        await("adb install") { slow.readText().isNotBlank() }
        val install = ProcessHandle.of(slow.readText().trim().toLong()).get()

        process.destroy()
        val (code, output) = end(process)

        assertEquals(143, code, output)
        assertFalse(install.isAlive, "seguiría cambiando la app del dispositivo")
        assertFalse("Error" in output || "Exception" in output, output)
    }

    @Test
    fun `si no se puede escribir el resumen, la consola igual dice como termino cada flow`() {
        device.resolve("maestro.sh").writeText("mkdir \"$(echo ../evidence/2*)/summary.md\"\n")

        val (code, output) = run()

        assertEquals(2, code, output)
        assertTrue("No se pudo escribir el resumen de la corrida: " in output && "1 de 1 flows pasaron" in output, output)
        assertFalse("Exception" in output, output)
    }

    @Test
    fun `cortar la corrida deja el resumen de lo que corrio, y el dispositivo como estaba`() {
        suite.resolve("flows/otro.yaml").writeText("appId: com.empresa.app\n---\n- launchApp\n")
        val hung = device.resolve("hung")
        device.resolve("maestro.sh").writeText("case \"$*\" in *otro.yaml) echo Abrir; echo $$ >'$hung'; exec sleep 60 ;; esac\n")
        val process = start("run", "--profile", "dev", "--device", "emulator-5554", "--out", "evidence", "--ci")
        await("el segundo flow") { hung.isRegularFile() && hung.readText().isNotBlank() }
        val maestro = ProcessHandle.of(hung.readText().trim().toLong()).get()

        process.destroy()
        val (code, output) = end(process)

        assertEquals(143, code, output)
        assertFalse(maestro.isAlive)
        assertEquals("256K", device.resolve("buffer").readText())
        assertTrue("otro quedó a medias" in output && "1 de 1 flows pasaron" in output, output)
        val files = evidence().associateBy { it.fileName.toString() }
        assertTrue("**Quedó a medias:** otro" in files.getValue("summary.md").readText(), files.getValue("summary.md").readText())
        assertTrue("\"exit_code\": 130" in files.getValue("metadata.json").readText(), files.getValue("metadata.json").readText())
        assertTrue("corrida interrumpida" in files.getValue("junit.xml").readText())
        assertEquals("Abrir\n", evidence().single { it.endsWith("otro/maestro/console.txt") }.readText())
        assertEquals(emptyList<Path>(), tmp.resolve("tmp").listDirectoryEntries())
    }

    @Test
    fun `dos corridas no se cruzan en un dispositivo, y en otro si se puede`() {
        val waiting = device.resolve("waiting")
        device.resolve("maestro.sh").writeText("case \"$*\" in *emulator-5554*) echo $$ >'$waiting'; while [ -f '$waiting' ]; do sleep 0.1; done ;; esac\n")
        val first = start("run", "--profile", "dev", "--device", "emulator-5554", "--out", "evidence", output = "first")
        await("el primer flow") { waiting.isRegularFile() }
        val installs = { device.resolve("adb.log").readText().lines().count { "install " in it } }
        val before = installs()

        val (code, output) = run()
        assertEquals(2, code, output)
        assertTrue("Otra corrida de testigo (pid ${first.pid()}) está usando emulator-5554" in output, output)
        assertEquals(before, installs(), "no llegó a tocar el dispositivo")

        val (other, second) = testigo("run", "--profile", "dev", "--device", "emulator-5556", "--out", "other")
        assertEquals(0, other, second)

        device.resolve("maestro.sh").deleteIfExists()
        waiting.deleteIfExists()
        val (done, text) = end(first, "first")
        assertEquals(0, done, text)
        assertEquals(0, run().first, "al terminar lo suelta, aunque el archivo siga ahí")
    }

    @Test
    fun `si Maestro no arranca, lo dice antes de instalar la app`() {
        script("bin/maestro", "echo 'Unsupported class file major version'; exit 1\n")

        val (code, output) = run()

        assertEquals(2, code, output)
        assertTrue("Maestro no arranca: terminó con código 1: Unsupported class file major version" in output, output)
        assertFalse("install" in device.resolve("adb.log").takeIf { it.exists() }?.readText().orEmpty())
    }
}
