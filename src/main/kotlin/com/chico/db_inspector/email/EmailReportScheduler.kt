package com.chico.dbinspector.email

import com.chico.dbinspector.report.ReportService
import com.chico.dbinspector.auth.AuthUserPrincipal
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.util.ReadOnlySqlValidator
import com.chico.dbinspector.web.UpstreamContext
import org.quartz.CronScheduleBuilder
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.quartz.JobBuilder
import org.quartz.JobDataMap
import org.quartz.JobKey
import org.quartz.Scheduler
import org.quartz.Trigger
import org.quartz.TriggerBuilder
import org.quartz.TriggerKey
import org.quartz.impl.matchers.GroupMatcher
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.server.ResponseStatusException
import org.springframework.stereotype.Service
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZonedDateTime
import java.util.Date
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ScheduledReportResult(
    val id: String,
    val cron: String,
    val nextRun: ZonedDateTime?
)

@Service
class EmailReportScheduler(
    private val scheduler: Scheduler,
    private val sqlExecClient: SqlExecClient,
    private val emailService: EmailReportService,
    private val comparisonService: EmailComparisonService,
    private val hanaQueryService: HanaQueryService,
    private val reportService: ReportService,
    private val cronService: EmailScheduleCronService,
    private val mapper: ObjectMapper,
    private val executionService: EmailScheduleExecutionService
) {
    private val log = LoggerFactory.getLogger(EmailReportScheduler::class.java)
    // Implantacao de um servidor so: um lock em memoria basta para serializar update/delete/pause e a limpeza.
    private val scheduleLock = ReentrantLock()
    private val LEGACY_PDF_MESSAGE = ScheduleMessages.LEGACY_REPORT_PDF

    fun sendNow(body: EmailReportRequest, ctx: UpstreamContext, query: String): EmailSendResult {
        ReadOnlySqlValidator.requireReadOnly(query)
        validateAdvancedOptions(body, "SQL")
        emailService.parseRecipients(body.to, "to")
        emailService.parseRecipients(body.cc, "cc")

        val result = sqlExecClient.exec(
            endpointUrl = ctx.endpointUrl,
            bearer = ctx.bearer,
            query = query,
            asDict = body.asDict ?: true,
            withDescription = body.withDescription ?: true
        )

        val extraAttachments = mutableListOf<EmailAttachment>()
        var payloadForEmail = result
        var comparisonDetail: ComparisonEmailDetail? = null

        if (body.attachPdf == true) {
            extraAttachments += EmailAttachment(
                filename = "agendamento-sql.pdf",
                contentType = "application/pdf",
                bytes = emailService.generateScheduledSqlPdf(
                    title = body.pdfTitle,
                    subtitle = body.pdfSubtitle,
                    includeSummary = body.pdfIncludeSummary ?: true,
                    maxRows = body.pdfMaxRows ?: 2000,
                    queryResult = result
                )
            )
        }

        if (body.compareWithSap == true) {
            val secondSql = body.secondSql?.trim().orEmpty()
            val sourceRows = (result["data"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
            val hanaResult = hanaQueryService.exec(secondSql)
            val comparison = comparisonService.compareRows(
                sourceRows = sourceRows,
                source2Rows = hanaResult.rows,
                options = comparisonOptions(body)
            )
            val sendOnlyIfDifferent = body.sendOnlyIfDifferent ?: true
            if (sendOnlyIfDifferent && !comparison.hasDifference) {
                return EmailSendResult(previewRows = 0, attachedXlsx = false, sent = false)
            }

            comparisonDetail = comparisonService.buildDetail(
                differences = comparison.differences,
                source1Label = "agromobi",
                source2Label = "sap",
                groupByColumn = body.comparisonGroupBy,
                valueColumn = body.comparisonValueColumn,
                topN = body.comparisonTopN ?: 0
            )

            val comparisonWorkbook = EmailReportFormatter.buildComparisonWorkbook(
                source1Label = "agromobi",
                source1Rows = sourceRows,
                source2Label = "sap",
                source2Rows = hanaResult.rows,
                differences = comparison.differences,
                groups = comparisonDetail?.groups ?: emptyList(),
                maxRowsPerSheet = 50_000
            )
            if (body.attachXlsx ?: true) {
                extraAttachments += EmailAttachment(
                    filename = "comparacao-agromobi-sap.xlsx",
                    contentType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    bytes = comparisonWorkbook
                )
            }

            payloadForEmail = mapOf(
                "data" to listOf(
                    mapOf(
                        "status" to if (comparison.hasDifference) "DIVERGENCIA" else "SEM_DIVERGENCIA",
                        "apenas_agromobi" to comparison.onlyInSource1,
                        "apenas_sap" to comparison.onlyInSource2,
                        "linhas_diferentes" to comparison.differentRows,
                        "linhas_correspondentes" to comparison.matchedRows
                    )
                )
            )
        }

        val includeTabularXlsx = body.attachXlsx ?: true
        val includeDefaultTableAttachment = includeTabularXlsx && body.compareWithSap != true
        return emailService.sendReport(
            request = body,
            queryResult = payloadForEmail,
            extraAttachments = extraAttachments,
            attachTabularXlsx = includeDefaultTableAttachment,
            comparisonDetail = comparisonDetail
        )
    }

    fun previewComparison(request: ComparisonPreviewRequest, ctx: UpstreamContext): ComparisonPreviewResponse {
        val query = request.sql.trim()
        val secondQuery = request.secondSql.trim()
        require(query.isNotEmpty()) { "SQL nao pode ser vazia" }
        require(secondQuery.isNotEmpty()) { "Para comparar com SAP, informe 'secondSql'" }
        ReadOnlySqlValidator.requireReadOnly(query)
        ReadOnlySqlValidator.requireReadOnly(secondQuery)
        validateComparisonColumns(
            columns = request.comparisonColumns,
            ignoreColumns = request.comparisonIgnoreColumns,
            groupBy = request.comparisonGroupBy,
            valueColumn = request.comparisonValueColumn
        )
        validateTolerances(request.comparisonTolerances, "comparisonTolerances")
        validateTolerances(request.comparisonTolerancePercents, "comparisonTolerancePercents")

        val result = sqlExecClient.exec(
            endpointUrl = ctx.endpointUrl,
            bearer = ctx.bearer,
            query = query,
            asDict = true,
            withDescription = true
        )
        val sourceRows = (result["data"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
        val hanaResult = hanaQueryService.exec(secondQuery)

        val options = ComparisonOptions(
            comparisonKey = request.comparisonKey?.trim().takeUnless { it.isNullOrBlank() },
            tolerances = request.comparisonTolerances,
            tolerancePercents = request.comparisonTolerancePercents,
            columns = request.comparisonColumns,
            ignoreColumns = request.comparisonIgnoreColumns
        )
        val comparison = comparisonService.compareRows(sourceRows, hanaResult.rows, options)
        val columnsSource1 = sourceRows.firstOrNull()?.keys?.toList() ?: emptyList()
        val totalDif = comparison.onlyInSource1 + comparison.onlyInSource2 + comparison.differentRows
        val totalBase = totalDif + comparison.matchedRows
        val sampleLimit = (request.sampleLimit ?: 50).coerceIn(0, 500)

        return ComparisonPreviewResponse(
            status = if (comparison.hasDifference) "DIVERGENCIA" else "SEM_DIVERGENCIA",
            onlyInSource1 = comparison.onlyInSource1,
            onlyInSource2 = comparison.onlyInSource2,
            differentRows = comparison.differentRows,
            matchedRows = comparison.matchedRows,
            divergencePercent = if (totalBase == 0) 0.0 else totalDif * 100.0 / totalBase,
            columnsSource1 = columnsSource1,
            columnsSource2 = hanaResult.columns,
            comparedColumns = comparisonService.comparedColumns(columnsSource1, hanaResult.columns, options),
            groups = comparisonService.aggregate(
                comparison.differences,
                request.comparisonGroupBy,
                request.comparisonValueColumn
            ),
            differencesSample = comparisonService
                .topDifferences(comparison.differences, request.comparisonValueColumn, sampleLimit)
                .map { it.toView() },
            differencesTotal = comparison.differences.size
        )
    }

    fun runNow(id: String) {
        val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        scheduler.triggerJob(key, JobDataMap(mapOf("triggeredBy" to (currentUserEmail() ?: "MANUAL"))))
        log.info("Email schedule triggered manually scheduleId={}", id)
    }

    private val jobGroup = "email-report"

    /** Chamado pelo /email/send recorrente: exige a mesma permissao do POST /schedules. */
    @PreAuthorize("hasAuthority('EMAIL_SCHEDULE_WRITE')")
    fun schedule(body: EmailReportRequest, query: String): ScheduledReportResult {
        val scheduled = scheduleInternal(body, query)
        return ScheduledReportResult(id = scheduled.id, cron = scheduled.cron, nextRun = scheduled.nextRun?.let {
            ZonedDateTime.parse(it)
        })
    }

    /** paused=true cria como rascunho: so dispara depois que uma pessoa retomar (resume). */
    fun scheduleDetailed(body: EmailReportRequest, query: String, paused: Boolean = false): EmailScheduleResponse =
        scheduleInternal(body, query, paused)

    fun listSchedules(): List<EmailScheduleResponse> {
        val jobKeys = scheduler.getJobKeys(GroupMatcher.anyGroup())
        return jobKeys.mapNotNull { key ->
            val detail = scheduler.getJobDetail(key) ?: return@mapNotNull null
            if (detail.jobClass != EmailReportJob::class.java) return@mapNotNull null
            val trigger = scheduler.getTrigger(triggerKeyFor(key.name, key.group))
            toScheduleResponse(detail, trigger)
        }.sortedBy { it.nextRun ?: "" }
    }

    fun getSchedule(id: String): EmailScheduleResponse {
        val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        val detail = scheduler.getJobDetail(key) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        val trigger = scheduler.getTrigger(triggerKeyFor(key.name, key.group))
        return toScheduleResponse(detail, trigger)
    }

    fun updateSchedule(id: String, body: EmailReportRequest, query: String): EmailScheduleResponse {
        val caller = requireOwner()
        return scheduleLock.withLock {
            val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
            val plan = plan(body, query)

            val detail = scheduler.getJobDetail(key) ?: throw IllegalArgumentException("Agendamento nao encontrado")
            // Chaves antigas: o contexto do upstream agora e' resolvido na execucao, sem token guardado no Quartz.
            detail.jobDataMap.remove("endpointUrl")
            detail.jobDataMap.remove("bearer")
            // O dono original continua sendo quem recebe avisos e le o historico; so agendamento sem dono passa ao editor.
            val existing = detail.jobDataMap
            val owner = if (!existing.getString("createdById").isNullOrBlank()) {
                Owner(existing.getString("createdById"), existing.getString("createdBy")?.takeIf { it.isNotBlank() })
            } else caller
            detail.jobDataMap.putAll(jobData(body, query, plan, owner))
            scheduler.addJob(detail, true, true)

            val triggerKey = triggerKeyFor(id, key.group)
            val old = scheduler.getTrigger(triggerKey) as? org.quartz.CronTrigger
            val state = if (old == null) Trigger.TriggerState.NONE else scheduler.getTriggerState(triggerKey)
            // Pausado ou sem trigger: o trigger nao e' tocado (rescheduleJob o reinstalaria como ativo e o
            // agendador poderia despacha-lo antes da pausa). So o JobDetail muda; o resume instala o cron novo.
            if (old == null || state == Trigger.TriggerState.PAUSED || state == Trigger.TriggerState.NONE) {
                return@withLock toScheduleResponse(detail, old)
            }
            val trigger = cronTrigger(triggerKey, detail, plan.cron, old.misfireInstruction)
            // null = o trigger sumiu entre a leitura e a troca: nada foi gravado e o status NONE e' o real.
            val replaced = scheduler.rescheduleJob(triggerKey, trigger)
            toScheduleResponse(detail, if (replaced == null) null else trigger)
        }
    }

    private fun cronTrigger(key: TriggerKey, detail: org.quartz.JobDetail, cron: String, misfire: Int?): Trigger {
        val schedule = CronScheduleBuilder.cronSchedule(cron)
            .inTimeZone(TimeZone.getTimeZone(cronService.scheduleZone))
            .let { builder ->
                when (misfire) {
                    Trigger.MISFIRE_INSTRUCTION_IGNORE_MISFIRE_POLICY -> builder.withMisfireHandlingInstructionIgnoreMisfires()
                    org.quartz.CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING -> builder.withMisfireHandlingInstructionDoNothing()
                    org.quartz.CronTrigger.MISFIRE_INSTRUCTION_FIRE_ONCE_NOW -> builder.withMisfireHandlingInstructionFireAndProceed()
                    else -> builder
                }
            }
        return TriggerBuilder.newTrigger().withIdentity(key).forJob(detail).withSchedule(schedule).build()
    }

    fun pauseSchedule(id: String) {
        val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        scheduleLock.withLock { scheduler.pauseTrigger(triggerKeyFor(id, key.group)) }
    }

    fun resumeSchedule(id: String) {
        val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        scheduleLock.withLock {
            val triggerKey = triggerKeyFor(id, key.group)
            val detail = scheduler.getJobDetail(key) ?: throw IllegalArgumentException("Agendamento nao encontrado")
            val old = scheduler.getTrigger(triggerKey) as? org.quartz.CronTrigger
            val storedCron = detail.jobDataMap.getString("cron")?.takeIf { it.isNotBlank() }
            when {
                // Sem trigger (ex.: edicao de agendamento sem gatilho): instala o do JobDetail, agora ativo.
                old == null && storedCron != null -> scheduler.scheduleJob(cronTrigger(triggerKey, detail, storedCron, null))
                old == null -> throw IllegalArgumentException("Agendamento sem gatilho para retomar")
                // Editado enquanto pausado: ativar e' a intencao explicita, entao o cron novo entra em vigor ja.
                storedCron != null && storedCron != old.cronExpression ->
                    scheduler.rescheduleJob(triggerKey, cronTrigger(triggerKey, detail, storedCron, old.misfireInstruction))
                else -> scheduler.resumeTrigger(triggerKey)
            }
        }
    }

    fun deleteSchedule(id: String) {
        val key = findJobKey(id) ?: throw IllegalArgumentException("Agendamento nao encontrado")
        scheduleLock.withLock { scheduler.deleteJob(key) }
    }

    private data class SchedulePlan(val source: String, val frequency: String, val days: List<DayOfWeek>, val cron: String)

    /** Valida tudo (fonte, destinatarios, frequencia, relatorio e parametros) antes de gravar no Quartz. */
    private fun plan(body: EmailReportRequest, query: String): SchedulePlan {
        val source = normalizeSource(body.source)
        if (source == "SQL") {
            require(query.isNotBlank()) { "SQL nao pode ser vazia" }
            ReadOnlySqlValidator.requireReadOnly(query)
        }
        validateAdvancedOptions(body, source)
        emailService.parseRecipients(body.to, "to")
        emailService.parseRecipients(body.cc, "cc")
        val (hour, minute) = cronService.parseTime(body.time)
        val frequency = cronService.parseFrequency(body.frequency)
        val days = if (frequency == "WEEKLY") cronService.parseDays(body.days) else emptyList()
        val cron = cronService.buildCron(frequency, hour, minute, days, body.monthDay)
        return SchedulePlan(source, frequency, days, cron)
    }

    private fun jobData(body: EmailReportRequest, query: String, plan: SchedulePlan, owner: Owner?): JobDataMap = JobDataMap().apply {
        put("source", plan.source)
        put("cron", plan.cron)
        put("frequency", plan.frequency)
        put("monthDay", body.monthDay?.takeIf { plan.frequency == "MONTHLY" } ?: 0)
        put("reportParams", if (plan.source == "REPORT") mapper.writeValueAsString(body.reportParams) else "{}")
        put("createdBy", owner?.email ?: "")
        put("createdById", owner?.id ?: "")
        put("sql", if (plan.source == "SQL") query else "")
        put("to", body.to)
        put("cc", body.cc ?: "")
        put("subject", body.subject ?: "")
        put("asDict", body.asDict ?: true)
        put("withDescription", body.withDescription ?: true)
        put("attachXlsx", body.attachXlsx ?: true)
        put("message", body.message ?: "")
        put("reportId", if (plan.source == "REPORT") body.reportId?.toString() ?: "" else "")
        put("attachPdf", body.attachPdf ?: false)
        put("pdfMode", normalizePdfMode(body.pdfMode))
        put("pdfTitle", body.pdfTitle ?: "")
        put("pdfSubtitle", body.pdfSubtitle ?: "")
        put("pdfIncludeSummary", body.pdfIncludeSummary ?: true)
        put("pdfMaxRows", body.pdfMaxRows ?: 2000)
        put("compareWithSap", body.compareWithSap ?: false)
        put("comparisonTitle", body.comparisonTitle ?: "")
        put("comparisonNote", body.comparisonNote ?: "")
        put("secondSql", body.secondSql ?: "")
        put("comparisonKey", body.comparisonKey ?: "")
        put("comparisonTolerances", comparisonService.serializeTolerances(body.comparisonTolerances))
        put("comparisonTolerancePercents", comparisonService.serializeTolerances(body.comparisonTolerancePercents))
        put("comparisonColumns", comparisonService.serializeColumns(body.comparisonColumns))
        put("comparisonIgnoreColumns", comparisonService.serializeColumns(body.comparisonIgnoreColumns))
        put("comparisonGroupBy", body.comparisonGroupBy ?: "")
        put("comparisonValueColumn", body.comparisonValueColumn ?: "")
        put("comparisonTopN", body.comparisonTopN ?: 10)
        put("sendOnlyIfDifferent", body.sendOnlyIfDifferent ?: true)
        put("time", body.time)
        put("days", plan.days.joinToString(",") { it.name })
    }

    private fun scheduleInternal(body: EmailReportRequest, query: String, paused: Boolean = false): EmailScheduleResponse {
        val caller = requireOwner()
        val plan = plan(body, query)
        val id = UUID.randomUUID().toString()

        val jobDetail = JobBuilder.newJob(EmailReportJob::class.java)
            .withIdentity(id, jobGroup)
            .usingJobData(jobData(body, query, plan, caller))
            .storeDurably()
            .build()

        val cronSchedule = CronScheduleBuilder.cronSchedule(plan.cron)
            .inTimeZone(TimeZone.getTimeZone(cronService.scheduleZone))
            // Rascunho: ao ativar, nao manda de uma vez os horarios que passaram enquanto estava pausado.
            .let { if (paused) it.withMisfireHandlingInstructionDoNothing() else it }
        val trigger = TriggerBuilder.newTrigger()
            .withIdentity("trigger-$id", jobGroup)
            .forJob(jobDetail.key)
            .withSchedule(cronSchedule)
            // Rascunho: comeca daqui a 1 min para nao disparar entre o scheduleJob e o pauseTrigger.
            .apply { if (paused) startAt(Date.from(Instant.now().plusSeconds(60))) }
            .build()

        scheduler.scheduleJob(jobDetail, trigger)
        if (paused) scheduler.pauseTrigger(trigger.key)

        log.info("Scheduled email with quartz scheduleId={} cron={}", id, plan.cron)
        return toScheduleResponse(jobDetail, trigger)
    }

    private fun normalizeSource(raw: String?): String {
        val value = raw?.trim()?.uppercase().takeUnless { it.isNullOrEmpty() } ?: return "SQL"
        require(value == "SQL" || value == "REPORT") { "Fonte invalida: $raw (use SQL ou REPORT)" }
        return value
    }

    /**
     * Remove bearer/endpointUrl dos jobs antigos. Cada job e' relido dentro do lock (o mesmo de update/delete/pause):
     * se foi apagado ou ja foi limpo/editado, nao e' regravado.
     */
    fun purgeLegacyKeys(): Int {
        var purged = 0
        var failed = 0
        scheduler.getJobKeys(GroupMatcher.anyGroup()).forEach { key ->
            try {
                scheduleLock.withLock {
                    val detail = scheduler.getJobDetail(key) ?: return@withLock
                    if (detail.jobClass != EmailReportJob::class.java) return@withLock
                    val data = detail.jobDataMap
                    if (!data.containsKey("bearer") && !data.containsKey("endpointUrl")) return@withLock
                    data.remove("bearer")
                    data.remove("endpointUrl")
                    scheduler.addJob(detail, true, true)
                    purged++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        log.info("Quartz legacy upstream keys purged jobs={} failed={}", purged, failed)
        return purged
    }

    private data class Owner(val id: String?, val email: String?)

    /** So AuthUserPrincipal (UUID do usuario); qualquer outro principal nao pode ser dono. */
    private fun currentOwner(): Owner? {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthUserPrincipal ?: return null
        return Owner(id = principal.userId.toString(), email = principal.username)
    }

    private fun requireOwner(): Owner = currentOwner()
        ?: throw ResponseStatusException(HttpStatus.FORBIDDEN, "Nao foi possivel identificar o usuario do agendamento")

    private fun currentUserEmail(): String? = currentOwner()?.email

    private fun isAdmin(): Boolean =
        SecurityContextHolder.getContext().authentication?.authorities.orEmpty().any { it.authority == "ROLE_ADMIN" }

    /** EMAIL_SCHEDULE_READ e (dono pelo UUID do usuario ou ROLE_ADMIN); agendamento sem dono (legado) so o ADMIN. */
    private fun canReadExecutions(data: JobDataMap?): Boolean {
        val granted = SecurityContextHolder.getContext().authentication?.authorities.orEmpty().any { it.authority == "EMAIL_SCHEDULE_READ" }
        if (!granted) return false
        if (isAdmin()) return true
        val ownerId = data?.getString("createdById")?.takeIf { it.isNotBlank() } ?: return false
        return ownerId == currentOwner()?.id
    }

    /** Historico so para quem passa em [canReadExecutions]; agendamento apagado ou inexistente: so ADMIN. */
    fun executions(id: String, page: Int, size: Int): EmailScheduleExecutionPage {
        val data = findJobKey(id)?.let { scheduler.getJobDetail(it) }?.jobDataMap
        if (!canReadExecutions(data)) throw ResponseStatusException(HttpStatus.FORBIDDEN, "Sem permissao para ver o historico deste agendamento")
        return executionService.page(id, page, size)
    }

    private fun validateAdvancedOptions(body: EmailReportRequest, source: String) {
        if (source == "REPORT") {
            val reportId = requireNotNull(body.reportId) { "Para a fonte REPORT, informe 'reportId'" }
            require(body.compareWithSap != true) { "Comparacao com SAP so esta disponivel na fonte SQL" }
            val params = cronService.resolveParams(body.reportParams, ZonedDateTime.now(cronService.scheduleZone))
            reportService.requireSchedulable(reportId, body.attachPdf == true, params)
            return
        }
        if (body.attachPdf == true) {
            require(!(normalizePdfMode(body.pdfMode) == "report" && body.reportId != null)) { LEGACY_PDF_MESSAGE }
            require((body.pdfMaxRows ?: 2000) > 0) { "'pdfMaxRows' deve ser maior que zero" }
        }
        if (body.compareWithSap == true) {
            val secondSql = body.secondSql?.trim()
            require(!secondSql.isNullOrBlank()) { "Para comparar com SAP, informe 'secondSql'" }
            ReadOnlySqlValidator.requireReadOnly(secondSql)
            validateComparisonColumns(
                columns = body.comparisonColumns,
                ignoreColumns = body.comparisonIgnoreColumns,
                groupBy = body.comparisonGroupBy,
                valueColumn = body.comparisonValueColumn
            )
            validateTolerances(body.comparisonTolerances, "comparisonTolerances")
            validateTolerances(body.comparisonTolerancePercents, "comparisonTolerancePercents")
            require((body.comparisonTopN ?: 0) >= 0) { "'comparisonTopN' nao pode ser negativo" }
        }
    }

    private fun validateComparisonColumns(
        columns: List<String>,
        ignoreColumns: List<String>,
        groupBy: String?,
        valueColumn: String?
    ) {
        require(columns.isEmpty() || ignoreColumns.isEmpty()) {
            "Informe 'comparisonColumns' ou 'comparisonIgnoreColumns', nao os dois"
        }
        // o separador ';' e' usado para guardar as listas na jobDataMap do Quartz
        (columns + ignoreColumns + listOfNotNull(groupBy, valueColumn)).forEach { name ->
            require(!name.contains(';')) { "Nome de coluna nao pode conter ';': $name" }
        }
    }

    private fun validateTolerances(tolerances: Map<String, Double>, field: String) {
        tolerances.forEach { (column, value) ->
            require(column.isNotBlank()) { "Nome de campo em '$field' nao pode ser vazio" }
            require(!value.isNaN() && !value.isInfinite() && value >= 0.0) {
                "Tolerancia invalida em '$field' para '$column': $value"
            }
        }
    }

    private fun comparisonOptions(body: EmailReportRequest) = ComparisonOptions(
        comparisonKey = body.comparisonKey?.trim().takeUnless { it.isNullOrBlank() },
        tolerances = body.comparisonTolerances,
        tolerancePercents = body.comparisonTolerancePercents,
        columns = body.comparisonColumns,
        ignoreColumns = body.comparisonIgnoreColumns
    )

    private fun EmailComparisonDifference.toView() = ComparisonDifferenceView(
        type = type.name,
        key = key,
        column = column,
        value1 = value1?.toString(),
        value2 = value2?.toString(),
        delta = delta?.toDouble(),
        row = row
    )

    private fun findJobKey(id: String): JobKey? {
        val keys = scheduler.getJobKeys(GroupMatcher.anyGroup())
        return keys.firstOrNull { key ->
            key.name == id && scheduler.getJobDetail(key)?.jobClass == EmailReportJob::class.java
        }
    }

    private fun triggerKeyFor(id: String, group: String) = TriggerKey("trigger-$id", group)

    private fun toScheduleResponse(detail: org.quartz.JobDetail, trigger: Trigger?): EmailScheduleResponse {
        val data = detail.jobDataMap
        val triggerCron = (trigger as? org.quartz.CronTrigger)?.cronExpression
        val storedCron = data.getString("cron")?.takeIf { it.isNotBlank() }
        // Pausado e editado: o JobDetail manda; sem proxima execucao ate o resume instalar o cron novo.
        val cron = storedCron ?: triggerCron ?: ""
        val nextRun = trigger?.takeIf { storedCron == null || storedCron == triggerCron }
            ?.nextFireTime?.toInstant()?.atZone(cronService.scheduleZone)?.toString()
        val status = trigger?.let { scheduler.getTriggerState(it.key).name } ?: "NONE"
        return EmailScheduleResponse(
            id = detail.key.name,
            cron = cron,
            nextRun = nextRun,
            status = status,
            time = data.getString("time") ?: "",
            days = data.getString("days")?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
            sql = data.getString("sql") ?: "",
            to = data.getString("to") ?: "",
            cc = data.getString("cc"),
            subject = data.getString("subject"),
            asDict = data.getBooleanValue("asDict"),
            withDescription = data.getBooleanValue("withDescription"),
            attachXlsx = if (data.containsKey("attachXlsx")) data.getBooleanValue("attachXlsx") else true,
            message = data.getString("message")?.takeIf { it.isNotBlank() },
            reportId = data.getString("reportId")?.trim()?.takeIf { it.isNotBlank() }?.let { runCatching { UUID.fromString(it) }.getOrNull() },
            attachPdf = data.getBooleanValue("attachPdf"),
            pdfMode = normalizePdfMode(data.getString("pdfMode")),
            pdfTitle = data.getString("pdfTitle")?.takeIf { it.isNotBlank() },
            pdfSubtitle = data.getString("pdfSubtitle")?.takeIf { it.isNotBlank() },
            pdfIncludeSummary = if (data.containsKey("pdfIncludeSummary")) data.getBooleanValue("pdfIncludeSummary") else true,
            pdfMaxRows = if (data.containsKey("pdfMaxRows")) data.getIntValue("pdfMaxRows") else 2000,
            compareWithSap = data.getBooleanValue("compareWithSap"),
            comparisonTitle = data.getString("comparisonTitle")?.takeIf { it.isNotBlank() },
            comparisonNote = data.getString("comparisonNote")?.takeIf { it.isNotBlank() },
            secondSql = data.getString("secondSql")?.takeIf { it.isNotBlank() },
            comparisonKey = data.getString("comparisonKey")?.takeIf { it.isNotBlank() },
            comparisonTolerances = comparisonService.parseTolerances(data.getString("comparisonTolerances")),
            comparisonTolerancePercents = comparisonService.parseTolerances(data.getString("comparisonTolerancePercents")),
            comparisonColumns = comparisonService.parseColumns(data.getString("comparisonColumns")),
            comparisonIgnoreColumns = comparisonService.parseColumns(data.getString("comparisonIgnoreColumns")),
            comparisonGroupBy = data.getString("comparisonGroupBy")?.takeIf { it.isNotBlank() },
            comparisonValueColumn = data.getString("comparisonValueColumn")?.takeIf { it.isNotBlank() },
            comparisonTopN = if (data.containsKey("comparisonTopN")) data.getIntValue("comparisonTopN") else 10,
            sendOnlyIfDifferent = if (data.containsKey("sendOnlyIfDifferent")) data.getBooleanValue("sendOnlyIfDifferent") else true,
            source = data.getString("source")?.takeIf { it.isNotBlank() } ?: "SQL",
            reportParams = data.getString("reportParams")?.takeIf { it.isNotBlank() }
                ?.let { mapper.readValue(it, object : TypeReference<Map<String, Any>>() {}) } ?: emptyMap(),
            frequency = data.getString("frequency")?.takeIf { it.isNotBlank() } ?: "WEEKLY",
            monthDay = if (data.containsKey("monthDay")) data.getIntValue("monthDay").takeIf { it > 0 } else null,
            createdBy = data.getString("createdBy")?.takeIf { it.isNotBlank() },
            canReadExecutions = canReadExecutions(data)
        )
    }

    private fun normalizePdfMode(raw: String?): String {
        val mode = raw?.trim()?.lowercase()
        return if (mode == "scheduled_sql") "scheduled_sql" else "report"
    }

}
