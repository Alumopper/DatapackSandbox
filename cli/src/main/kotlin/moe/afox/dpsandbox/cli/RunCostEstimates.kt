package moe.afox.dpsandbox.cli

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import moe.afox.dpsandbox.core.DatapackSandbox
import java.nio.file.Path

internal class RunCostEstimates(
    private val sandbox: DatapackSandbox,
    private val packs: List<Path>,
    private val functions: Map<String, String>,
    private val knobs: CostKnobs,
    private val client: CostEstimatorClient,
    private val format: CostFormat,
) : AutoCloseable {
    private val operations = mutableListOf<Operation>()
    private val cycles get() = operations.sumOf { (it.estimate?.cycles ?: 0.0) * it.repetitions }
    private val millis get() = operations.sumOf { (it.estimate?.milliseconds ?: 0.0) * it.repetitions }
    private val bytes get() = operations.sumOf { (it.estimate?.allocBytes ?: 0.0) * it.repetitions }
    private val sc get() = totalIfAvailable(CostEstimate::sc)
    private val allocSc get() = totalIfAvailable(CostEstimate::allocSc)
    private val scReference get() = operations.firstNotNullOfOrNull { it.estimate?.scReference }
    private val missing get() = operations.count { it.estimate == null }
    private val allUnavailable get() = operations.isNotEmpty() && missing == operations.size

    fun record(
        label: String,
        command: String = label,
        repetitions: Int = 1,
        empty: Boolean = false,
    ) {
        operations +=
            try {
                val estimate =
                    if (empty) {
                        CostEstimate.zero()
                    } else {
                        client.estimate(command = command, packs = packs, knobs = knobs.forWorld(sandbox, command), functions = functions)
                    }
                Operation(label, repetitions, estimate)
            } catch (error: CostEstimationException) {
                Operation(label, repetitions, error = error.message ?: "Prediction failed")
            }
    }

    fun print() {
        println("Estimated cost at 2.304 GHz")
        if (allUnavailable) {
            println("  Total unavailable")
        } else {
            val label = if (missing == 0) "Total" else "Estimated subtotal ($missing unavailable)"
            // Predictions share the same model. Sum their deviations without assuming independence.
            val total =
                format.format(
                    cycles = cycles,
                    milliseconds = millis,
                    allocBytes = bytes,
                    sdCycles = totalIfAvailable(CostEstimate::sdCycles),
                    sc = sc,
                    sdSc = totalIfAvailable(CostEstimate::sdSc),
                    allocSc = allocSc,
                )
            println("  $label $total")
        }
        operations.forEach { operation ->
            val result = operation.estimate?.inline(operation.repetitions, format) ?: "unavailable (${operation.error})"
            println("  ${operation.label}  $result")
        }
    }

    fun toJson(): JsonObject =
        JsonObject().apply {
            addProperty("complete", missing == 0)
            addProperty("cycles", cycles)
            addProperty("millisecondsAt2304MHz", millis)
            addProperty("allocatedBytes", bytes)
            addProperty("sc", sc)
            addProperty("allocSc", allocSc)
            add("scReference", scReference?.toJson())
            add(
                "operations",
                JsonArray().apply {
                    operations.forEach { operation ->
                        add(
                            JsonObject().apply {
                                addProperty("command", operation.label)
                                addProperty("repetitions", operation.repetitions)
                                operation.estimate?.let { estimate ->
                                    addProperty("cycles", estimate.cycles * operation.repetitions)
                                    addProperty("millisecondsAt2304MHz", estimate.milliseconds * operation.repetitions)
                                    addProperty("allocatedBytes", estimate.allocBytes * operation.repetitions)
                                    addProperty("sc", estimate.sc?.times(operation.repetitions))
                                    addProperty("allocSc", estimate.allocSc?.times(operation.repetitions))
                                }
                                operation.error?.let { addProperty("error", it) }
                            },
                        )
                    }
                },
            )
        }

    private fun totalIfAvailable(value: (CostEstimate) -> Double?): Double? {
        if (allUnavailable) return null

        var total = 0.0
        for (operation in operations) {
            val estimate = operation.estimate ?: continue
            total += (value(estimate) ?: return null) * operation.repetitions
        }
        return total
    }

    override fun close() = client.close()

    private data class Operation(
        val label: String,
        val repetitions: Int,
        val estimate: CostEstimate? = null,
        val error: String? = null,
    )
}
