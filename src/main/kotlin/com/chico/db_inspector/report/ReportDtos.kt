package com.chico.dbinspector.report

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import java.util.UUID

data class ReportRequest(
    @field:NotBlank
    val name: String,
    @field:NotBlank
    val templateName: String,
    @field:NotBlank
    val sql: String,
    val description: String? = null,
    val archived: Boolean? = null,
    val folderId: UUID? = null,
    val jasperTemplateId: UUID? = null,
    @field:Valid
    val variables: List<ReportVariableRequest> = emptyList(),
    val secondSql: String? = null,
    val comparisonKey: String? = null
)

data class ReportVariableRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Za-z_][A-Za-z0-9_]*$")
    val key: String,
    @field:NotBlank
    val label: String,
    @field:NotBlank
    val type: String,
    val required: Boolean = true,
    val multiple: Boolean = false,
    val defaultValue: String? = null,
    val optionsSql: String? = null,
    val orderIndex: Int? = null
)

data class ReportResponse(
    val id: String,
    val name: String,
    val templateName: String,
    val sql: String,
    val description: String?,
    val archived: Boolean,
    val folder: ReportFolderSummaryResponse?,
    val jasperTemplate: JasperTemplateSummaryResponse?,
    val variables: List<ReportVariableResponse>,
    val createdAt: Long,
    val updatedAt: Long,
    val secondSql: String? = null,
    val comparisonKey: String? = null,
    val draft: Boolean = false,
    val openDraftVersion: Int? = null,
    val hasPdfTemplate: Boolean = false
)

data class ReportFolderSummaryResponse(
    val id: String,
    val name: String,
    val archived: Boolean
)

data class JasperTemplateSummaryResponse(
    val id: String,
    val name: String,
    val archived: Boolean
)

data class ReportVariableResponse(
    val id: String,
    val key: String,
    val label: String,
    val type: String,
    val required: Boolean,
    val multiple: Boolean,
    val defaultValue: String?,
    val optionsSql: String?,
    val orderIndex: Int
)

data class ReportVariableOptionsRequest(
    val params: Map<String, Any?> = emptyMap(),
    val limit: Int? = null
)

data class ReportVariableOptionResponse(
    val valor: Any?,
    val descricao: String
)

data class ReportRunMeta(
    val environment: String,
    val generatedAt: String,
    val lastRunAt: String,
    val page: Int,
    val size: Int,
    val rowCount: Int,
    val elapsedMs: Long,
    val truncated: Boolean
)

data class ReportSummary(
    val column: String,
    val sum: Double
)

data class ReportRunRequest(
    val params: Map<String, Any?> = emptyMap(),
    val safe: Boolean = false,
    val page: Int? = 0,
    val size: Int? = 200,
    val comparisonTolerances: Map<String, Double> = emptyMap()
)

data class ReportValidationRequest(
    @field:NotBlank
    val sql: String,
    @field:Valid
    val variables: List<ReportVariableRequest> = emptyList(),
    val params: Map<String, Any?> = emptyMap(),
    val validateSyntax: Boolean = true,
    val enforceRequired: Boolean = true,
    val enforceReadOnly: Boolean = true
)

data class ReportValidationResponse(
    val valid: Boolean,
    val errors: List<String>,
    val renderedQuery: String?
)

data class ReportConnectionTestRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^sap$", flags = [Pattern.Flag.CASE_INSENSITIVE])
    val source: String,
    @field:NotBlank
    val sql: String
)

data class ReportConnectionTestResponse(
    val source: String,
    val columns: List<String>,
    val rows: List<Map<String, Any?>>
)

data class ReportRunResponse(
    val name: String,
    val meta: ReportRunMeta,
    val query: String,
    val columns: List<String>,
    val rows: List<Map<String, Any?>>,
    val summaries: List<ReportSummary>
)

data class ReportFolderRequest(
    @field:NotBlank
    val name: String,
    val description: String? = null,
    val archived: Boolean? = null
)

