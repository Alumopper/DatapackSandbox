package moe.afox.dpsandbox.cli

import java.math.BigDecimal
import kotlin.math.abs

internal class CostFormat private constructor(
    val spec: String,
    private val template: String,
) {
    fun format(estimate: CostEstimate, count: Int = 1): String =
        format(
            cycles = estimate.cycles * count,
            milliseconds = estimate.milliseconds * count,
            allocBytes = estimate.allocBytes * count,
            sdCycles = estimate.sdCycles?.times(count),
            sc = estimate.sc?.times(count),
            sdSc = estimate.sdSc?.times(count),
            allocSc = estimate.allocSc?.times(count),
        )

    fun format(
        cycles: Double,
        milliseconds: Double,
        allocBytes: Double,
        sdCycles: Double?,
        sc: Double?,
        sdSc: Double?,
        allocSc: Double?,
    ): String =
        placeholder.replace(template) { match ->
            if (match.value == "{{" || match.value == "}}") return@replace match.value.take(1)
            when (match.groupValues[1]) {
                "sc" -> sc?.let { CostEstimate.decimal(it, 2) }
                "sc_raw" -> sc?.let { BigDecimal.valueOf(it).toPlainString() }
                "sd_sc" -> sdSc?.let { CostEstimate.decimal(it, 2) }
                "alloc_sc" -> allocSc?.let { CostEstimate.decimal(it, 2) }
                "cycles" -> CostEstimate.whole(cycles)
                "cycles_raw" -> CostEstimate.decimal(cycles, 0)
                "cycles_short" -> compact(cycles, 1_000, cycleUnits)
                "sd_cycles" -> sdCycles?.let(CostEstimate::whole)
                "ms" -> CostEstimate.decimal(milliseconds, 4)
                "us" -> CostEstimate.decimal(milliseconds * 1_000, 1)
                "bytes" -> CostEstimate.whole(allocBytes)
                "bytes_raw" -> CostEstimate.decimal(allocBytes, 0)
                "bytes_human" -> compact(allocBytes, 1_024, byteUnits, bytes = true)
                else -> error("Invalid cost placeholder ${match.value}")
            } ?: "—"
        }

    companion object {
        private const val DEFAULT_TEMPLATE = "{cycles} cyc / {ms} ms / {bytes} B / {sc} sc"
        private val presets =
            mapOf(
                "default" to DEFAULT_TEMPLATE,
                "full" to DEFAULT_TEMPLATE,
                "sc" to "{sc} sc",
                "compact" to "{sc} sc ({cycles_short} cyc, {bytes_human})",
                "cycles" to "{cycles} cyc",
                "ms" to "{ms} ms",
                "bytes" to "{bytes} B",
                "detail" to "{sc} sc ± {sd_sc} ({cycles} cyc / {ms} ms / {bytes} B / {alloc_sc} alloc_sc)",
            )
        private val names =
            setOf(
                "sc",
                "sc_raw",
                "sd_sc",
                "alloc_sc",
                "cycles",
                "cycles_raw",
                "cycles_short",
                "sd_cycles",
                "ms",
                "us",
                "bytes",
                "bytes_raw",
                "bytes_human",
            )
        private val placeholder = Regex("\\{\\{|}}|\\{([^{}]*)\\}|[{}]")
        private val cycleUnits = listOf("", "k", "M", "B", "T")
        private val byteUnits = listOf(" B", " KB", " MB", " GB", " TB")

        val DEFAULT: CostFormat = CostFormat("default", DEFAULT_TEMPLATE)
        val presetNames: List<String> = presets.keys.toList()
        val supportedFormats: String =
            "Presets: ${presetNames.joinToString()}\nPlaceholders: ${names.joinToString { "{$it}" }}"

        fun parse(spec: String): CostFormat {
            require(spec.isNotBlank()) { "Cost format cannot be empty.\n$supportedFormats" }
            val template = presets[spec] ?: spec
            for (match in placeholder.findAll(template)) {
                if (match.value == "{{" || match.value == "}}") continue
                require(match.groupValues[1] in names) {
                    "Invalid cost format placeholder '${match.value}'.\n$supportedFormats"
                }
            }
            return CostFormat(spec, template)
        }

        private fun compact(value: Double, base: Int, units: List<String>, bytes: Boolean = false): String {
            var scaled = value
            var unit = 0
            while (abs(scaled) >= base && unit < units.lastIndex) {
                scaled /= base
                unit++
            }
            val places =
                when {
                    unit == 0 -> 0
                    bytes -> if (unit == 1) 1 else 2
                    abs(scaled) >= 100 -> 0
                    abs(scaled) >= 10 -> 1
                    else -> 2
                }
            val number = CostEstimate.decimal(scaled, places)
            return (if (places == 0) number else number.trimEnd('0').trimEnd('.')) + units[unit]
        }
    }
}
