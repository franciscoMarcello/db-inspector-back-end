package com.chico.dbinspector.email

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import java.time.Instant

class EmailScheduleExecutionServiceTest {
    private val repository = Mockito.mock(EmailScheduleExecutionRepository::class.java)
    private val service = EmailScheduleExecutionService(repository)
    private val fire = Instant.parse("2026-12-01T12:00:00Z")

    @Test
    fun `start devolve null so para a violacao da chave unica do horario`() {
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java)))
            .thenThrow(DataIntegrityViolationException("duplicate key value violates unique constraint \"uk_email_schedule_exec_fire\""))
        assertNull(service.start("s1", fire, "SCHEDULE"))
    }

    @Test
    fun `start propaga qualquer outra violacao e limita triggeredBy`() {
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java)))
            .thenThrow(DataIntegrityViolationException("null value in column \"status\" violates not-null constraint"))
        org.junit.jupiter.api.Assertions.assertThrows(DataIntegrityViolationException::class.java) { service.start("s1", fire, "SCHEDULE") }

        Mockito.reset(repository)
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java))).thenAnswer { it.arguments[0] }
        val started = service.start("s1", fire, "x".repeat(999), "u-1", "dono@gruporovema.com.br")
        assertNotNull(started)
        assertEquals(320, started!!.triggeredBy!!.length)
        assertEquals("u-1", started.ownerId)
    }

    @Test
    fun `finish deve gravar status, erro truncado e fim`() {
        val entity = EmailScheduleExecutionEntity(scheduleId = "s1", fireTime = fire)
        service.finish(entity, ExecutionStatus.FAILED, error = "x".repeat(900))
        assertEquals("FAILED", entity.status)
        assertEquals(500, entity.error!!.length)
        assertNotNull(entity.finishedAt)
        Mockito.verify(repository).save(entity)
    }

    @Test
    fun `page deve limitar o tamanho da pagina`() {
        val pageable = PageRequest.of(0, 100)
        Mockito.`when`(repository.findByScheduleIdOrderByStartedAtDesc("s1", pageable)).thenReturn(PageImpl(emptyList(), pageable, 0))
        val page = service.page("s1", -3, 5000)
        assertEquals(0, page.page)
        assertEquals(100, page.size)
    }
}
