package testigo.process

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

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

    @Volatile
    private var runThread: Thread? = null

    @Volatile
    private var parked = CountDownLatch(1)

    @Volatile
    private var beforeClosing: (() -> Unit)? = null

    /**
     * El hilo de la corrida tiene un flow que guardar: si testigo se cierra, sigue con sus comandos hasta terminarlo, y quien
     * cierra lo espera con [awaitRun].
     */
    @Volatile
    internal var saving = false

    /**
     * Lo primero de una corrida, en su hilo. Sin esto, [closing] no se enteraría de un Ctrl+C hasta el primer [register]: el
     * hilo seguiría con la JVM a medio cerrar y mostraría un error interno.
     */
    fun watch() {
        hook()
        runThread = Thread.currentThread()
        parked = CountDownLatch(1)
    }

    @Synchronized
    private fun hook() {
        if (hooked) return
        Runtime.getRuntime().addShutdownHook(Thread(::close, "testigo-cleanup"))
        hooked = true
    }

    internal fun close() {
        synchronized(this) { closing = true }
        val _ = beforeClosing?.let { runCatching(it) }
        runAll()
    }

    /** Lo que va antes de deshacer nada, como guardar lo que ya corrió. null cuando ya no hace falta: también se sale por aquí al terminar bien. */
    fun beforeClosing(action: (() -> Unit)?) {
        beforeClosing = action
    }

    /** Espera a que el hilo de la corrida termine de guardar y se detenga en [stopIfClosing]. false si no llegó en [limit]. */
    fun awaitRun(limit: Duration): Boolean = parked.await(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    @Synchronized
    fun register(key: Any, action: () -> Unit) {
        hook()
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

    /** Como [start], para un comando que también usan las acciones de limpieza y lo que guarda un flow: esos no esperan. */
    internal fun startCommand(open: () -> Process, close: (Process) -> Unit): Process =
        if (Thread.currentThread() === runThread && !saving) start(open, close) else open().also { process -> register(process) { close(process) } }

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

    /** Lo que sigue registrado. */
    @Synchronized
    internal fun pending(): Int = actions.size

    /** De a una: mientras corre, otro hilo puede quitar la suya porque ya terminó, o registrar algo que también hay que deshacer. */
    internal fun runAll() {
        while (true) {
            val action = synchronized(this) { actions.keys.lastOrNull()?.let(actions::remove) } ?: return
            val _ = runCatching(action)
        }
    }

    /**
     * Para el hilo de la corrida: si testigo se está cerrando, no sigue. Con Ctrl+C, Maestro termina y la corrida podría pasar
     * al flow siguiente mientras se limpia el dispositivo. El hilo espera aquí a que la JVM termine.
     */
    fun stopIfClosing() {
        while (closing) {
            if (Thread.currentThread() === runThread) parked.countDown()
            Thread.sleep(200)
        }
    }

    /** Tras un comando que falló: true si fue porque testigo se cierra. Con Ctrl+C, la señal lo mata a él un momento antes. */
    fun interrupted(): Boolean {
        Thread.sleep(300)
        return closing
    }

    /** Como [interrupted], para no seguir: el hilo espera aquí a que la JVM termine. */
    fun settle() {
        if (interrupted()) stopIfClosing()
    }
}
