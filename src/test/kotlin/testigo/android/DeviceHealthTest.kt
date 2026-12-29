package testigo.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import testigo.TestigoException
import testigo.process.CommandResult
import java.nio.file.Path

class DeviceHealthTest {

    /** Lo que contesta un emulador con Android 15 a las tres preguntas. */
    private fun output(freeKb: Int = 5_091_736, timeout: String = "2147483647", stayOn: Boolean = false) = """
        Filesystem       1K-blocks   Used Available Use% Mounted on
        /dev/block/dm-44   6082144 848196   $freeKb  15% /data/user/0
        $timeout
          mStayOn=$stayOn
    """.trimIndent() + "\n"

    private fun warnings(output: String, sdk: Int? = 35, serial: String = "NJ4") =
        DeviceHealth.warnings(Adb(Path.of("adb")) { _, _ -> CommandResult(0, output, "") }, DeviceInfo(serial, "Pixel", "15", sdk))

    @Test
    fun `un dispositivo sano no avisa de nada, y tampoco uno que no contesta`() {
        assertEquals(emptyList<Any>(), warnings(output()))
        assertEquals(emptyList<Any>(), warnings("df: /data: Permission denied\nnull\n"))
        val hung = Adb(Path.of("adb")) { _, _ -> throw TestigoException("adb shell no terminó en 30s.") }
        assertEquals(emptyList<Any>(), DeviceHealth.warnings(hung, DeviceInfo("NJ4", "Pixel", "15", 35)))
    }

    @Test
    fun `avisa si queda poco espacio`() {
        val warning = warnings(output(freeKb = 19_976)).single()

        assertEquals("Espacio", warning.name)
        assertTrue("quedan 19 MB libres" in warning.what, warning.what)
    }

    @Test
    fun `avisa si la pantalla se apaga pronto, salvo que siga encendida mientras carga`() {
        val warning = warnings(output(timeout = "30000"), serial = "adb-1A (2)._adb-tls-connect._tcp").single()

        assertTrue("se apaga a los 30 s" in warning.what, warning.what)
        assertTrue("adb -s 'adb-1A (2)._adb-tls-connect._tcp' shell settings put system screen_off_timeout 1800000" in warning.fix, warning.fix)
        assertEquals(emptyList<Any>(), warnings(output(timeout = "30000", stayOn = true)))
        assertEquals(emptyList<Any>(), warnings(output(timeout = "120000")))
    }

    @Test
    fun `avisa si Android es menor al que pide el driver de Maestro`() {
        assertEquals("Android", warnings(output(), sdk = 23).single().name)
        assertEquals(emptyList<Any>(), warnings(output(), sdk = 24))
    }
}
