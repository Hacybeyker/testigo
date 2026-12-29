package testigo.android

import testigo.TestigoException
import testigo.util.shellQuote

/**
 * Lo que puede hacer fallar un flow por culpa del dispositivo y que testigo no arregla solo, porque no cambia sus ajustes.
 * Lo dicen `testigo run`, antes de empezar, y `testigo doctor`. Solo lee.
 */
object DeviceHealth {
    /** Los APK del driver de Maestro 2.11.0 declaran `minSdkVersion 24`. */
    const val MAESTRO_MIN_SDK = 24

    /** Con menos, fallan la instalación de la app o la del driver de Maestro. Android avisa con el mismo margen. */
    private const val LOW_SPACE_MB = 500

    /** Un flow puede pasar este rato esperando sin tocar la pantalla. */
    private const val SHORT_SCREEN_SECONDS = 60

    /** [name] nombra la revisión en doctor; [what] es lo que pasa y [fix] qué hacer. */
    data class Warning(val name: String, val what: String, val fix: String)

    /** Vacío si todo está bien o si no se pudo leer: no saberlo no es un problema. */
    fun warnings(adb: Adb, device: DeviceInfo): List<Warning> {
        val output = try {
            adb.shell(device.serial, "df -k /data; settings get system screen_off_timeout; dumpsys power | grep mStayOn=").stdout
        } catch (_: TestigoException) {
            ""
        }
        return listOfNotNull(android(device), space(output), screen(output, device.serial))
    }

    private fun android(device: DeviceInfo): Warning? {
        if (device.sdk == null || device.sdk >= MAESTRO_MIN_SDK) return null
        return Warning(
            "Android",
            "Android ${device.androidRelease} es muy viejo para Maestro: su driver pide Android 7 (API $MAESTRO_MIN_SDK) o más y no se va a instalar",
            "Usa otro dispositivo.",
        )
    }

    /** `/dev/block/dm-44   6082144 848196   5091736  15% /data`: el espacio libre es el número de delante del porcentaje. */
    private fun space(output: String): Warning? {
        val free = Regex("""(?m)^\S+\s+\d+\s+\d+\s+(\d+)\s+\d+%""").find(output)?.groupValues?.get(1)?.toLongOrNull()?.div(1024) ?: return null
        if (free >= LOW_SPACE_MB) return null
        return Warning(
            "Espacio",
            "quedan $free MB libres en el dispositivo: puede fallar la instalación de la app o la del driver de Maestro",
            "Borra apps o archivos. En un emulador, sube su almacenamiento interno.",
        )
    }

    /** `mStayOn` ya junta el ajuste de «mantener encendida mientras carga» con si está cargando. */
    private fun screen(output: String, serial: String): Warning? {
        val seconds = Regex("""(?m)^\s*(\d+)\s*$""").find(output)?.groupValues?.get(1)?.toLongOrNull()?.div(1000) ?: return null
        if (seconds >= SHORT_SCREEN_SECONDS || "mStayOn=true" in output) return null
        return Warning(
            "Pantalla",
            "se apaga a los $seconds s sin tocarla: un flow que espere más que eso va a fallar",
            "Para 30 minutos: adb -s ${shellQuote(serial)} shell settings put system screen_off_timeout 1800000",
        )
    }
}
