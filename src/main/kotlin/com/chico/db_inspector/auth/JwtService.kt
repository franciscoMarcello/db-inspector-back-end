package com.chico.dbinspector.auth

import org.springframework.beans.factory.annotation.Value
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@Service
class JwtService(
    @Value("\${dbinspector.auth.jwt.secret}") jwtSecret: String,
    @Value("\${dbinspector.auth.jwt.access-ttl-minutes:15}")
    private val accessTtlMinutes: Long,
    @Value("\${dbinspector.auth.refresh-ttl-days:7}")
    private val refreshTtlDays: Long
) {
    private val secretKey: SecretKey = toSecretKey(jwtSecret)
    private val algorithm = macAlgorithmFor(secretKey.encoded.size)
    private val encoder = NimbusJwtEncoder.withSecretKey(secretKey).algorithm(algorithm).build()
    private val decoder = NimbusJwtDecoder.withSecretKey(secretKey).macAlgorithm(algorithm).build().apply {
        setJwtValidator(JwtTimestampValidator(Duration.ZERO))
    }
    private val secureRandom = SecureRandom()

    fun generateAccessToken(user: AppUserEntity): Pair<String, Instant> {
        val userId = user.id ?: error("user id ausente")
        val now = Instant.now()
        val expiresAt = now.plusSeconds(accessTtlMinutes * 60)

        val claims = JwtClaimsSet.builder()
            .subject(user.email)
            .claim("uid", userId.toString())
            .issuedAt(now)
            .expiresAt(expiresAt)
            .build()
        val token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(algorithm).build(), claims)).tokenValue

        return token to expiresAt
    }

    fun parseAccessToken(token: String): Jwt = decoder.decode(token)

    fun generateRefreshToken(): RefreshTokenPayload {
        val raw = randomToken()
        val expiresAt = Instant.now().plusSeconds(refreshTtlDays * 24 * 60 * 60)
        return RefreshTokenPayload(
            rawToken = raw,
            tokenHash = sha256Hex(raw),
            expiresAt = expiresAt
        )
    }

    fun hashRefreshToken(rawToken: String): String = sha256Hex(rawToken)

    private fun randomToken(): String {
        val bytes = ByteArray(48)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun toSecretKey(rawSecret: String): SecretKey {
        val normalized = rawSecret.trim()
        require(normalized.isNotBlank()) { "dbinspector.auth.jwt.secret nao pode ser vazio" }

        val bytes = runCatching { Base64.getDecoder().decode(normalized) }
            .getOrElse { normalized.toByteArray(Charsets.UTF_8) }

        require(bytes.size >= 32) { "JWT secret precisa de pelo menos 32 bytes" }
        return SecretKeySpec(bytes, macAlgorithmFor(bytes.size).jcaName())
    }

    /** Como a jjwt escolhia: assim os tokens emitidos antes da troca continuam validos. */
    private fun macAlgorithmFor(keyBytes: Int): MacAlgorithm = when {
        keyBytes >= 64 -> MacAlgorithm.HS512
        keyBytes >= 48 -> MacAlgorithm.HS384
        else -> MacAlgorithm.HS256
    }

    private fun MacAlgorithm.jcaName() = when (this) {
        MacAlgorithm.HS512 -> "HmacSHA512"
        MacAlgorithm.HS384 -> "HmacSHA384"
        else -> "HmacSHA256"
    }
}

data class RefreshTokenPayload(
    val rawToken: String,
    val tokenHash: String,
    val expiresAt: Instant
)

data class AuthUserPrincipal(
    val userId: UUID,
    val name: String,
    private val email: String,
    private val passwordHash: String,
    private val active: Boolean,
    private val authoritiesList: Collection<String>
) : org.springframework.security.core.userdetails.UserDetails {
    override fun getAuthorities(): MutableCollection<out org.springframework.security.core.GrantedAuthority> =
        authoritiesList
            .map { org.springframework.security.core.authority.SimpleGrantedAuthority(it) }
            .toMutableList()

    override fun getPassword(): String = passwordHash
    override fun getUsername(): String = email
    override fun isAccountNonExpired(): Boolean = true
    override fun isAccountNonLocked(): Boolean = true
    override fun isCredentialsNonExpired(): Boolean = true
    override fun isEnabled(): Boolean = active
}
