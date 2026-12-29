package testigo.android

import testigo.TestigoException
import testigo.util.shellQuote
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Elige el dispositivo de la corrida. Con `--device`, ese serial; sin él, el único listo.
 * Con más de uno conectado nunca adivina: pide `--device`, porque Maestro y adb podrían elegir distinto.
 */
object DeviceSelector {
    /** Estados por los que pasa un dispositivo recién conectado antes de quedar listo. */
    private val SETTLING = setOf("authorizing", "connecting", "offline")
    private const val SETTLE_CHECKS = 5

    /**
     * Como [select], pero le da unos segundos a un dispositivo que se está conectando. [devices] lee `adb devices` cada vez.
     */
    fun await(devices: () -> List<AdbDevice>, requested: String?, sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) }): AdbDevice {
        var found = devices()
        repeat(SETTLE_CHECKS) {
            val candidates = found.filter { requested == null || it.serial == requested }
            if (candidates.any { it.ready } || candidates.none { it.state in SETTLING }) return select(found, requested)
            sleep(1.seconds)
            found = devices()
        }
        return select(found, requested)
    }

    fun select(devices: List<AdbDevice>, requested: String?): AdbDevice {
        if (requested != null) {
            val device = devices.firstOrNull { it.serial == requested }
                ?: throw TestigoException("El dispositivo $requested no está conectado. ${connected(devices)}")
            if (!device.ready) throw TestigoException(notReady(device))
            return device
        }

        val ready = devices.filter { it.ready }
        return when {
            ready.size == 1 -> ready.single()
            ready.size > 1 -> throw TestigoException(
                "Hay ${ready.size} dispositivos conectados: elige uno con --device <serial>.\n" +
                    ready.joinToString("\n") { "  ${shellQuote(it.serial)}" + (it.model?.let { model -> "  ($model)" } ?: "") },
            )
            devices.size == 1 -> throw TestigoException(notReady(devices.single()))
            devices.isNotEmpty() -> throw TestigoException("Ningún dispositivo está listo:\n" + devices.joinToString("\n") { "  ${notReady(it)}" })
            else -> throw TestigoException(
                "No hay dispositivos conectados: inicia el emulador o conecta un teléfono con Depuración USB activada.",
            )
        }
    }

    /** Por qué no se puede usar y qué hacer. Los estados son los de `adb devices` (`connection_state_name`, en adb.cpp). */
    private fun notReady(device: AdbDevice): String {
        val serial = device.serial
        return when (device.state) {
            "unauthorized" -> "$serial no autorizó la depuración: acepta el aviso \"¿Permitir depuración USB?\" en el teléfono."
            "authorizing" -> "$serial espera la autorización de la depuración: desbloquéalo y acepta el aviso si aparece."
            "connecting" -> "$serial no termina de conectarse: desconéctalo y vuelve a conectarlo."
            "offline" -> "$serial está offline: reconéctalo o reinicia adb con `adb kill-server`."
            "no permissions" -> "$serial está conectado, pero tu usuario de Linux no tiene permiso para usarlo: agrega las reglas " +
                "de udev de Android (en Debian y Ubuntu, el paquete android-sdk-platform-tools-common) y vuelve a conectarlo."
            "bootloader" -> "$serial está en el bootloader, no en Android: reinícialo con `fastboot -s ${shellQuote(serial)} reboot`."
            "recovery", "rescue", "sideload" ->
                "$serial está en modo ${device.state}, no en Android: reinícialo desde su pantalla o con `adb -s ${shellQuote(serial)} reboot`."
            "detached" -> "adb soltó a $serial (`adb detach`): recupéralo con `adb -s ${shellQuote(serial)} attach`."
            else -> "$serial no está listo (estado: ${device.state})."
        }
    }

    private fun connected(devices: List<AdbDevice>): String =
        if (devices.isEmpty()) {
            "No hay ninguno conectado."
        } else {
            "Conectados: " + devices.joinToString(", ") { "${it.serial} (${it.state})" } + "."
        }
}
