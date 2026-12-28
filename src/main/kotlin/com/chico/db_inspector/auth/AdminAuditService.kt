package com.chico.dbinspector.auth

import jakarta.servlet.http.HttpServletRequest
import tools.jackson.databind.ObjectMapper
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.UUID

interface AdminAuditLogRepository : JpaRepository<AdminAuditLogEntity, UUID>

private const val MAX_SQL_LENGTH = 4_000

/** Primeiro IP do X-Forwarded-For (o cliente, atras do Traefik), senao o endereco da conexao. */
fun HttpServletRequest.clientIp(): String =
    getHeader("X-Forwarded-For")?.split(",")?.firstOrNull()?.trim().takeUnless { it.isNullOrBlank() }
        ?: remoteAddr
        ?: "unknown"

@Service
class AdminAuditService(
    private val repository: AdminAuditLogRepository,
    private val objectMapper: ObjectMapper
) {
    fun log(action: String, targetType: String, targetId: String?, details: Map<String, Any?> = emptyMap()) {
        val auth = SecurityContextHolder.getContext().authentication
        val principal = auth?.principal as? AuthUserPrincipal
        val clientIp = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.clientIp()
        val fullDetails = if (clientIp != null && "clientIp" !in details) details + ("clientIp" to clientIp) else details

        val entity = AdminAuditLogEntity(
            actorUserId = principal?.userId,
            actorEmail = principal?.username,
            action = action,
            targetType = targetType,
            targetId = targetId,
            details = objectMapper.writeValueAsString(fullDetails)
        )
        repository.save(entity)
    }

    fun logReportRun(
        reportId: UUID?,
        relatorio: String,
        versao: Int?,
        modo: String,
        sql: String,
        params: Map<String, Any?>,
        token: String? = null
    ) {
        val details = mapOf(
            "relatorio" to relatorio,
            "versao" to versao,
            "modo" to modo,
            "sql" to sql.take(MAX_SQL_LENGTH),
            "params" to params
        )
        log("REPORT_RUN", "REPORT", reportId?.toString(), token?.let { details + ("token" to it) } ?: details)
    }

    fun logSqlQuery(sql: String) {
        log("SQL_QUERY", "SQL", null, mapOf("sql" to sql.take(MAX_SQL_LENGTH)))
    }
}
