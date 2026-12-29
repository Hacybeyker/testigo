package testigo.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path

class PathsTest {

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `una ruta arrastrada a la terminal se entiende con sus barras o con comillas`() {
        val cwd = Path.of("/suite")
        val expected = Path.of("/builds/mi app (1).apk")
        assertEquals(expected, cwd.resolveTyped("""/builds/mi\ app\ \(1\).apk """))
        assertEquals(expected, cwd.resolveTyped("'/builds/mi app (1).apk'"))
        assertEquals(Path.of("/suite/app.apk"), cwd.resolveTyped("./app.apk"))
    }
}
