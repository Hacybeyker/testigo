package testigo.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import kotlin.time.Duration.Companion.seconds

class CommandRunnerTest {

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
