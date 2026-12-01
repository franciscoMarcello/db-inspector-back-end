package com.chico.dbinspector.email

import com.chico.dbinspector.config.DbInspectorProperties
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.mail.javamail.JavaMailSender
import java.util.Properties

class EmailReportServiceTest {

    @Test
    fun `sendReport should skip sending when result has no data rows`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        val service = EmailReportService(
            mailSender = mailSender,
            properties = DbInspectorProperties(),
            mapper = ObjectMapper()
        )

        val result = service.sendReport(
            request = EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br"),
            queryResult = mapOf("data" to emptyList<Map<String, Any?>>())
        )

        assertFalse(result.sent)
        assertEquals(0, result.previewRows)
        assertFalse(result.attachedXlsx)
        Mockito.verify(mailSender, Mockito.never()).createMimeMessage()
        Mockito.verify(mailSender, Mockito.never()).send(Mockito.any(MimeMessage::class.java))
    }

    @Test
    fun `sendReport should send email when result has data rows`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        Mockito.`when`(mailSender.createMimeMessage())
            .thenReturn(MimeMessage(Session.getInstance(Properties())))

        val service = EmailReportService(
            mailSender = mailSender,
            properties = DbInspectorProperties(),
            mapper = ObjectMapper()
        )

        val result = service.sendReport(
            request = EmailReportRequest(sql = "select 1", to = "dev@gruporovema.com.br"),
            queryResult = mapOf("data" to listOf(mapOf("id" to 1, "name" to "abc")))
        )

        assertTrue(result.sent)
        assertEquals(1, result.previewRows)
        Mockito.verify(mailSender).createMimeMessage()
        Mockito.verify(mailSender).send(Mockito.any(MimeMessage::class.java))
    }

    @Test
    fun `sendReport should include custom message and extra attachment`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        val mimeMessage = MimeMessage(Session.getInstance(Properties()))
        Mockito.`when`(mailSender.createMimeMessage()).thenReturn(mimeMessage)

        val service = EmailReportService(
            mailSender = mailSender,
            properties = DbInspectorProperties(),
            mapper = ObjectMapper()
        )

        val result = service.sendReport(
            request = EmailReportRequest(
                sql = "select 1",
                to = "dev@gruporovema.com.br",
                message = "Comparacao encontrou divergencia"
            ),
            queryResult = mapOf("data" to listOf(mapOf("id" to 1))),
            extraAttachments = listOf(
                EmailAttachment(
                    filename = "report.pdf",
                    contentType = "application/pdf",
                    bytes = byteArrayOf(1, 2, 3)
                )
            )
        )

        assertTrue(result.sent)
        assertTrue(result.attachedXlsx)
        Mockito.verify(mailSender).send(Mockito.any(MimeMessage::class.java))
    }

    @Test
    fun `sendReport deve recusar destinatario fora dos dominios e aceitar subdominio`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        Mockito.`when`(mailSender.createMimeMessage()).thenReturn(MimeMessage(Session.getInstance(Properties())))
        val service = EmailReportService(mailSender, DbInspectorProperties(), ObjectMapper())
        val data = mapOf("data" to listOf(mapOf("id" to 1)))

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.sendReport(EmailReportRequest(sql = "x", to = "a@gruporovema.com.br", cc = "b@evilgruporovema.com.br"), data)
        }
        assertTrue(ex.message!!.contains("'cc'"))
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.sendReport(EmailReportRequest(sql = "x", to = "nao-e-email"), data)
        }
        assertTrue(service.sendReport(EmailReportRequest(sql = "x", to = "a@filial.gruporovema.com.br"), data).sent)
    }

    @Test
    fun `sendReport deve falhar quando a soma dos anexos passa do limite`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        val properties = DbInspectorProperties(schedule = DbInspectorProperties.ScheduleProperties(attachmentSizeLimitBytes = 100))
        val service = EmailReportService(mailSender, properties, ObjectMapper())

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.sendReport(
                EmailReportRequest(sql = "x", to = "a@gruporovema.com.br"),
                mapOf("data" to listOf(mapOf("id" to 1))),
                extraAttachments = listOf(EmailAttachment("r.pdf", "application/pdf", ByteArray(80)))
            )
        }
        assertTrue(ex.message!!.startsWith("Anexos acima do limite"))
        Mockito.verify(mailSender, Mockito.never()).send(Mockito.any(MimeMessage::class.java))
    }

    @Test
    fun `sendReport sem anexos deve mandar so o preview HTML`() {
        val mailSender = Mockito.mock(JavaMailSender::class.java)
        Mockito.`when`(mailSender.createMimeMessage()).thenReturn(MimeMessage(Session.getInstance(Properties())))
        val service = EmailReportService(mailSender, DbInspectorProperties(), ObjectMapper())

        val result = service.sendReport(
            EmailReportRequest(sql = "x", to = "a@gruporovema.com.br"),
            mapOf("data" to listOf(mapOf("id" to 1))),
            attachTabularXlsx = false
        )

        assertTrue(result.sent)
        assertFalse(result.attachedXlsx)
        assertEquals(0, result.attachmentBytes)
    }

    @Test
    fun `parseRecipients exige to e recusa sintaxe invalida e itens vazios`() {
        val service = EmailReportService(Mockito.mock(JavaMailSender::class.java), DbInspectorProperties(), ObjectMapper())
        listOf("", "  ", ",,;", "a@gruporovema.com.br,,b@gruporovema.com.br", "a..b@gruporovema.com.br", ".a@gruporovema.com.br",
            "a.@gruporovema.com.br", "a@@gruporovema.com.br", "Nome <a@gruporovema.com.br>", "a@gruporovema.com.br;").forEach {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java, { service.parseRecipients(it, "to") }, "to='$it'")
        }
        assertEquals(listOf("a.b@gruporovema.com.br", "c@x.gruporovema.com.br"), service.parseRecipients("a.b@gruporovema.com.br; c@x.gruporovema.com.br", "to"))
        assertEquals(emptyList<String>(), service.parseRecipients(null, "cc"))
    }

    @Test
    fun `PDF generico da tabela e gerado de verdade com e sem subtitulo e resumo`() {
        val service = EmailReportService(Mockito.mock(JavaMailSender::class.java), DbInspectorProperties(), ObjectMapper())
        val result = mapOf("data" to listOf(mapOf("a" to 1, "b" to "x"), mapOf("a" to 2, "b" to "y")))
        val nasty = mapOf("data" to listOf(mapOf("x]]><y>" to "1", "aspas \"'\" & <tag>" to "2", "Código ação" to "3")))
        assertEquals("%PDF", String(service.generateScheduledSqlPdf("T & <t>", "Sub ]]> \"", true, 10, nasty), 0, 4))

        val full = service.generateScheduledSqlPdf("Titulo", "Sub", true, 10, result)
        val bare = service.generateScheduledSqlPdf(null, null, false, 10, result)

        assertEquals("%PDF", String(full, 0, 4))
        assertEquals("%PDF", String(bare, 0, 4))
    }
}
