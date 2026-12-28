package com.chico.dbinspector.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

class JwtServiceTest {
    private val user = AppUserEntity(id = UUID.randomUUID(), name = "Ana", email = "ana@rovema.com.br", active = true)
    // "#" nao e Base64: o segredo vale pelos bytes UTF-8, como num valor de ambiente comum.
    private fun secret(size: Int, char: Char = '#') = char.toString().repeat(size)
    private val secret = secret(32)

    @Test
    fun `token emitido volta com subject e uid`() {
        val service = JwtService(secret, 15, 7)

        val claims = service.parseAccessToken(service.generateAccessToken(user).first)

        assertEquals("ana@rovema.com.br", claims.subject)
        assertEquals(user.id.toString(), claims.getClaimAsString("uid"))
    }

    @Test
    fun `token de outra chave e recusado`() {
        val token = JwtService(secret, 15, 7).generateAccessToken(user).first

        assertThrows(Exception::class.java) { JwtService(secret(32, '%'), 15, 7).parseAccessToken(token) }
    }

    @Test
    fun `token expirado e recusado`() {
        val service = JwtService(secret, -1, 7)

        assertThrows(Exception::class.java) { service.parseAccessToken(service.generateAccessToken(user).first) }
    }

    // A jjwt escolhia o algoritmo pelo tamanho da chave: manter isso deixa validos os tokens emitidos antes do deploy.
    @Test
    fun `algoritmo segue o tamanho da chave`() {
        mapOf(32 to "HS256", 48 to "HS384", 64 to "HS512").forEach { (size, alg) ->
            val token = JwtService(secret(size), 15, 7).generateAccessToken(user).first
            val header = String(Base64.getUrlDecoder().decode(token.substringBefore('.')))
            assertEquals(true, header.contains("\"alg\":\"$alg\""), "$size bytes: $header")
        }
    }
}
