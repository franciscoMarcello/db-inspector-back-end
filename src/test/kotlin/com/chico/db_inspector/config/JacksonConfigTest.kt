package com.chico.dbinspector.config

import com.chico.dbinspector.auth.AdminSetUserActiveRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.LocalDate

class JacksonConfigTest {

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration::class.java))
        .withUserConfiguration(JacksonConfig::class.java)

    @Test
    fun `active null no PATCH continua virando false como no Boot 3`() {
        runner.run { ctx ->
            val request = ctx.getBean(JsonMapper::class.java).readValue<AdminSetUserActiveRequest>("""{"active":null}""")
            assertFalse(request.active)
        }
    }

    @Test
    fun `padroes do mapper autoconfigurado que o contrato da API usa`() {
        runner.run { ctx ->
            val mapper = ctx.getBean(JsonMapper::class.java)
            assertEquals("\"2026-01-02\"", mapper.writeValueAsString(LocalDate.of(2026, 1, 2)))
            val ignored = mapper.readValue<AdminSetUserActiveRequest>("""{"active":true,"extra":1}""")
            assertEquals(true, ignored.active)
        }
    }
}
