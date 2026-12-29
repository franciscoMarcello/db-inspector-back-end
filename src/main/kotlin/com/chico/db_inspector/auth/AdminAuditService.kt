package com.chico.dbinspector.auth

import jakarta.servlet.http.HttpServletRequest
import tools.jackson.databind.ObjectMapper
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.UUID

interface AdminAuditLogRepository : JpaRepository<AdminAuditLogEntity, UUID>

// O maior SQL de relatorio hoje tem ~15 mil caracteres: 20 mil guarda a consulta inteira.
private const val MAX_SQL_LENGTH = 20_000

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
    fun log(action: String, targetType: String, targetId: String?, details: Map<String, Any?> = emptyMap()) =
        save(action, targetType, targetId, details, actorUserId = null, actorEmail = null)

    private fun save(
        action: String,
        targetType: String,
        targetId: String?,
        details: Map<String, Any?>,
        actorUserId: UUID?,
        actorEmail: String?
    ) {
        val auth = SecurityContextHolder.getContext().authentication
        val principal = auth?.principal as? AuthUserPrincipal
        val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
        // O Traefik repassa o X-Forwarded-For do cliente: o primeiro IP pode ser forjado, a cadeia e o
        // remoteAddr ficam para conferir.
        val requestDetails = request?.let {
            mapOf("clientIp" to it.clientIp(), "forwardedFor" to it.getHeader("X-Forwarded-For"), "remoteAddr" to it.remoteAddr)
                .filterValues { value -> value != null }
                .filterKeys { key -> key !in details }
        } ?: emptyMap()
        val fullDetails = details + requestDetails

        val entity = AdminAuditLogEntity(
            actorUserId = principal?.userId ?: actorUserId,
            actorEmail = principal?.username ?: actorEmail,
            action = action,
            targetType = targetType,
            targetId = targetId,
            details = objectMapper.writeValueAsString(fullDetails)
        )
        repository.save(entity)
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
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

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun logSqlQuery(sql: String) {
        log("SQL_QUERY", "SQL", null, mapOf("sql" to sql.take(MAX_SQL_LENGTH)))
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun logSsoLogin(userId: UUID?, email: String, authTime: Any, sid: Any?) {
        // No login ainda nao ha principal no SecurityContext: o ator e o proprio usuario que entrou.
        save(
            "AUTH_SSO_LOGIN", "USER", userId?.toString(),
            mapOf("email" to email, "authTime" to authTime, "sid" to sid),
            actorUserId = userId, actorEmail = email
        )
    }
}
