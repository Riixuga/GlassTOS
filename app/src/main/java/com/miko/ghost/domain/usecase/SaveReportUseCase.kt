package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.StatusRepository

class SaveReportUseCase(private val repository: StatusRepository) {
    suspend operator fun invoke(target: String, report: String): Boolean {
        val files = linkedMapOf(REPORT_FILE to report)
        files[DIAGNOSTIC_FILE] = report
        repository.systemLogs().forEach { (kind, text) -> files[kind.fileName] = text }
        return repository.saveReport(target, files)
    }

    private companion object {
        const val REPORT_FILE = "report.txt"
        const val DIAGNOSTIC_FILE = "diagnostic.txt"
    }
}
