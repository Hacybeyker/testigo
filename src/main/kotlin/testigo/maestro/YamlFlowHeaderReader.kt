package testigo.maestro

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.DuplicateKeyException
import com.charleskorn.kaml.MalformedYamlException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import kotlinx.serialization.Serializable
import testigo.config.ConfigErrors
import testigo.config.EnvFile
import testigo.policy.YamlCause
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Lee el header de un flow con kaml. No es estricto: el header de Maestro tiene muchas claves
 * (onFlowStart, env, jsEngine...) que el runner no necesita.
 */
class YamlFlowHeaderReader : FlowHeaderReader {
    private val yaml = Yaml(
        configuration = YamlConfiguration(strictMode = false, anchorsAndAliases = AnchorsAndAliases.Permitted()),
    )

    /** `tags:` sin valor es un null: no por eso se pierden el nombre y el appId. */
    @Serializable
    private data class Fields(val appId: String? = null, val name: String? = null, val tags: List<String>? = null)

    override fun read(path: Path): FlowHeader {
        val header = FlowHeaderText.extract(path.readText().removePrefix(EnvFile.BOM))
        if (header.isBlank()) return FlowHeader()
        return try {
            yaml.decodeFromString(Fields.serializer(), header).let { FlowHeader(it.appId, it.name, it.tags.orEmpty()) }
        } catch (e: YamlException) {
            val syntax = e is MalformedYamlException || e is DuplicateKeyException
            val reason = if (syntax) YamlCause.explain(e.message, header.lines().getOrNull(e.line - 1).orEmpty()) else ConfigErrors.explain(e)
            throw IllegalArgumentException("línea ${e.line}: $reason", e)
        }
    }
}
