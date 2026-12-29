package testigo.process

/**
 * Lo que hay que deshacer si la corrida se corta a la mitad (Ctrl+C o el proceso termina): el wrapper de video junto
 * al flow, los videos en el dispositivo, logcat corriendo y los datos crudos en carpetas temporales. Cada parte se
 * registra mientras existe y se quita al terminar bien; al cerrarse la JVM se ejecuta lo que quede, de lo último a
 * lo primero. Un fallo en una acción no impide las demás.
 *
 * Las acciones corren sin el candado tomado: una puede esperar a otro hilo (el que cierra el video) que a su vez registra o
 * quita algo aquí. Con el candado, los dos se esperarían para siempre.
 */
object Cleanup {
    private val actions = LinkedHashMap<Any, () -> Unit>()
    private var hooked = false

    /** La JVM se está cerrando: no hay que empezar nada más. */
    @Volatile
    internal var closing = false

    @Synchronized
    fun register(key: Any, action: () -> Unit) {
        if (!hooked) {
            Runtime.getRuntime().addShutdownHook(Thread({ synchronized(this) { closing = true }; runAll() }, "testigo-cleanup"))
            hooked = true
        }
        actions[key] = action
    }

    /**
     * Abre un proceso y registra cómo cerrarlo, sin que el cierre de testigo quepa en medio: así no queda uno que nadie cierre.
     * Si ya se está cerrando no abre nada, y el hilo espera como en [stopIfClosing]. Solo para el hilo de la corrida: una
     * acción de limpieza se quedaría esperándose a sí misma.
     */
    fun start(open: () -> Process, close: (Process) -> Unit): Process {
        while (true) {
            synchronized(this) {
                if (!closing) return open().also { process -> register(process) { close(process) } }
            }
            stopIfClosing()
        }
    }

    /**
     * Unos cambios que no pueden quedar a la mitad: si testigo se cierra, espera a que terminen. Tienen que ser cosa de un
     * momento, y vale lo mismo que en [start] para quien lo llama.
     */
    fun <T> uninterrupted(block: () -> T): T {
        while (true) {
            synchronized(this) { if (!closing) return block() }
            stopIfClosing()
        }
    }

    @Synchronized
    fun unregister(key: Any) {
        actions.remove(key)
    }

    /** Lo que sigue registrado, para probarlo sin cerrar la JVM. */
    @Synchronized
    internal fun pending(): Int = actions.size

    /** Repite mientras haya algo: una acción puede registrar otra cosa que también hay que deshacer. */
    internal fun runAll() {
        while (true) {
            val pending = synchronized(this) { actions.values.toList().asReversed().also { actions.clear() } }
            if (pending.isEmpty()) return
            pending.forEach { action -> runCatching(action) }
        }
    }

    /**
     * Para el hilo de la corrida: si testigo se está cerrando, no sigue. Con Ctrl+C, Maestro termina y la corrida podría pasar
     * al flow siguiente mientras se limpia el dispositivo. El hilo espera aquí a que la JVM termine.
     */
    fun stopIfClosing() {
        while (closing) Thread.sleep(200)
    }

    /** Tras un comando que falló: con Ctrl+C, la señal lo mata a él un momento antes de que testigo empiece a cerrarse. */
    fun settle() {
        Thread.sleep(300)
        stopIfClosing()
    }
}
