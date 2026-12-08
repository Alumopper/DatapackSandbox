package moe.afox.dpsandbox.core.command

import com.google.gson.JsonObject
import moe.afox.dpsandbox.core.CommandFailure
import moe.afox.dpsandbox.core.CommandToken
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.DiagnosticCode
import moe.afox.dpsandbox.core.EntitySelectors
import moe.afox.dpsandbox.core.ExecutionContext
import moe.afox.dpsandbox.core.JsonValues
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SourceLocation

internal fun DatapackSandbox.executeClientCommand(tokens: List<CommandToken>, context: ExecutionContext, location: SourceLocation?): Int {
    val root = tokens.first().text

    fun invalid(): Nothing = throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid $root arguments", location)
    when (root) {
        "version" -> {
            if (tokens.size != 1) invalid()
            world.recordOutput(root, "data", text = "Minecraft Java ${profile.id} (DatapackSandbox)")
            return 1
        }
        "swing" -> {
            if (tokens.size > 5) invalid()
            val hand = tokens.getOrNull(2)?.text ?: "mainhand"
            val animation = tokens.getOrNull(3)?.text ?: "whack"
            val duration = tokens.getOrNull(4)?.let { parseTime(it.text, location) } ?: 6
            if (hand !in setOf("mainhand", "offhand") || animation !in setOf("none", "whack", "stab") || duration < 1) invalid()
            val targets = EntitySelectors.select(world, tokens.getOrNull(1)?.text ?: "@s", context, location).map { it.scoreHolder }
            if (targets.isEmpty()) throw CommandFailure("No swing targets", location)
            world.recordOutput(
                root,
                "visual",
                targets,
                targets.size.toString(),
                JsonObject().also {
                    it.addProperty("hand", hand)
                    it.addProperty("animation", animation)
                    it.addProperty("duration", duration)
                },
            )
            return targets.size
        }
    }
    requireSize(tokens, 3, "$root <action> <players>", location)
    val action = tokens[1].text
    val players = resolvePlayers(tokens[2].text, location, context).map { it.name }
    if (players.isEmpty()) throw CommandFailure("No target players", location)
    if (root == "dialog") {
        val payload = JsonObject()
        when (action) {
            "show" -> {
                if (tokens.size != 4) invalid()
                val raw = tokens[3].text
                if (raw.startsWith('{')) {
                    payload.add("dialog", JsonValues.parse(raw, location))
                } else {
                    payload.addProperty("dialog", ResourceLocation.parse(raw).toString())
                }
            }
            "clear" -> if (tokens.size != 3) invalid()
            else -> invalid()
        }
        world.recordOutput("$root $action", "visual", players, players.size.toString(), payload)
        return players.size
    }
    if (action == "list") {
        if (tokens.size != 3 || players.size != 1) invalid()
        val effects = world.postEffects[players.single()].orEmpty()
        world.recordOutput("$root list", "data", players, effects.joinToString())
        return effects.size
    }
    if (action !in setOf("add", "remove", "clear") || tokens.size != if (action == "clear") 3 else 4) invalid()
    val effect = tokens.getOrNull(3)?.text?.let(ResourceLocation::parse)
    val changed =
        players.filter { player ->
            when (action) {
                "add" -> world.postEffects.getOrPut(player) { linkedSetOf() }.add(requireNotNull(effect))
                "remove" -> world.postEffects[player]?.remove(effect) == true
                else -> world.postEffects.remove(player)?.isNotEmpty() == true
            }
        }
    if (changed.isEmpty()) throw CommandFailure("No post effects changed", location)
    world.recordOutput("$root $action", "visual", changed, changed.size.toString(), JsonObject().also { if (effect != null) it.addProperty("effect", effect.toString()) })
    return changed.size
}
