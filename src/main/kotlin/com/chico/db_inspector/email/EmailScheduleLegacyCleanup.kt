package com.chico.dbinspector.email

import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/** Agendamentos antigos guardavam o bearer do upstream no Quartz; a limpeza (sem SQL) roda no lock do agendador. */
@Component
class EmailScheduleLegacyCleanup(private val emailScheduler: EmailReportScheduler) {
    @EventListener(ApplicationReadyEvent::class)
    fun purgeOnStartup() {
        emailScheduler.purgeLegacyKeys()
    }
}
