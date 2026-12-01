package com.chico.dbinspector.email

import com.chico.dbinspector.auth.AppUserEntity
import com.chico.dbinspector.auth.AppUserRepository
import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.report.ExecutionResult
import com.chico.dbinspector.report.ReportEntity
import com.chico.dbinspector.report.ReportService
import com.chico.dbinspector.report.ScheduledReportSnapshot
import com.chico.dbinspector.report.ScheduledReportRun
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.web.UpstreamContext
import com.chico.dbinspector.web.UpstreamContextFactory
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.quartz.JobDataMap
import org.quartz.JobExecutionContext
import org.quartz.impl.JobDetailImpl
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mail.javamail.JavaMailSender
import java.time.Instant
import java.util.Date
import java.util.Properties
import java.util.UUID

class EmailReportJobTest {
    private val ctx = UpstreamContext("https://api.example.com/sql/exec/", "Bearer token")
    private val reportId = UUID.randomUUID()
    private val fire = Instant.parse("2027-01-05T12:00:00Z")

    private val mailSender = Mockito.mock(JavaMailSender::class.java)
    private val reportService = Mockito.mock(ReportService::class.java)
    private val sqlExecClient = Mockito.mock(SqlExecClient::class.java)
    private val factory = Mockito.mock(UpstreamContextFactory::class.java)
    private val repository = Mockito.mock(EmailScheduleExecutionRepository::class.java)
    private val userRepository = Mockito.mock(AppUserRepository::class.java)
    private val ownerUuid = UUID.nameUUIDFromBytes("dono".toByteArray())
    private val saved = mutableListOf<EmailScheduleExecutionEntity>()

    private val snapshot = ScheduledReportSnapshot(ReportEntity())

