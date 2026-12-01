package com.chico.dbinspector.email

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.UUID

data class EmailReportRequest(
    /** Obrigatorio na fonte SQL; ignorado na fonte REPORT. */
    @field:Size(max = 65535)
    val sql: String = "",

    @field:NotBlank
    @field:Size(max = 2048)
    val to: String,

    @field:Size(max = 2048)
    val cc: String? = null,

    @field:Size(max = 256)
    val subject: String? = null,

    val asDict: Boolean? = true,
    val withDescription: Boolean? = true,
    val attachXlsx: Boolean? = true,
    @field:Size(max = 4000)
    val message: String? = null,
    val reportId: UUID? = null,
    val attachPdf: Boolean? = false,
    @field:Size(max = 32)
    val pdfMode: String? = "report",
    @field:Size(max = 120)
    val pdfTitle: String? = null,
    @field:Size(max = 180)
    val pdfSubtitle: String? = null,
    val pdfIncludeSummary: Boolean? = true,
    val pdfMaxRows: Int? = 2000,
    val compareWithSap: Boolean? = false,
    @field:Size(max = 120)
    val comparisonTitle: String? = null,
    @field:Size(max = 280)
    val comparisonNote: String? = null,
    @field:Size(max = 65535)
    val secondSql: String? = null,
    @field:Size(max = 128)
    val comparisonKey: String? = null,
    val comparisonTolerances: Map<String, Double> = emptyMap(),
    val comparisonTolerancePercents: Map<String, Double> = emptyMap(),
    /** Whitelist de colunas comparadas. Vazio compara a uniao das colunas das duas origens. */
    val comparisonColumns: List<String> = emptyList(),
    val comparisonIgnoreColumns: List<String> = emptyList(),
    @field:Size(max = 128)
    val comparisonGroupBy: String? = null,
    @field:Size(max = 128)
    val comparisonValueColumn: String? = null,
    val comparisonTopN: Int? = 10,
    val sendOnlyIfDifferent: Boolean? = true,

    /** Time in HH:mm (e.g. "08:30") for recurring schedule. */
    @field:Size(min = 4, max = 5)
    val time: String? = null,

    /** Weekday abbreviations for schedule (mon,tue,wed,thu,fri,sat,sun). */
    @field:Size(max = 7)
    val days: List<String>? = null,

    /** SQL (padrao) ou REPORT (relatorio publicado em 'reportId'). */
    @field:Size(max = 16)
    val source: String? = null,

    /** Parametros do relatorio (fonte REPORT): texto ou lista de textos; aceita tokens @hoje, @ontem, @inicio_mes... */
    val reportParams: Map<String, Any> = emptyMap(),

    /** DAILY, WEEKLY (padrao, usa 'days') ou MONTHLY (usa 'monthDay'). */
    @field:Size(max = 16)
    val frequency: String? = null,
    val monthDay: Int? = null
)
