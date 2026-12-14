package com.chico.dbinspector.ai

import com.chico.dbinspector.auth.AdminAuditService
import com.chico.dbinspector.auth.AuthUserPrincipal
import com.chico.dbinspector.config.DbInspectorProperties
import com.chico.dbinspector.service.HanaQueryService
import com.chico.dbinspector.service.SqlExecClient
import com.chico.dbinspector.web.UpstreamContext
import tools.jackson.module.kotlin.jacksonMapperBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Duration
import java.time.Instant
import java.util.UUID

class AiQueryServiceTest {

    private val sqlExecClient = Mockito.mock(SqlExecClient::class.java)
    private val approvals = Mockito.mock(AiApprovalService::class.java)
    private val auditService = Mockito.mock(AdminAuditService::class.java)
    private val hana = Mockito.mock(HanaQueryService::class.java)
    private val properties = DbInspectorProperties().apply {
        ai.queryMaxRows = 2
        ai.queriesPerMinute = 3
    }
    private val guard = AiSqlGuard(sqlExecClient, properties, jacksonMapperBuilder().build())
    private val service = AiQueryService(guard, AiQueryLimiter(properties), approvals, sqlExecClient, auditService, properties, hana)
    private val ctx = UpstreamContext("https://api.example.com/sql/exec/", "Bearer x")
    private val tokenId = UUID.randomUUID()
    private val executed = mutableListOf<String>()

