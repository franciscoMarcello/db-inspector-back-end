package com.chico.dbinspector.email

import com.chico.dbinspector.auth.AppUserRepository
import com.chico.dbinspector.report.ReportService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.util.ReadOnlySqlValidator
import com.chico.dbinspector.web.UpstreamContextFactory
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.quartz.DisallowConcurrentExecution
import org.quartz.Job
import org.quartz.JobExecutionContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

@DisallowConcurrentExecution
@Component
class EmailReportJob(
    private val sqlExecClient: SqlExecClient,
    private val emailService: EmailReportService,
    private val comparisonService: EmailComparisonService,
    private val hanaQueryService: HanaQueryService,
    private val reportService: ReportService,
    private val upstreamContextFactory: UpstreamContextFactory,
    private val executionService: EmailScheduleExecutionService,
    private val cronService: EmailScheduleCronService,
    private val mapper: ObjectMapper,
    private val userRepository: AppUserRepository
) : Job {
    private val log = LoggerFactory.getLogger(EmailReportJob::class.java)

    override fun execute(context: JobExecutionContext) {
        val data = context.mergedJobDataMap

        val sql = data.getString("sql") ?: ""
        val source = data.getString("source")?.takeIf { it.isNotBlank() } ?: "SQL"
        val reportParams = data.getString("reportParams")?.takeIf { it.isNotBlank() }
            ?.let { mapper.readValue(it, object : TypeReference<Map<String, Any>>() {}) } ?: emptyMap()
        val createdBy = data.getString("createdBy")?.takeIf { it.isNotBlank() }
        val to = data.getString("to")
        val cc = data.getString("cc")
        val subject = data.getString("subject")
        val asDict = data.getBooleanValue("asDict")
        val withDescription = data.getBooleanValue("withDescription")
        val attachXlsx = if (data.containsKey("attachXlsx")) data.getBooleanValue("attachXlsx") else true
        val message = data.getString("message")
        val reportId = data.getString("reportId")?.trim()?.takeIf { it.isNotBlank() }?.let(UUID::fromString)
        val attachPdf = data.getBooleanValue("attachPdf")
        val pdfMode = normalizePdfMode(data.getString("pdfMode"))
        val pdfTitle = data.getString("pdfTitle")
        val pdfSubtitle = data.getString("pdfSubtitle")
        val pdfIncludeSummary = if (data.containsKey("pdfIncludeSummary")) data.getBooleanValue("pdfIncludeSummary") else true
        val pdfMaxRows = if (data.containsKey("pdfMaxRows")) data.getIntValue("pdfMaxRows") else 2000
        val compareWithSap = data.getBooleanValue("compareWithSap")
        val comparisonTitle = data.getString("comparisonTitle")
        val comparisonNote = data.getString("comparisonNote")
        val secondSql = data.getString("secondSql")?.trim().takeUnless { it.isNullOrBlank() }
        val comparisonKey = data.getString("comparisonKey")?.trim().takeUnless { it.isNullOrBlank() }
        val comparisonTolerances = comparisonService.parseTolerances(data.getString("comparisonTolerances"))
        val comparisonTolerancePercents = comparisonService.parseTolerances(data.getString("comparisonTolerancePercents"))
        val comparisonColumns = comparisonService.parseColumns(data.getString("comparisonColumns"))
        val comparisonIgnoreColumns = comparisonService.parseColumns(data.getString("comparisonIgnoreColumns"))
        val comparisonGroupBy = data.getString("comparisonGroupBy")?.trim().takeUnless { it.isNullOrBlank() }
        val comparisonValueColumn = data.getString("comparisonValueColumn")?.trim().takeUnless { it.isNullOrBlank() }
        val comparisonTopN = if (data.containsKey("comparisonTopN")) data.getIntValue("comparisonTopN") else 10
        val sendOnlyIfDifferent = if (data.containsKey("sendOnlyIfDifferent")) data.getBooleanValue("sendOnlyIfDifferent") else true
        val days = data.getString("days")?.split(",") ?: emptyList()
        val time = data.getString("time")
        val scheduleId = context.jobDetail.key.name
        val fireTime = (context.scheduledFireTime ?: context.fireTime).toInstant()
        val triggeredBy = data.getString("triggeredBy") ?: "SCHEDULE"
        val ownerId = data.getString("createdById")?.takeIf { it.isNotBlank() }
        val execution = try {
            executionService.start(scheduleId, fireTime, triggeredBy, ownerId, createdBy)
        } catch (ex: Exception) {
            // Nao da para reservar o horario: aborta sem enviar (enviar sem registro permitiria duplicar).
            log.error("Quartz job aborted scheduleId={} fireTime={} reason=reservation_failed errorClass={}", scheduleId, fireTime, ex.javaClass.simpleName)
            return
        }
        if (execution == null) {
            log.warn("Quartz job skipped scheduleId={} fireTime={} reason=duplicate_execution", scheduleId, fireTime)
            return
        }

        val sendResult: EmailSendResult?
        try {
            // Revalida no envio: o 'to'/'cc' guardado pode ter sido gravado antes da regra de dominios.
            stage(ScheduleMessages.RECIPIENT) {
                emailService.parseRecipients(to, "to")
                emailService.parseRecipients(cc, "cc")
            }
            if (source == "SQL" && attachPdf && pdfMode == "report" && reportId != null) {
                throw ScheduleFailure(ScheduleMessages.LEGACY_REPORT_PDF)
            }
            val ctx = stage(ScheduleMessages.QUERY) { upstreamContextFactory.create() }
            val extraAttachments = mutableListOf<EmailAttachment>()
            var comparisonDetail: ComparisonEmailDetail? = null
            val result: Map<String, Any?>
            if (source == "REPORT") {
                val id = stage(ScheduleMessages.NOT_FOUND) { requireNotNull(reportId) }
                val params = stage(ScheduleMessages.INVALID_PARAM) {
                    cronService.resolveParams(reportParams, fireTime.atZone(cronService.scheduleZone))
                }
                val snapshot = stage(ScheduleMessages.QUERY) { reportService.loadScheduled(id, attachPdf) }
                val run = stage(ScheduleMessages.QUERY) { reportService.runScheduled(snapshot, ctx, params, withPdf = attachPdf) }
                result = mapOf("data" to run.execution.allRows)
                run.pdf?.let {
                    extraAttachments += EmailAttachment("report-$id.pdf", "application/pdf", it)
                }
            } else {
                result = stage(ScheduleMessages.QUERY) {
                    ReadOnlySqlValidator.requireReadOnly(sql)
                    sqlExecClient.exec(endpointUrl = ctx.endpointUrl, bearer = ctx.bearer, query = sql, asDict = asDict, withDescription = withDescription)
                }
                if (attachPdf && hasRows(result)) {
                    extraAttachments += EmailAttachment(
                        filename = "agendamento-sql.pdf",
                        contentType = "application/pdf",
                        bytes = stage(ScheduleMessages.PDF) {
                            emailService.generateScheduledSqlPdf(
                                title = pdfTitle,
                                subtitle = pdfSubtitle,
                                includeSummary = pdfIncludeSummary,
                                maxRows = pdfMaxRows,
                                queryResult = result
                            )
                        }
                    )
                }
            }
            var payloadForEmail = result
            if (!compareWithSap && !hasRows(result)) {
                safeFinish(execution, ExecutionStatus.SKIPPED, scheduleId)
                log.info("Quartz job skipped scheduleId={} reason=no_data", scheduleId)
                return
            }

            if (compareWithSap) {
                // comparacao SAP (somente fonte SQL)
                val secondQuery = stage(ScheduleMessages.QUERY) {
                    requireNotNull(secondSql).also { ReadOnlySqlValidator.requireReadOnly(it) }
                }
                val sourceRows = (result["data"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
                val hanaResult = stage(ScheduleMessages.QUERY) { hanaQueryService.exec(secondQuery) }
                val comparison = comparisonService.compareRows(
                    sourceRows = sourceRows,
                    source2Rows = hanaResult.rows,
                    options = ComparisonOptions(
                        comparisonKey = comparisonKey,
                        tolerances = comparisonTolerances,
                        tolerancePercents = comparisonTolerancePercents,
                        columns = comparisonColumns,
                        ignoreColumns = comparisonIgnoreColumns
                    )
                )
                if (sendOnlyIfDifferent && !comparison.hasDifference) {
                    safeFinish(execution, ExecutionStatus.SKIPPED, scheduleId)
                    log.info("Quartz job skipped scheduleId={} reason=no_difference", scheduleId)
                    return
                }

                comparisonDetail = comparisonService.buildDetail(
                    differences = comparison.differences,
                    source1Label = "agromobi",
                    source2Label = "sap",
                    groupByColumn = comparisonGroupBy,
                    valueColumn = comparisonValueColumn,
                    topN = comparisonTopN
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
                if (attachXlsx) {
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

            sendResult = sendStage {
                emailService.sendReport(
                EmailReportRequest(
                    sql = sql,
                    to = to,
                    cc = cc,
                    subject = subject,
                    asDict = asDict,
                    withDescription = withDescription,
                    attachXlsx = attachXlsx,
                    message = message,
                    reportId = reportId,
                    attachPdf = attachPdf,
                    pdfMode = pdfMode,
                    pdfTitle = pdfTitle,
                    pdfSubtitle = pdfSubtitle,
                    pdfIncludeSummary = pdfIncludeSummary,
                    pdfMaxRows = pdfMaxRows,
                    compareWithSap = compareWithSap,
                    comparisonTitle = comparisonTitle,
                    comparisonNote = comparisonNote,
                    secondSql = secondSql,
                    comparisonKey = comparisonKey,
                    comparisonTolerances = comparisonTolerances,
                    comparisonTolerancePercents = comparisonTolerancePercents,
                    comparisonColumns = comparisonColumns,
                    comparisonIgnoreColumns = comparisonIgnoreColumns,
                    comparisonGroupBy = comparisonGroupBy,
                    comparisonValueColumn = comparisonValueColumn,
                    comparisonTopN = comparisonTopN,
                    sendOnlyIfDifferent = sendOnlyIfDifferent,
                    time = time,
                    days = days
                ),
                payloadForEmail,
                extraAttachments,
                attachTabularXlsx = attachXlsx && !compareWithSap,
                scheduleId = scheduleId,
                comparisonDetail = comparisonDetail
            )
            }
        } catch (ex: Exception) {
            val reason = (ex as? ScheduleFailure)?.message ?: ScheduleMessages.GENERIC
            // Sem a mensagem da excecao: ela pode trazer SQL, corpo do upstream ou dados.
            log.error(
                "Quartz job failed scheduleId={} fireTime={} reason={} errorClass={}",
                scheduleId, fireTime, reason, (ex.cause ?: ex).javaClass.simpleName
            )
            safeFinish(execution, ExecutionStatus.FAILED, scheduleId, error = reason)
            notifyOwner(ownerId, scheduleId, fireTime, reason)
            return
        }

        // O e-mail ja saiu: falha ao gravar o resultado nao vira FAILED nem aviso de "nao enviado".
        safeFinish(
            execution,
            if (sendResult?.sent == true) ExecutionStatus.SENT else ExecutionStatus.SKIPPED,
            scheduleId,
            attachmentBytes = sendResult?.attachmentBytes,
            recipientsCount = sendResult?.recipientsCount
        )
        log.info(
            "Quartz job executed scheduleId={} sent={} previewRows={} attachedXlsx={}",
            scheduleId,
            sendResult?.sent,
            sendResult?.previewRows,
            sendResult?.attachedXlsx
        )
    }

    private fun safeFinish(
        execution: EmailScheduleExecutionEntity,
        status: ExecutionStatus,
        scheduleId: String,
        error: String? = null,
        attachmentBytes: Long? = null,
        recipientsCount: Int? = null
    ) {
        try {
            executionService.finish(execution, status, error, attachmentBytes, recipientsCount)
        } catch (ex: Exception) {
            log.error("Quartz job result not persisted scheduleId={} status={} errorClass={}", scheduleId, status, ex.javaClass.simpleName)
        }
    }

    private inline fun <T> stage(message: String, block: () -> T): T =
        try {
            block()
        } catch (ex: ScheduleFailure) {
            throw ex
        } catch (ex: Exception) {
            throw ScheduleFailure(message, ex)
        }

    private inline fun <T> sendStage(block: () -> T): T =
        try {
            block()
        } catch (ex: ScheduleFailure) {
            throw ex
        } catch (ex: AttachmentLimitException) {
            throw ScheduleFailure(ScheduleMessages.SIZE_LIMIT, ex)
        } catch (ex: Exception) {
            throw ScheduleFailure(ScheduleMessages.MAIL, ex)
        }

    private fun hasRows(result: Map<String, Any?>): Boolean = (result["data"] as? List<*>)?.isNotEmpty() == true

    /**
     * Sem retry automatico: a falha fica registrada e o dono e' avisado, sem dados do relatorio. O e-mail do dono
     * e' o atual (busca pelo UUID no envio); sem usuario, inativo ou sem e-mail, nao avisa e loga so o agendamento.
     */
    private fun notifyOwner(ownerId: String?, scheduleId: String, fireTime: Instant, reason: String) {
        try {
            val user = ownerId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?.let { userRepository.findById(it).orElse(null) }
            if (user == null || !user.active || user.email.isBlank()) {
                log.warn("Quartz job failure owner unavailable scheduleId={}", scheduleId)
                return
            }
            emailService.sendFailureNotice(user.email, scheduleId, fireTime, reason)
        } catch (ex: Exception) {
            log.warn("Failed to notify owner scheduleId={} errorClass={}", scheduleId, ex.javaClass.simpleName)
        }
    }

    private fun normalizePdfMode(raw: String?): String {
        val mode = raw?.trim()?.lowercase()
        return if (mode == "scheduled_sql") "scheduled_sql" else "report"
    }
}
