package com.chico.dbinspector.email

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

const val EXECUTION_UNIQUE_FIRE = "uk_email_schedule_exec_fire"

enum class ExecutionStatus { STARTED, SENT, SKIPPED, FAILED }

/** Falhas conhecidas do fluxo agendado: a mensagem e' fixa e e' a unica coisa que vai ao historico e ao e-mail. */
class ScheduleFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class AttachmentLimitException(message: String) : IllegalArgumentException(message)

object ScheduleMessages {
    const val NOT_FOUND = "Relatório não encontrado"
    const val NOT_PUBLISHED = "Relatório não publicado"
    const val ARCHIVED = "Relatório arquivado"
    const val NO_TEMPLATE = "Relatório sem template de PDF"
    const val INVALID_PARAM = "Parâmetro do relatório inválido"
    const val SIZE_LIMIT = "Anexos acima do limite"
    const val RECIPIENT = "Destinatário não permitido ou inválido"
    const val QUERY = "Falha ao consultar os dados"
    const val PDF = "Falha ao gerar o PDF"
    const val MAIL = "Falha no envio do e-mail"
    const val LEGACY_REPORT_PDF = "Agendamento antigo com PDF de relatório: edite e salve escolhendo a origem Relatório"
    const val GENERIC = "Erro ao executar o agendamento"
}

@Entity
@Table(
    name = "email_schedule_executions",
    uniqueConstraints = [UniqueConstraint(name = EXECUTION_UNIQUE_FIRE, columnNames = ["schedule_id", "fire_time"])],
    indexes = [Index(name = "idx_email_schedule_exec_schedule", columnList = "schedule_id, started_at")]
)
class EmailScheduleExecutionEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null,
    @Column(name = "schedule_id", nullable = false, length = 64)
    var scheduleId: String = "",
    @Column(name = "fire_time", nullable = false)
    var fireTime: Instant = Instant.EPOCH,
    @Column(nullable = false, length = 16)
    var status: String = ExecutionStatus.STARTED.name,
    @Column(length = 500)
    var error: String? = null,
    @Column(name = "attachment_bytes")
    var attachmentBytes: Long? = null,
    @Column(name = "recipients_count")
    var recipientsCount: Int? = null,
    @Column(name = "started_at", nullable = false)
    var startedAt: Instant = Instant.now(),
    @Column(name = "finished_at")
    var finishedAt: Instant? = null,
    @Column(name = "triggered_by", length = 320)
    var triggeredBy: String? = null,
    @Column(name = "owner_id", length = 64)
    var ownerId: String? = null,
    @Column(name = "owner_email", length = 320)
    var ownerEmail: String? = null
)

interface EmailScheduleExecutionRepository : JpaRepository<EmailScheduleExecutionEntity, UUID> {
    fun findByScheduleIdOrderByStartedAtDesc(scheduleId: String, pageable: Pageable): org.springframework.data.domain.Page<EmailScheduleExecutionEntity>
}

data class EmailScheduleExecutionResponse(
    val id: String,
    val scheduleId: String,
    val fireTime: String,
    val status: String,
    val error: String?,
    val attachmentBytes: Long?,
    val recipientsCount: Int?,
    val startedAt: String,
    val finishedAt: String?,
    val triggeredBy: String?
)

data class EmailScheduleExecutionPage(
    val items: List<EmailScheduleExecutionResponse>,
    val page: Int,
    val size: Int,
    val total: Long
)

@Service
class EmailScheduleExecutionService(
    private val repository: EmailScheduleExecutionRepository
) {
    companion object {
        const val MAX_PAGE_SIZE = 100
    }

    /**
     * Devolve null so quando a violacao e' a da chave unica (agendamento, horario): execucao duplicada.
     * Qualquer outro erro de persistencia sobe para quem chamou, que aborta sem enviar.
     */
    fun start(
        scheduleId: String,
        fireTime: Instant,
        triggeredBy: String?,
        ownerId: String? = null,
        ownerEmail: String? = null
    ): EmailScheduleExecutionEntity? =
        try {
            repository.saveAndFlush(
                EmailScheduleExecutionEntity(
                    scheduleId = scheduleId,
                    fireTime = fireTime,
                    triggeredBy = triggeredBy?.take(320),
                    ownerId = ownerId?.take(64),
                    ownerEmail = ownerEmail?.take(320)
                )
            )
        } catch (ex: DataIntegrityViolationException) {
            if (isDuplicate(ex)) null else throw ex
        }

    private fun isDuplicate(ex: Throwable): Boolean = generateSequence(ex) { it.cause }.any {
        (it as? org.hibernate.exception.ConstraintViolationException)?.constraintName?.contains(EXECUTION_UNIQUE_FIRE, ignoreCase = true) == true ||
            it.message?.contains(EXECUTION_UNIQUE_FIRE, ignoreCase = true) == true
    }

    fun finish(
        execution: EmailScheduleExecutionEntity,
        status: ExecutionStatus,
        error: String? = null,
        attachmentBytes: Long? = null,
        recipientsCount: Int? = null
    ) {
        execution.status = status.name
        execution.error = error?.take(500)
        execution.attachmentBytes = attachmentBytes
        execution.recipientsCount = recipientsCount
        execution.finishedAt = Instant.now()
        repository.save(execution)
    }

    fun page(scheduleId: String, page: Int, size: Int): EmailScheduleExecutionPage {
        val safePage = page.coerceAtLeast(0)
        val safeSize = size.coerceIn(1, MAX_PAGE_SIZE)
        val result = repository.findByScheduleIdOrderByStartedAtDesc(scheduleId, PageRequest.of(safePage, safeSize))
        return EmailScheduleExecutionPage(
            items = result.content.map {
                EmailScheduleExecutionResponse(
                    id = it.id.toString(),
                    scheduleId = it.scheduleId,
                    fireTime = it.fireTime.toString(),
                    status = it.status,
                    error = it.error,
                    attachmentBytes = it.attachmentBytes,
                    recipientsCount = it.recipientsCount,
                    startedAt = it.startedAt.toString(),
                    finishedAt = it.finishedAt?.toString(),
                    triggeredBy = it.triggeredBy
                )
            },
            page = safePage,
            size = safeSize,
            total = result.totalElements
        )
    }
}
