package moe.afox.dpsandbox.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import moe.afox.dpsandbox.core.JsonValues

class CostCommand : CliktCommand(name = "cost") {
    private val command by option("--command", "-c", help = "Estimate a Minecraft command.")
    private val packs by option("--pack", "-p", help = "Datapack directory used to resolve resources.")
        .path(mustExist = true, canBeFile = false)
        .multiple()
    private val function by option("--function", "-f", help = "Datapack function or tag. Defaults to #minecraft:tick.")
    private val entities by option("--entities", help = "Entity count for selector scans.").int()
    private val entityKind by option("--entity-kind", help = "Entity kind for selector scans.").choice("marker", "armor_stand", "zombie", "player")
    private val playerItems by option("--player-items", help = "Occupied slots in the player's inventory.").int()
    private val nbtSize by option("--nbt-size", help = "Largest NBT compound or list size.").int()
    private val macroPool by option("--macro-pool", help = "Number of distinct macro arguments (1 to 64).").int()
    private val advState by option("--adv-state").choice("ungranted", "granted")
    private val symbolic by option("--symbolic", help = "Include symbolic formulas and Big O complexity.").flag()
    private val json by option("--json", help = "Print the estimate as JSON.").flag()
    private val costFormat by option(
        "--cost-format",
        metavar = "PRESET|TEMPLATE",
        help = "Format the estimate with a preset or template. ${CostFormat.supportedFormats.replace('\n', ' ')}",
    )
    private val backend by option("--backend").choice("numpy", "onnx").default("numpy")
    private val bundle by option("--cost-bundle", help = "Path to the CostFuzzer predictor bundle.").path()
    private val python by option("--cost-python", help = "Python executable for the predictor.")

    override fun run() {
        val format =
            try {
                costFormat?.let(CostFormat::parse) ?: CostFormat.DEFAULT
            } catch (error: IllegalArgumentException) {
                throw UsageError(error.message ?: "Invalid cost format")
            }
        if (command != null && function != null) throw UsageError("Choose either --command or --function")
        if (command == null && packs.isEmpty()) throw UsageError("Supply --command or at least one --pack directory")
        if (entities?.let { it < 0 } == true) throw UsageError("--entities must be nonnegative")
        if (playerItems?.let { it < 0 } == true) throw UsageError("--player-items must be nonnegative")
        if (nbtSize?.let { it < 1 } == true) throw UsageError("--nbt-size must be positive")
        if (macroPool?.let { it !in 1..64 } == true) throw UsageError("--macro-pool must be between 1 and 64")

        val knobs = CostKnobs(entities, nbtSize, macroPool, advState, entityKind, playerItems)
        try {
            CostEstimatorClient(bundle, python, backend).use { estimator ->
                val estimate = estimator.estimate(command, packs, function, knobs, symbolic)
                when {
                    json -> {
                        val output = estimate.json.deepCopy()
                        output.addProperty("formatted", format.format(estimate))
                        println(JsonValues.render(output))
                    }
                    costFormat != null -> println(estimate.inline(format = format))
                    else -> println(estimate.detailed())
                }
            }
        } catch (error: CostEstimationException) {
            throw UsageError(error.message ?: "Cost estimate unavailable")
        }
    }
}
