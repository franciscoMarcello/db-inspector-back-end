# Troca da jjwt Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Remover a jjwt e validar/emitir JWT com `spring-security-oauth2-jose` sem mudar o comportamento.

**Architecture:** Refatoracao com rede de testes: primeiro os testes passam a gerar tokens com a Nimbus e ganham um teste de caracterizacao do `JwtService`, verdes ainda com a jjwt; depois a implementacao troca e os mesmos testes continuam verdes.

**Tech Stack:** Kotlin 2.4, Spring Boot 4.0.10, Spring Security 7.0.9, Nimbus JOSE+JWT 10.4, JUnit 5 + Mockito.

**Spec:** `docs/superpowers/specs/2026-12-28-jwt-spring-security-design.md`

## Global Constraints

- Regras do Keycloak inalteradas: so RS256, issuer do realm, `azp == clientId`, `typ == "Bearer"`, tolerancia 30 s, recarga de JWKS no maximo a cada 30 s, so chaves `use=sig` (ou sem `use`).
- Token local: algoritmo pelo tamanho da chave (>= 64 bytes HS512, >= 48 HS384, senao HS256), claims `sub` (e-mail), `uid`, `iat`, `exp`, sem tolerancia de relogio.
- Mensagens de erro do `validate` iguais (`"outro client"`, `"nao e de acesso"`, `"nao permitido"`, `"nao encontrada no JWKS"`), lancadas como `IllegalArgumentException`.
- Filtro e `SecurityConfig` sem mudanca de comportamento.

## Review Focus

- Token assinado pela jjwt antes do deploy (mesma chave) continua valido: coberto pelo teste de algoritmo por tamanho de chave na Task 1.
- JWE (5 partes) chegando no filtro: `readHeader` recusa antes de qualquer parse (`parts.size == 3`); sem teste novo.
- `auth_time`/`email_verified` mantem o tipo lido do JSON (Long/Boolean) no `Map`: coberto pelos testes do `KeycloakUserServiceTest`.
- Chave de criptografia do realm (`use=enc`) nao valida assinatura: teste existente.
- Excecao da Nimbus (`JwtException`) no lugar da da jjwt: o filtro captura `Exception`; sem mudanca.

---

### Task 1: Rede de testes independente da jjwt

**Files:**
- Modify: `build.gradle.kts` (acrescenta `implementation("org.springframework.security:spring-security-oauth2-jose")`)
- Modify: `src/test/kotlin/com/chico/db_inspector/auth/KeycloakJwtServiceTest.kt` (`token()` e o HS256 forjado gerados com `SignedJWT` + `RSASSASigner`/`MACSigner`; asserts iguais)
- Create: `src/test/kotlin/com/chico/db_inspector/auth/JwtServiceTest.kt`

- [ ] **Step 1: Write the tests**

```kotlin
@Test fun `token emitido volta com subject e uid`()            // parseAccessToken(generate(user)).subject == email; claim "uid" == id
@Test fun `token de outra chave e recusado`()                  // assertThrows<Exception>
@Test fun `token expirado e recusado`()                        // accessTtlMinutes = -1
@Test fun `algoritmo segue o tamanho da chave`()               // segredo de 32/48/64 bytes -> header alg HS256/HS384/HS512
```

- [ ] **Step 2: Run** `./gradlew test --tests '*JwtServiceTest' --tests '*KeycloakJwtServiceTest'` — Expected: PASS ainda com a jjwt (caracterizacao)
- [ ] **Step 3: Commit** `test(auth): testes de JWT independentes da jjwt`

---

### Task 2: Trocar a implementacao e remover a jjwt

**Files:**
- Modify: `src/main/kotlin/com/chico/db_inspector/auth/KeycloakJwtService.kt`, `auth/JwtService.kt`, `auth/KeycloakUserService.kt`, `security/JwtAuthenticationFilter.kt`
- Modify: `src/test/kotlin/com/chico/db_inspector/auth/KeycloakUserServiceTest.kt`, `security/JwtAuthenticationFilterTest.kt`, `auth/KeycloakJwtServiceTest.kt` (claims como `Map`; `claims["sub"]`)
- Modify: `build.gradle.kts` (remove jjwt), `.github/workflows/dependency-review.yml` (remove `allow-ghsas` e o comentario)

**Interfaces:**
- `KeycloakJwtService.validate(token: String): Map<String, Any>`
- `JwtService.parseAccessToken(token: String): Jwt` (`org.springframework.security.oauth2.jwt.Jwt`)
- `KeycloakUserService.principalFor(claims: Map<String, Any>): AuthUserPrincipal`

- [ ] **Step 1: Ajustar os testes ao novo tipo** (claims viram `Map`); Run `./gradlew compileTestKotlin` — Expected: FAIL (assinaturas antigas)
- [ ] **Step 2: Implement** conforme spec; decoder por `kid` guardado junto da chave
- [ ] **Step 3: Run** `./gradlew test` — Expected: PASS, exceto as 4 falhas pre-existentes sem Postgres (`AuthConfigEndpointTest`, `DbInspectorApplicationTests`)
- [ ] **Step 4: Run** `grep -rn "io.jsonwebtoken" src build.gradle.kts` — Expected: nada
- [ ] **Step 5: Commit** `refactor(auth): troca jjwt pelo JWT do Spring Security`
