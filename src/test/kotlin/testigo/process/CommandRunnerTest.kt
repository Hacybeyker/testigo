package testigo.process

import testigo.ExitCode
import testigo.TestigoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CommandRunnerTest {

    @TempDir
    lateinit var tmp: Path

    /** El proceso que dejó su pid en [file]. */
    private fun process(file: Path): ProcessHandle? {
        val deadline = System.nanoTime() + 10.seconds.inWholeNanoseconds
        while ((!file.exists() || file.readText().isBlank()) && System.nanoTime() < deadline) Thread.sleep(20)
        return ProcessHandle.of(file.readText().trim().toLong()).orElse(null)
    }

    private fun gone(process: ProcessHandle?): Boolean =
        process == null || runCatching { process.onExit().get(5, TimeUnit.SECONDS) }.isSuccess

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `un comando colgado se corta al agotar su tiempo, y no queda corriendo`() {
        val pid = tmp.resolve("pid")

        val error = assertThrows(TestigoException::class.java) {
            ProcessCommandRunner().run(listOf("sh", "-c", "echo $$ >'$pid'; exec sleep 60"), 500.milliseconds)
        }

        assertEquals("sh no terminó en 500ms.", error.message)
        assertEquals(ExitCode.ENVIRONMENT, error.exitCode)
        assertTrue(gone(process(pid)), "seguiría usando el dispositivo")
    }

    @Test
    fun `una herramienta que no se puede ejecutar dice cual es, sin stacktrace`() {
        val error = assertThrows(TestigoException::class.java) { ProcessCommandRunner().run(listOf("${tmp.resolve("no-hay-adb")}", "devices"), 5.seconds) }

        assertTrue(error.message!!.startsWith("No se pudo ejecutar no-hay-adb devices: "), error.message)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si testigo se cierra, el comando en curso no lo sobrevive`() {
        Cleanup.runAll()
        val pid = tmp.resolve("pid")
        val run = thread { ProcessCommandRunner().run(listOf("sh", "-c", "echo $$ >'$pid'; exec sleep 60"), 60.seconds) }
        val command = process(pid)

        Cleanup.runAll()

        assertTrue(gone(command), "un bundletool o un adb install seguiría solo")
        run.join(5_000)
        assertFalse(run.isAlive)
        assertEquals(0, Cleanup.pending())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `una copia binaria solo vale si el comando termino bien, a tiempo y escribio algo`() {
        fun save(script: String) = tmp.resolve("copia").let { BinaryOutput.save(listOf("sh", "-c", script), it, 500.milliseconds) to it.toFile().readBytes().toList() }

        assertEquals(true to listOf<Byte>(97, -1, 0), save("printf 'a\\377\\000'"))
        assertEquals(false, save("printf a; exit 1").first, "una base a medias se leería como la red entera")
        assertEquals(false, save("exit 0").first)
        val pid = tmp.resolve("pid")
        assertEquals(false, save("echo $$ >'$pid'; printf a; exec sleep 60").first)
        assertTrue(gone(process(pid)))
        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `la causa de un fallo es la linea que la dice, o la ultima que no es ruido de Java`() {
        fun reason(stderr: String, stdout: String = "") = CommandResult(1, stdout, stderr).reason

        assertEquals(
            "adb: failed to install app.apk: Failure [INSTALL_FAILED_OLDER_SDK]",
            reason("adb: failed to install app.apk: Failure [INSTALL_FAILED_OLDER_SDK]\nError: otra cosa", stdout = "Performing Streamed Install"),
        )
        assertEquals("No key found with alias 'zz' in keystore.", reason("[BT:1.18.3] Error: No key found with alias 'zz' in keystore.\n\tat Main.main(Main.java:12)"))
        assertEquals(
            "java.io.FileNotFoundException: /x/debug.keystore (No space left on device)",
            reason("Generating 2048-bit RSA key pair\n\tfor: CN=Android Debug, O=Android, C=US", stdout = "keytool error: java.io.FileNotFoundException: /x/debug.keystore (No space left on device)"),
        )
        assertEquals("adb: device offline", reason("WARNING: algo\nadb: device offline\nPicked up JAVA_TOOL_OPTIONS: -Dx=y"))
        assertEquals("código 1", reason("\tat Main.main(Main.java:12)\n\t... 12 more"))
    }

    @Test
    fun `los errores nombran el subcomando, no el dispositivo ni las rutas`() {
        val runner = ProcessCommandRunner()

        assertEquals("adb logcat", runner.describe(listOf("/sdk/platform-tools/adb", "-s", "emulator-5554", "logcat", "-b", "crash", "-d")))
        assertEquals("adb devices", runner.describe(listOf("/sdk/platform-tools/adb", "devices", "-l")))
        assertEquals("aapt2 dump", runner.describe(listOf("/sdk/build-tools/35.0.0/aapt2", "dump", "badging", "/x/app.apk")))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `no hereda las variables que se le piden quitar`() {
        // HOME está siempre: hace de GIT_DIR dentro de un hook.
        val command = listOf("sh", "-c", "echo \"[\$HOME]\"")

        assertEquals("[]", ProcessCommandRunner(withoutEnv = setOf("HOME")).run(command, 10.seconds).stdout.trim())
        assertNotEquals("[]", ProcessCommandRunner().run(command, 10.seconds).stdout.trim())
    }
}
