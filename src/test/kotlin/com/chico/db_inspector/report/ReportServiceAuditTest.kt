package com.chico.dbinspector.report

import com.chico.dbinspector.auth.AdminAuditService
import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.web.UpstreamContext
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.util.Optional
import java.util.UUID

class ReportServiceAuditTest {
    private val repository = Mockito.mock(ReportRepository::class.java)
    private val executionService = Mockito.mock(ReportExecutionService::class.java)
    private val versionService = Mockito.mock(ReportVersionService::class.java)
    private val auditService = Mockito.mock(AdminAuditService::class.java)
    private val sqlExecClient = Mockito.mock(SqlExecClient::class.java)

    private val reportId = UUID.randomUUID()
    private val report = ReportEntity(id = reportId, name = "Venda de Graos", templateName = "T", sql = "SELECT :safra")
    private val ctx = UpstreamContext("https://api.local/sql", "Bearer x")
    private val params = mapOf<String, Any?>("safra" to "2026")

    private val service = ReportService(
        repository = repository,
        folderRepository = Mockito.mock(ReportFolderRepository::class.java),
        jasperTemplateRepository = Mockito.mock(ReportJasperTemplateRepository::class.java),
        accessControl = Mockito.mock(ReportAccessControlService::class.java),
        queryService = ReportQueryService(),
        executionService = executionService,
        variableService = ReportVariableService(),
        columnsService = Mockito.mock(ReportColumnsService::class.java),
        pdfService = ReportPdfService(),
        mapperService = ReportMapperService(),
        validationService = ReportValidationService(ReportVariableService(), ReportQueryService(), sqlExecClient),
        summaryService = ReportSummaryService(),
        comparisonService = ReportComparisonService(),
        versionService = versionService,
        jrxmlGuard = com.chico.dbinspector.ai.AiJrxmlGuard(),
        sqlExecClient = sqlExecClient,
        hanaQueryService = Mockito.mock(HanaQueryService::class.java),
        properties = DbInspectorProperties(),
        auditService = auditService
    )

    init {
        Mockito.`when`(repository.findById(reportId)).thenReturn(Optional.of(report))
    }

    private fun stubPage(page: Int) {
        Mockito.`when`(executionService.executeReportPage(report, ctx, params, page, 200))
            .thenReturn(PaginatedExecutionResult("SELECT '2026'", listOf("a"), listOf(mapOf("a" to 1)), 1, 5))
    }

    @Test
    fun `run da pagina 0 grava SQL final e params`() {
        stubPage(0)

        service.run(reportId, ctx, ReportRunRequest(params = params))

        Mockito.verify(auditService).logReportRun(
            reportId, "Venda de Graos", null, "tela", "SELECT '2026'", params, null
        )
    }

    @Test
    fun `run da pagina 1 nao grava`() {
        stubPage(1)

        service.run(reportId, ctx, ReportRunRequest(params = params, page = 1))

        Mockito.verifyNoInteractions(auditService)
    }

    @Test
    fun `runVersion grava a versao`() {
        Mockito.`when`(versionService.transientReport(reportId, 3)).thenReturn(report)
        stubPage(0)

        service.runVersion(reportId, 3, ctx, ReportRunRequest(params = params))

        Mockito.verify(auditService).logReportRun(
            reportId, "Venda de Graos", 3, "tela", "SELECT '2026'", params, null
        )
    }

    @Test
    fun `consulta que falha nao grava`() {
        Mockito.`when`(executionService.executeReportPage(report, ctx, params, 0, 200))
            .thenThrow(IllegalStateException("banco fora"))

        assertThrows(IllegalStateException::class.java) {
            service.run(reportId, ctx, ReportRunRequest(params = params))
        }
        Mockito.verifyNoInteractions(auditService)
    }

    @Test
    fun `runAll nao grava`() {
        Mockito.`when`(executionService.executeReport(report, ctx, params))
            .thenReturn(ExecutionResult("SELECT '2026'", listOf("a"), listOf(mapOf("a" to 1)), 5))

        service.runAll(reportId, ctx, ReportRunRequest(params = params))

        Mockito.verifyNoInteractions(auditService)
    }
}
