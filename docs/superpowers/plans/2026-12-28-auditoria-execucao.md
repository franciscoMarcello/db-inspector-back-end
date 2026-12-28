# Auditoria de execucao Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Gravar em `admin_audit_logs` cada consulta de relatorio (tela, comparacao, previa da IA) e de SQL pela API, com quem, IP, o SQL final e os parametros.

**Architecture:** `AdminAuditService` ganha o IP da requisicao e dois metodos que montam os details (`logReportRun`, `logSqlQuery`). `ReportService` grava em `runPage` e `compareEntity`; `AiReportService` em `preview`; `SqlMetadataController` em `/query` e `/query/all`. Grava depois que a consulta roda.

**Tech Stack:** Kotlin 2.4, Spring Boot 4, JUnit 5 + Mockito, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-28-auditoria-execucao-design.md`

## Global Constraints

- So consulta e parametros: sem linhas, tempo ou status.
- SQL gravado cortado em 4.000 caracteres (`take(4_000)`).
- Paginado (`/run`, `/versions/{n}/run`, `/query`) so grava na pagina 0.
- Nao gravam: `runAll`, `generatePdf`, `generateVersionPdf`, `AiReportService.pdf`, `runScheduled`.
- Regras do `CLAUDE.md` do repo: sem `!!`, constructor injection, sem emojis, sem pacote novo.

## Review Focus

- Sem requisicao HTTP no thread (job Quartz, teste): `log` nao quebra e nao grava `clientIp`. Teste na Task 1.
- `X-Forwarded-For` com varios IPs: grava o primeiro. Teste na Task 1.
- Consulta que falha nao grava (decisao do spec); o erro chega a quem chamou como antes. Teste na Task 2.
- Parametro nulo no map entra no JSON como `null` (Jackson); sem teste novo.
- `SELECT` enorme: corte em 4.000. Teste na Task 1.

---

### Task 1: IP e metodos de auditoria no `AdminAuditService`

**Files:**
- Modify: `src/main/kotlin/com/chico/db_inspector/auth/AdminAuditService.kt`
- Modify: `src/main/kotlin/com/chico/db_inspector/auth/AuthController.kt:20-22`
- Test: `src/test/kotlin/com/chico/db_inspector/auth/AdminAuditServiceTest.kt` (novo)

**Interfaces:**
- Produces:
  - `fun HttpServletRequest.clientIp(): String` (top-level, mesmo arquivo): primeiro item de `X-Forwarded-For`, senao `remoteAddr`.
  - `log(...)` com a mesma assinatura; acrescenta `"clientIp"` quando ha `ServletRequestAttributes` no `RequestContextHolder` e `details` nao tem a chave.
  - `fun logReportRun(reportId: UUID?, relatorio: String, versao: Int?, modo: String, sql: String, params: Map<String, Any?>, token: String? = null)` -> `log("REPORT_RUN", "REPORT", reportId?.toString(), ...)` com `relatorio, versao, modo, sql, params` e `token` so quando nao nulo.
  - `fun logSqlQuery(sql: String)` -> `log("SQL_QUERY", "SQL", null, mapOf("sql" to ...))`.

- [ ] **Step 1: Write the failing tests** (repository mockado, `ArgumentCaptor<AdminAuditLogEntity>`, `ObjectMapper` real; limpar `SecurityContextHolder` e `RequestContextHolder` em `@AfterEach`)

```kotlin
@Test fun `log grava o primeiro IP do X-Forwarded-For`()  // "10.0.0.9, 172.18.0.2" -> details["clientIp"] == "10.0.0.9"
@Test fun `log sem requisicao nao grava clientIp`()         // resetRequestAttributes() -> !containsKey("clientIp")
@Test fun `logReportRun grava sql e params`()               // action "REPORT_RUN", targetType "REPORT", details["params"] == mapOf("safra" to "2026"), sem chave "token"
@Test fun `logReportRun corta sql em 4000`()                // sql de 5_000 chars -> length 4_000
@Test fun `logSqlQuery grava SQL_QUERY`()                   // action "SQL_QUERY", targetType "SQL", targetId null, details["sql"] == "select 1"
```

- [ ] **Step 2: Run** `./gradlew test --tests '*AdminAuditServiceTest'` — Expected: FAIL (metodos inexistentes)
- [ ] **Step 3: Implement** os itens de Produces; `AuthController` passa a usar `servletRequest.clientIp()`.
- [ ] **Step 4: Run** `./gradlew test --tests '*AdminAuditServiceTest' --tests '*Auth*'` — Expected: PASS
- [ ] **Step 5: Commit** `feat(auditoria): ip da requisicao e eventos de consulta no AdminAuditService`

---

### Task 2: Gravar consultas do `ReportService` e da previa da IA

**Files:**
- Modify: `src/main/kotlin/com/chico/db_inspector/report/ReportService.kt` (construtor; `run`/`runVersion` -> `runPage` l.271; `compare`/`compareVersion` -> `compareEntity` l.356)
- Modify: `src/main/kotlin/com/chico/db_inspector/ai/AiReportService.kt` (`preview` l.119-139)
- Modify (so o mock novo no construtor): `report/ReportServiceQueryTemplateTest`, `report/ReportServiceScheduleTest`, `report/ReportServiceColumnsTest`, `report/ReportServiceCompareVersionTest`, `email/EmailScheduleMethodSecurityTest`, `email/EmailReportSchedulerTest`, `email/EmailReportJobTest`, `email/EmailReportServiceTest`
- Test: `src/test/kotlin/com/chico/db_inspector/report/ReportServiceAuditTest.kt` (novo), `src/test/kotlin/com/chico/db_inspector/ai/AiReportServiceTest.kt`

**Interfaces:**
- Consumes: `AdminAuditService.logReportRun` (Task 1).
- `ReportService` ganha `auditService: AdminAuditService` no construtor, antes de `clock`.
- `runPage(entity, ctx, request, versao: Int?)`: depois de `executeReportPage`, se `page == 0`, `logReportRun(entity.id, entity.name, versao, "tela", execution.query, request.params)`. `run` passa `null`, `runVersion` passa `versionNumber`.
- `compareEntity(entity, ctx, request, versao: Int?)`: depois de `execution1`, `logReportRun(..., "comparacao", execution1.query, request.params)`.
- `AiReportService.preview`: depois do `execute(...)`, `logReportRun(reportId, report.name, versionNumber, "previa_ia", rendered, request.parametros, token?.tokenName)`.

- [ ] **Step 1: Write the failing tests** (montagem de `ReportServiceColumnsTest`, `executionService` mockado; no AI, a montagem existente)

```kotlin
@Test fun `run da pagina 0 grava SQL final e params`()  // verify(auditService).logReportRun(eq(id), eq(nome), isNull(), eq("tela"), eq("SELECT final"), eq(params), isNull())
@Test fun `run da pagina 1 nao grava`()                  // verifyNoInteractions(auditService)
@Test fun `runVersion grava a versao`()                  // versao == 3
@Test fun `consulta que falha nao grava`()               // executionService lanca -> assertThrows; verifyNoInteractions(auditService)
@Test fun `runAll nao grava`()                           // verifyNoInteractions(auditService)
// AiReportServiceTest
@Test fun `preview grava REPORT_RUN com token`()         // modo "previa_ia", sql == rendered, token == nome do token
```

- [ ] **Step 2: Run** `./gradlew test --tests '*ReportServiceAuditTest' --tests '*AiReportServiceTest'` — Expected: FAIL
- [ ] **Step 3: Implement** conforme Interfaces; acrescentar `auditService = Mockito.mock(AdminAuditService::class.java)` nos 8 testes listados.
- [ ] **Step 4: Run** `./gradlew test` — Expected: PASS (suite inteira, por causa dos testes tocados)
- [ ] **Step 5: Commit** `feat(auditoria): registra consulta de relatorio e previa da IA (REPORT_RUN)`

---

### Task 3: Gravar SQL pela API

**Files:**
- Modify: `src/main/kotlin/com/chico/db_inspector/controller/SqlMetadataController.kt` (construtor l.16; `runQuery` l.142-167; `runQueryAll` l.169-176)
- Test: `src/test/kotlin/com/chico/db_inspector/controller/SqlMetadataControllerTest.kt`

**Interfaces:**
- Consumes: `AdminAuditService.logSqlQuery` (Task 1).
- Construtor: `SqlMetadataController(private val sql: SqlExecClient, private val auditService: AdminAuditService)`.
- Depois de `sql.exec`, `logSqlQuery(q)` com o SQL como enviado (nao o paginado); em `/query` so quando `page == 0`.

- [ ] **Step 1: Write the failing tests** (MockMvc standalone existente)

```kotlin
@Test fun `query da pagina 0 grava SQL enviado`()  // POST /api/db/query {"query":"select 1"} -> verify(auditService).logSqlQuery("select 1")
@Test fun `query da pagina 1 nao grava`()           // {"query":"select 1","page":1} -> verifyNoInteractions(auditService)
@Test fun `query all grava`()                       // POST /api/db/query/all -> logSqlQuery("select 1")
```

- [ ] **Step 2: Run** `./gradlew test --tests '*SqlMetadataControllerTest'` — Expected: FAIL
- [ ] **Step 3: Implement** conforme Interfaces.
- [ ] **Step 4: Run** `./gradlew test` — Expected: PASS
- [ ] **Step 5: Commit** `feat(auditoria): registra SQL executado pela API (SQL_QUERY)`

---

### Task 4: Registrar login via SSO (`AUTH_SSO_LOGIN`)

Decisao de 28/12, depois do spec: registrar cada login via Keycloak, uma vez por autenticacao.

**Files:**
- Modify: `src/main/kotlin/com/chico/db_inspector/auth/KeycloakUserService.kt` (`principalFor`)
- Test: `src/test/kotlin/com/chico/db_inspector/auth/KeycloakUserServiceTest.kt`

**Interfaces:**
- Consumes: `AdminAuditService.log` (com IP da Task 1).
- Chave do login: `"$keycloakId|${claims["auth_time"]}"`. O client `agroreports` recebe `auth_time` pelo escopo `basic` (conferido no banco do Keycloak); ele nao muda ao renovar o token e muda a cada login. Sem `auth_time` no token, nao grava.
- Chaves ja vistas em memoria (`ConcurrentHashMap.newKeySet<String>()`); grava so quando `add` retorna `true`. Comentario `shortcut:`: reinicio do backend grava de novo quem esta logado; trocar por consulta ao banco se incomodar.
- Grava depois das checagens de usuario ativo, com o mesmo `user` resolvido: `log("AUTH_SSO_LOGIN", "USER", user.id?.toString(), mapOf("email" to user.email, "authTime" to authTime, "sid" to claims["sid"]))`. `actor` vem do `SecurityContext`, que ainda nao esta preenchido nesse ponto, por isso o e-mail vai no details, como no `AUTH_LOGIN_SUCCESS`.

- [ ] **Step 1: Write the failing tests** (montagem existente do `KeycloakUserServiceTest`)

```kotlin
@Test fun `primeiro token da autenticacao grava AUTH_SSO_LOGIN`()  // verify(auditService).log(eq("AUTH_SSO_LOGIN"), eq("USER"), eq(userId.toString()), argThat { it["authTime"] == 1767000000L })
@Test fun `mesmo auth_time nao grava de novo`()                   // dois principalFor com o mesmo claims -> times(1)
@Test fun `novo auth_time grava outro login`()                     // times(2)
@Test fun `token sem auth_time nao grava`()                        // never()
@Test fun `usuario desativado nao grava login`()                   // assertThrows<KeycloakLoginRejectedException>; never()
```

- [ ] **Step 2: Run** `./gradlew test --tests '*KeycloakUserServiceTest'` — Expected: FAIL
- [ ] **Step 3: Implement** conforme Interfaces.
- [ ] **Step 4: Run** `./gradlew test` — Expected: PASS
- [ ] **Step 5: Commit** `feat(auditoria): registra login via SSO (AUTH_SSO_LOGIN)`
