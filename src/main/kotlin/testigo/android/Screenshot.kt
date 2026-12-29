package testigo.android

import testigo.process.BinaryOutput
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Lo que muestra la pantalla del dispositivo en este momento. No lo cambia ni deja nada en él. */
class Screenshot(
    private val adb: Path,
    private val serial: String,
    private val save: (List<String>, Path, Duration) -> Boolean = BinaryOutput::save,
) {
    /** La guarda en [target], un PNG. false si no se pudo: un dispositivo colgado también cuelga a adb. */
    fun take(target: Path): Boolean = try {
        // En exec-out, stderr va mezclado: con varias pantallas, screencap escribe ahí un aviso que rompería el PNG.
        save(listOf(adb.toString(), "-s", serial, "exec-out", "screencap -p 2>/dev/null"), target, TIMEOUT) &&
            target.inputStream().use { it.readNBytes(PNG.size) }.contentEquals(PNG)
    } catch (_: IOException) {
        false
    }

    private companion object {
        val TIMEOUT = 15.seconds
        val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    }
}
