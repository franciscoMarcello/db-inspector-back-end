package com.chico.dbinspector.auth

import com.chico.dbinspector.config.DbInspectorProperties
import tools.jackson.databind.ObjectMapper
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * Valida o access token do Keycloak: so RS256, assinatura pelas chaves publicas do realm (JWKS em
 * memoria), issuer do realm e azp do client de login. Sem o azp, um token de outro sistema do mesmo
 * realm seria aceito aqui.
 */
@Service
class KeycloakJwtService(
    private val properties: DbInspectorProperties,
    @Qualifier("keycloakRestClient") private val http: RestClient,
    private val objectMapper: ObjectMapper,
    private val clock: Clock = Clock.systemUTC()
) {
    private val log = LoggerFactory.getLogger(KeycloakJwtService::class.java)

    /** Um decoder por kid, ja com a chave publica, o issuer e a tolerancia de relogio. */
    @Volatile
    private var keys: Map<String, JwtDecoder> = emptyMap()

    @Volatile
    private var keysLoadedAt: Instant = Instant.EPOCH

    init {
        val keycloak = properties.keycloak
        if (keycloak.enabled) {
            require(keycloak.url.isNotBlank() && keycloak.realm.isNotBlank() && keycloak.clientId.isNotBlank()) {
                "dbinspector.keycloak.url, realm e client-id sao obrigatorios com dbinspector.keycloak.enabled=true"
            }
        }
    }

    /** Token do Keycloak e RS256; o token local, aceito durante a transicao, e HS256. */
    fun isKeycloakToken(token: String): Boolean =
        runCatching { readHeader(token).alg == "RS256" }.getOrDefault(false)

    fun validate(token: String): Map<String, Any> {
        val keycloak = properties.keycloak
        check(keycloak.enabled) { "Login pelo Keycloak desligado" }
        val header = readHeader(token)
        require(header.alg == "RS256") { "Algoritmo JWT '${header.alg}' nao permitido" }
        val claims = findKey(header.kid).decode(token).claims
        require(claims["azp"]?.toString() == keycloak.clientId) { "Token emitido para outro client" }
        // ID token e refresh token do mesmo client tem typ ID/Refresh: so o access token autoriza a API.
        require(claims["typ"]?.toString() == "Bearer") { "Token do Keycloak nao e de acesso" }
        return claims
    }

    private fun readHeader(token: String): JwtHeader {
        val parts = token.split('.')
        require(parts.size == 3) { "JWT malformado" }
        val node = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[0]))
        return JwtHeader(
            alg = node["alg"]?.asText() ?: throw IllegalArgumentException("JWT sem alg"),
            kid = node["kid"]?.asText() ?: throw IllegalArgumentException("JWT sem kid")
        )
    }

    private fun findKey(kid: String): JwtDecoder {
        keys[kid]?.let { return it }
        reloadKeysIfDue(kid)
        return keys[kid] ?: throw IllegalArgumentException("Chave '$kid' nao encontrada no JWKS")
    }

    /**
     * kid desconhecido e o sinal de rotacao de chave. O intervalo minimo impede que tokens com kid inventado
     * virem uma requisicao ao Keycloak cada um; conferido dentro do bloco, as requisicoes que esperavam na
     * fila aproveitam a carga da primeira.
     */
    @Synchronized
    private fun reloadKeysIfDue(kid: String) {
        if (keys.containsKey(kid)) return
        if (keys.isNotEmpty() && Duration.between(keysLoadedAt, Instant.now(clock)) < MIN_RELOAD_INTERVAL) return
        reloadKeys()
    }

    private fun reloadKeys() {
        val body = http.get().uri(properties.keycloak.jwksUri()).retrieve().body(String::class.java)
            ?: throw IllegalStateException("JWKS vazio")
        // O realm publica tambem a chave de criptografia (use=enc, RSA-OAEP): so as de assinatura servem aqui.
        val loaded = JWKSet.parse(body).keys
            .filter { jwk -> jwk.keyUse == null || jwk.keyUse == KeyUse.SIGNATURE }
            .filterIsInstance<RSAKey>()
            .associate { jwk -> jwk.keyID to decoderFor(jwk.toRSAPublicKey()) }
        require(loaded.isNotEmpty()) { "JWKS sem chave publica" }
        keys = loaded
        keysLoadedAt = Instant.now(clock)
        log.info("JWKS do Keycloak carregado: {} chave(s)", loaded.size)
    }

    private fun decoderFor(key: RSAPublicKey): JwtDecoder =
        NimbusJwtDecoder.withPublicKey(key).signatureAlgorithm(SignatureAlgorithm.RS256).build().apply {
            setJwtValidator(
                DelegatingOAuth2TokenValidator(
                    JwtIssuerValidator(properties.keycloak.issuer()),
                    JwtTimestampValidator(Duration.ofSeconds(CLOCK_SKEW_SECONDS)).apply { setClock(clock) }
                )
            )
        }

    private data class JwtHeader(val alg: String, val kid: String)

    private companion object {
        const val CLOCK_SKEW_SECONDS = 30L
        val MIN_RELOAD_INTERVAL: Duration = Duration.ofSeconds(30)
    }
}
