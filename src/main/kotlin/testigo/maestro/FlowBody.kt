package testigo.maestro

import testigo.config.EnvFile
import testigo.policy.KamlTreeParser
import testigo.policy.TreeList
import testigo.policy.TreeMap
import testigo.policy.YamlDocuments
import testigo.util.Json
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Red de seguridad contra un falso verde: Maestro sale con 0, pero solo corrió los hooks del flow. Dentro de un `runFlow` lo
 * hace sin avisar, según lo que devuelva `onFlowStart`.
 */
internal object FlowBody {
    private const val CONFIGURATION = "applyConfigurationCommand"

    /**
     * Maestro anota en `commands.json` los hooks de `onFlowStart`, después la configuración, después los comandos del flow y al
     * final `onFlowComplete`. true si tras la configuración no hay más que `onFlowComplete`; false también si no se puede saber.
     */
    fun skipped(commandsJson: String, flow: Path): Boolean = runCatching {
        val entries = (Json.parse(commandsJson) as List<*>).map { it as Map<*, *> }
        val configuration = entries.indexOfFirst { CONFIGURATION in (it["command"] as Map<*, *>) }
        if (configuration < 0) return false
        val ran = entries.drop(configuration + 1).filter { ((it["metadata"] as Map<*, *>)["depth"] as? Number ?: 0).toInt() == 0 }
        val own = ran.count { StepTimeline.isRecorderHook(it["command"] as Map<*, *>) }
        ran.size - own <= completeHooks(flow)
    }.getOrDefault(false)

    private fun completeHooks(flow: Path): Int {
        val header = YamlDocuments.split(flow.readText().removePrefix(EnvFile.BOM)).first().text
        val hooks = (KamlTreeParser().parse(header) as TreeMap).entries.firstOrNull { it.first.text == "onFlowComplete" }?.second
        return (hooks as? TreeList)?.items?.size ?: 0
    }
}
