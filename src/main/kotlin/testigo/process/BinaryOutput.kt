package testigo.process

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Para un comando con salida binaria, como `adb exec-out`: va directo a un archivo, sin pasar por texto. */
object BinaryOutput {
    /** true si [command] terminó bien, a tiempo, y escribió algo en [target]. */
    fun save(command: List<String>, target: Path, timeout: Duration = 2.minutes): Boolean {
        val builder = ProcessBuilder(command)
            .redirectOutput(target.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        val process = Cleanup.startCommand(builder::start) { it.destroyForcibly() }
        try {
            if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return false
            }
        } finally {
            Cleanup.unregister(process)
        }
        return process.exitValue() == 0 && target.isRegularFile() && target.fileSize() > 0
    }
}
