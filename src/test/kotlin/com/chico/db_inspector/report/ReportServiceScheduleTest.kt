package com.chico.dbinspector.report

import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.web.UpstreamContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import com.chico.dbinspector.email.ScheduleFailure
import com.chico.dbinspector.email.ScheduleMessages
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.util.Optional
import java.util.UUID

class ReportServiceScheduleTest {

    private val id = UUID.randomUUID()
    private val ctx = UpstreamContext("https://api.example.com/sql/exec/", "Bearer token")
    private val repository = Mockito.mock(ReportRepository::class.java)
    private val executionService = Mockito.mock(ReportExecutionService::class.java)
    private val pdfService = Mockito.mock(ReportPdfService::class.java)
    private val accessControl = Mockito.mock(ReportAccessControlService::class.java)
    private val service = createService()

    private fun report(draft: Boolean = false, template: Boolean = true, archived: Boolean = false): ReportEntity {
        val entity = ReportEntity(
            id = id,
            name = "Vendas",
            sql = "SELECT * FROM t WHERE d >= :ini",
            draft = draft,
            archived = archived,
            jasperTemplate = if (template) ReportJasperTemplateEntity(name = "t", jrxml = "<x/>") else null
        )
        entity.variables = mutableListOf(
            ReportVariableEntity(key = "ini", label = "Inicio", type = "date", required = true, orderIndex = 0)
        )
        Mockito.`when`(repository.findById(id)).thenReturn(Optional.of(entity))
        return entity
    }

    @BeforeEach
    fun authenticate() = login("REPORT_RUN")

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun login(vararg authorities: String) {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken("u@gruporovema.com.br", null, authorities.map { SimpleGrantedAuthority(it) })
    }

    @Test
    fun `agendamento deve exigir REPORT_RUN global alem da ACL`() {
        report()
        login("REPORT_READ")
        val ex = assertThrows(ResponseStatusException::class.java) { service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01")) }
        assertEquals(HttpStatus.FORBIDDEN, ex.statusCode)
    }

    @Test
    fun `seletor de relatorios agendaveis deve exigir REPORT_RUN`() {
        login("REPORT_READ")
        val ex = assertThrows(ResponseStatusException::class.java) { service.list(schedulable = true) }
        assertEquals(HttpStatus.FORBIDDEN, ex.statusCode)
    }

    @Test
    fun `agendamento deve recusar parametro desconhecido`() {
        report()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01", "xpto" to "1"))
        }
        assertEquals("Parametros desconhecidos: xpto", ex.message)
    }

    @Test
    fun `agendamento deve recusar parametro obrigatorio ausente`() {
        report()
        val ex = assertThrows(IllegalArgumentException::class.java) { service.requireSchedulable(id, false, emptyMap()) }
        assertEquals("Parametro obrigatorio ausente: 'ini'", ex.message)
    }

