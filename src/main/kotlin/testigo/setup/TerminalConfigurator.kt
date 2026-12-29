package testigo.setup

import testigo.TestigoException
import testigo.util.ensureDirectory
import testigo.util.reason
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.writeText

/** Qué se escribió. [profileError]: no se pudo tocar el perfil (archivo de solo lectura, una política de la empresa). */
data class TerminalResult(val envFile: Path, val profile: Path?, val backup: Path?, val profileChanged: Boolean, val profileError: String?)

/**
 * Deja el entorno de testigo en la terminal sin root: escribe el archivo de entorno y, si la terminal no lo carga sola
 * (fish sí), agrega al final del perfil un bloque marcado que lo carga. Antes de cambiar el perfil guarda una copia.
 */
object TerminalConfigurator {

    fun apply(s: MachineState, entries: List<EnvEntry>): TerminalResult {
        val envFile = s.shell.envFile
        try {
            envFile.parent.ensureDirectory()
            envFile.writeText(SetupPlan.rendered(s, entries))
        } catch (e: IOException) {
            throw TestigoException("No pude escribir ${s.show(envFile)}: ${e.reason()}")
        }
        val profile = s.shell.profile ?: return TerminalResult(envFile, null, null, profileChanged = false, profileError = null)
        return try {
            val existing = if (profile.isRegularFile()) ShellEnv.readProfile(profile) else null
            val updated = ShellEnv.upsert(existing, s.profileBlock)
            if (updated == existing) return TerminalResult(envFile, profile, null, profileChanged = false, profileError = null)
            val backup = existing?.let { backup(profile) }
            profile.parent?.ensureDirectory()
            ShellEnv.writeProfile(profile, updated)
            TerminalResult(envFile, profile, backup, profileChanged = true, profileError = null)
        } catch (e: IOException) {
            TerminalResult(envFile, profile, null, profileChanged = false, profileError = e.reason())
        }
    }

    /** `.zshrc.testigo-backup` es el perfil de antes de testigo y no se pisa: las copias siguientes llevan la fecha. */
    private fun backup(profile: Path): Path {
        val first = profile.resolveSibling(profile.name + ShellEnv.BACKUP_SUFFIX)
        if (first.exists() && Files.mismatch(profile, first) == -1L) return first
        val copy = if (first.exists()) first.resolveSibling("${first.name}-${LocalDateTime.now().format(STAMP)}") else first
        if (!copy.exists()) Files.copy(profile, copy)
        return copy
    }

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
}
