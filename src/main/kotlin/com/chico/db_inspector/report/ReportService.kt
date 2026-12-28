package com.chico.dbinspector.report

import com.chico.dbinspector.ai.AiJrxmlGuard
import com.chico.dbinspector.auth.AdminAuditService
import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.email.ScheduleFailure
import com.chico.dbinspector.email.ScheduleMessages
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.util.ReadOnlySqlValidator
import com.chico.dbinspector.web.UpstreamContext
import org.hibernate.Hibernate
import org.springframework.data.domain.Sort
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Clock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

class ScheduledReportSnapshot(val entity: ReportEntity)

class ScheduledReportRun(val execution: ExecutionResult, val pdf: ByteArray?)

@Service
class ReportService(
    private val repository: ReportRepository,
    private val folderRepository: ReportFolderRepository,
    private val jasperTemplateRepository: ReportJasperTemplateRepository,
    private val accessControl: ReportAccessControlService,
    private val queryService: ReportQueryService,
    private val executionService: ReportExecutionService,
    private val variableService: ReportVariableService,
    private val columnsService: ReportColumnsService,
    private val pdfService: ReportPdfService,
    private val mapperService: ReportMapperService,
    private val validationService: ReportValidationService,
    private val summaryService: ReportSummaryService,
    private val comparisonService: ReportComparisonService,
    private val versionService: ReportVersionService,
    private val jrxmlGuard: AiJrxmlGuard,
    private val sqlExecClient: SqlExecClient,
    private val hanaQueryService: HanaQueryService,
    private val properties: DbInspectorProperties,
    private val auditService: AdminAuditService,
    private val clock: Clock = Clock.systemDefaultZone()
) {
    companion object {
        private const val DEFAULT_PAGE_SIZE = 200
        private const val MAX_PAGE_SIZE = 1_000
    }

    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val defaultFilterOptionsLimit = 100

    /** schedulable=true: so publicados, nao arquivados, com template de PDF e que a pessoa pode executar (seletor de agendamento). */
    fun list(schedulable: Boolean = false): List<ReportResponse> {
        if (schedulable) requireRunAuthority()
        val openDrafts = versionService.openDraftNumbers()
        return repository.findAll(Sort.by(Sort.Direction.DESC, "createdAt"))
            .filter { accessControl.canViewReport(it) && (!it.draft || accessControl.canEditReport(it)) }
            .filter { !schedulable || (!it.draft && !it.archived && it.jasperTemplate != null && accessControl.canRunReport(it)) }
            .map { mapperService.toResponse(it, openDrafts[it.id]) }
    }

    @Transactional
    fun create(request: ReportRequest): ReportResponse {
        versionService.lockWrites()
        request.folderId?.let { accessControl.requireFolderAccess(it, AccessAction.EDIT) }
        val secondSql = request.secondSql?.trim().takeUnless { it.isNullOrBlank() }
        secondSql?.let { ReadOnlySqlValidator.requireReadOnly(it) }
        val entity = ReportEntity(
            name = request.name.trim(),
            templateName = request.templateName.trim(),
            sql = request.sql.trim(),
            description = request.description?.trim().takeUnless { it.isNullOrBlank() },
            archived = request.archived ?: false,
            folder = resolveFolder(request.folderId),
            jasperTemplate = resolveJasperTemplate(request.jasperTemplateId),
            secondSql = secondSql,
            comparisonKey = request.comparisonKey?.trim().takeUnless { it.isNullOrBlank() }
        )
        require(entity.sql.isNotBlank()) { "SQL nao pode ser vazia" }
        ReadOnlySqlValidator.requireReadOnly(entity.sql)
        entity.replaceVariables(variableService.normalizeVariables(request.variables))
        val saved = repository.save(entity)
        versionService.recordPublished(saved)
        return mapperService.toResponse(saved)
    }

    @Transactional
    fun update(id: UUID, request: ReportRequest): ReportResponse {
        // Trava antes de ler: a decisao rascunho x publicado usa o estado atual, nao um anterior a uma publicacao.
        versionService.lockReport(id)
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        accessControl.requireReportAccess(entity, AccessAction.EDIT)
        versionService.ensureBaseline(entity)
        request.folderId?.let { accessControl.requireFolderAccess(it, AccessAction.EDIT) }
        val secondSql = request.secondSql?.trim().takeUnless { it.isNullOrBlank() }
        secondSql?.let { ReadOnlySqlValidator.requireReadOnly(it) }
        entity.name = request.name.trim()
        entity.templateName = request.templateName.trim()
        entity.sql = request.sql.trim()
        entity.description = request.description?.trim().takeUnless { it.isNullOrBlank() }
        entity.secondSql = secondSql
        entity.comparisonKey = request.comparisonKey?.trim().takeUnless { it.isNullOrBlank() }
        request.archived?.let { entity.archived = it }
        entity.folder = resolveFolder(request.folderId)
        entity.jasperTemplate = resolveJasperTemplate(request.jasperTemplateId)
        require(entity.sql.isNotBlank()) { "SQL nao pode ser vazia" }
        ReadOnlySqlValidator.requireReadOnly(entity.sql)
        entity.replaceVariables(variableService.normalizeVariables(request.variables))
        // Edicao pela tela publica direto; um relatorio ainda em rascunho continua rascunho.
        val saved = repository.save(entity)
        if (saved.draft) versionService.syncDraft(saved) else versionService.recordPublished(saved)
        return mapperService.toResponse(saved)
    }

    @Transactional
    fun delete(id: UUID) {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        accessControl.requireReportAccess(entity, AccessAction.DELETE)
        versionService.deleteAll(id)
        repository.deleteById(id)
    }

    fun get(id: UUID): ReportResponse {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        accessControl.requireReportAccess(entity, AccessAction.VIEW)
        if (entity.draft && !accessControl.canEditReport(entity)) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        return mapperService.toResponse(entity, versionService.openDraftNumbers()[id])
    }

    /** Agendamentos so podem apontar para relatorio publicado. */
    fun requirePublished(id: UUID) {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        require(!entity.draft) { "Relatorio em rascunho nao pode ser agendado. Publique antes." }
    }

    /**
     * Ao criar/atualizar agendamento (com a pessoa autenticada): REPORT_RUN global + ACL de execucao, publicado,
     * nao arquivado, template quando vai anexar PDF e parametros ligando as variaveis (sem executar a query).
     */
    @Transactional(readOnly = true)
    fun requireSchedulable(id: UUID, needsPdfTemplate: Boolean, params: Map<String, Any>) {
        requireRunAuthority()
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        require(!entity.draft) { "Relatorio em rascunho nao pode ser agendado. Publique antes." }
        require(!entity.archived) { "Relatorio arquivado nao pode ser agendado" }
        if (needsPdfTemplate && entity.jasperTemplate == null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Relatorio sem template de PDF vinculado")
        }
        queryService.buildQueryWithParams(entity.sql.trim(), entity.variables, bindableParams(entity.variables, params))
    }

    /**
     * Execucao sem SecurityContext (Quartz), em duas etapas: esta le tudo que precisa numa transacao curta
     * (o acesso da pessoa foi conferido ao salvar o agendamento) e a transacao fecha antes de consultar/renderizar.
     */
    @Transactional(readOnly = true)
    fun loadScheduled(id: UUID, withPdf: Boolean): ScheduledReportSnapshot {
        val entity = repository.findById(id).orElseThrow { ScheduleFailure(ScheduleMessages.NOT_FOUND) }
        if (entity.draft) throw ScheduleFailure(ScheduleMessages.NOT_PUBLISHED)
        if (entity.archived) throw ScheduleFailure(ScheduleMessages.ARCHIVED)
        if (withPdf && entity.jasperTemplate == null) throw ScheduleFailure(ScheduleMessages.NO_TEMPLATE)
        Hibernate.initialize(entity.variables)
        Hibernate.initialize(entity.jasperTemplate)
        return ScheduledReportSnapshot(entity)
    }

    /** Sem transacao aberta: roda a query uma vez e gera o PDF (se pedido e houver linhas) do mesmo resultado. */
    fun runScheduled(snapshot: ScheduledReportSnapshot, ctx: UpstreamContext, params: Map<String, Any>, withPdf: Boolean): ScheduledReportRun {
        val entity = snapshot.entity
        val bound = try {
            bindableParams(entity.variables, params).also { queryService.buildQueryWithParams(entity.sql.trim(), entity.variables, it) }
        } catch (ex: IllegalArgumentException) {
            throw ScheduleFailure(ScheduleMessages.INVALID_PARAM, ex)
        }
        val execution = try {
            executeReport(entity, ctx, bound)
        } catch (ex: Exception) {
            throw ScheduleFailure(ScheduleMessages.QUERY, ex)
        }
        val pdf = if (withPdf && execution.allRows.isNotEmpty()) {
            try {
                pdfService.generatePdf(entity.id ?: error("id ausente"), entity, execution, ReportRunRequest(params = bound, safe = true))
            } catch (ex: Exception) {
                throw ScheduleFailure(ScheduleMessages.PDF, ex)
            }
        } else null
        return ScheduledReportRun(execution, pdf)
    }

    /**
     * Texto vira valor unico (a virgula faz parte do valor); lista so vale em variavel `multiple`, onde um texto
     * solto vira lista de um elemento.
     */
    private fun bindableParams(variables: List<ReportVariableEntity>, params: Map<String, Any>): Map<String, Any?> {
        val byKey = variables.associateBy { it.key }
        return params.mapValues { (key, value) ->
            val variable = byKey[key]
            when {
                variable == null -> value
                variable.multiple -> if (value is List<*>) value else listOf(value)
                value is List<*> -> throw IllegalArgumentException("Parametro '$key' nao aceita lista")
                else -> value
            }
        }
    }

    private fun requireRunAuthority() {
        val granted = SecurityContextHolder.getContext().authentication?.authorities.orEmpty().any { it.authority == "REPORT_RUN" }
        if (!granted) throw ResponseStatusException(HttpStatus.FORBIDDEN, "Agendar relatorio exige a permissao REPORT_RUN")
    }

    private fun requireRunnable(entity: ReportEntity) {
        accessControl.requireReportAccess(entity, AccessAction.RUN)
        if (entity.draft && !accessControl.canEditReport(entity)) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
    }

    fun run(id: UUID, ctx: UpstreamContext, request: ReportRunRequest): ReportRunResponse {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        return runPage(entity, ctx, request, versao = null)
    }

    /** Previa de uma versao (rascunho ou antiga) sem publica-la. Exige permissao de edicao. */
    @Transactional(readOnly = true)
    fun runVersion(id: UUID, versionNumber: Int, ctx: UpstreamContext, request: ReportRunRequest): ReportRunResponse {
        requireRunAccess(id)
        return runPage(versionService.transientReport(id, versionNumber), ctx, request, versionNumber)
    }

    @Transactional(readOnly = true)
    fun generateVersionPdf(id: UUID, versionNumber: Int, ctx: UpstreamContext, request: ReportRunRequest): ByteArray {
        requireRunAccess(id)
        // JRXML de IA ja foi validado ao gravar; confere de novo antes de compilar no servidor.
        val version = versionService.get(id, versionNumber)
        if (version.authorType == ReportVersionAuthorType.AI_TOKEN.name) {
            version.jrxml?.let { jrxml ->
                val problems = jrxmlGuard.problems(jrxml)
                if (problems.isNotEmpty()) {
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "JRXML recusado: ${problems.first().mensagem}")
                }
            }
        }
        val entity = versionService.transientReport(id, versionNumber)
        val execution = executeReport(entity, ctx, request.params)
        return pdfService.generatePdf(id, entity, execution, request)
    }

    private fun runPage(entity: ReportEntity, ctx: UpstreamContext, request: ReportRunRequest, versao: Int?): ReportRunResponse {
        val page = (request.page ?: 0).coerceAtLeast(0)
        val size = (request.size ?: DEFAULT_PAGE_SIZE).coerceIn(1, MAX_PAGE_SIZE)
        val execution = executeReportPage(entity, ctx, request.params, page, size)
        // Trocar de pagina repete a mesma consulta: so a primeira entra na auditoria.
        if (page == 0) auditService.logReportRun(entity.id, entity.name, versao, "tela", execution.query, request.params)
        val summaries = summaryService.compute(execution.columns, execution.rows)

        val now = ZonedDateTime.now(clock)
        val meta = ReportRunMeta(
            environment = properties.environment,
            generatedAt = now.format(timestampFormatter),
            lastRunAt = now.format(timestampFormatter),
            page = page,
            size = size,
            rowCount = execution.rowCount,
            elapsedMs = execution.elapsedMs,
            truncated = execution.rowCount > ((page * size) + execution.rows.size)
        )

        return ReportRunResponse(
            name = entity.name,
            meta = meta,
            query = execution.query,
            columns = execution.columns,
            rows = execution.rows,
            summaries = summaries
        )
    }

    fun runAll(id: UUID, ctx: UpstreamContext, request: ReportRunRequest): ReportRunResponse {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        val execution = executeReport(entity, ctx, request.params)
        val summaries = summaryService.compute(execution.columns, execution.allRows)
        val totalRows = execution.allRows.size

        val now = ZonedDateTime.now(clock)
        val meta = ReportRunMeta(
            environment = properties.environment,
            generatedAt = now.format(timestampFormatter),
            lastRunAt = now.format(timestampFormatter),
            page = 0,
            size = totalRows,
            rowCount = totalRows,
            elapsedMs = execution.elapsedMs,
            truncated = false
        )

        return ReportRunResponse(
            name = entity.name,
            meta = meta,
            query = execution.query,
            columns = execution.columns,
            rows = execution.allRows,
            summaries = summaries
        )
    }

    fun compare(id: UUID, ctx: UpstreamContext, request: ReportRunRequest): ComparisonResponse {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        return compareEntity(entity, ctx, request, versao = null)
    }

    /** Comparacao de uma versao (rascunho ou antiga) com o SAP, sem publica-la. */
    @Transactional(readOnly = true)
    fun compareVersion(id: UUID, versionNumber: Int, ctx: UpstreamContext, request: ReportRunRequest): ComparisonResponse {
        requireRunAccess(id)
        return compareEntity(versionService.transientReport(id, versionNumber), ctx, request, versionNumber)
    }

    /**
     * Executar, PDF e comparacao de versao exigem editar (transientReport) e tambem executar o relatorio:
     * na ACL as duas sao independentes, e as tres trazem dados.
     */
    private fun requireRunAccess(id: UUID) {
        val report = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        accessControl.requireReportAccess(report, AccessAction.RUN)
    }

    private fun compareEntity(entity: ReportEntity, ctx: UpstreamContext, request: ReportRunRequest, versao: Int?): ComparisonResponse {
        val secondSql = entity.secondSql?.trim().takeIf { !it.isNullOrBlank() }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Relatorio sem SQL de comparacao configurado")

        val execution1 = executeReport(entity, ctx, request.params)
        auditService.logReportRun(entity.id, entity.name, versao, "comparacao", execution1.query, request.params)
        val source1 = ComparisonSource(
            label = "Sistema",
            columns = execution1.columns,
            rows = execution1.allRows,
            rowCount = execution1.allRows.size
        )

        val interpolatedSecondSql = buildQueryWithParams(secondSql, entity.variables, request.params)
        val hanaResult = hanaQueryService.exec(interpolatedSecondSql)
        val source2 = ComparisonSource(
            label = "SAP HANA",
            columns = hanaResult.columns,
            rows = hanaResult.rows,
            rowCount = hanaResult.rows.size
        )

        val comparisonKey = entity.comparisonKey?.trim().takeIf { !it.isNullOrBlank() }
        if (comparisonKey != null) {
            if (!source1.columns.contains(comparisonKey)) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Campo de comparacao '$comparisonKey' ausente na origem Sistema")
            }
            if (!source2.columns.contains(comparisonKey)) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Campo de comparacao '$comparisonKey' ausente na origem SAP HANA")
            }
        }

        val commonColumns = (execution1.columns.toSet() intersect hanaResult.columns.toSet()) - setOfNotNull(comparisonKey)
        val toleranceByField = comparisonService.normalizeTolerances(request.comparisonTolerances)
        val diff = if (comparisonKey != null) {
            comparisonService.buildKeyedDiff(source1, source2, comparisonKey, commonColumns, toleranceByField)
        } else {
            comparisonService.buildContentDiff(source1, source2, commonColumns, toleranceByField)
        }

        return ComparisonResponse(
            name = entity.name,
            comparisonKey = entity.comparisonKey,
            source1 = source1,
            source2 = source2,
            diff = diff
        )
    }

    fun columns(
        id: UUID,
        ctx: UpstreamContext,
        source: String = "both",
        includeTypes: Boolean = false,
        refresh: Boolean = false
    ): ReportColumnsResponse {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)

        return columnsService.columns(entity, id, ctx, source, includeTypes, refresh)
    }

    fun generatePdf(id: UUID, ctx: UpstreamContext, request: ReportRunRequest): ByteArray {
        val entity = repository.findById(id).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        val execution = executeReport(entity, ctx, request.params)
        return pdfService.generatePdf(id, entity, execution, request)
    }

    fun validate(request: ReportValidationRequest, ctx: UpstreamContext): ReportValidationResponse =
        validationService.validate(request, ctx)

    fun connectionTest(request: ReportConnectionTestRequest): ReportConnectionTestResponse {
        val source = request.source.trim().lowercase()
        val query = request.sql.trim()
        require(query.isNotEmpty()) { "SQL nao pode ser vazia" }

        return when (source) {
            "sap" -> {
                val result = hanaQueryService.exec(query)
                ReportConnectionTestResponse(
                    source = source,
                    columns = result.columns,
                    rows = result.rows
                )
            }
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Fonte nao suportada: $source")
        }
    }

    fun listVariableOptions(
        reportId: UUID,
        variableKey: String,
        ctx: UpstreamContext,
        request: ReportVariableOptionsRequest
    ): List<ReportVariableOptionResponse> {
        val entity = repository.findById(reportId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Report nao encontrado")
        }
        requireRunnable(entity)
        val variable = entity.variables.firstOrNull { it.key.equals(variableKey, ignoreCase = true) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Variavel '$variableKey' nao encontrada")
        return try {
            val optionsSql = variableService.normalizeOptionsSql(variable.optionsSql)
            val query = buildQueryWithParams(optionsSql, entity.variables, request.params, enforceRequired = false)
            val result = sqlExecClient.exec(ctx.endpointUrl, ctx.bearer, query, true, true)
            val rows = variableService.extractOptionRows(result)

            if (rows.isEmpty()) {
                variableService.extractOptionColumnsFromDescription(result)?.let { variableService.validateOptionColumns(it) }
                return emptyList()
            }

            val columns = variableService.validateOptionColumns(rows.first().keys)
            val limit = (request.limit ?: defaultFilterOptionsLimit).coerceIn(1, properties.reports.maxRows)

            rows.take(limit).map { row ->
                ReportVariableOptionResponse(
                    valor = row[columns.valor],
                    descricao = row[columns.descricao]?.toString() ?: ""
                )
            }
        } catch (ex: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, ex.message ?: "Erro de validacao", ex)
        }
    }

    private fun resolveFolder(folderId: UUID?): ReportFolderEntity? {
        if (folderId == null) return null
        return folderRepository.findById(folderId).orElseThrow {
            ResponseStatusException(HttpStatus.NOT_FOUND, "Pasta de relatorio nao encontrada")
        }
    }

    private fun resolveJasperTemplate(templateId: UUID?): ReportJasperTemplateEntity? {
        if (templateId == null) return null
        // Vincular trava o template, para nao cruzar com uma publicacao que decide altera-lo no lugar.
        return jasperTemplateRepository.lockById(templateId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Template Jasper nao encontrado")
    }

    private fun executeReport(
        entity: ReportEntity,
        ctx: UpstreamContext,
        params: Map<String, Any?>
    ): ExecutionResult = executionService.executeReport(entity, ctx, params)

    private fun executeReportPage(
        entity: ReportEntity,
        ctx: UpstreamContext,
        params: Map<String, Any?>,
        page: Int,
        size: Int
    ): PaginatedExecutionResult = executionService.executeReportPage(entity, ctx, params, page, size)

    private fun buildQueryWithParams(
        queryTemplate: String,
        variables: List<ReportVariableEntity>,
        params: Map<String, Any?>,
        enforceRequired: Boolean = true
    ): String = queryService.buildQueryWithParams(queryTemplate, variables, params, enforceRequired)

    private fun compareFieldValue(v1: Any?, v2: Any?, tolerance: BigDecimal?): FieldComparison =
        comparisonService.compareField(v1, v2, tolerance)

}
