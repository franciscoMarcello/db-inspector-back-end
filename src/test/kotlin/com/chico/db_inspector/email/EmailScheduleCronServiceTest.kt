package com.chico.dbinspector.email

import com.chico.dbinspector.config.DbInspectorProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.ZonedDateTime

class EmailScheduleCronServiceTest {
    private val service = EmailScheduleCronService(DbInspectorProperties())
    private val zone = service.scheduleZone

    private fun resolve(token: String, fire: String) =
        service.resolveParams(mapOf("d" to token), ZonedDateTime.parse(fire).withZoneSameInstant(zone))["d"]

    @Test
    fun `tokens relativos devem resolver a partir do horario de disparo`() {
        val fire = "2026-12-02T08:00:00-04:00"
        assertEquals("2026-12-02", resolve("@hoje", fire))
        assertEquals("2026-12-01", resolve("@ontem", fire))
        assertEquals("2026-12-01", resolve("@inicio_mes", fire))
        assertEquals("2026-12-31", resolve("@fim_mes", fire))
        assertEquals("2026-11-01", resolve("@inicio_mes_anterior", fire))
        assertEquals("2026-11-30", resolve("@fim_mes_anterior", fire))
        assertEquals("2026-11-23", resolve("@inicio_semana_anterior", fire))
        assertEquals("2026-11-29", resolve("@fim_semana_anterior", fire))
    }

    @Test
    fun `virada de mes e de ano`() {
        assertEquals("2026-12-31", resolve("@ontem", "2027-01-01T08:00:00-04:00"))
        assertEquals("2026-12-01", resolve("@inicio_mes_anterior", "2027-01-05T08:00:00-04:00"))
        assertEquals("2026-12-31", resolve("@fim_mes_anterior", "2027-01-05T08:00:00-04:00"))
        assertEquals("2026-12-28", resolve("@inicio_semana_anterior", "2027-01-05T08:00:00-04:00"))
        assertEquals("2027-01-03", resolve("@fim_semana_anterior", "2027-01-05T08:00:00-04:00"))
    }

    @Test
    fun `usa o fuso do agendamento e nao o UTC`() {
        // 02:00 UTC de 02/12 ainda e dia 01/12 em Porto Velho
        assertEquals("2026-12-01", resolve("@hoje", "2026-12-02T02:00:00Z"))
    }

    @Test
    fun `valores comuns passam e token desconhecido e recusado`() {
        assertEquals("abc", resolve("abc", "2026-12-02T08:00:00-04:00"))
        assertThrows(IllegalArgumentException::class.java) { resolve("@amanha", "2026-12-02T08:00:00-04:00") }
    }

    @Test
    fun `lista de tokens e resolvida por elemento e outros tipos sao recusados`() {
        val fire = ZonedDateTime.parse("2026-12-02T08:00:00-04:00")
        val resolved = service.resolveParams(mapOf("dias" to listOf("@hoje", "@ontem", "2026-01-01"), "n" to "Matriz, Porto Velho"), fire)
        assertEquals(listOf("2026-12-02", "2026-12-01", "2026-01-01"), resolved["dias"])
        assertEquals("Matriz, Porto Velho", resolved["n"])
        listOf<Any>(1, true, mapOf("a" to 1), listOf(1)).forEach {
            assertThrows(IllegalArgumentException::class.java) { service.resolveParams(mapOf("p" to it), fire) }
        }
    }
}