data class ReportFolderResponse(
    val id: String,
    val name: String,
    val description: String?,
    val archived: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

data class JasperTemplateRequest(
    @field:NotBlank
    val name: String,
    val description: String? = null,
    @field:NotBlank
    val jrxml: String,
    val archived: Boolean? = null
)

data class JasperTemplateResponse(
    val id: String,
    val name: String,
    val description: String?,
    val jrxml: String,
    val archived: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

data class ComparisonSource(
    val label: String,
    val columns: List<String>,
    val rows: List<Map<String, Any?>>,
    val rowCount: Int
)

data class FieldComparison(
    val source1: Any?,
    val source2: Any?,
    val equal: Boolean,
    val diff: Double?
)

data class MatchedRecord(
    val key: String?,
    val fields: Map<String, FieldComparison>
)

data class ComparisonDiff(
    val onlyInSource1: List<Map<String, Any?>>,
    val onlyInSource2: List<Map<String, Any?>>,
    val matchCount: Int,
    val equalCount: Int,
    val differentCount: Int,
    val withDifferences: List<MatchedRecord>,
    val duplicateKeysSource1: Map<String, Int> = emptyMap(),
    val duplicateKeysSource2: Map<String, Int> = emptyMap(),
    val mode: String = "keyed"
) {
    constructor(
        onlyInSource1: List<Map<String, Any?>>,
        onlyInSource2: List<Map<String, Any?>>,
        matchCount: Int,
        equalCount: Int,
        differentCount: Int,
        withDifferences: List<MatchedRecord>
    ) : this(
        onlyInSource1 = onlyInSource1,
        onlyInSource2 = onlyInSource2,
        matchCount = matchCount,
        equalCount = equalCount,
        differentCount = differentCount,
        withDifferences = withDifferences,
        duplicateKeysSource1 = emptyMap(),
        duplicateKeysSource2 = emptyMap(),
        mode = "keyed"
    )
}

data class ComparisonResponse(
    val name: String,
    val comparisonKey: String?,
    val source1: ComparisonSource,
    val source2: ComparisonSource,
    val diff: ComparisonDiff?
)

data class ReportColumnsCacheInfo(
    val hit: Boolean,
    val ttlSeconds: Long
)

data class ReportColumnMeta(
    val name: String,
    val type: String? = null
)

data class ReportColumnsSourceResponse(
    val label: String,
    val columns: List<ReportColumnMeta>
)

data class ReportColumnsResponse(
    val reportId: String,
    val generatedAt: String,
    val cache: ReportColumnsCacheInfo,
    val sources: Map<String, ReportColumnsSourceResponse>,
    val mergedColumns: List<String>
)

/** Conteudo versionado de um relatorio: o que muda de uma versao para outra. */
data class ReportVersionContent(
    val name: String,
    val description: String?,
    val folderId: UUID?,
    val sql: String,
    val secondSql: String?,
    val comparisonKey: String?,
    val variables: List<ReportVariableRequest>,
    val jasperTemplateId: UUID?,
    val jrxml: String?
)

data class ReportVersionActionRequest(
    val note: String? = null,
    /** `revision` da versao que a pessoa revisou; publicar recusa (409) se o rascunho mudou depois. */
    val expectedRevision: Long? = null
)

data class ReportVersionSummaryResponse(
    val versionNumber: Int,
    val status: String,
    val name: String,
    val baseVersionNumber: Int?,
    val authorType: String,
    val authorName: String,
    val note: String?,
    val hasJrxml: Boolean,
    val createdAt: Long,
    val updatedAt: Long?,
    val publishedAt: Long?,
    val publishedBy: String?,
    val revision: Long = 0
)

data class ReportVersionResponse(
    val reportId: String,
    val versionNumber: Int,
    val status: String,
    val baseVersionNumber: Int?,
    val name: String,
    val description: String?,
    val folderId: String?,
    val sql: String,
    val secondSql: String?,
    val comparisonKey: String?,
    val variables: List<ReportVariableRequest>,
    val jasperTemplateId: String?,
    val jrxml: String?,
    val authorType: String,
    val authorName: String,
    val note: String?,
    val createdAt: Long,
    val updatedAt: Long?,
    val publishedAt: Long?,
    val publishedBy: String?,
    val revision: Long = 0
)