    @Test
    fun `agendamento deve recusar rascunho e arquivado`() {
        val entity = report(draft = true)
        Mockito.`when`(accessControl.canEditReport(entity)).thenReturn(true)
        assertThrows(IllegalArgumentException::class.java) { service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01")) }
        report(archived = true)
        val ex = assertThrows(IllegalArgumentException::class.java) { service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01")) }
        assertEquals("Relatorio arquivado nao pode ser agendado", ex.message)
    }

    @Test
    fun `agendamento com PDF deve recusar relatorio sem template com 400`() {
        report(template = false)
        val ex = assertThrows(ResponseStatusException::class.java) { service.requireSchedulable(id, true, mapOf("ini" to "2026-01-01")) }
        assertEquals(HttpStatus.BAD_REQUEST, ex.statusCode)
        service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01"))
    }

    private fun multiReport(type: String = "number"): ReportEntity {
        val entity = report()
        entity.variables = mutableListOf(
            ReportVariableEntity(key = "ini", label = "Inicio", type = "date", required = true, orderIndex = 0),
            ReportVariableEntity(key = "filiais", label = "Filiais", type = type, required = true, multiple = true, orderIndex = 1)
        )
        entity.sql = "SELECT * FROM t WHERE d >= :ini AND f IN :filiais"
        return entity
    }

    @Test
    fun `variavel multipla aceita lista e um texto solto vira lista de um elemento`() {
        val entity = multiReport()
        service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01", "filiais" to listOf("1", "2")))
        service.requireSchedulable(id, false, mapOf("ini" to "2026-01-01", "filiais" to "7"))

        val params = mapOf("ini" to "2026-01-01", "filiais" to listOf("1", "2"))
        Mockito.`when`(executionService.executeReport(entity, ctx, params)).thenReturn(ExecutionResult("q", listOf("a"), listOf(mapOf("a" to 1)), 1))
        assertEquals(1, service.runScheduled(service.loadScheduled(id, false), ctx, params, false).execution.allRows.size)

        val single = mapOf("ini" to "2026-01-01", "filiais" to listOf("7"))
        Mockito.`when`(executionService.executeReport(entity, ctx, single)).thenReturn(ExecutionResult("q", listOf("a"), listOf(mapOf("a" to 1)), 1))
        service.runScheduled(service.loadScheduled(id, false), ctx, mapOf("ini" to "2026-01-01", "filiais" to "7"), false)
        Mockito.verify(executionService).executeReport(entity, ctx, single)
    }

    @Test
    fun `virgula dentro do valor e preservada`() {
        val entity = multiReport(type = "string")
        val params = mapOf("ini" to "2026-01-01", "filiais" to "Matriz, Porto Velho")
        service.requireSchedulable(id, false, params)
        Mockito.`when`(executionService.executeReport(entity, ctx, mapOf("ini" to "2026-01-01", "filiais" to listOf("Matriz, Porto Velho"))))
            .thenReturn(ExecutionResult("q", listOf("a"), listOf(mapOf("a" to 1)), 1))
        service.runScheduled(service.loadScheduled(id, false), ctx, params, false)
        Mockito.verify(executionService).executeReport(entity, ctx, mapOf("ini" to "2026-01-01", "filiais" to listOf("Matriz, Porto Velho")))
    }

    @Test
    fun `lista em variavel que nao e multipla e recusada com 400 e na execucao vira parametro invalido`() {
        report()
        val params = mapOf("ini" to listOf("2026-01-01"))
        val ex = assertThrows(IllegalArgumentException::class.java) { service.requireSchedulable(id, false, params) }
        assertEquals("Parametro 'ini' nao aceita lista", ex.message)
        val failure = assertThrows(ScheduleFailure::class.java) { service.runScheduled(service.loadScheduled(id, false), ctx, params, false) }
        assertEquals(ScheduleMessages.INVALID_PARAM, failure.message)
    }

    @Test
    fun `execucao sem usuario deve recusar rascunho, arquivado e sem template com mensagem fixa`() {
        report(draft = true)
        assertEquals(ScheduleMessages.NOT_PUBLISHED, assertThrows(ScheduleFailure::class.java) { service.loadScheduled(id, true) }.message)
        report(archived = true)
        assertEquals(ScheduleMessages.ARCHIVED, assertThrows(ScheduleFailure::class.java) { service.loadScheduled(id, true) }.message)
        report(template = false)
        assertEquals(ScheduleMessages.NO_TEMPLATE, assertThrows(ScheduleFailure::class.java) { service.loadScheduled(id, true) }.message)
        Mockito.verifyNoInteractions(executionService, pdfService)
    }

    @Test
    fun `execucao roda a query uma vez e gera o PDF do mesmo resultado`() {
        val entity = report()
        val params = mapOf("ini" to "2026-01-01")
        val execution = ExecutionResult("q", listOf("a"), listOf(mapOf("a" to 1)), 1)
        Mockito.`when`(executionService.executeReport(entity, ctx, params)).thenReturn(execution)
        val request = ReportRunRequest(params = params, safe = true)
        Mockito.`when`(pdfService.generatePdf(id, entity, execution, request)).thenReturn(byteArrayOf(1))

        val run = service.runScheduled(service.loadScheduled(id, true), ctx, params, true)

        assertEquals(execution, run.execution)
        assertNotNull(run.pdf)
        Mockito.verify(executionService, Mockito.times(1)).executeReport(entity, ctx, params)
    }

    @Test
    fun `execucao sem resultado nao gera PDF`() {
        val entity = report()
        val params = mapOf("ini" to "2026-01-01")
        Mockito.`when`(executionService.executeReport(entity, ctx, params)).thenReturn(ExecutionResult("q", emptyList(), emptyList(), 1))
        assertNull(service.runScheduled(service.loadScheduled(id, true), ctx, params, true).pdf)
    }

    @Test
    fun `falhas na execucao viram mensagens fixas sem o texto da excecao`() {
        val entity = report()
        val snapshot = service.loadScheduled(id, true)
        val params = mapOf("ini" to "2026-01-01")
        Mockito.`when`(executionService.executeReport(entity, ctx, params)).thenThrow(IllegalStateException("HTTP 500 body=select secret"))
        assertEquals(ScheduleMessages.QUERY, assertThrows(ScheduleFailure::class.java) { service.runScheduled(snapshot, ctx, params, true) }.message)
        assertEquals(ScheduleMessages.INVALID_PARAM, assertThrows(ScheduleFailure::class.java) { service.runScheduled(snapshot, ctx, emptyMap(), true) }.message)

        val execution = ExecutionResult("q", listOf("a"), listOf(mapOf("a" to 1)), 1)
        Mockito.reset(executionService)
        Mockito.`when`(executionService.executeReport(entity, ctx, params)).thenReturn(execution)
        Mockito.`when`(pdfService.generatePdf(id, entity, execution, ReportRunRequest(params = params, safe = true)))
            .thenThrow(ResponseStatusException(HttpStatus.BAD_REQUEST, "Falha ao gerar PDF Jasper: expr x"))
        assertEquals(ScheduleMessages.PDF, assertThrows(ScheduleFailure::class.java) { service.runScheduled(snapshot, ctx, params, true) }.message)
    }

    @Test
    fun `leitura fica em transacao curta e a execucao nao tem transacao`() {
        val tx = org.springframework.transaction.annotation.Transactional::class.java
        assertNotNull(ReportService::class.java.getMethod("loadScheduled", UUID::class.java, Boolean::class.java).getAnnotation(tx))
        val run = ReportService::class.java.methods.single { it.name == "runScheduled" }
        assertNull(run.getAnnotation(tx))
        assertNull(ReportService::class.java.getAnnotation(tx))
    }

    private fun createService(): ReportService {
        val sqlExecClient = Mockito.mock(SqlExecClient::class.java)
        val hana = HanaQueryService(null)
        return ReportService(
            repository = repository,
            folderRepository = Mockito.mock(ReportFolderRepository::class.java),
            jasperTemplateRepository = Mockito.mock(ReportJasperTemplateRepository::class.java),
            accessControl = accessControl,
            queryService = ReportQueryService(),
            executionService = executionService,
            variableService = ReportVariableService(),
            columnsService = ReportColumnsService(sqlExecClient, hana, ReportQueryService()),
            pdfService = pdfService,
            mapperService = ReportMapperService(),
            validationService = ReportValidationService(ReportVariableService(), ReportQueryService(), sqlExecClient),
            summaryService = ReportSummaryService(),
            comparisonService = ReportComparisonService(),
            versionService = Mockito.mock(ReportVersionService::class.java),
            jrxmlGuard = com.chico.dbinspector.ai.AiJrxmlGuard(),
            sqlExecClient = sqlExecClient,
            hanaQueryService = hana,
            properties = DbInspectorProperties(),
            auditService = Mockito.mock(com.chico.dbinspector.auth.AdminAuditService::class.java)
        )
    }
}
