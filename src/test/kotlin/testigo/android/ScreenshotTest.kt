package testigo.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class ScreenshotTest {
    @TempDir
    lateinit var tmp: Path

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 1, 2)

    @Test
    fun `guarda el PNG del dispositivo elegido, sin los avisos de screencap`() {
        val commands = mutableListOf<List<String>>()
        val target = tmp.resolve("timeout.png")

        val taken = Screenshot(Path.of("adb"), "emulator-5554") { command, file, _ -> commands += command; file.writeBytes(png); true }.take(target)

        assertTrue(taken)
        assertEquals(png.toList(), target.readBytes().toList())
        // En exec-out, stderr va mezclado: con varias pantallas, screencap escribe ahí un aviso que rompería el PNG.
        assertEquals(listOf(listOf("adb", "-s", "emulator-5554", "exec-out", "screencap -p 2>/dev/null")), commands)
    }

    @Test
    fun `lo que no es un PNG, o un adb que falla, no cuenta como captura`() {
        fun take(save: (List<String>, Path, kotlin.time.Duration) -> Boolean) = Screenshot(Path.of("adb"), "s", save).take(tmp.resolve("x.png"))

        assertFalse(take { _, file, _ -> file.writeText("/system/bin/sh: screencap: not found"); true })
        assertFalse(take { _, file, _ -> file.writeText(""); true })
        assertFalse(take { _, _, _ -> false })
        assertFalse(take { _, _, _ -> throw IOException("no existe adb") })
    }
}