    init {
        Mockito.`when`(reportService.loadScheduled(reportId, true)).thenReturn(snapshot)
        Mockito.`when`(reportService.loadScheduled(reportId, false)).thenReturn(snapshot)
        Mockito.`when`(mailSender.createMimeMessage()).thenAnswer { MimeMessage(Session.getInstance(Properties())) }
        Mockito.`when`(factory.create()).thenReturn(ctx)
        owner(AppUserEntity(id = ownerUuid, email = "dono@gruporovema.com.br", active = true))
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java))).thenAnswer {
            (it.arguments[0] as EmailScheduleExecutionEntity).also(saved::add)
        }
    }

    private fun job(sizeLimit: Long = 5 * 1024 * 1024): EmailReportJob {
        val properties = DbInspectorProperties(schedule = DbInspectorProperties.ScheduleProperties(attachmentSizeLimitBytes = sizeLimit))
        return EmailReportJob(
            sqlExecClient = sqlExecClient,
            emailService = EmailReportService(mailSender, properties, ObjectMapper()),
            comparisonService = EmailComparisonService(),
            hanaQueryService = HanaQueryService(null),
            reportService = reportService,
            upstreamContextFactory = factory,
            executionService = EmailScheduleExecutionService(repository),
            cronService = EmailScheduleCronService(properties),
            mapper = ObjectMapper(),
            userRepository = userRepository
        )
    }

    private fun context(attachPdf: Boolean, attachXlsx: Boolean, legacyPdf: Boolean = false): JobExecutionContext {
        val data = JobDataMap().apply {
            put("source", if (legacyPdf) "SQL" else "REPORT")
            put("sql", "select 1")
            put("pdfMode", "report")
            put("reportId", reportId.toString())
            put("createdById", ownerUuid.toString())
            put("reportParams", """{"ini":"@inicio_mes_anterior","fim":"@fim_mes_anterior"}""")
            put("to", "dest@gruporovema.com.br")
            put("cc", "")
            put("createdBy", "dono@gruporovema.com.br")
            put("attachPdf", attachPdf)
            put("attachXlsx", attachXlsx)
        }
        val detail = JobDetailImpl().apply { name = "sched-1"; group = "email-report" }
        val context = Mockito.mock(JobExecutionContext::class.java)
        Mockito.`when`(context.mergedJobDataMap).thenReturn(data)
        Mockito.`when`(context.jobDetail).thenReturn(detail)
        Mockito.`when`(context.scheduledFireTime).thenReturn(Date.from(fire))
        return context
    }

    private fun owner(user: AppUserEntity?) {
        Mockito.`when`(userRepository.findById(ownerUuid)).thenReturn(java.util.Optional.ofNullable(user))
    }

    private val resolved = mapOf("ini" to "2026-12-01", "fim" to "2026-12-31")
    private val rows = listOf(mapOf("a" to 1, "b" to "x"), mapOf("a" to 2, "b" to "y"))

    private fun sent(): List<MimeMessage> {
        val captor = ArgumentCaptor.forClass(MimeMessage::class.java)
        Mockito.verify(mailSender, Mockito.atLeast(0)).send(captor.capture())
        return captor.allValues
    }

    private fun filenames(part: Part): List<String> = when (val content = part.content) {
        is MimeMultipart -> (0 until content.count).flatMap { filenames(content.getBodyPart(it)) }
        else -> listOfNotNull(part.fileName)
    }

    @Test
    fun `relatorio com PDF e XLSX gera os dois anexos de uma unica execucao e resolve parametros pela data do disparo`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), ByteArray(10) { 1 }))

        job().execute(context(attachPdf = true, attachXlsx = true))

        Mockito.verify(reportService, Mockito.times(1)).runScheduled(snapshot, ctx, resolved, true)
        val messages = sent()
        assertEquals(1, messages.size)
        assertEquals(setOf("report.xlsx", "report-$reportId.pdf"), filenames(messages[0]).toSet())
        assertEquals("SENT", saved.single().status)
        assertEquals(1, saved.single().recipientsCount)
    }

    @Test
    fun `anexos sao independentes`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), ByteArray(10)))
        job().execute(context(attachPdf = true, attachXlsx = false))
        assertEquals(listOf("report-$reportId.pdf"), filenames(sent().single()))
    }

    @Test
    fun `sem anexos manda so o preview`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, false))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), null))
        job().execute(context(attachPdf = false, attachXlsx = false))
        assertEquals(emptyList<String>(), filenames(sent().single()))
    }

    @Test
    fun `horario de disparo repetido e ignorado`() {
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java)))
            .thenThrow(DataIntegrityViolationException("duplicate key"))

        job().execute(context(attachPdf = true, attachXlsx = true))

        Mockito.verifyNoInteractions(reportService)
        assertTrue(sent().isEmpty())
    }

    @Test
    fun `sem dados registra SKIPPED e nao envia`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a"), emptyList(), 1), null))

        job().execute(context(attachPdf = true, attachXlsx = true))

        assertEquals("SKIPPED", saved.single().status)
        assertTrue(sent().isEmpty())
    }

    @Test
    fun `falha registra FAILED sanitizado e avisa so o dono`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenThrow(RuntimeException("ERROR: relation \"secret_table\" does not exist\n at org.postgresql..."))

        job().execute(context(attachPdf = true, attachXlsx = true))

        val execution = saved.single()
        assertEquals("FAILED", execution.status)
        assertEquals(ScheduleMessages.QUERY, execution.error)
        assertEquals(ownerUuid.toString(), execution.ownerId)
        assertEquals("dono@gruporovema.com.br", execution.ownerEmail)
        val messages = sent()
        assertEquals(1, messages.size)
        assertEquals("dono@gruporovema.com.br", messages[0].allRecipients.single().toString())
        assertTrue(messages[0].subject.contains("sched-1"))
        assertTrue(!messages[0].content.toString().contains("secret_table"))
    }

    @Test
    fun `anexos acima do limite falham e avisam o dono`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), ByteArray(500)))

        job(sizeLimit = 100).execute(context(attachPdf = true, attachXlsx = true))

        assertEquals("FAILED", saved.single().status)
        assertEquals(ScheduleMessages.SIZE_LIMIT, saved.single().error)
        val messages = sent()
        assertEquals(1, messages.size)
        assertEquals("dono@gruporovema.com.br", messages[0].allRecipients.single().toString())
    }

    private fun noticeText(message: MimeMessage) = message.content.toString()

    @Test
    fun `historico e aviso nunca trazem o texto da excecao`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, true))
            .thenThrow(RuntimeException("HTTP 500 body=select cpf from clientes"))
        job().execute(context(attachPdf = true, attachXlsx = true))
        assertTrue(!saved.single().error!!.contains("cpf"))
        assertTrue(!noticeText(sent().single()).contains("cpf"))
        assertTrue(noticeText(sent().single()).contains(ScheduleMessages.QUERY))
    }

    @Test
    fun `falha conhecida do relatorio usa a mensagem fixa`() {
        Mockito.`when`(reportService.loadScheduled(reportId, true)).thenThrow(ScheduleFailure(ScheduleMessages.ARCHIVED))
        job().execute(context(attachPdf = true, attachXlsx = true))
        assertEquals(ScheduleMessages.ARCHIVED, saved.single().error)
    }

    @Test
    fun `agendamento antigo SQL com pdfMode report falha com orientacao e avisa o dono`() {
        job().execute(context(attachPdf = true, attachXlsx = true, legacyPdf = true))
        assertEquals("FAILED", saved.single().status)
        assertEquals(ScheduleMessages.LEGACY_REPORT_PDF, saved.single().error)
        Mockito.verifyNoInteractions(sqlExecClient)
        assertEquals(1, sent().size)
    }

    @Test
    fun `erro de persistencia que nao e duplicidade aborta sem enviar`() {
        Mockito.`when`(repository.saveAndFlush(Mockito.any(EmailScheduleExecutionEntity::class.java)))
            .thenThrow(DataIntegrityViolationException("null value in column \"schedule_id\" violates not-null constraint"))
        job().execute(context(attachPdf = true, attachXlsx = true))
        Mockito.verifyNoInteractions(reportService)
        assertTrue(sent().isEmpty())
    }

    @Test
    fun `falha ao gravar o SENT depois do SMTP nao vira FAILED nem aviso`() {
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, resolved, false))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), null))
        Mockito.`when`(repository.save(Mockito.any(EmailScheduleExecutionEntity::class.java))).thenThrow(RuntimeException("db down"))

        job().execute(context(attachPdf = false, attachXlsx = false))

        assertEquals(1, sent().size)
        assertTrue(!sent().single().subject.startsWith("Falha"))
        assertTrue(saved.single().error == null)
    }

    @Test
    fun `destinatario fora do dominio guardado falha com mensagem fixa`() {
        val ctxJob = context(attachPdf = false, attachXlsx = false)
        ctxJob.mergedJobDataMap.put("to", "x@example.com")
        job().execute(ctxJob)
        assertEquals(ScheduleMessages.RECIPIENT, saved.single().error)
        Mockito.verifyNoInteractions(reportService)
    }

    @Test
    fun `aviso usa o e-mail atual do dono pelo UUID, nao o guardado`() {
        owner(AppUserEntity(id = ownerUuid, email = "novo@gruporovema.com.br", active = true))
        Mockito.`when`(reportService.loadScheduled(reportId, true)).thenThrow(ScheduleFailure(ScheduleMessages.ARCHIVED))
        job().execute(context(attachPdf = true, attachXlsx = true))
        assertEquals("novo@gruporovema.com.br", sent().single().allRecipients.single().toString())
    }

    @Test
    fun `dono inativo ou inexistente nao recebe aviso mas a falha e registrada`() {
        Mockito.`when`(reportService.loadScheduled(reportId, true)).thenThrow(ScheduleFailure(ScheduleMessages.ARCHIVED))
        owner(AppUserEntity(id = ownerUuid, email = "dono@gruporovema.com.br", active = false))
        job().execute(context(attachPdf = true, attachXlsx = true))
        owner(null)
        job().execute(context(attachPdf = true, attachXlsx = true))
        assertTrue(sent().isEmpty())
        assertEquals(listOf("FAILED", "FAILED"), saved.map { it.status })
    }

    @Test
    fun `parametros em lista sao resolvidos por elemento e a virgula do valor e preservada`() {
        val expected = mapOf("dias" to listOf("2027-01-05", "2027-01-04"), "filial" to "Matriz, Porto Velho")
        Mockito.`when`(reportService.runScheduled(snapshot, ctx, expected, false))
            .thenReturn(ScheduledReportRun(ExecutionResult("q", listOf("a", "b"), rows, 1), null))
        val c = context(attachPdf = false, attachXlsx = false)
        c.mergedJobDataMap.put("reportParams", """{"dias":["@hoje","@ontem"],"filial":"Matriz, Porto Velho"}""")

        job().execute(c)

        assertEquals("SENT", saved.single().status)
    }
}
