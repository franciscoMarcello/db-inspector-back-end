package com.chico.dbinspector.email

import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.report.ReportService
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.quartz.Scheduler
import org.quartz.Trigger
import org.quartz.TriggerKey
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.util.UUID

/** Seguranca de metodo ligada (sem subir a aplicacao inteira): o /email/send recorrente cai em schedule(). */
@SpringJUnitConfig(EmailScheduleMethodSecurityTest.Config::class)
class EmailScheduleMethodSecurityTest(@Autowired private val scheduler: EmailReportScheduler) {

    @Configuration
    @EnableMethodSecurity
    class Config {
        @Bean
        fun scheduler(): EmailReportScheduler {
            val quartz = Mockito.mock(Scheduler::class.java)
            Mockito.`when`(quartz.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
            val properties = DbInspectorProperties()
            return EmailReportScheduler(
                scheduler = quartz,
                sqlExecClient = Mockito.mock(SqlExecClient::class.java),
                emailService = EmailReportService(Mockito.mock(JavaMailSender::class.java), properties, ObjectMapper()),
                comparisonService = EmailComparisonService(),
                hanaQueryService = HanaQueryService(null),
                reportService = Mockito.mock(ReportService::class.java),
                cronService = EmailScheduleCronService(properties),
                mapper = ObjectMapper(),
                executionService = Mockito.mock(EmailScheduleExecutionService::class.java)
            )
        }
    }

    private fun login(vararg authorities: String) {
        val principal = com.chico.dbinspector.auth.AuthUserPrincipal(UUID.randomUUID(), "u", "u@gruporovema.com.br", "x", true, authorities.toList())
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private val sql = EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY")
    private val report = EmailReportRequest(
        to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT", reportId = UUID.randomUUID()
    )

    @Test
    fun `envio recorrente exige EMAIL_SCHEDULE_WRITE para SQL e REPORT`() {
        login("EMAIL_SEND")
        assertThrows(AccessDeniedException::class.java) { scheduler.schedule(sql, "select 1") }
        assertThrows(AccessDeniedException::class.java) { scheduler.schedule(report, "") }
    }

    @Test
    fun `com EMAIL_SCHEDULE_WRITE o envio recorrente passa pela seguranca`() {
        login("EMAIL_SEND", "EMAIL_SCHEDULE_WRITE")
        scheduler.schedule(sql, "select 1")
    }
}
