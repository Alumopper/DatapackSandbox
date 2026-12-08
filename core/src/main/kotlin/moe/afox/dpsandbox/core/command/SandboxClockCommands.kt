package moe.afox.dpsandbox.core.command

import com.google.gson.JsonObject
import moe.afox.dpsandbox.core.CommandFailure
import moe.afox.dpsandbox.core.CommandToken
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.DiagnosticCode
import moe.afox.dpsandbox.core.ExecutionContext
import moe.afox.dpsandbox.core.OVERWORLD
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SourceLocation
import moe.afox.dpsandbox.core.VanillaCommands263
import moe.afox.dpsandbox.core.WorldClock
import kotlin.math.floor

internal fun DatapackSandbox.executeClock(tokens: List<CommandToken>, context: ExecutionContext, location: SourceLocation?): Int {
    fun invalid(): Nothing = throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid time arguments", location)
    val explicit = tokens.getOrNull(1)?.text == "of"
    val index = if (explicit) 3 else 1
    val action = tokens.getOrNull(index)?.text ?: invalid()
    val argument = tokens.getOrNull(index + 1)?.text
    if (!explicit && action == "query" && argument == "gametime" && tokens.size == 3) {
        world.recordOutput("time query", "data", text = world.gameTime.toString())
        return world.gameTime.toInt()
    }
    val dimension = context.dimension
    val type =
        datapack.rawResources["dimension"]
            ?.get(dimension)
            ?.root
            ?.asJsonObject
            ?.get("type")
            ?.asString
            ?.let(ResourceLocation::parse) ?: dimension
    val defaultClock =
        datapack.rawResources["dimension_type"]
            ?.get(type)
            ?.root
            ?.asJsonObject
            ?.get("default_clock")
            ?.asString
    val id =
        if (explicit) {
            ResourceLocation.parse(tokens[2].text)
        } else {
            defaultClock?.let(ResourceLocation::parse) ?: when (type.path) {
                "the_end" -> ResourceLocation.parse("the_end")
                "overworld", "overworld_caves" -> OVERWORLD
                else -> throw CommandFailure("Dimension '$dimension' has no default clock", location)
            }
        }
    if (id != OVERWORLD && id != ResourceLocation.parse("the_end") && datapack.rawResources["world_clock"]?.containsKey(id) != true) throw CommandFailure("Unknown clock '$id'", location)
    val clock = world.clocks.getOrPut(id) { WorldClock(world.gameTime) }
    val timelines =
        VanillaCommands263.timelines.entrySet().associate { ResourceLocation.parse(it.key) to it.value.asJsonObject } +
            datapack.rawResources["timeline"].orEmpty().mapValues { it.value.root.asJsonObject }
    val active = timelines.filterValues { it.get("clock")?.asString?.let(ResourceLocation::parse) == id }
    val result =
        when (action) {
            "pause", "resume" -> {
                if (tokens.size != index + 1) invalid()
                clock.paused = action == "pause"
                1L
            }
            "rate" -> {
                val rate = argument?.toDoubleOrNull() ?: invalid()
                if (!(rate > 0 && rate <= 1000) || tokens.size != index + 2) invalid()
                clock.rate = rate
                rate.toLong()
            }
            "add", "set" -> {
                if (argument == null || tokens.size != index + 2) invalid()
                if (action == "add") {
                    val delta = parseTime(argument.removePrefix("-"), location)
                    clock.ticks = (clock.ticks + if (argument.startsWith('-')) -delta else delta).coerceAtLeast(0)
                } else if (argument.first().isDigit() || argument.first() == '.') {
                    clock.ticks = parseTime(argument, location)
                } else {
                    val markerId = ResourceLocation.parse(argument).toString()
                    val timeline =
                        active.values.firstOrNull { (it.get("time_markers") as? JsonObject)?.has(markerId) == true }
                            ?: throw CommandFailure("Unknown time marker '$markerId'", location)
                    val marker = timeline.getAsJsonObject("time_markers").get(markerId)
                    val offset = (if (marker.isJsonObject) marker.asJsonObject.get("ticks") else marker).asLong
                    val period = timeline.get("period_ticks")?.takeUnless { it.isJsonNull }?.asLong
                    if (period == null && offset < clock.ticks) throw CommandFailure("Time marker has passed", location)
                    clock.ticks = if (period == null) offset else clock.ticks + Math.floorMod(offset - clock.ticks, period)
                }
                clock.fraction = 0.0
                clock.ticks
            }
            "query" -> {
                if (argument == null || tokens.size !in index + 2..index + 3) invalid()
                val repetition = tokens.getOrNull(index + 2)?.text
                if (repetition != null && repetition != "repetition") invalid()
                if (argument == "time" && repetition == null) {
                    clock.ticks
                } else {
                    val timeline = active[ResourceLocation.parse(argument)] ?: throw CommandFailure("Unknown timeline '$argument' for '$id'", location)
                    val period = timeline.get("period_ticks")?.takeUnless { it.isJsonNull }?.asLong
                    if (repetition == null) period?.let { clock.ticks % it } ?: clock.ticks else period?.let { clock.ticks / it } ?: 0
                }
            }
            else -> invalid()
        }
    world.recordOutput("time $action", "data", text = result.toString(), payload = clock.toJson().also { it.addProperty("clock", id.toString()) })
    return result.toInt()
}

internal fun DatapackSandbox.stopwatchSeconds(id: ResourceLocation, location: SourceLocation?): Double {
    val start = world.stopwatches[id] ?: throw CommandFailure("Unknown stopwatch '$id'", location)
    val now = world.monotonicNanos()
    return if (profile.id == "26.3") {
        (now / 1_000_000L - start / 1_000_000L) / 1_000.0
    } else {
        (now - start) / 1_000_000_000.0
    }
}

internal fun DatapackSandbox.executeStopwatch(tokens: List<CommandToken>, location: SourceLocation?): Int {
    requireSize(tokens, 3, "stopwatch <create|remove|restart|query> <id>", location)
    val id = ResourceLocation.parse(tokens[2].text)
    val action = tokens[1].text
    if (tokens.size > if (action == "query") 4 else 3) throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Unexpected stopwatch arguments", location)
    when (action) {
        "create" -> if (world.stopwatches.putIfAbsent(id, world.monotonicNanos()) != null) throw CommandFailure("Stopwatch already exists", location)
        "remove" -> if (world.stopwatches.remove(id) == null) throw CommandFailure("Unknown stopwatch '$id'", location)
        "restart" -> if (world.stopwatches.replace(id, world.monotonicNanos()) == null) throw CommandFailure("Unknown stopwatch '$id'", location)
        "query" -> {
            val seconds = stopwatchSeconds(id, location)
            val scale = tokens.getOrNull(3)?.let { parseDouble(it.text, "scale", location) } ?: 1.0
            world.recordOutput("stopwatch query", "data", text = seconds.toString())
            val scaledSeconds = seconds * scale
            return if (profile.id == "26.3") scaledSeconds.toInt() else floor(scaledSeconds).toInt()
        }
        else -> throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid stopwatch action", location)
    }
    world.recordOutput("stopwatch $action", "data", targets = listOf(id.toString()), text = "1")
    return 1
}
