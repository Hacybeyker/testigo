package testigo.artifact

import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.setLastModifiedTime
import kotlin.time.Duration.Companion.hours

/**
 * Los APKs que bundletool generó desde cada AAB, en `~/.testigo/cache/apks`. Cada build y cada dispositivo distinto suman uno
 * del tamaño de la app: al pasar [limit], se borran los que hace más que no se usan.
 */
class ApkCache(val dir: Path, val limit: Long = LIMIT) {

    fun files(): List<Path> =
        if (dir.isDirectory()) dir.listDirectoryEntries("*.apks").filterNot { it.name.endsWith(PARTIAL) } else emptyList()

    /** Lo que ocupan, en bytes. */
    fun size(): Long = files().sumOf(::sizeOf)

    /** [file] se acaba de usar: es el último que se borraría. */
    fun used(file: Path) {
        val _ = runCatching { file.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis())) }
    }

    /** Borra del menos usado al más usado hasta volver al límite. No toca los de la última hora: otra corrida puede estar instalándolos. */
    fun trim() {
        var size = size()
        val recent = System.currentTimeMillis() - 1.hours.inWholeMilliseconds
        for ((file, time) in files().map { it to timeOf(it) }.sortedBy { it.second }) {
            if (size <= limit || time > recent) return
            size -= sizeOf(file)
            val _ = runCatching { file.deleteIfExists() }
        }
    }

    // Otra corrida puede borrar uno mientras se miran.
    private fun sizeOf(file: Path): Long = runCatching { file.fileSize() }.getOrDefault(0)

    private fun timeOf(file: Path): Long = runCatching { file.getLastModifiedTime().toMillis() }.getOrDefault(0)

    companion object {
        /** Lo que se está generando; al terminar pierde este final. */
        internal const val PARTIAL = ".tmp.apks"

        const val LIMIT = 2L * 1024 * 1024 * 1024
    }
}
