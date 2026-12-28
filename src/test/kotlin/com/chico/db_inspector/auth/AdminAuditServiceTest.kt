package com.chico.dbinspector.auth

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import tools.jackson.databind.ObjectMapper
import java.util.UUID

class AdminAuditServiceTest {
    private val repository = Mockito.mock(AdminAuditLogRepository::class.java)
    private val objectMapper = ObjectMapper()
    private val service = AdminAuditService(repository, objectMapper)

    @AfterEach
    fun cleanup() {
        RequestContextHolder.resetRequestAttributes()
    }

    @Test
    fun `log grava o primeiro IP do X-Forwarded-For`() {
        val request = MockHttpServletRequest().apply {
            addHeader("X-Forwarded-For", "10.0.0.9, 172.18.0.2")
            remoteAddr = "172.18.0.2"
        }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        service.log("ACAO", "TIPO", null)

        assertEquals("10.0.0.9", savedDetails()["clientIp"])
    }

    @Test
    fun `log sem requisicao nao grava clientIp`() {
        service.log("ACAO", "TIPO", null)

        assertFalse(savedDetails().containsKey("clientIp"))
    }

    @Test
    fun `logReportRun grava sql e params`() {
        val reportId = UUID.randomUUID()

        service.logReportRun(reportId, "Venda de Graos", null, "tela", "SELECT 1", mapOf("safra" to "2026"))

        val entity = savedEntity()
        assertEquals("REPORT_RUN", entity.action)
        assertEquals("REPORT", entity.targetType)
        assertEquals(reportId.toString(), entity.targetId)
        val details = details(entity)
        assertEquals("Venda de Graos", details["relatorio"])
        assertEquals("tela", details["modo"])
        assertEquals("SELECT 1", details["sql"])
        assertEquals(mapOf("safra" to "2026"), details["params"])
        assertFalse(details.containsKey("token"))
    }

    @Test
    fun `logReportRun corta sql em 4000`() {
        service.logReportRun(null, "R", 2, "tela", "x".repeat(5_000), emptyMap(), token = "Alef")

        val details = savedDetails()
        assertEquals(4_000, (details["sql"] as String).length)
        assertEquals("Alef", details["token"])
        assertEquals(2, details["versao"])
    }

    @Test
    fun `logSqlQuery grava SQL_QUERY`() {
        service.logSqlQuery("select 1")

        val entity = savedEntity()
        assertEquals("SQL_QUERY", entity.action)
        assertEquals("SQL", entity.targetType)
        assertNull(entity.targetId)
        assertEquals("select 1", details(entity)["sql"])
    }

    private fun savedEntity(): AdminAuditLogEntity {
        val captor = ArgumentCaptor.forClass(AdminAuditLogEntity::class.java)
        Mockito.verify(repository).save(captor.capture())
        return captor.value
    }

    private fun savedDetails(): Map<*, *> = details(savedEntity())

    private fun details(entity: AdminAuditLogEntity): Map<*, *> =
        objectMapper.readValue(entity.details, Map::class.java)
}
