package testigo.preflight

import testigo.util.userHome
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TestigoHomeTest {
    @Test
    fun `una TESTIGO_HOME vacia es como no definirla, igual que en install sh y en setup`() {
        val default = userHome(emptyMap()).resolve(".testigo")

        assertEquals(listOf(default, default, Path.of("/otra")), listOf(emptyMap(), mapOf("TESTIGO_HOME" to ""), mapOf("TESTIGO_HOME" to "/otra")).map { TestigoHome.dir(it) })
    }
}
