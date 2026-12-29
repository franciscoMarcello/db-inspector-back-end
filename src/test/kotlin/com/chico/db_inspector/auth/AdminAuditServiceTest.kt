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
    fun `log guarda a cadeia X-Forwarded-For e o remoteAddr`() {
        val request = MockHttpServletRequest().apply {
            addHeader("X-Forwarded-For", "8.8.8.8, 10.0.0.5")
            remoteAddr = "10.0.1.7"
        }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        service.log("ACAO", "TIPO", null)

        val details = savedDetails()
        assertEquals("8.8.8.8, 10.0.0.5", details["forwardedFor"])
        assertEquals("10.0.1.7", details["remoteAddr"])
    }

    @Test
    fun `logSsoLogin grava AUTH_SSO_LOGIN`() {
        val userId = UUID.randomUUID()

        service.logSsoLogin(userId, "ana@rovema.com.br", 1767000000L, "sid-1")

        val entity = savedEntity()
        assertEquals("AUTH_SSO_LOGIN", entity.action)
        assertEquals("USER", entity.targetType)
        assertEquals(userId.toString(), entity.targetId)
        val details = details(entity)
        assertEquals("ana@rovema.com.br", details["email"])
        assertEquals(1767000000L, (details["authTime"] as Number).toLong())
        assertEquals("sid-1", details["sid"])
    }

    // No login SSO ainda nao ha principal no SecurityContext: sem isso actor_email/actor_user_id ficam nulos.
    @Test
    fun `logSsoLogin preenche o ator com o usuario que entrou`() {
        val userId = UUID.randomUUID()

        service.logSsoLogin(userId, "ana@rovema.com.br", 1767000000L, "sid-1")

        val entity = savedEntity()
        assertEquals(userId, entity.actorUserId)
        assertEquals("ana@rovema.com.br", entity.actorEmail)
    }

    // Chamados dentro de transacao readOnly (runVersion) ou que pode sofrer rollback (principalFor):
    // sem transacao propria a linha nao e gravada.
    @Test
    fun `auditoria de consulta e login roda em transacao propria`() {
        listOf("logReportRun", "logSqlQuery", "logSsoLogin").forEach { name ->
            val method = AdminAuditService::class.java.methods.first { it.name == name }
            val tx = method.getAnnotation(org.springframework.transaction.annotation.Transactional::class.java)
            assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, tx?.propagation, name)
        }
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
    fun `logReportRun corta sql em 20000`() {
        service.logReportRun(null, "R", 2, "tela", "x".repeat(25_000), emptyMap(), token = "Alef")

        val details = savedDetails()
        assertEquals(20_000, (details["sql"] as String).length)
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
