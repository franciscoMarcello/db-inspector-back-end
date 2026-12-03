package com.chico.dbinspector.email

import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.report.ReportService
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Date
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.quartz.CronTrigger
import org.quartz.JobDetail
import org.quartz.Scheduler
import org.quartz.Trigger
import org.quartz.TriggerKey
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.ExchangeFunction
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono

class EmailReportSchedulerTest {

    @Test
    fun `scheduleDetailed should create cron and apply America Porto Velho timezone`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java)))
            .thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)

        val response = scheduler.scheduleDetailed(
            body = EmailReportRequest(
                sql = "select 1",
                to = "dev@gruporovema.com.br",
                time = "08:00",
                days = listOf("mon", "wed")
            ),
            query = "select 1"
        )

        assertEquals("0 0 8 ? * MON,WED", response.cron)
        assertEquals("NORMAL", response.status)
        assertEquals(true, response.sendOnlyIfDifferent)
        assertTrue(response.comparisonTolerances.isEmpty())

        val triggerCaptor = ArgumentCaptor.forClass(Trigger::class.java)
        Mockito.verify(schedulerMock).scheduleJob(Mockito.any(JobDetail::class.java), triggerCaptor.capture())
        val cronTrigger = triggerCaptor.value as CronTrigger
        assertEquals("America/Porto_Velho", cronTrigger.timeZone.id)
    }

    @Test
    fun `scheduleDetailed paused cria rascunho que nao dispara antes da pausa nem compensa horarios perdidos`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java)))
            .thenReturn(Trigger.TriggerState.PAUSED)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)
        val before = System.currentTimeMillis()

        val response = scheduler.scheduleDetailed(
            body = EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br", time = "08:00", days = listOf("mon")),
            query = "select 1",
            paused = true
        )

        assertEquals("PAUSED", response.status)
        val triggerCaptor = ArgumentCaptor.forClass(Trigger::class.java)
        val order = Mockito.inOrder(schedulerMock)
        order.verify(schedulerMock).scheduleJob(Mockito.any(JobDetail::class.java), triggerCaptor.capture())
        order.verify(schedulerMock).pauseTrigger(triggerCaptor.value.key)
        val trigger = triggerCaptor.value as CronTrigger
        assertEquals(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING, trigger.misfireInstruction)
        assertTrue(trigger.startTime.time >= before + 59_000)
    }

    @Test
    fun `scheduleDetailed should reject invalid day alias`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))

        val ex = assertThrows(IllegalArgumentException::class.java) {
            scheduler.scheduleDetailed(
                body = EmailReportRequest(
                    sql = "select 1",
                    to = "dev@gruporovema.com.br",
                    time = "08:00",
                    days = listOf("monday")
                ),
                query = "select 1"
            )
        }

        assertEquals("Dia invalido em 'days': monday (use mon,tue,wed,thu,fri,sat,sun)", ex.message)
    }

    @Test
    fun `scheduler should fallback to America Porto Velho when timezone is invalid`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java)))
            .thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("Invalid/Zone", schedulerMock)

        scheduler.scheduleDetailed(
            body = EmailReportRequest(
                sql = "select 1",
                to = "dev@gruporovema.com.br",
                time = "08:00",
                days = listOf("fri")
            ),
            query = "select 1"
        )

        val triggerCaptor = ArgumentCaptor.forClass(Trigger::class.java)
        Mockito.verify(schedulerMock).scheduleJob(Mockito.any(JobDetail::class.java), triggerCaptor.capture())
        val cronTrigger = triggerCaptor.value as CronTrigger
        assertEquals("America/Porto_Velho", cronTrigger.timeZone.id)
    }

    @Test
    fun `scheduleDetailed should reject compareWithSap without secondSql`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))

        val ex = assertThrows(IllegalArgumentException::class.java) {
            scheduler.scheduleDetailed(
                body = EmailReportRequest(
                    sql = "select 1",
                    to = "dev@gruporovema.com.br",
                    compareWithSap = true,
                    time = "08:00",
                    days = listOf("mon")
                ),
                query = "select 1"
            )
        }

        assertEquals("Para comparar com SAP, informe 'secondSql'", ex.message)
    }

    @Test
    fun `deve gerar cron diario e mensal`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)

        val daily = scheduler.scheduleDetailed(
            EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br", time = "07:30", frequency = "DAILY"), "select 1"
        )
        val monthly = scheduler.scheduleDetailed(
            EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br", time = "07:30", frequency = "MONTHLY", monthDay = 5), "select 1"
        )

        assertEquals("0 30 7 * * ?", daily.cron)
        assertEquals("DAILY", daily.frequency)
        assertEquals("0 30 7 5 * ?", monthly.cron)
        assertEquals(5, monthly.monthDay)
        val legacy = EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br", time = "07:30", frequency = "MONTHLY", monthDay = 29)
        assertThrows(IllegalArgumentException::class.java) { scheduler.scheduleDetailed(legacy, "select 1") }
    }

    @Test
    fun `deve recusar destinatario de dominio externo ao salvar`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))

        val ex = assertThrows(IllegalArgumentException::class.java) {
            scheduler.scheduleDetailed(
                EmailReportRequest(sql = "select 1", to = "dev@example.com", time = "08:00", days = listOf("mon")), "select 1"
            )
        }
        assertTrue(ex.message!!.startsWith("Destinatario fora dos dominios permitidos em 'to': dev@example.com"))
    }

    @Test
    fun `nao deve guardar bearer nem endpoint no Quartz e deve guardar o dono`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)
        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_WRITE")
        try {
            scheduler.scheduleDetailed(
                EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br", time = "08:00", days = listOf("mon")), "select 1"
            )
        } finally {
            // limpeza fica por conta do AfterEach
        }

        val detailCaptor = ArgumentCaptor.forClass(JobDetail::class.java)
        Mockito.verify(schedulerMock).scheduleJob(detailCaptor.capture(), Mockito.any(Trigger::class.java))
        val data = detailCaptor.value.jobDataMap
        assertFalse(data.containsKey("bearer"))
        assertFalse(data.containsKey("endpointUrl"))
        assertEquals("dono@gruporovema.com.br", data.getString("createdBy"))
        assertEquals("SQL", data.getString("source"))
    }

    @Test
    fun `fonte REPORT nao exige sql, valida o relatorio com os parametros resolvidos e guarda os parametros`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val reportService = Mockito.mock(ReportService::class.java)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock, reportService)
        val reportId = java.util.UUID.randomUUID()

        val response = scheduler.scheduleDetailed(
            EmailReportRequest(
                to = "dev@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT", reportId = reportId,
                attachPdf = true, reportParams = mapOf("ini" to "2026-01-01")
            ), ""
        )

        assertEquals("REPORT", response.source)
        assertEquals(mapOf("ini" to "2026-01-01"), response.reportParams)
        Mockito.verify(reportService).requireSchedulable(reportId, true, mapOf("ini" to "2026-01-01"))
    }

    @Test
    fun `fonte REPORT sem reportId ou com compareWithSap deve ser recusada`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))
        assertThrows(IllegalArgumentException::class.java) {
            scheduler.scheduleDetailed(EmailReportRequest(to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT"), "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            scheduler.scheduleDetailed(
                EmailReportRequest(to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT",
                    reportId = java.util.UUID.randomUUID(), compareWithSap = true), ""
            )
        }
    }

    private fun auth(id: String, email: String, vararg authorities: String) {
        val principal = com.chico.dbinspector.auth.AuthUserPrincipal(
            java.util.UUID.nameUUIDFromBytes(id.toByteArray()), email, email, "x", true, authorities.toList()
        )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    private fun schedulerWithOwner(ownerId: String?, ownerEmail: String?): EmailReportScheduler {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        val key = org.quartz.JobKey("s1", "email-report")
        val detail = Mockito.mock(JobDetail::class.java)
        val data = org.quartz.JobDataMap().apply {
            put("createdById", ownerId ?: "")
            put("createdBy", ownerEmail ?: "")
        }
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(schedulerMock.getJobDetail(key)).thenReturn(detail)
        Mockito.`when`(detail.jobClass).thenReturn(EmailReportJob::class.java)
        Mockito.`when`(detail.jobDataMap).thenReturn(data)
        return createScheduler("America/Porto_Velho", schedulerMock)
    }

    @org.junit.jupiter.api.BeforeEach
    fun defaultLogin() = auth("padrao", "padrao@gruporovema.com.br", "EMAIL_SCHEDULE_WRITE")

    @org.junit.jupiter.api.AfterEach
    fun clearAuth() = SecurityContextHolder.clearContext()

    @Test
    fun `historico so para o dono ou ADMIN`() {
        val ownerUuid = java.util.UUID.nameUUIDFromBytes("dono".toByteArray()).toString()
        val scheduler = schedulerWithOwner(ownerUuid, "dono@gruporovema.com.br")
        val page = EmailScheduleExecutionPage(emptyList(), 0, 20, 0)
        Mockito.`when`(executionService.page("s1", 0, 20)).thenReturn(page)

        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertEquals(page, scheduler.executions("s1", 0, 20))

        auth("outro", "outro@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        val ex = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { scheduler.executions("s1", 0, 20) }
        assertEquals(HttpStatus.FORBIDDEN, ex.statusCode)

        auth("admin", "admin@gruporovema.com.br", "EMAIL_SCHEDULE_READ", "ROLE_ADMIN")
        assertEquals(page, scheduler.executions("s1", 0, 20))
    }

    @Test
    fun `agendamento apagado ou inexistente so ADMIN le o historico`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))
        Mockito.`when`(executionService.page("gone", 0, 20)).thenReturn(EmailScheduleExecutionPage(emptyList(), 0, 20, 0))
        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { scheduler.executions("gone", 0, 20) }
        auth("admin", "admin@gruporovema.com.br", "EMAIL_SCHEDULE_READ", "ROLE_ADMIN")
        assertEquals(0L, scheduler.executions("gone", 0, 20).total)
    }

    @Test
    fun `editar preserva o dono original`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val key = org.quartz.JobKey("s1", "email-report")
        val detail = org.quartz.impl.JobDetailImpl("s1", "email-report", EmailReportJob::class.java).apply {
            jobDataMap.put("createdById", "owner-id")
            jobDataMap.put("createdBy", "dono@gruporovema.com.br")
            jobDataMap.put("bearer", "Bearer legado")
            jobDataMap.put("endpointUrl", "https://x/sql/exec/")
        }
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(schedulerMock.getJobDetail(key)).thenReturn(detail)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)
        auth("editor", "editor@gruporovema.com.br", "EMAIL_SCHEDULE_WRITE")

        val response = scheduler.updateSchedule(
            "s1", EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", days = listOf("mon")), "select 1"
        )

        assertEquals("dono@gruporovema.com.br", response.createdBy)
        assertEquals("owner-id", detail.jobDataMap.getString("createdById"))
        assertFalse(detail.jobDataMap.containsKey("bearer"))
        assertFalse(detail.jobDataMap.containsKey("endpointUrl"))
    }

    @Test
    fun `SQL com pdfMode report e reportId e recusado ao salvar e no envio imediato`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))
        val body = EmailReportRequest(
            sql = "select 1", to = "a@gruporovema.com.br", time = "08:00", days = listOf("mon"),
            attachPdf = true, pdfMode = "report", reportId = java.util.UUID.randomUUID()
        )
        assertEquals(ScheduleMessages.LEGACY_REPORT_PDF, assertThrows(IllegalArgumentException::class.java) { scheduler.scheduleDetailed(body, "select 1") }.message)
        assertEquals(
            ScheduleMessages.LEGACY_REPORT_PDF,
            assertThrows(IllegalArgumentException::class.java) {
                scheduler.sendNow(body, com.chico.dbinspector.web.UpstreamContext("https://x/sql/exec/", "Bearer t"), "select 1")
            }.message
        )
    }

    @Test
    fun `destinatario vazio ou malformado e recusado ao salvar`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))
        listOf("", "a..b@gruporovema.com.br", "a@gruporovema.com.br,,", ",,;").forEach { to ->
            assertThrows(IllegalArgumentException::class.java) {
                scheduler.scheduleDetailed(EmailReportRequest(sql = "select 1", to = to, time = "08:00", days = listOf("mon")), "select 1")
            }
        }
    }

    @Test
    fun `agendamento sem UUID de dono nao e lido por e-mail, so por ADMIN`() {
        val scheduler = schedulerWithOwner(null, "dono@gruporovema.com.br")
        Mockito.`when`(executionService.page("s1", 0, 20)).thenReturn(EmailScheduleExecutionPage(emptyList(), 0, 20, 0))
        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { scheduler.executions("s1", 0, 20) }
        auth("admin", "admin@gruporovema.com.br", "EMAIL_SCHEDULE_READ", "ROLE_ADMIN")
        assertEquals(0L, scheduler.executions("s1", 0, 20).total)
    }

    @Test
    fun `editar agendamento sem UUID de dono faz do editor o dono`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val key = org.quartz.JobKey("s1", "email-report")
        val detail = org.quartz.impl.JobDetailImpl("s1", "email-report", EmailReportJob::class.java).apply {
            jobDataMap.put("createdBy", "legado@gruporovema.com.br")
        }
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(schedulerMock.getJobDetail(key)).thenReturn(detail)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)
        auth("editor", "editor@gruporovema.com.br", "EMAIL_SCHEDULE_WRITE")

        scheduler.updateSchedule("s1", EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", days = listOf("mon")), "select 1")

        assertEquals(java.util.UUID.nameUUIDFromBytes("editor".toByteArray()).toString(), detail.jobDataMap.getString("createdById"))
        assertEquals("editor@gruporovema.com.br", detail.jobDataMap.getString("createdBy"))
    }

    private fun legacyJob(name: String, legacy: Boolean = true) =
        org.quartz.impl.JobDetailImpl(name, "email-report", EmailReportJob::class.java).apply {
            jobDataMap.put("sql", "select 1")
            if (legacy) { jobDataMap.put("bearer", "Bearer x"); jobDataMap.put("endpointUrl", "https://x") }
        }

    @Test
    fun `limpeza remove chaves antigas, ignora o ja limpo e e idempotente`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        val legacy = legacyJob("a")
        val clean = legacyJob("b", legacy = false)
        val keys = listOf(legacy, clean).associateBy { it.key }
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(keys.keys.toSet())
        keys.forEach { (k, d) -> Mockito.`when`(schedulerMock.getJobDetail(k)).thenReturn(d) }
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)

        assertEquals(1, scheduler.purgeLegacyKeys())
        assertFalse(legacy.jobDataMap.containsKey("bearer"))
        assertEquals("select 1", legacy.jobDataMap.getString("sql"))
        Mockito.verify(schedulerMock).addJob(legacy, true, true)
        assertEquals(0, scheduler.purgeLegacyKeys())
    }

    @Test
    fun `limpeza nao recria job apagado entre a listagem e a limpeza`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        val key = org.quartz.JobKey("gone", "email-report")
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(schedulerMock.getJobDetail(key)).thenReturn(null)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)

        assertEquals(0, scheduler.purgeLegacyKeys())
        Mockito.verify(schedulerMock, Mockito.never()).addJob(Mockito.any(JobDetail::class.java), Mockito.anyBoolean(), Mockito.anyBoolean())
    }

    @Test
    fun `limpeza nao reverte uma edicao feita antes dela`() {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        val edited = legacyJob("a", legacy = false).apply { jobDataMap.put("subject", "novo assunto") }
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(edited.key))
        // a listagem viu o job antigo; quando a limpeza pega o lock, o job relido ja foi salvo sem as chaves
        Mockito.`when`(schedulerMock.getJobDetail(edited.key)).thenReturn(edited)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock)

        assertEquals(0, scheduler.purgeLegacyKeys())
        Mockito.verify(schedulerMock, Mockito.never()).addJob(Mockito.any(JobDetail::class.java), Mockito.anyBoolean(), Mockito.anyBoolean())
        assertEquals("novo assunto", edited.jobDataMap.getString("subject"))
    }

    @Test
    fun `reportParams aceita texto ou lista de textos e recusa outros tipos`() {
        val reportService = Mockito.mock(ReportService::class.java)
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        Mockito.`when`(schedulerMock.getTriggerState(Mockito.any(TriggerKey::class.java))).thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", schedulerMock, reportService)
        val reportId = java.util.UUID.randomUUID()
        fun body(params: Map<String, Any>) = EmailReportRequest(
            to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT", reportId = reportId, reportParams = params
        )

        val ok = scheduler.scheduleDetailed(body(mapOf("filiais" to listOf("1", "2"), "nome" to "Matriz, Porto Velho")), "")
        assertEquals(listOf("1", "2"), ok.reportParams["filiais"])
        assertEquals("Matriz, Porto Velho", ok.reportParams["nome"])

        listOf<Any>(5, true, mapOf("a" to "b"), listOf(1, 2)).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { scheduler.scheduleDetailed(body(mapOf("p" to bad)), "") }
        }
    }

    private fun pausedSetup(state: Trigger.TriggerState, misfire: Int): Pair<Scheduler, org.quartz.impl.JobDetailImpl> {
        val schedulerMock = Mockito.mock(Scheduler::class.java)
        val key = org.quartz.JobKey("s1", "email-report")
        val triggerKey = TriggerKey("trigger-s1", "email-report")
        val detail = org.quartz.impl.JobDetailImpl("s1", "email-report", EmailReportJob::class.java).apply {
            jobDataMap.put("createdById", "owner-id")
        }
        val old = org.quartz.TriggerBuilder.newTrigger().withIdentity(triggerKey).forJob(detail)
            .withSchedule(
                org.quartz.CronScheduleBuilder.cronSchedule("0 0 8 * * ?").let {
                    if (misfire == CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING) it.withMisfireHandlingInstructionDoNothing() else it
                }
            ).build()
        Mockito.`when`(schedulerMock.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(schedulerMock.getJobDetail(key)).thenReturn(detail)
        Mockito.`when`(schedulerMock.getTrigger(triggerKey)).thenReturn(old)
        Mockito.`when`(schedulerMock.getTriggerState(triggerKey)).thenReturn(state)
        return schedulerMock to detail
    }

    private val putBody = EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", days = listOf("mon"))
    private val triggerKey = TriggerKey("trigger-s1", "email-report")

    @Test
    fun `editar agendamento pausado nao toca no trigger, atualiza o JobDetail e responde com as novas configuracoes`() {
        val (quartz, detail) = pausedSetup(Trigger.TriggerState.PAUSED, CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING)
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        val response = scheduler.updateSchedule("s1", putBody, "select 1")

        Mockito.verify(quartz, Mockito.never()).rescheduleJob(Mockito.any(TriggerKey::class.java), Mockito.any(Trigger::class.java))
        Mockito.verify(quartz, Mockito.never()).pauseTrigger(Mockito.any(TriggerKey::class.java))
        Mockito.verify(quartz, Mockito.never()).unscheduleJob(Mockito.any(TriggerKey::class.java))
        Mockito.verify(quartz).addJob(detail, true, true)
        assertEquals("0 0 9 ? * MON", detail.jobDataMap.getString("cron"))
        assertEquals("0 0 9 ? * MON", response.cron)
        assertEquals("09:00", response.time)
        assertEquals("PAUSED", response.status)
        assertEquals(null, response.nextRun)
    }

    @Test
    fun `retomar depois de editar instala o cron novo, ativo e com o misfire antigo`() {
        val (quartz, _) = pausedSetup(Trigger.TriggerState.PAUSED, CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING)
        val scheduler = createScheduler("America/Porto_Velho", quartz)
        scheduler.updateSchedule("s1", putBody, "select 1")

        scheduler.resumeSchedule("s1")

        val captor = ArgumentCaptor.forClass(Trigger::class.java)
        Mockito.verify(quartz).rescheduleJob(Mockito.eq(triggerKey), captor.capture())
        val trigger = captor.value as CronTrigger
        assertEquals("0 0 9 ? * MON", trigger.cronExpression)
        assertEquals(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING, trigger.misfireInstruction)
        Mockito.verify(quartz, Mockito.never()).resumeTrigger(Mockito.any(TriggerKey::class.java))
    }

    @Test
    fun `retomar sem edicao so retoma o trigger`() {
        val (quartz, detail) = pausedSetup(Trigger.TriggerState.PAUSED, CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING)
        detail.jobDataMap.put("cron", "0 0 8 * * ?")
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        scheduler.resumeSchedule("s1")

        Mockito.verify(quartz).resumeTrigger(triggerKey)
        Mockito.verify(quartz, Mockito.never()).rescheduleJob(Mockito.any(TriggerKey::class.java), Mockito.any(Trigger::class.java))
    }

    @Test
    fun `editar sem trigger guarda so o JobDetail, mostra status NONE e o resume instala o trigger`() {
        val (quartz, detail) = pausedSetup(Trigger.TriggerState.NONE, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        Mockito.`when`(quartz.getTrigger(triggerKey)).thenReturn(null)
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        val response = scheduler.updateSchedule("s1", putBody, "select 1")

        assertEquals("NONE", response.status)
        assertEquals("0 0 9 ? * MON", response.cron)
        Mockito.verify(quartz).addJob(detail, true, true)
        Mockito.verify(quartz, Mockito.never()).rescheduleJob(Mockito.any(TriggerKey::class.java), Mockito.any(Trigger::class.java))
        Mockito.verify(quartz, Mockito.never()).scheduleJob(Mockito.any(Trigger::class.java))

        scheduler.resumeSchedule("s1")
        val captor = ArgumentCaptor.forClass(Trigger::class.java)
        Mockito.verify(quartz).scheduleJob(captor.capture())
        assertEquals("0 0 9 ? * MON", (captor.value as CronTrigger).cronExpression)
    }

    @Test
    fun `trigger que some durante a troca responde NONE`() {
        val (quartz, _) = pausedSetup(Trigger.TriggerState.NORMAL, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        // rescheduleJob devolve null (Mockito default) = nada foi substituido
        val scheduler = createScheduler("America/Porto_Velho", quartz)
        assertEquals("NONE", scheduler.updateSchedule("s1", putBody, "select 1").status)
    }

    private fun manualTrigger(detail: org.quartz.JobDetail) =
        org.quartz.TriggerBuilder.newTrigger().withIdentity("MT_manual", "DEFAULT").forJob(detail).startNow().build()

    @Test
    fun `list e get usam o trigger recorrente e ignoram o disparo manual`() {
        val (quartz, detail) = pausedSetup(Trigger.TriggerState.PAUSED, CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING)
        detail.jobDataMap.put("cron", "0 0 8 * * ?")
        val manual = manualTrigger(detail)
        val recurring = quartz.getTrigger(triggerKey)
        // o disparo manual vem primeiro entre os triggers do job
        Mockito.`when`(quartz.getTriggersOfJob(detail.key)).thenReturn(listOf(manual, recurring))
        Mockito.`when`(quartz.getTriggerState(manual.key)).thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        for (r in listOf(scheduler.getSchedule("s1"), scheduler.listSchedules().single())) {
            assertEquals("PAUSED", r.status)
            assertEquals("0 0 8 * * ?", r.cron)
        }
    }

    @Test
    fun `sem trigger recorrente o status e NONE mesmo com disparo manual`() {
        val (quartz, detail) = pausedSetup(Trigger.TriggerState.NONE, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        Mockito.`when`(quartz.getTrigger(triggerKey)).thenReturn(null)
        val manual = manualTrigger(detail)
        Mockito.`when`(quartz.getTriggersOfJob(detail.key)).thenReturn(listOf(manual))
        Mockito.`when`(quartz.getTriggerState(manual.key)).thenReturn(Trigger.TriggerState.NORMAL)
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        assertEquals("NONE", scheduler.getSchedule("s1").status)
        assertEquals("NONE", scheduler.listSchedules().single().status)
    }

    @Test
    fun `PUT de agendamento que ja tem dono tambem exige principal tipado`() {
        val (quartz, _) = pausedSetup(Trigger.TriggerState.NORMAL, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        val scheduler = createScheduler("America/Porto_Velho", quartz)
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken("token-x", null, emptyList())
        val ex = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            scheduler.updateSchedule("s1", EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", days = listOf("mon")), "select 1")
        }
        assertEquals(HttpStatus.FORBIDDEN, ex.statusCode)
        Mockito.verify(quartz, Mockito.never()).rescheduleJob(Mockito.any(TriggerKey::class.java), Mockito.any(Trigger::class.java))
    }

    @Test
    fun `canReadExecutions segue a mesma regra do endpoint`() {
        val ownerUuid = java.util.UUID.nameUUIDFromBytes("dono".toByteArray()).toString()
        val quartz = Mockito.mock(Scheduler::class.java)
        val key = org.quartz.JobKey("s1", "email-report")
        val detail = org.quartz.impl.JobDetailImpl("s1", "email-report", EmailReportJob::class.java).apply {
            jobDataMap.put("createdById", ownerUuid)
        }
        Mockito.`when`(quartz.getJobKeys(Mockito.any())).thenReturn(setOf(key))
        Mockito.`when`(quartz.getJobDetail(key)).thenReturn(detail)
        val scheduler = createScheduler("America/Porto_Velho", quartz)

        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertTrue(scheduler.getSchedule("s1").canReadExecutions)
        assertTrue(scheduler.listSchedules().single().canReadExecutions)
        auth("outro", "outro@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertFalse(scheduler.getSchedule("s1").canReadExecutions)
        auth("admin", "admin@gruporovema.com.br", "EMAIL_SCHEDULE_READ", "ROLE_ADMIN")
        assertTrue(scheduler.getSchedule("s1").canReadExecutions)
        auth("admin", "admin@gruporovema.com.br", "ROLE_ADMIN")
        assertFalse(scheduler.getSchedule("s1").canReadExecutions)
        auth("dono", "dono@gruporovema.com.br")
        assertFalse(scheduler.getSchedule("s1").canReadExecutions)
        detail.jobDataMap.put("createdById", "")
        auth("dono", "dono@gruporovema.com.br", "EMAIL_SCHEDULE_READ")
        assertFalse(scheduler.getSchedule("s1").canReadExecutions)
    }

    @Test
    fun `editar agendamento ativo continua ativo`() {
        val (quartz, _) = pausedSetup(Trigger.TriggerState.NORMAL, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        val scheduler = createScheduler("America/Porto_Velho", quartz)
        val before = System.currentTimeMillis()

        scheduler.updateSchedule("s1", EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", days = listOf("mon")), "select 1")

        Mockito.verify(quartz, Mockito.never()).pauseTrigger(Mockito.any(TriggerKey::class.java))
        val captor = ArgumentCaptor.forClass(Trigger::class.java)
        Mockito.verify(quartz).rescheduleJob(Mockito.eq(TriggerKey("trigger-s1", "email-report")), captor.capture())
        assertTrue(captor.value.startTime.time < before + 30_000)
    }

    @Test
    fun `PUT aceita days vazio em DAILY e MONTHLY mas WEEKLY exige dia`() {
        val (quartz, _) = pausedSetup(Trigger.TriggerState.NORMAL, CronTrigger.MISFIRE_INSTRUCTION_SMART_POLICY)
        val scheduler = createScheduler("America/Porto_Velho", quartz)
        fun put(frequency: String, monthDay: Int? = null) = scheduler.updateSchedule(
            "s1", EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "09:00", frequency = frequency, monthDay = monthDay, days = emptyList()), "select 1"
        )
        assertEquals("0 0 9 * * ?", put("DAILY").cron)
        assertEquals("0 0 9 4 * ?", put("MONTHLY", 4).cron)
        assertThrows(IllegalArgumentException::class.java) { put("WEEKLY") }
    }

    @Test
    fun `principal sem UUID de usuario nao pode criar agendamento`() {
        val scheduler = createScheduler("America/Porto_Velho", Mockito.mock(Scheduler::class.java))
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken("token-x", null, emptyList())
        val ex = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            scheduler.scheduleDetailed(EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "08:00", days = listOf("mon")), "select 1")
        }
        assertEquals(HttpStatus.FORBIDDEN, ex.statusCode)
        SecurityContextHolder.clearContext()
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            scheduler.scheduleDetailed(EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "08:00", days = listOf("mon")), "select 1")
        }
    }

    private val executionService = Mockito.mock(EmailScheduleExecutionService::class.java)

    private fun createScheduler(
        timeZone: String,
        scheduler: Scheduler,
        reportService: ReportService = Mockito.mock(ReportService::class.java)
    ): EmailReportScheduler {
        val properties = DbInspectorProperties(
            schedule = DbInspectorProperties.ScheduleProperties(timeZone = timeZone)
        )
        val sqlExecClient = SqlExecClient(
            WebClient.builder()
                .exchangeFunction(ExchangeFunction { Mono.just(ClientResponse.create(HttpStatus.INTERNAL_SERVER_ERROR).build()) })
                .build()
        )
        val emailService = EmailReportService(
            mailSender = Mockito.mock(JavaMailSender::class.java),
            properties = DbInspectorProperties(),
            mapper = ObjectMapper()
        )

        return EmailReportScheduler(
            scheduler = scheduler,
            sqlExecClient = sqlExecClient,
            emailService = emailService,
            comparisonService = EmailComparisonService(),
            hanaQueryService = HanaQueryService(null),
            reportService = reportService,
            cronService = EmailScheduleCronService(properties),
            mapper = ObjectMapper(),
            executionService = executionService
        )
    }
}
