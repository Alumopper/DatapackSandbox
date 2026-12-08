package moe.afox.dpsandbox.core.command

import moe.afox.dpsandbox.core.CommandFailure
import moe.afox.dpsandbox.core.CommandToken
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.DiagnosticCode
import moe.afox.dpsandbox.core.EntitySelectors
import moe.afox.dpsandbox.core.ExecutionContext
import moe.afox.dpsandbox.core.Position
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SandboxPlayer
import moe.afox.dpsandbox.core.SourceLocation
import kotlin.math.floor

internal fun DatapackSandbox.heightAt(ctx: ExecutionContext, heightmap: String, location: SourceLocation?): Int {
    val tag =
        when (heightmap) {
            "world_surface" -> null
            "ocean_floor" -> "blocks_motion"
            "motion_blocking" -> "blocks_motion_in_heightmap"
            "motion_blocking_no_leaves" -> "blocks_motion_in_heightmap_no_leaves"
            else -> throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Unknown heightmap '$heightmap'", location)
        }?.let(ResourceLocation::parse)
    val x = floor(ctx.position.x).toInt()
    val z = floor(ctx.position.z).toInt()
    val top =
        world
            .terrain(ctx.dimension)
            .blocks.entries
            .asSequence()
            .filter { (pos, block) ->
                pos.x == x &&
                    pos.z == z &&
                    if (tag == null) {
                        !tagContains("block", ResourceLocation.parse("air"), block.id)
                    } else {
                        tagContains("block", tag, block.id) || (heightmap.startsWith("motion_blocking") && block.properties["waterlogged"] == "true")
                    }
            }.maxOfOrNull { it.key.y }
    val type =
        datapack.rawResources["dimension"]
            ?.get(ctx.dimension)
            ?.root
            ?.asJsonObject
            ?.get("type")
            ?.asString
            ?.let(ResourceLocation::parse) ?: ctx.dimension
    return top?.plus(1) ?: datapack.rawResources["dimension_type"]
        ?.get(type)
        ?.root
        ?.asJsonObject
        ?.get("min_y")
        ?.asInt
        ?: if (type.path in setOf("the_nether", "the_end")) 0 else -64
}

internal fun DatapackSandbox.spreadOnTerrain(tokens: List<CommandToken>, context: ExecutionContext, location: SourceLocation?) {
    val under = tokens.getOrNull(5)?.text == "under"
    val teamIndex = if (under) 7 else 5
    if (tokens.size != teamIndex + 2) throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid spreadplayers arguments", location)
    val centerX = parseCoordinate(tokens[1].text, context.position.x, location)
    val centerZ = parseCoordinate(tokens[2].text, context.position.z, location)
    val distance = parseDouble(tokens[3].text, "spread distance", location)
    val range = parseDouble(tokens[4].text, "max range", location)
    if (!distance.isFinite() || distance < 0 || !range.isFinite() || range < 1) throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid spread distance or range", location)
    val ceiling = if (under) parseInt(tokens[6].text, "maximum height", location) else Int.MAX_VALUE
    val teams = parseBoolean(tokens[teamIndex].text, "respect teams", location)
    val targets = EntitySelectors.select(world, tokens.last().text, context, location)
    if (targets.isEmpty()) throw CommandFailure("No entities to spread", location)
    val groups =
        targets.groupBy { entity ->
            if (teams) {
                (entity as? SandboxPlayer)?.let { player ->
                    world.teams.values
                        .find { player.name in it.members }
                        ?.name
                }
            } else {
                entity.uuid
            }
        }
    val terrain = world.terrain(context.dimension)
    val candidates =
        terrain.blocks.keys
            .asSequence()
            .filter { pos ->
                pos.y < ceiling && kotlin.math.abs(pos.x + 0.5 - centerX) <= range && kotlin.math.abs(pos.z + 0.5 - centerZ) <= range
            }.groupBy { it.x to it.z }
            .values
            .mapNotNull { column ->
                val top = column.maxBy { it.y }
                if (top.y + 1 > ceiling || !tagContains("block", ResourceLocation.parse("entities_can_teleport_to"), terrain.blocks.getValue(top).id)) {
                    null
                } else {
                    Position(top.x + 0.5, top.y + 1.0, top.z + 0.5)
                }
            }
    val chosen = mutableListOf<Position>()
    for (attempt in 0..31) {
        chosen.clear()
        for (pos in candidates.shuffled(kotlin.random.Random(world.seed + world.gameTime + attempt))) {
            if (chosen.all { kotlin.math.hypot(it.x - pos.x, it.z - pos.z) >= distance }) chosen += pos
            if (chosen.size == groups.size) break
        }
        if (chosen.size == groups.size) break
    }
    if (chosen.size < groups.size) throw CommandFailure("Could not spread entities on safe terrain", location)
    groups.values.zip(chosen).forEach { (group, pos) -> moveEntities(group, pos, null, context.dimension) }
    world.recordOutput("spreadplayers", "data", targets = targets.map { it.scoreHolder }, text = groups.size.toString())
}
