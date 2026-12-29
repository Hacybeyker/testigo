package testigo.artifact

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream

/**
 * Qué build instaló el runner en cada dispositivo: hash del artefacto y `lastUpdateTime` que reportó el dispositivo
 * justo después. Si alguien instala otra cosa a mano, `lastUpdateTime` cambia y el runner vuelve a instalar.
 */
class InstallState(private val file: Path) {

    data class Record(val sha256: String, val lastUpdateTime: String)

    fun get(serial: String, packageName: String): Record? {
        val value = load().getProperty(key(serial, packageName)) ?: return null
        val sha256 = value.substringBefore('|')
        return Record(sha256, value.substringAfter('|', ""))
    }

    fun put(serial: String, packageName: String, record: Record) {
        file.parent.createDirectories()
        locked {
            val properties = load()
            properties.setProperty(key(serial, packageName), "${record.sha256}|${record.lastUpdateTime}")
            val tmp = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
            tmp.outputStream().use { properties.store(it, "Instalaciones hechas por testigo. Se puede borrar sin problema.") }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /**
     * Entre leer y escribir, otra corrida (en otro dispositivo) podría anotar la suya, y se perdería una de las dos. Donde no se
     * puede bloquear (una carpeta de red, un candado de otra persona) se anota igual: lo peor es que la app se vuelva a instalar.
     */
    private fun locked(action: () -> Unit) {
        fun <T> orNull(open: () -> T): T? = try {
            open()
        } catch (_: IOException) {
            null
        }
        orNull { FileChannel.open(file.resolveSibling("${file.fileName}.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE) }.use { channel ->
            val _ = channel?.let { orNull(it::lock) }
            action()
        }
    }

    private fun load(): Properties = Properties().also { properties ->
        if (file.exists()) file.inputStream().use { properties.load(it) }
    }

    private fun key(serial: String, packageName: String) = "$serial/$packageName"
}
