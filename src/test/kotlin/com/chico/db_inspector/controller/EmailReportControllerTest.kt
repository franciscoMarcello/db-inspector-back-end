package com.chico.dbinspector.controller

import com.chico.dbinspector.email.EmailReportRequest
import com.chico.dbinspector.email.EmailReportScheduler
import com.chico.dbinspector.email.EmailReportService
import com.chico.dbinspector.email.ScheduledReportResult
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.http.HttpStatus
import java.util.UUID

class EmailReportControllerTest {
    private val scheduler = Mockito.mock(EmailReportScheduler::class.java)
    private val mapper = jacksonObjectMapper()
    private val mockMvc = MockMvcBuilders
        .standaloneSetup(EmailReportController(scheduler, Mockito.mock(EmailReportService::class.java)))
        .setMessageConverters(MappingJackson2HttpMessageConverter(mapper))
        .setCustomArgumentResolvers(FixedUpstreamContextResolver(CTX))
        .setControllerAdvice(com.chico.dbinspector.web.ApiExceptionHandler())
        .build()

    @Test
    fun `send agenda fonte REPORT sem SQL e frequencia diaria sem days`() {
        val reportId = UUID.randomUUID()
        val body = EmailReportRequest(
            to = "a@gruporovema.com.br", time = "08:00", frequency = "DAILY", source = "REPORT",
            reportId = reportId, reportParams = mapOf("ini" to "@ontem")
        )
        Mockito.`when`(scheduler.schedule(body, "")).thenReturn(ScheduledReportResult("id1", "0 0 8 * * ?", null))

        mockMvc.perform(post("/api/db/email/send").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("scheduled"))
            .andExpect(jsonPath("$.scheduleId").value("id1"))
    }

    @Test
    fun `send agenda mensal sem days`() {
        val body = EmailReportRequest(sql = "select 1", to = "a@gruporovema.com.br", time = "08:00", frequency = "MONTHLY", monthDay = 3)
        Mockito.`when`(scheduler.schedule(body, "select 1")).thenReturn(ScheduledReportResult("id2", "0 0 8 3 * ?", null))
        mockMvc.perform(post("/api/db/email/send").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.cron").value("0 0 8 3 * ?"))
    }

    @Test
    fun `envio imediato com fonte REPORT e recusado com 400`() {
        val body = EmailReportRequest(to = "a@gruporovema.com.br", source = "REPORT", reportId = UUID.randomUUID())
        mockMvc.perform(post("/api/db/email/send").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))
            .andExpect(status().`is`(HttpStatus.BAD_REQUEST.value()))
    }

    private class FixedUpstreamContextResolver(private val ctx: com.chico.dbinspector.web.UpstreamContext) :
        org.springframework.web.method.support.HandlerMethodArgumentResolver {
        override fun supportsParameter(parameter: org.springframework.core.MethodParameter): Boolean =
            parameter.parameterType == com.chico.dbinspector.web.UpstreamContext::class.java

        override fun resolveArgument(
            parameter: org.springframework.core.MethodParameter,
            mavContainer: org.springframework.web.method.support.ModelAndViewContainer?,
            webRequest: org.springframework.web.context.request.NativeWebRequest,
            binderFactory: org.springframework.web.bind.support.WebDataBinderFactory?
        ): Any = ctx
    }

    companion object {
        private val CTX = com.chico.dbinspector.web.UpstreamContext("https://api.example.com/sql/exec/", "Bearer token")
    }
}
