package testigo.cli

import testigo.config.ConfigEdit
import testigo.config.ConfigPaths
import testigo.config.LoadedProject
import testigo.config.RunOptions
import testigo.util.displayFrom
import testigo.util.resolvePath
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Lo que `--save` va a escribir en `testigo.yaml`. [skipped]: lo que se pidió y no se puede guardar, con su motivo.
 * [requested]: false si ningún flag de la corrida tiene lugar en `testigo.yaml`.
 */
internal data class SaveRequest(val edits: List<ConfigEdit>, val skipped: List<String> = emptyList(), val requested: Boolean = true) {

    operator fun plus(other: SaveRequest) =
        SaveRequest(edits + other.edits, skipped + other.skipped, requested || other.requested)

    companion object {
        /** Los flags que tienen lugar en `testigo.yaml` y todavía no están ahí. Las rutas quedan relativas a `testigo.yaml`. */
        fun fromFlags(given: RunOptions, project: LoadedProject, cwd: Path): SaveRequest {
            val skipped = mutableListOf<String>()
            val edits = buildList {
                given.app?.let { cwd.resolvePath(it) }?.let { app ->
                    if (app.isRegularFile()) {
                        add(ConfigEdit.artifact(ConfigPaths.relative(project.dir, app)))
                    } else {
                        skipped += "--app: no existe ${app.displayFrom(cwd)}"
                    }
                }
                given.profile?.let { add(ConfigEdit.profile(it)) }
                if (given.flows.size > 1) skipped += "--flows: testigo.yaml guarda una sola ruta"
                given.flows.singleOrNull()?.let { cwd.resolvePath(it) }?.let { flows ->
                    val relative = ConfigPaths.relative(project.dir, flows)
                    add(ConfigEdit.flows(if (flows.isDirectory() && !relative.endsWith("/")) "$relative/" else relative))
                }
                given.videoBitrate?.let { add(ConfigEdit.videoBitrate(it)) }
                given.networkFormat?.let { add(ConfigEdit.networkFormat(it)) }
                // Tienen su clave, pero cambian lo que hace cada perfil: se escriben a mano.
                given.network?.takeIf { it != project.config.network.capture }?.let { skipped += "--network: escríbelo en network.capture" }
                given.flowTimeout?.takeIf { it != project.config.defaults.flowTimeoutS }?.let { skipped += "--flow-timeout: escríbelo en defaults.flow_timeout_s" }
                given.keepRaw?.takeIf { it != project.config.evidence.keepRaw }?.let { skipped += "${if (it) "--keep-raw" else "--no-keep-raw"}: escríbelo en evidence.keep_raw" }
                given.redact?.let { add(ConfigEdit.redact(it)) }
                given.out?.let { add(ConfigEdit.evidenceDir(ConfigPaths.relative(project.dir, cwd.resolvePath(it)))) }
            }
            return SaveRequest(
                edits = edits.filterNot { it.applied(project.config) },
                skipped = skipped,
                requested = edits.isNotEmpty() || skipped.isNotEmpty(),
            )
        }
    }
}
