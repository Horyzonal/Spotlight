package zone.hory.spotlight.platform

import java.nio.file.Files

object DiagnosticToolsCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(!SafeMode.active)
        check(SafeMode.toggle())
        check(SafeMode.blocked("macro:example"))
        check(SafeMode.blocked("custom:example:name"))
        check(!SafeMode.blocked("spotlight:safe_mode"))
        val optionDirectory = Files.createTempDirectory("spotlight-safe-mode-check").toRealPath()
        try {
            val options = ExtendedOptionsStore(optionDirectory.resolve("options.properties"))
            check(runCatching { options.previewGamma(0.5, 1) }.isFailure)
            check(runCatching { options.previewFov(70, 1) }.isFailure)
            check(runCatching { options.confirmPreview() }.isFailure)
            check(!Files.exists(optionDirectory.resolve("options.properties")))
        } finally { Files.delete(optionDirectory) }
        check(!SafeMode.toggle())
        check(!SafeMode.blocked("macro:example"))
        val start = SearchDiagnostics.start()
        SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_RANK, start, length = 50, input = 123, output = 4)
        check(SearchDiagnostics.summary().contains("PALETTE_RANK: 1 samples"))
        DiagnosticCounters.command(true)
        DiagnosticCounters.command(false)
        check(DiagnosticCounters.snapshot().contains("1 completed / 1 failed"))
        val report = diagnosticReportLines("1.5.0", "26.4", "25", "macOS", false, "Search samples: 1")
        check(report.contains("no addresses") && report.contains("Search samples: 1"))
        check(!report.contains(System.getProperty("user.home")))
        val privatePath = "/Users/alice/private"
        val scrubbed = diagnosticReportLines(privatePath, privatePath, privatePath, privatePath, false, "Counts only")
        check(!scrubbed.contains(privatePath) && !scrubbed.contains("alice") && scrubbed.contains("OS: Other"))
        val directory = Files.createTempDirectory("spotlight-report-check").toRealPath()
        try {
            val first = writeDiagnosticReport(directory.resolve("reports"), report)
            val second = writeDiagnosticReport(directory.resolve("reports"), report)
            check(first != second && Files.readString(first) == report && Files.readString(second) == report)
            Files.createSymbolicLink(directory.resolve("linked"), directory.resolve("reports"))
            check(runCatching { writeDiagnosticReport(directory.resolve("linked"), report) }.isFailure)
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
        println("DiagnosticToolsCheck passed: temporary safe mode, argument-free metrics, local report persistence, symlink refusal")
    }
}
