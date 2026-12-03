package com.chico.dbinspector.report

import com.chico.dbinspector.web.UpstreamContext
import jakarta.validation.Valid
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/db/reports")
class ReportController(
    private val reportService: ReportService
) {
    @GetMapping
    @PreAuthorize("hasAuthority('REPORT_READ')")
    fun list(@RequestParam(defaultValue = "false") schedulable: Boolean): List<ReportResponse> =
        reportService.list(schedulable)

    @PostMapping
    @PreAuthorize("hasAuthority('REPORT_WRITE')")
    fun create(@Valid @RequestBody body: ReportRequest): ReportResponse =
        reportService.create(body)

    @PostMapping("/validate")
    @PreAuthorize("hasAuthority('REPORT_WRITE')")
    fun validate(
        @Valid @RequestBody body: ReportValidationRequest,
        ctx: UpstreamContext
    ): ReportValidationResponse = reportService.validate(body, ctx)

    @PostMapping("/connection-test")
    @PreAuthorize("hasAuthority('SQL_QUERY_EXECUTE')")
    fun connectionTest(
        @Valid @RequestBody body: ReportConnectionTestRequest
    ): ReportConnectionTestResponse = reportService.connectionTest(body)

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('REPORT_WRITE')")
    fun update(
        @PathVariable id: UUID,
        @Valid @RequestBody body: ReportRequest
    ): ReportResponse = reportService.update(id, body)

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('REPORT_WRITE')")
    fun delete(@PathVariable id: UUID): ResponseEntity<Void> {
        reportService.delete(id)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{id}/run")
    @PreAuthorize("hasAuthority('REPORT_RUN')")
    fun run(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: ReportRunRequest?,
        ctx: UpstreamContext
    ): ReportRunResponse = reportService.run(id, ctx, body ?: ReportRunRequest())

    @PostMapping("/{id}/run/all")
    @PreAuthorize("hasAuthority('REPORT_RUN')")
    fun runAll(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: ReportRunRequest?,
        ctx: UpstreamContext
    ): ReportRunResponse = reportService.runAll(id, ctx, body ?: ReportRunRequest())

    @PostMapping("/{id}/pdf")
    @PreAuthorize("hasAuthority('REPORT_RUN')")
    fun pdf(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: ReportRunRequest?,
        ctx: UpstreamContext
    ): ResponseEntity<ByteArray> {
        val payload = body ?: ReportRunRequest()
        val pdfBytes = reportService.generatePdf(id, ctx, payload)
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_PDF)
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"report-$id.pdf\"")
            .body(pdfBytes)
    }

    @PostMapping("/{id}/compare")
    @PreAuthorize("hasAuthority('REPORT_RUN')")
    fun compare(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: ReportRunRequest?,
        ctx: UpstreamContext
    ): ComparisonResponse = reportService.compare(id, ctx, body ?: ReportRunRequest())

    @PostMapping("/{id}/variables/{key}/options")
    @PreAuthorize("hasAuthority('REPORT_RUN')")
    fun variableOptions(
        @PathVariable id: UUID,
        @PathVariable key: String,
        @RequestBody(required = false) body: ReportVariableOptionsRequest?,
        ctx: UpstreamContext
    ): List<ReportVariableOptionResponse> {
        val payload = body ?: ReportVariableOptionsRequest()
        return reportService.listVariableOptions(id, key, ctx, payload)
    }

    @GetMapping("/{id}/columns")
    @PreAuthorize("hasAuthority('REPORT_READ')")
    fun columns(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "both") source: String,
        @RequestParam(defaultValue = "false") includeTypes: Boolean,
        @RequestParam(defaultValue = "false") refresh: Boolean,
        ctx: UpstreamContext
    ): ReportColumnsResponse = reportService.columns(id, ctx, source, includeTypes, refresh)
}