    @BeforeEach
    fun setup() {
        val principal = AuthUserPrincipal(UUID.randomUUID(), "IA: t", "ana@example.com", "", true, listOf("REPORT_RUN"))
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities).apply {
                details = AiTokenAuthenticationDetails(tokenId, "t")
            }
        Mockito.`when`(sqlExecClient.execWithTimeout(anyString(), anyString(), anyString(), anyDuration())).thenAnswer { inv ->
            val query = inv.getArgument<String>(2)
            executed += query
            if (query.contains("pg_proc")) return@thenAnswer mapOf("data" to emptyList<Any>())
            if (query.startsWith("EXPLAIN")) {
                mapOf("data" to listOf(mapOf("QUERY PLAN" to plan(cost = 10.0))))
            } else {
                mapOf(
                    "data" to listOf(mapOf("status" to "E", "n" to 1), mapOf("status" to "A", "n" to 2), mapOf("status" to "C", "n" to 3)),
                    "fields" to listOf(mapOf("name" to "status"), mapOf("name" to "n"))
                )
            }
        }
    }

    @AfterEach
    fun cleanup() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `consulta roda EXPLAIN antes e embrulha com LIMIT para saber se cortou`() {
        val response = service.query(AiQueryRequest("SELECT status, count(*) n FROM agricola.colheita GROUP BY status"), ctx)

        val sent = executed.filterNot { it.contains("pg_proc") }
        assertTrue(sent[0].startsWith("EXPLAIN (VERBOSE, FORMAT JSON) SELECT status"))
        assertTrue(sent[1].endsWith("ai_consulta LIMIT 3"))
        assertEquals(listOf("status", "n"), response.colunas)
        assertEquals(2, response.quantidade)
        assertTrue(response.truncado)
        assertEquals(10.0, response.custoEstimado)
    }

    @Test
    fun `pedido acima do limite e reduzido com aviso`() {
        val response = service.query(AiQueryRequest("SELECT 1 FROM agricola.colheita", limite = 500), ctx)

        assertEquals(2, response.limiteAplicado)
        assertTrue(response.aviso?.contains("solicite liberacao") == true)
    }

    @Test
    fun `liberacao vigente amplia linhas e ignora o custo`() {
        val sql = "SELECT * FROM agricola.colheita"
        Mockito.`when`(approvals.findActive(tokenId, sql)).thenReturn(
            AiQueryApprovalEntity(
                id = UUID.randomUUID(), status = AiApprovalStatus.APPROVED.name, approvedRows = 1_000,
                expiresAt = Instant.now().plusSeconds(600)
            )
        )
        Mockito.`when`(sqlExecClient.execWithTimeout(anyString(), anyString(), Mockito.startsWith("EXPLAIN") ?: "", anyDuration()))
            .thenReturn(mapOf("data" to listOf(mapOf("QUERY PLAN" to plan(cost = properties.ai.maxPlanCost * 10)))))

        val response = service.query(AiQueryRequest(sql, limite = 1_000), ctx)

        assertEquals(1_000, response.limiteAplicado)
        assertFalse(response.liberacaoId.isNullOrBlank())
    }

    @Test
    fun `SQL proibido nao chega ao banco`() {
        assertThrows<AiValidationException> { service.query(AiQueryRequest("SELECT nextval('s')"), ctx) }

        assertTrue(executed.isEmpty())
    }

    @Test
    fun `limite por minuto devolve 429 com dica`() {
        repeat(3) { service.query(AiQueryRequest("SELECT 1 FROM agricola.colheita"), ctx) }

        val ex = assertThrows<AiRuleException> { service.query(AiQueryRequest("SELECT 1 FROM agricola.colheita"), ctx) }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ex.status)
        assertEquals("limite_de_frequencia", ex.regra)
    }

    @Test
    fun `consulta no SAP pede uma linha a mais, corta no limite e nao tem custo`() {
        Mockito.`when`(hana.execLimited("SELECT \"DocNum\" FROM OIGE", 3, 60)).thenReturn(
            HanaQueryService.QueryResult(listOf("DocNum"), listOf(mapOf("DocNum" to 1), mapOf("DocNum" to 2), mapOf("DocNum" to 3)))
        )

        val response = service.querySap(AiQueryRequest("SELECT \"DocNum\" FROM OIGE;"))

        assertEquals(listOf("DocNum"), response.colunas)
        assertEquals(2, response.quantidade)
        assertTrue(response.truncado)
        assertEquals(null, response.custoEstimado)
        assertTrue(executed.isEmpty())
    }

    @Test
    fun `consulta no SAP so com token de IA`() {
        val principal = AuthUserPrincipal(UUID.randomUUID(), "Ana", "ana@example.com", "", true, listOf("REPORT_RUN"))
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)

        val ex = assertThrows<AiRuleException> { service.querySap(AiQueryRequest("SELECT 1 FROM DUMMY")) }

        assertEquals(HttpStatus.FORBIDDEN, ex.status)
        assertEquals("so_token_ia", ex.regra)
        Mockito.verifyNoInteractions(hana)
    }

    @Test
    fun `consulta no SAP recusada tambem vai para a auditoria`() {
        Mockito.`when`(hana.execLimited(Mockito.anyString(), Mockito.anyInt(), Mockito.anyInt()))
            .thenThrow(IllegalArgumentException("SQL do SAP nao pode ler senha"))

        assertThrows<IllegalArgumentException> { service.querySap(AiQueryRequest("SELECT \"PASSWORD\" FROM OUSR")) }

        Mockito.verify(auditService).log(
            Mockito.eq("AI_QUERY_SAP") ?: "", Mockito.eq("AI_TOKEN") ?: "", Mockito.anyString(),
            Mockito.argThat<Map<String, Any?>> { it?.get("resultado") == "recusada" && it?.get("sql") == "SELECT \"PASSWORD\" FROM OUSR" } ?: emptyMap()
        )
    }

    @Test
    fun `SQL do SAP acima de 4000 caracteres e recusado antes do banco`() {
        val sql = "SELECT '" + "x".repeat(4_000) + "' AS p FROM DUMMY"

        val ex = assertThrows<AiRuleException> { service.querySap(AiQueryRequest(sql)) }

        assertEquals("sql_grande", ex.regra)
        Mockito.verifyNoInteractions(hana)
    }

    private fun explainReturns(queryPlan: Any?, rows: List<Any?> = listOf(mapOf("QUERY PLAN" to queryPlan))) {
        Mockito.`when`(sqlExecClient.execWithTimeout(anyString(), anyString(), Mockito.startsWith("EXPLAIN") ?: "", anyDuration()))
            .thenAnswer { inv ->
                executed += inv.getArgument<String>(2)
                mapOf("data" to rows)
            }
    }

    private fun assertBlockedBeforeExecution(sql: String = "SELECT status FROM agricola.colheita") {
        val fresh = AiQueryService(guard, AiQueryLimiter(properties), approvals, sqlExecClient, auditService, properties, hana)
        val ex = assertThrows<AiValidationException> { fresh.query(AiQueryRequest(sql), ctx) }
        assertEquals("plano_invalido", ex.problems.first().regra)
        assertTrue(executed.none { it.contains("ai_consulta") }, "a consulta nao pode executar sem plano valido")
    }

    @Test
    fun `plano com conteudo apos o JSON bloqueia antes de executar`() {
        explainReturns("""[{"Plan":{"Node Type":"Seq Scan","Total Cost":1.0,"Schema":"agricola","Relation Name":"colheita"}}] lixo""")
        assertBlockedBeforeExecution()
    }

    @Test
    fun `plano malformado, vazio ou sem Plan bloqueia antes de executar`() {
        val plan = """"Node Type":"Seq Scan","Schema":"agricola","Relation Name":"colheita""""
        val incomplete = listOf(
            """[{"Plan":{}}]""",
            """[{"Plan":{$plan}}]""",
            """[{"Plan":{"Node Type":"Seq Scan","Total Cost":"abc"}}]""",
            """[{"Plan":{"Node Type":"Limit","Total Cost":1.0,"Plans":[{"Node Type":"Seq Scan"}]}}]""",
            """[{"Plan":{"Node Type":"Limit","Total Cost":1.0,"Plans":["x"]}}]""",
            """[{"Plan":{"Node Type":"Limit","Total Cost":1.0,"Plans":null}}]""",
            """[{"Plan":{"Node Type":"Limit","Total Cost":1.0,"Plans":{}}}]"""
        )
        for (bad in listOf<Any?>("nao e json", "{}", "[]", "[{\"x\":1}]", null) + incomplete) {
            executed.clear()
            explainReturns(bad)
            assertBlockedBeforeExecution()
        }
        executed.clear()
        explainReturns(null, rows = emptyList())
        assertBlockedBeforeExecution()
    }

    @Test
    fun `plano valido como texto JSON ou como lista continua passando`() {
        explainReturns("""[{"Plan":{"Node Type":"Seq Scan","Total Cost":1.0,"Schema":"agricola","Relation Name":"colheita"}}]""")
        service.query(AiQueryRequest("SELECT status FROM agricola.colheita"), ctx)
        assertTrue(executed.any { it.contains("ai_consulta") })
    }

    private fun plan(cost: Double) = listOf(
        mapOf("Plan" to mapOf("Node Type" to "Seq Scan", "Total Cost" to cost, "Schema" to "agricola", "Relation Name" to "colheita"))
    )

    private fun anyString(): String {
        Mockito.anyString()
        return ""
    }

    private fun anyDuration(): Duration {
        Mockito.any(Duration::class.java)
        return Duration.ZERO
    }
}
