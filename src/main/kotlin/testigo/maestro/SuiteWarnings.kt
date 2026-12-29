package testigo.maestro

import testigo.config.EnvFile
import testigo.config.ProjectLocator
import testigo.policy.FlowWarning
import testigo.policy.KamlTreeParser
import testigo.policy.TreeMap
import testigo.policy.YamlSyntaxException
import testigo.util.displayFrom
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/** Lo que conviene saber de la carpeta de flows y no se ve leyendo un flow solo. */
internal object SuiteWarnings {
    /** Las claves del `config.yaml` de Maestro que deciden qué corre, y lo que va en su lugar: testigo le pasa un flow por vez. */
    private val WORKSPACE = mapOf(
        "flows" to "la carpeta va en flows de ${ProjectLocator.FILE_NAME} o en --flows",
        "includeTags" to "para elegir por tag, usa --tags",
        "excludeTags" to "para excluir por tag, usa --exclude-tags",
        "executionOrder" to "los flows corren en el orden de sus rutas",
    )

    fun of(roots: List<Path>, flows: List<FlowFile>, cwd: Path): List<FlowWarning> = roots.mapNotNull(::ignoredConfig) + repeatedNames(flows, cwd)

    private fun ignoredConfig(root: Path): FlowWarning? {
        val file = listOf("config.yaml", "config.yml").map(root::resolve).firstOrNull { it.isRegularFile() } ?: return null
        val config = try {
            KamlTreeParser().parse(file.readText().removePrefix(EnvFile.BOM)) as? TreeMap
        } catch (_: YamlSyntaxException) {
            null
        } catch (_: IOException) {
            null
        }
        val keys = config?.entries.orEmpty().map { it.first }.filter { it.text in WORKSPACE }.ifEmpty { return null }
        val fix = keys.joinToString("; ") { WORKSPACE.getValue(it.text) }.replaceFirstChar(Char::uppercase)
        return FlowWarning(file, keys.first().line, "define ${keys.joinToString { it.text }}, que testigo no aplica", fix)
    }

    private fun repeatedNames(flows: List<FlowFile>, cwd: Path): List<FlowWarning> {
        val folders = FlowExecutor.uniqueNames(flows)
        return flows.indices.groupBy { flows[it].displayName.lowercase() }.values.flatMap { same ->
            same.drop(1).map { index ->
                FlowWarning(
                    flows[index].path, null, "se llama ${flows[index].displayName}, igual que ${flows[same.first()].path.displayFrom(cwd)}",
                    "En la evidencia quedan como ${folders[same.first()]} y ${folders[index]}: cambia el name de uno",
                )
            }
        }
    }

    /** Los flows cuyo `appId` no es [packageName], la app que se prueba. */
    fun otherApp(flows: List<FlowFile>, packageName: String): List<FlowWarning> = flows
        .filter { flow -> flow.header.appId.let { it != null && "\${" !in it && it != packageName } }
        .groupBy { it.header.appId }
        .map { (appId, same) ->
            FlowWarning(
                same.first().path, null, "usa appId $appId, distinto de la app que se prueba ($packageName)",
                "Maestro abriría la otra: corrige el appId del flow, o el build", same.size - 1,
            )
        }

    /** La carpeta [root], que no existe. Si al lado hay flows en `.maestro/`, el nombre que usa Maestro, lo dice. */
    fun missing(root: Path, cwd: Path): String {
        val usual = root.resolveSibling(".maestro")
        if (!usual.isDirectory() || !FlowDiscovery.hasFlows(usual)) return root.displayFrom(cwd)
        return "${root.displayFrom(cwd)}. Hay flows en ${usual.displayFrom(cwd)}: pon esa carpeta en flows de ${ProjectLocator.FILE_NAME}, o en --flows"
    }
}
