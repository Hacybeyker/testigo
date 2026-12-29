package testigo.preflight

import testigo.TestigoException
import testigo.util.ensureDirectory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.readText

/**
 * Una corrida por dispositivo. Dos a la vez terminan bien y con la evidencia dañada: la segunda reinstala la app de la primera,
 * le limpia el logcat y le corta el video. En dos dispositivos distintos no se estorban.
 *
 * Es un candado del sistema sobre un archivo de [dir][take]: lo suelta solo cuando el proceso termina, también con `kill -9`. Por
 * eso el archivo se queda, y que exista no quiere decir que haya una corrida.
 */
object DeviceLock {
    /** Los de este proceso. Sin una referencia, el recolector cerraría el archivo y con él el candado. */
    private val held = ConcurrentHashMap<Path, FileLock>()

    /** Toma el de [serial] hasta que testigo termine. Si no se puede ni crear el archivo, la corrida sigue sin candado. */
    fun take(dir: Path, serial: String) {
        val file = dir.toAbsolutePath().resolve(serial.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".lock")
        if (held.containsKey(file)) return
        try {
            dir.ensureDirectory()
            val channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = channel.tryLock()
            if (lock == null) {
                channel.close()
                throw busy(file, serial)
            }
            held[file] = lock
            channel.truncate(0)
            channel.write(ByteBuffer.wrap("${ProcessHandle.current().pid()}\n".toByteArray()))
        } catch (_: IOException) {
            // Una carpeta de solo lectura, o un disco de red sin candados.
        }
    }

    private fun busy(file: Path, serial: String): TestigoException {
        val pid = runCatching { file.readText().trim().toLong() }.getOrNull()
        return TestigoException(
            "Otra corrida de testigo${pid?.let { " (pid $it)" } ?: ""} está usando $serial, y las dos se dañarían la evidencia. " +
                "Espera a que termine, o usa otro dispositivo con --device.",
        )
    }
}
