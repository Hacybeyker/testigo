package testigo.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppExitsTest {

    /** `dumpsys activity exit-info`, capturado de un emulador con Android 15: Maestro cerró la app, y antes ella llamó a `System.exit(3)`. */
    private val real = """
        ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)
        Last Timestamp of Persistence Into Persistent Storage: 1969-12-31 19:00:00.000
          package: com.empresa.app
            Historical Process Exit for uid=10207
                ApplicationExitInfo #0:
                  timestamp=2026-12-29 10:47:44.710 pid=7019 realUid=10207 packageUid=10207 definingUid=10207 user=0
                  process=com.empresa.app reason=10 (USER REQUESTED) subreason=21 (FORCE STOP) status=0
                  importance=100 pss=0.00 rss=0.00 description=stop com.empresa.app due to from pid 7603 state=empty trace=null
                ApplicationExitInfo #1:
                  timestamp=2026-12-29 10:46:20.047 pid=4056 realUid=10207 packageUid=10207 definingUid=10207 user=0
                  process=com.empresa.app reason=1 (EXIT_SELF) subreason=0 (UNKNOWN) status=3
                  importance=100 pss=0.00 rss=0.00 description=null state=empty trace=null
    """.trimIndent()

    @Test
    fun `dice que la app se cerro sola y con que codigo, y no cuenta el cierre que hace Maestro`() {
        val exits = AppExits.parse(real)

        assertEquals(listOf(10, 1), exits.map { it.reason })
        assertEquals("la app se cerró sola, sin un crash (System.exit, código 3)", AppExits.explain(exits))
        assertNull(AppExits.explain(exits.take(1)), "force-stop: lo pidió Maestro")
        assertNull(AppExits.explain(AppExits.parse("")))
    }

    @Test
    fun `una senal o la falta de memoria se explican, un crash y un proceso en segundo plano no`() {
        fun explain(reason: Int, status: Int = 0, importance: Int = 100) = AppExits.explain(listOf(AppExits.Exit("x", reason, status, importance)))

        assertTrue(explain(2, status = 9)!!.contains("señal 9"))
        assertTrue(explain(3)!!.contains("falta de memoria"))
        assertNull(explain(4), "un crash ya tiene su archivo")
        assertNull(explain(6), "y un ANR también")
        assertNull(explain(3, importance = 400), "Android cierra procesos en segundo plano todo el tiempo")
    }
}
