package testigo.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import kotlin.time.Duration.Companion.seconds

class CommandRunnerTest {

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
