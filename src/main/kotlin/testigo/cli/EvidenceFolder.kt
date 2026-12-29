package testigo.cli

import testigo.config.ConfigPaths
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isWritable

/** Si la carpeta de la evidencia no se va a poder crear, mejor saberlo antes de instalar la app y correr un flow. */
internal object EvidenceFolder {

    /** null si se puede escribir en [dir]. No crea nada: revisa la primera carpeta que ya existe. */
    fun problem(dir: Path, cwd: Path): String? {
        val existing = generateSequence(dir.toAbsolutePath().normalize()) { it.parent }
            .firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: return null
        val shown = ConfigPaths.relative(cwd, existing)
        return when {
            !existing.isDirectory() -> "$shown no es una carpeta: la evidencia no se puede guardar en ${ConfigPaths.relative(cwd, dir)}. $FIX"
            !existing.isWritable() -> "No tienes permiso para escribir en ${if (shown == ".") "esta carpeta" else shown}, donde va la evidencia. $FIX"
            else -> null
        }
    }

    private const val FIX = "Elige otra con --out o evidence.dir."
}
