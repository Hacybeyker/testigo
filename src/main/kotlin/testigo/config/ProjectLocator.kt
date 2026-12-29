package testigo.config

import java.nio.file.Path
import kotlin.io.path.isRegularFile

object ProjectLocator {
    const val FILE_NAME = "testigo.yaml"
    const val NOT_FOUND = "No encontré $FILE_NAME en esta carpeta ni en las de arriba: crea la suite con testigo init, entra a su carpeta " +
        "o indícala con --config."

    /** Busca testigo.yaml desde [start] hacia arriba, como hace git con .git. */
    fun find(start: Path): Path? =
        generateSequence(start.toAbsolutePath().normalize()) { it.parent }
            .map { it.resolve(FILE_NAME) }
            .firstOrNull { it.isRegularFile() }
}
