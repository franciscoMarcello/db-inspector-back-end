package com.chico.dbinspector.email

import com.chico.dbinspector.config.DbInspectorProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

@Service
class EmailScheduleCronService(
    properties: DbInspectorProperties
) {
    private val log = LoggerFactory.getLogger(EmailScheduleCronService::class.java)
    private val dayOfWeekAlias = mapOf(
        "mon" to DayOfWeek.MONDAY,
        "tue" to DayOfWeek.TUESDAY,
        "wed" to DayOfWeek.WEDNESDAY,
        "thu" to DayOfWeek.THURSDAY,
        "fri" to DayOfWeek.FRIDAY,
        "sat" to DayOfWeek.SATURDAY,
        "sun" to DayOfWeek.SUNDAY
    )

    val scheduleZone: ZoneId = runCatching { ZoneId.of(properties.schedule.timeZone.trim()) }
        .getOrElse {
            log.warn(
                "Timezone invalido em dbinspector.schedule.time-zone='{}'. Usando America/Porto_Velho",
                properties.schedule.timeZone
            )
            ZoneId.of("America/Porto_Velho")
        }

    fun parseTime(raw: String?): Pair<Int, Int> {
        val time = raw?.trim() ?: throw IllegalArgumentException("Para agendar, informe 'time' no formato HH:mm")
        require(time.matches(Regex("^([01]\\d|2[0-3]):[0-5]\\d$"))) { "Formato invalido para 'time' (use HH:mm, ex.: 08:00)" }
        val (hourStr, minuteStr) = time.split(":")
        return hourStr.toInt() to minuteStr.toInt()
    }

    fun parseDays(rawDays: List<String>?): List<DayOfWeek> {
        val days = rawDays?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Para agendar, informe pelo menos um dia em 'days'")
        require(days.isNotEmpty()) { "Para agendar, informe pelo menos um dia em 'days'" }

        return days.map { alias ->
            dayOfWeekAlias[alias] ?: throw IllegalArgumentException("Dia invalido em 'days': $alias (use mon,tue,wed,thu,fri,sat,sun)")
        }.distinct()
    }

    fun buildCron(hour: Int, minute: Int, days: List<DayOfWeek>): String {
        require(days.isNotEmpty()) { "Para agendar, informe pelo menos um dia em 'days'" }
        val dow = days.joinToString(",") { it.name.take(3) }
        return "0 $minute $hour ? * $dow"
    }

    /** Legado (sem 'frequency') e' semanal com 'days'. */
    fun parseFrequency(raw: String?): String {
        val value = raw?.trim()?.uppercase().takeUnless { it.isNullOrEmpty() } ?: return "WEEKLY"
        require(value in setOf("DAILY", "WEEKLY", "MONTHLY")) { "Frequencia invalida: $raw (use DAILY, WEEKLY ou MONTHLY)" }
        return value
    }

    fun buildCron(frequency: String, hour: Int, minute: Int, days: List<DayOfWeek>, monthDay: Int?): String = when (frequency) {
        "DAILY" -> "0 $minute $hour * * ?"
        "MONTHLY" -> {
            val day = requireNotNull(monthDay) { "Para frequencia MONTHLY, informe 'monthDay' (1 a 28)" }
            require(day in 1..28) { "'monthDay' deve estar entre 1 e 28" }
            "0 $minute $hour $day * ?"
        }
        else -> buildCron(hour, minute, days)
    }

    /**
     * Troca os tokens relativos (@hoje, @ontem...) por datas ISO com base no horario de disparo, no fuso do agendamento.
     * Cada valor e' texto ou lista de textos (tokens resolvidos por elemento); outro tipo e' 400.
     */
    fun resolveParams(params: Map<String, Any>, fireTime: ZonedDateTime): Map<String, Any> {
        val today = fireTime.withZoneSameInstant(scheduleZone).toLocalDate()
        return params.mapValues { (key, raw) ->
            when (raw) {
                is String -> resolveValue(key, raw, today)
                is List<*> -> raw.map { item ->
                    resolveValue(key, item as? String ?: throw IllegalArgumentException("Parametro '$key' deve ser texto ou lista de textos"), today)
                }
                else -> throw IllegalArgumentException("Parametro '$key' deve ser texto ou lista de textos")
            }
        }
    }

    private fun resolveValue(key: String, raw: String, today: LocalDate): String {
        val value = raw.trim()
        if (!value.startsWith("@")) return raw
        return dateToken(value.lowercase(), today)?.toString()
            ?: throw IllegalArgumentException("Token de data invalido em '$key': $value")
    }

    private fun dateToken(token: String, today: LocalDate): LocalDate? {
        val previousWeekMonday = today.minusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return when (token) {
            "@hoje" -> today
            "@ontem" -> today.minusDays(1)
            "@inicio_mes" -> today.withDayOfMonth(1)
            "@fim_mes" -> today.with(TemporalAdjusters.lastDayOfMonth())
            "@inicio_mes_anterior" -> today.minusMonths(1).withDayOfMonth(1)
            "@fim_mes_anterior" -> today.withDayOfMonth(1).minusDays(1)
            "@inicio_semana_anterior" -> previousWeekMonday
            "@fim_semana_anterior" -> previousWeekMonday.plusDays(6)
            else -> null
        }
    }
}
