package testigo.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CommandRunnerTest {

    @Test
    fun `los errores nombran el subcomando, no el dispositivo ni las rutas`() {
        val runner = ProcessCommandRunner()

        assertEquals("adb logcat", runner.describe(listOf("/sdk/platform-tools/adb", "-s", "emulator-5554", "logcat", "-b", "crash", "-d")))
        assertEquals("adb devices", runner.describe(listOf("/sdk/platform-tools/adb", "devices", "-l")))
        assertEquals("aapt2 dump", runner.describe(listOf("/sdk/build-tools/35.0.0/aapt2", "dump", "badging", "/x/app.apk")))
    }
}
