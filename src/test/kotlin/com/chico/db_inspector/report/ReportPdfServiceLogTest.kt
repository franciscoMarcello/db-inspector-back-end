package com.chico.dbinspector.report

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/** O PDF roda no fluxo agendado: o log nao pode trazer valor de dado nem mensagem interna do Jasper. */
class ReportPdfServiceLogTest {
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(ReportPdfService::class.java) as Logger
    private val service = ReportPdfService()
    private val id = UUID.randomUUID()

    @BeforeEach
    fun attach() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
    }

    private fun jrxml(field: String, expression: String) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <jasperReport name="t" language="java" pageWidth="595" pageHeight="842" columnWidth="555" leftMargin="20" rightMargin="20" topMargin="20" bottomMargin="20">
            <field name="$field" class="java.lang.Long"/>
            <detail><band height="20">
                <element kind="textField" x="0" y="0" width="200" height="20"><expression><![CDATA[$expression]]></expression></element>
            </band></detail>
        </jasperReport>
    """.trimIndent()

    private fun entity(jrxml: String) = ReportEntity(
        id = id, name = "Vendas", sql = "select 1",
        jasperTemplate = ReportJasperTemplateEntity(id = UUID.randomUUID(), name = "tpl", jrxml = jrxml)
    )

    private fun logs() = appender.list.joinToString("\n") { it.formattedMessage + (it.throwableProxy?.message ?: "") }

    @Test
    fun `coercao que falha nao loga o valor e o PDF sai mesmo assim`() {
        val execution = ExecutionResult("q", listOf("n"), listOf(mapOf("n" to "VALOR-SECRETO-123")), 1)

        val pdf = service.generatePdf(id, entity(jrxml("n", "String.valueOf(\$F{n})")), execution, ReportRunRequest(safe = true))

        assertTrue(String(pdf, 0, 4) == "%PDF")
        val text = logs()
        assertTrue(text.contains("Safe mode"), text)
        assertTrue(text.contains("field 'n'") && text.contains("java.lang.Long"), text)
        assertTrue(!text.contains("VALOR-SECRETO-123"), text)
    }

    @Test
    fun `falha do Jasper loga so a classe do erro`() {
        val execution = ExecutionResult("q", listOf("n"), listOf(mapOf("n" to 1L)), 1)
        val broken = entity(jrxml("n", "\$F{campo_inexistente_secreto}"))

        assertThrows<ResponseStatusException> { service.generatePdf(id, broken, execution, ReportRunRequest()) }

        val text = logs()
        assertTrue(text.contains("Falha ao gerar PDF Jasper"), text)
        assertTrue(text.contains("errorClass="), text)
        assertTrue(!text.contains("campo_inexistente_secreto"), text)
        assertEquals(null, appender.list.firstNotNullOfOrNull { it.throwableProxy })
    }

    @Test
    fun `template que executaria codigo e recusado antes de compilar`() {
        val execution = ExecutionResult("q", listOf("n"), listOf(mapOf("n" to 1L)), 1)
        val unsafe = entity(jrxml("n", "Runtime.getRuntime().exec(\"id\").toString()"))

        val ex = assertThrows<ResponseStatusException> { service.generatePdf(id, unsafe, execution, ReportRunRequest()) }

        assertEquals(400, ex.statusCode.value())
        assertTrue(ex.reason.orEmpty().startsWith("JRXML recusado"), ex.reason)
    }
}
