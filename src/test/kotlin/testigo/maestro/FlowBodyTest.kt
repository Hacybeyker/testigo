package testigo.maestro

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class FlowBodyTest {

    @TempDir
    lateinit var tmp: Path

    private val start = """"evalScriptCommand":{"scriptString":"${'$'}{http.get('http://127.0.0.1:1/start?token=a')}"}"""
    private val stop = start.replace("/start", "/stop")
    private val hook = """"runFlowCommand":{"commands":[]}"""
    private val configuration = """"applyConfigurationCommand":{"config":{}}"""
    private val back = """"backPressCommand":{}"""

    private fun skipped(header: String, vararg commands: Pair<String, Int>): Boolean {
        val flow = tmp.resolve("caso.yaml").also { it.writeText("appId: a\n$header---\n- back\n") }
        return FlowBody.skipped(commands.joinToString(",", "[", "]") { (command, depth) -> """{"command":{$command},"metadata":{"depth":$depth}}""" }, flow)
    }

    @Test
    fun `solo hooks es no haber probado nada`() {
        assertTrue(skipped("onFlowStart:\n  - back\n", hook to 0, back to 1, configuration to 0))
        assertTrue(skipped("onFlowComplete: [back]\n", start to 0, configuration to 0, back to 0, stop to 0), "con los avisos de la grabación")
    }

    @Test
    fun `con algun comando del flow esta bien`() {
        assertFalse(skipped("", configuration to 0, back to 0))
        assertFalse(skipped("onFlowComplete:\n  - back\n", start to 0, configuration to 0, back to 0, back to 0, stop to 0))
    }

    @Test
    fun `si no se entiende, no se dice nada`() {
        assertFalse(skipped("", back to 0), "sin la configuración")
        assertFalse(FlowBody.skipped("{}", tmp.resolve("no-existe.yaml")))
        assertFalse(FlowBody.skipped("no es JSON", tmp.resolve("no-existe.yaml")))
    }
}
