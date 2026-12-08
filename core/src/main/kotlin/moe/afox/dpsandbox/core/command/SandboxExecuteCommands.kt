package moe.afox.dpsandbox.core.command
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import moe.afox.dpsandbox.core.BlockPos
import moe.afox.dpsandbox.core.ChunkPos
import moe.afox.dpsandbox.core.CommandCallbacks
import moe.afox.dpsandbox.core.CommandFailure
import moe.afox.dpsandbox.core.CommandToken
import moe.afox.dpsandbox.core.CommandTokenizer
import moe.afox.dpsandbox.core.DataTargetSpec
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.DiagnosticCode
import moe.afox.dpsandbox.core.EntitySelectors
import moe.afox.dpsandbox.core.ExecutionContext
import moe.afox.dpsandbox.core.JsonPaths
import moe.afox.dpsandbox.core.JsonValues
import moe.afox.dpsandbox.core.NbtSchemas
import moe.afox.dpsandbox.core.PredicateContext
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxBlock
import moe.afox.dpsandbox.core.SandboxEntity
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SandboxPlayer
import moe.afox.dpsandbox.core.ScoreKey
import moe.afox.dpsandbox.core.SourceLocation
import moe.afox.dpsandbox.core.SpecialEntitySupport
import moe.afox.dpsandbox.core.TagKey
import moe.afox.dpsandbox.core.WeatherState
import moe.afox.dpsandbox.core.unsupportedFeature
import kotlin.math.floor

private data class ExecuteBranch(
    val context: ExecutionContext,
    val callbacks: CommandCallbacks?,
)

private inline fun List<ExecuteBranch>.move(transform: (ExecutionContext) -> ExecutionContext): List<ExecuteBranch> =
    map { it.copy(context = transform(it.context)) }

private inline fun List<ExecuteBranch>.fork(transform: (ExecutionContext) -> List<ExecutionContext>): List<ExecuteBranch> =
    flatMap { branch -> transform(branch.context).map { branch.copy(context = it) } }

private fun DatapackSandbox.coordinateScale(dimension: ResourceLocation, location: SourceLocation?): Double {
    val definition =
        datapack.rawResources["dimension"]
            ?.get(dimension)
            ?.root
            ?.asJsonObject
    val type = definition?.get("type")?.asString?.let(ResourceLocation::parse) ?: dimension
    val scale =
        datapack.rawResources["dimension_type"]
            ?.get(type)
            ?.root
            ?.asJsonObject
            ?.get("coordinate_scale")
            ?: return if (type == ResourceLocation("minecraft", "the_nether")) 8.0 else 1.0
    return scale.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.takeIf { it.isFinite() && it > 0.0 }
        ?: throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid coordinate_scale for dimension type '$type'", location)
}

internal fun DatapackSandbox.executeExecute(
    command: String,
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
    callbacks: CommandCallbacks?,
): Boolean {
    var index = 1
    var contexts = listOf(ExecuteBranch(context, callbacks))

    while (index < tokens.size) {
        when (tokens[index].text) {
            "run" -> {
                val rest = CommandTokenizer.tailAfter(command, tokens[index])
                return contexts.map { executeOne(rest, location, it.context, it.callbacks) }.any { it }
            }
            "as" -> {
                requireIndex(tokens, index + 1, "execute as <selector>", location)
                contexts =
                    contexts.fork { ctx ->
                        EntitySelectors.select(world, tokens[index + 1].text, ctx, location).map {
                            ctx.copy(entity = it)
                        }
                    }
                index += 2
            }
            "summon" -> {
                requireIndex(tokens, index + 1, "execute summon <entity>", location)
                val summon = "summon ${tokens[index + 1].text}"
                val summonTokens = CommandTokenizer.tokenize(summon, location)
                contexts =
                    contexts.move { ctx ->
                        ctx.copy(entity = executeSummon(summon, summonTokens, location, ctx))
                    }
                index += 2
            }
            "at" -> {
                requireIndex(tokens, index + 1, "execute at <selector>", location)
                contexts =
                    contexts.fork { ctx ->
                        EntitySelectors.select(world, tokens[index + 1].text, ctx, location).map {
                            ctx.copy(position = it.position, dimension = entityDimension(it), yaw = it.yaw, pitch = it.pitch)
                        }
                    }
                index += 2
            }
            "on" -> {
                requireIndex(tokens, index + 1, "execute on <target|attacker|origin>", location)
                val relation = tokens[index + 1].text
                if (relation !in setOf("target", "attacker", "origin", "passengers", "vehicle", "owner", "controller", "leasher")) {
                    unsupportedFeature("Unsupported execute on relation '$relation'", profile.id, location, command)
                }
                contexts =
                    contexts.fork { ctx ->
                        if (relation == "passengers") {
                            val passengers = ctx.entity?.passengers.orEmpty()
                            passengers.mapNotNull { uuid ->
                                world.entities.firstOrNull { it.uuid == uuid }?.let { ctx.copy(entity = it) }
                            }
                        } else {
                            listOfNotNull(SpecialEntitySupport.relation(ctx.entity, relation, world)?.let { ctx.copy(entity = it) })
                        }
                    }
                index += 2
            }
            "positioned" -> {
                requireIndex(tokens, index + 1, "execute positioned <x> <y> <z>|as <selector>", location)
                if (tokens[index + 1].text == "as") {
                    requireIndex(tokens, index + 2, "execute positioned as <selector>", location)
                    contexts =
                        contexts.fork { ctx ->
                            EntitySelectors.select(world, tokens[index + 2].text, ctx, location).map {
                                ctx.copy(position = it.position)
                            }
                        }
                    index += 3
                } else if (tokens[index + 1].text == "over") {
                    requireIndex(tokens, index + 2, "execute positioned over <heightmap>", location)
                    val heightmap = tokens[index + 2].text
                    contexts =
                        contexts.move { ctx ->
                            val y = heightAt(ctx, heightmap, location)
                            ctx.copy(position = ctx.position.copy(y = y.toDouble()))
                        }
                    index += 3
                } else {
                    requireSizeFrom(tokens, index, 4, "execute positioned <x> <y> <z>", location)
                    contexts =
                        contexts.move { ctx ->
                            ctx.copy(position = parsePosition(tokens, index + 1, ctx, location))
                        }
                    index += 4
                }
            }
            "align" -> {
                requireIndex(tokens, index + 1, "execute align <axes>", location)
                val axes = tokens[index + 1].text
                if (axes.isBlank() || axes.any { it !in setOf('x', 'y', 'z') } || axes.toSet().size != axes.length) {
                    throw SandboxException(
                        DiagnosticCode.INPUT_FORMAT,
                        "execute align axes must be a unique combination of x, y, and z",
                        location,
                    )
                }
                contexts =
                    contexts.move { ctx ->
                        var pos = ctx.position
                        if ('x' in axes) pos = pos.copy(x = floor(pos.x))
                        if ('y' in axes) pos = pos.copy(y = floor(pos.y))
                        if ('z' in axes) pos = pos.copy(z = floor(pos.z))
                        ctx.copy(position = pos)
                    }
                index += 2
            }
            "anchored" -> {
                requireIndex(tokens, index + 1, "execute anchored <eyes|feet>", location)
                val anchor = tokens[index + 1].text
                if (anchor !in setOf("eyes", "feet")) {
                    throw SandboxException(DiagnosticCode.INPUT_FORMAT, "execute anchored must be eyes or feet", location)
                }
                contexts = contexts.move { it.copy(anchor = anchor) }
                index += 2
            }
            "facing" -> {
                requireIndex(tokens, index + 1, "execute facing <pos|entity>", location)
                if (tokens[index + 1].text == "entity") {
                    requireSizeFrom(tokens, index, 4, "execute facing entity <target> <eyes|feet>", location)
                    val anchor = tokens[index + 3].text
                    contexts =
                        contexts.fork { ctx ->
                            EntitySelectors.select(world, tokens[index + 2].text, ctx, location).map { target ->
                                ctx.facing(facingPosition(target, anchor, location))
                            }
                        }
                } else {
                    requireSizeFrom(tokens, index, 4, "execute facing <x> <y> <z>", location)
                    contexts =
                        contexts.move { ctx ->
                            ctx.facing(parsePosition(tokens, index + 1, ctx, location))
                        }
                }
                index += 4
            }
            "in" -> {
                requireIndex(tokens, index + 1, "execute in <dimension>", location)
                val dimension = ResourceLocation.parse(tokens[index + 1].text)
                contexts =
                    contexts.move { ctx ->
                        if (ctx.dimension == dimension) {
                            ctx
                        } else {
                            val scale = coordinateScale(ctx.dimension, location) / coordinateScale(dimension, location)
                            ctx.copy(dimension = dimension, position = ctx.position.copy(x = ctx.position.x * scale, z = ctx.position.z * scale))
                        }
                    }
                index += 2
            }
            "rotated" -> {
                requireIndex(tokens, index + 1, "execute rotated <yaw pitch>|as <target>", location)
                if (tokens[index + 1].text == "as") {
                    requireIndex(tokens, index + 2, "execute rotated as <target>", location)
                    contexts =
                        contexts.fork { ctx ->
                            EntitySelectors.select(world, tokens[index + 2].text, ctx, location).map {
                                ctx.copy(yaw = it.yaw, pitch = it.pitch)
                            }
                        }
                } else {
                    requireSizeFrom(tokens, index, 3, "execute rotated <yaw> <pitch>", location)
                    contexts =
                        contexts.move { ctx ->
                            ctx.copy(
                                yaw = parseRotation(tokens[index + 1].text, ctx.yaw, "yaw", location),
                                pitch = parseRotation(tokens[index + 2].text, ctx.pitch, "pitch", location),
                            )
                        }
                }
                index += 3
            }
            "store" -> {
                requireIndex(tokens, index + 2, "execute store <result|success> <target>", location)
                val size =
                    when (tokens[index + 2].text) {
                        "score", "bossbar" -> 5
                        "storage", "entity" -> 7
                        "block" -> 9
                        else -> throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Unknown execute store target", location)
                    }
                requireIndex(tokens, index + size, "execute store must be followed by a condition or command", location)
                contexts =
                    contexts.map { branch ->
                        val store = bindExecuteStore(tokens, index + 1, location, branch.context)
                        val previous = branch.callbacks
                        branch.copy(callbacks = CommandCallbacks(previous?.stores.orEmpty() + store, previous?.onReturn))
                    }
                index += size
            }
            "if", "unless" -> {
                val positive = tokens[index].text == "if"
                val conditionIndex = index + 1
                index = nextConditionIndex(tokens, conditionIndex, location)
                val function = if (tokens[conditionIndex].text == "function") tokens[conditionIndex + 1].text else null
                contexts =
                    contexts.filter { branch ->
                        val count =
                            if (function == null) {
                                conditionResult(tokens, conditionIndex, location, branch.context)
                            } else {
                                val matches = evaluateFunctionCondition(function, branch.context, location) ?: return@filter false
                                1.takeIf { matches }
                            }
                        val passed = (count != null) == positive
                        if (index == tokens.size) {
                            val value = if (passed) count ?: 1 else 0
                            world.recordOutput("execute", "data", text = value.toString())
                            branch.callbacks?.complete(passed, value)
                        }
                        passed
                    }
            }
            else -> unsupportedFeature("Unsupported execute subcommand '${tokens[index].text}'", profile.id, location, command)
        }
    }
    return contexts.isNotEmpty()
}

private fun DatapackSandbox.conditionResult(
    tokens: List<CommandToken>,
    index: Int,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireIndex(tokens, index, "execute if|unless <condition>", location)
    val matches =
        when (tokens[index].text) {
            "entity" -> {
                requireIndex(tokens, index + 1, "execute if entity <selector>", location)
                return EntitySelectors.select(world, tokens[index + 1].text, context, location).size.takeIf { it > 0 }
            }
            "score" -> evaluateScoreCondition(tokens, index, location, context)
            "data" -> return evaluateDataCondition(tokens, index, location, context).takeIf { it > 0 }
            "block" -> {
                requireSizeFrom(tokens, index, 5, "execute if|unless block <pos> <block>", location)
                val pos = parseBlockPos(tokens, index + 1, context, location)
                blockFilter(tokens[index + 4].text, location)(world.terrain(context.dimension).block(pos), pos)
            }
            "stopwatch" -> {
                val raw = tokens[index + 2].text
                val pieces = raw.split("..", limit = 2)

                fun bound(value: String, fallback: Double): Double =
                    if (value.isEmpty()) {
                        fallback
                    } else {
                        value.toDoubleOrNull()?.takeIf { it.isFinite() }
                            ?: throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid stopwatch range '$raw'", location)
                    }
                val low = bound(pieces.first(), Double.NEGATIVE_INFINITY)
                val high = bound(pieces.last(), Double.POSITIVE_INFINITY)
                if (low > high || raw == "..") throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid stopwatch range '$raw'", location)
                stopwatchSeconds(ResourceLocation.parse(tokens[index + 1].text), location) in low..high
            }
            "items", "slots" -> return itemCommands.countSlots(tokens, index, context, location).takeIf { it > 0 }
            "blocks" -> return evaluateBlocksCondition(tokens, index, location, context)
            "predicate" -> {
                requireIndex(tokens, index + 1, "execute if|unless predicate <id>", location)
                val argument = tokens[index + 1].text
                val result =
                    if (argument.startsWith("{")) {
                        predicates.testElement(JsonValues.parse(argument, location), executePredicateContext(context))
                    } else {
                        predicates.test(ResourceLocation.parse(argument), executePredicateContext(context))
                    }
                result
            }
            "dimension" -> {
                requireIndex(tokens, index + 1, "execute if|unless dimension <id>", location)
                context.dimension == ResourceLocation.parse(tokens[index + 1].text)
            }
            "biome" -> {
                requireSizeFrom(tokens, index, 5, "execute if|unless biome <pos> <biome>", location)
                val pos = parseBlockPos(tokens, index + 1, context, location)
                val biome = world.terrain(context.dimension).biomeAt(pos)
                val raw = tokens[index + 4].text
                val id = ResourceLocation.parse(raw.removePrefix("#"))
                biome != null && if (raw.startsWith('#')) tagContains("worldgen/biome", id, biome) else biome == id
            }
            "loaded" -> {
                requireSizeFrom(tokens, index, 4, "execute if|unless loaded <pos>", location)
                val pos = parseBlockPos(tokens, index + 1, context, location)
                val chunk = ChunkPos(Math.floorDiv(pos.x, 16), Math.floorDiv(pos.z, 16))
                val terrain = world.terrain(context.dimension)
                chunk in terrain.forcedChunks ||
                    chunk in terrain.importedChunks ||
                    world.players.values.any {
                        it.dimension == context.dimension && floor(it.position.x / 16).toInt() == chunk.x && floor(it.position.z / 16).toInt() == chunk.z
                    }
            }
            else -> unsupportedFeature("Unsupported execute condition '${tokens[index].text}'", profile.id, location)
        }
    return if (matches) 1 else null
}

internal fun DatapackSandbox.nextConditionIndex(
    tokens: List<CommandToken>,
    index: Int,
    location: SourceLocation?,
): Int {
    requireIndex(tokens, index, "execute if|unless <condition>", location)
    return when (tokens[index].text) {
        "entity", "predicate", "function", "dimension" -> {
            requireIndex(tokens, index + 1, "execute if|unless ${tokens[index].text} <argument>", location)
            index + 2
        }
        "stopwatch" -> {
            requireSizeFrom(tokens, index, 3, "execute if stopwatch <id> <range>", location)
            index + 3
        }
        "slots", "items" -> {
            val size = (if (tokens.getOrNull(index + 1)?.text == "block") 6 else 4) + (if (tokens[index].text == "items") 1 else 0)
            requireSizeFrom(tokens, index, size, "execute if slots/items <source> <slots> [predicate]", location)
            index + size
        }
        "score" -> nextScoreConditionIndex(tokens, index)
        "data" -> {
            val pathIndex = if (tokens.getOrNull(index + 1)?.text == "block") index + 5 else index + 3
            requireIndex(tokens, pathIndex, "execute if data <target> <path>", location)
            pathIndex + 1
        }
        "block", "biome" -> {
            requireSizeFrom(tokens, index, 5, "execute if|unless ${tokens[index].text} <pos> <id>", location)
            index + 5
        }
        "blocks" -> {
            requireSizeFrom(tokens, index, 11, "execute if|unless blocks <begin> <end> <destination> <all|masked>", location)
            index + 11
        }
        "loaded" -> {
            requireSizeFrom(tokens, index, 4, "execute if|unless loaded <pos>", location)
            index + 4
        }
        else -> unsupportedFeature("Unsupported execute condition '${tokens[index].text}'", profile.id, location)
    }
}

private fun DatapackSandbox.evaluateFunctionCondition(
    raw: String,
    context: ExecutionContext,
    location: SourceLocation?,
): Boolean? {
    val ids =
        if (raw.startsWith("#")) {
            resolveFunctionTag(ResourceLocation.parse(raw.removePrefix("#")), location)
        } else {
            listOf(ResourceLocation.parse(raw))
        }
    // An empty tag removes the incoming context before either branch can test a return value.
    if (ids.isEmpty() && profile.id == "26.3") return null
    for (id in ids) {
        val result = runFunction(id, context)
        if (result.returnValue != null) return result.success && result.returnValue != 0
    }
    return false
}

internal fun DatapackSandbox.resolveFunctionTag(
    id: ResourceLocation,
    location: SourceLocation?,
    visited: MutableSet<ResourceLocation> = linkedSetOf(),
): List<ResourceLocation> {
    if (!visited.add(id)) {
        throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Function tag '#$id' contains a cycle", location)
    }
    val definition =
        datapack.tags[TagKey("function", id)]
            ?: datapack.tags[TagKey("functions", id)]
            ?: throw SandboxException(DiagnosticCode.RESOURCE_NOT_FOUND, "Function tag '#$id' was not found", location)
    val functions =
        definition.values.flatMap { value ->
            if (value.id.startsWith("#")) {
                try {
                    resolveFunctionTag(ResourceLocation.parse(value.id.removePrefix("#")), location, visited)
                } catch (error: SandboxException) {
                    if (error.code == DiagnosticCode.RESOURCE_NOT_FOUND && !value.required) emptyList() else throw error
                }
            } else {
                val functionId = ResourceLocation.parse(value.id)
                if (datapack.functions.containsKey(functionId)) {
                    listOf(functionId)
                } else if (!value.required) {
                    emptyList()
                } else {
                    throw SandboxException(
                        DiagnosticCode.RESOURCE_NOT_FOUND,
                        "Function '$functionId' in tag '#$id' was not found",
                        location,
                    )
                }
            }
        }
    visited.remove(id)
    return functions.distinct()
}

internal fun DatapackSandbox.executePredicateContext(context: ExecutionContext): PredicateContext {
    val player = context.entity as? SandboxPlayer
    return PredicateContext(
        world = world,
        origin = context.position,
        dimension = context.dimension,
        thisEntity = context.entity,
        player = player,
        tool = player?.selectedItem,
        weather = currentWeatherState(),
    )
}

internal fun DatapackSandbox.currentWeatherState(): WeatherState =
    WeatherState(raining = world.weather == "rain" || world.weather == "thunder", thundering = world.weather == "thunder")

internal fun DatapackSandbox.entityDimension(entity: SandboxEntity): ResourceLocation = entity.dimension

internal fun DatapackSandbox.evaluateBlocksCondition(
    tokens: List<CommandToken>,
    index: Int,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSizeFrom(tokens, index, 11, "execute if|unless blocks <begin> <end> <destination> <all|masked>", location)
    val from = parseBlockPos(tokens, index + 1, context, location)
    val to = parseBlockPos(tokens, index + 4, context, location)
    val dest = parseBlockPos(tokens, index + 7, context, location)
    val mode = tokens[index + 10].text
    if (mode !in setOf("all", "masked")) {
        unsupportedFeature("Unsupported execute blocks mode '$mode'", profile.id, location)
    }

    val xs = minOf(from.x, to.x)..maxOf(from.x, to.x)
    val ys = minOf(from.y, to.y)..maxOf(from.y, to.y)
    val zs = minOf(from.z, to.z)..maxOf(from.z, to.z)
    val volume = xs.count() * ys.count() * zs.count()
    if (volume > 32768) {
        throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Execute blocks volume $volume exceeds sandbox limit 32768", location)
    }

    var compared = 0
    for ((dx, x) in xs.withIndex()) {
        for ((dy, y) in ys.withIndex()) {
            for ((dz, z) in zs.withIndex()) {
                val source = world.terrain(context.dimension).block(BlockPos(x, y, z))
                if (mode == "masked" && (source == null || source.id == ResourceLocation("minecraft", "air"))) continue
                val target = world.terrain(context.dimension).block(BlockPos(dest.x + dx, dest.y + dy, dest.z + dz))
                if (!sameBlock(source, target)) return null
                compared++
            }
        }
    }
    return compared
}

internal fun DatapackSandbox.sameBlock(
    left: SandboxBlock?,
    right: SandboxBlock?,
): Boolean {
    if (left == null || left.id == ResourceLocation("minecraft", "air")) {
        return right == null || right.id == ResourceLocation("minecraft", "air")
    }
    if (right == null || right.id == ResourceLocation("minecraft", "air")) return false
    return left.id == right.id && left.properties == right.properties && left.nbt == right.nbt
}

internal fun DatapackSandbox.evaluateScoreCondition(
    tokens: List<CommandToken>,
    index: Int,
    location: SourceLocation?,
    context: ExecutionContext,
): Boolean {
    requireSizeFrom(tokens, index, 5, "execute if score <target> <objective> matches <range>", location)
    val targets = scoreTargets(tokens[index + 1].text, context, location)
    if (targets.isEmpty()) return false
    if (targets.size != 1) {
        throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Execute score target must resolve to exactly one score holder", location)
    }
    val target = targets.single()
    val objective = tokens[index + 2].text
    val value = world.scores[ScoreKey(target, objective)] ?: return false
    return when (val operator = tokens[index + 3].text) {
        "matches" -> scoreMatches(value, tokens[index + 4].text, location)
        "=", "<", "<=", ">", ">=" -> {
            requireIndex(tokens, index + 5, "execute if score comparison requires source target and objective", location)
            val otherTargets = scoreTargets(tokens[index + 4].text, context, location)
            if (otherTargets.isEmpty()) return false
            if (otherTargets.size != 1) {
                throw SandboxException(
                    DiagnosticCode.COMMAND_ERROR,
                    "Execute score comparison target must resolve to exactly one score holder",
                    location,
                )
            }
            val otherTarget = otherTargets.single()
            val otherObjective = tokens[index + 5].text
            val other = world.scores[ScoreKey(otherTarget, otherObjective)] ?: return false
            when (operator) {
                "=" -> value == other
                "<" -> value < other
                "<=" -> value <= other
                ">" -> value > other
                else -> value >= other
            }
        }
        else -> unsupportedFeature("Unsupported score condition operator '$operator'", profile.id, location)
    }
}

internal fun DatapackSandbox.nextScoreConditionIndex(
    tokens: List<CommandToken>,
    index: Int,
): Int = if (index + 3 < tokens.size && tokens[index + 3].text == "matches") index + 5 else index + 6

internal fun DatapackSandbox.evaluateDataCondition(
    tokens: List<CommandToken>,
    index: Int,
    location: SourceLocation?,
    context: ExecutionContext,
): Int {
    requireSizeFrom(tokens, index, 4, "execute if data <storage|entity> ...", location)
    val (target, pathIndex) = parseDataTarget(tokens, index + 1, context, location)
    requireIndex(tokens, pathIndex, "execute if data <target> <path>", location)
    return dataTargetNbtValues(target, location).sumOf { JsonPaths.getAll(it, tokens[pathIndex].sourceText).size }
}

internal fun DatapackSandbox.executeData(
    command: String,
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSize(tokens, 3, "data <modify|get|remove> ...", location)
    return when (tokens[1].text) {
        "modify" -> executeDataModify(command, tokens, location, context)
        "merge" -> executeDataMergeResult(command, tokens, location, context)
        "get" -> executeDataGet(tokens, location, context)
        "remove" -> executeDataRemoveResult(tokens, location, context)
        else -> unsupportedFeature("Unsupported data action '${tokens[1].text}'", profile.id, location)
    }
}

internal fun DatapackSandbox.executeDataModify(
    command: String,
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSize(tokens, 6, "data modify <storage|entity|block> <target> <path> <set|merge|append|prepend|insert> ...", location)
    val (target, pathIndex) = parseDataTarget(tokens, 2, context, location)
    requireIndex(tokens, pathIndex + 1, "data modify <target> <path> <operation>", location)
    val path = tokens[pathIndex].sourceText
    val mutation = tokens[pathIndex + 1].text
    val insertIndex =
        if (mutation == "insert") {
            requireIndex(tokens, pathIndex + 3, "data modify ... insert <index> <value|from> ...", location)
            parseInt(tokens[pathIndex + 2].text, "insert index", location)
        } else {
            null
        }
    val sourceKindIndex =
        when (mutation) {
            "set", "merge", "append", "prepend" -> pathIndex + 2
            "insert" -> pathIndex + 3
            else -> unsupportedFeature("Unsupported data modify operation '$mutation'", profile.id, location, command)
        }
    requireIndex(tokens, sourceKindIndex, "data modify ... $mutation <value|from> ...", location)
    val values = readDataModifyValues(command, tokens, sourceKindIndex, context, location)
    if (values.isEmpty()) return null
    val listIndex =
        when (mutation) {
            "prepend" -> 0
            "append" -> -1
            else -> insertIndex
        }
    val liveStorage = (target as? DataTargetSpec.Storage)?.takeIf { profile.id == "26.3" && (mutation == "append" || mutation == "prepend") }
    val before = dataTargetNbtValues(target, location).map { it.deepCopy() }
    var changed = 0
    val applyMutation: (JsonObject) -> Boolean = { targetNbt ->
        changed +=
            when (mutation) {
                "set" -> JsonPaths.setCount(targetNbt, path, values.last())
                "merge" -> JsonPaths.mergeValues(targetNbt, path, values)
                else ->
                    JsonPaths.insertValues(
                        targetNbt,
                        path,
                        checkNotNull(listIndex),
                        values,
                        location,
                        validateAllTargets = liveStorage == null,
                    )
            }
        changed != 0
    }
    if (liveStorage == null) {
        mutateDataTarget(target, location, applyMutation)
    } else {
        // Vanilla keeps mutations to earlier matches if a later list target fails.
        applyMutation(world.storage(liveStorage.id))
    }
    val after = dataTargetNbtValues(target, location).map { it.deepCopy() }
    return recordDataMutationOutputResult(
        "data modify",
        target,
        values.singleOrNull()
            ?: JsonArray().also { array -> values.forEach { array.add(it.deepCopy()) } },
        before,
        after,
        JsonObject().also { details ->
            details.addProperty("operation", mutation)
            details.addProperty("path", path)
            insertIndex?.let { details.addProperty("insertIndex", it) }
        },
        changed,
    ).takeIf { it != 0 }
}

internal fun DatapackSandbox.readDataModifyValues(
    command: String,
    tokens: List<CommandToken>,
    sourceKindIndex: Int,
    context: ExecutionContext,
    location: SourceLocation?,
): List<JsonElement> =
    when (tokens[sourceKindIndex].text) {
        "compute" -> {
            val computed = computeValue(tokens, sourceKindIndex + 1, context, location)
            if (computed.nextIndex != tokens.size) throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Unexpected data compute arguments", location)
            listOf(computed.value)
        }
        "value" -> {
            requireIndex(tokens, sourceKindIndex + 1, "data modify ... value <value>", location)
            listOf(JsonValues.parse(CommandTokenizer.tailFrom(command, tokens[sourceKindIndex + 1]), location))
        }
        "from" -> {
            val (sourceTarget, sourcePathIndex) = parseDataTarget(tokens, sourceKindIndex + 1, context, location)
            val sourcePath = tokens.getOrNull(sourcePathIndex)?.sourceText
            dataTargetNbtValues(sourceTarget, location)
                .firstOrNull()
                ?.let { JsonPaths.getAll(it, sourcePath).map { value -> value.deepCopy() } }
                .orEmpty()
        }
        "string" -> listOf(readDataModifyString(tokens, sourceKindIndex, context, location))
        else -> unsupportedFeature("Unsupported data modify source '${tokens[sourceKindIndex].text}'", profile.id, location, command)
    }

internal fun DatapackSandbox.readDataModifyString(
    tokens: List<CommandToken>,
    sourceKindIndex: Int,
    context: ExecutionContext,
    location: SourceLocation?,
): JsonPrimitive {
    val (sourceTarget, sourcePathIndex) = parseDataTarget(tokens, sourceKindIndex + 1, context, location)
    requireIndex(tokens, sourcePathIndex, "data modify ... string <source> <path> [start] [end]", location)
    val source =
        dataTargetNbtValues(sourceTarget, location)
            .firstOrNull()
            ?.let { JsonPaths.get(it, tokens[sourcePathIndex].sourceText) }
            ?: throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Data modify string source did not resolve", location)
    if (!source.isJsonPrimitive) {
        throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Data modify string source must be a primitive value", location)
    }
    val text = source.asJsonPrimitive.asString
    val start = tokens.getOrNull(sourcePathIndex + 1)?.text?.let { parseInt(it, "string start", location) } ?: 0
    val end = tokens.getOrNull(sourcePathIndex + 2)?.text?.let { parseInt(it, "string end", location) } ?: text.length
    return JsonPrimitive(sliceString(text, start, end, location))
}

internal fun DatapackSandbox.sliceString(
    text: String,
    rawStart: Int,
    rawEnd: Int,
    location: SourceLocation?,
): String {
    val start = normalizeStringIndex(rawStart, text.length)
    val end = normalizeStringIndex(rawEnd, text.length)
    if (start > end) {
        throw SandboxException(DiagnosticCode.INPUT_FORMAT, "String slice start $rawStart is after end $rawEnd", location)
    }
    return text.substring(start, end)
}

internal fun DatapackSandbox.normalizeStringIndex(
    index: Int,
    length: Int,
): Int = (if (index < 0) length + index else index).coerceIn(0, length)

internal fun DatapackSandbox.executeDataMerge(
    command: String,
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
) {
    executeDataMergeResult(command, tokens, location, context)
}

private fun DatapackSandbox.executeDataMergeResult(
    command: String,
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSize(tokens, 4, "data merge <storage|entity|block> <target> <nbt>", location)
    val (target, valueIndex) = parseDataTarget(tokens, 2, context, location)
    requireIndex(tokens, valueIndex, "data merge <target> <nbt>", location)
    val value = JsonValues.parse(CommandTokenizer.tailFrom(command, tokens[valueIndex]), location)
    val before = dataTargetNbtValues(target, location).map { it.deepCopy() }
    mutateDataTarget(target, location) { JsonPaths.mergeValues(it, null, listOf(value)) != 0 }
    val after = dataTargetNbtValues(target, location).map { it.deepCopy() }
    return recordDataMutationOutputResult("data merge", target, value, before, after).takeIf { it != 0 }
}

internal fun DatapackSandbox.executeDataGet(
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSize(tokens, 3, "data get <storage|entity|block> <target> [path] [scale]", location)
    val (target, pathIndex) = parseDataTarget(tokens, 2, context, location)
    val path = tokens.getOrNull(pathIndex)?.sourceText
    val value = dataTargetNbtValues(target, location).singleOrNull()?.let { JsonPaths.getAll(it, path).singleOrNull() }
    val scale = if (path != null) tokens.getOrNull(pathIndex + 1)?.text?.let { parseDouble(it, "data get scale", location) } else null
    if (value == null) return null
    val output = if (scale == null) value else scaleDataGetResult(value, scale, location)
    world.recordOutput("get", "data", text = JsonValues.render(output), payload = output)
    return when {
        path == null -> 1
        output.isJsonArray -> output.asJsonArray.size()
        output.isJsonObject -> output.asJsonObject.size()
        output.asJsonPrimitive.isNumber -> floor(output.asDouble).toInt()
        output.asJsonPrimitive.isBoolean -> if (output.asBoolean) 1 else 0
        else -> output.asString.length
    }
}

internal fun DatapackSandbox.scaleDataGetResult(
    value: JsonElement,
    scale: Double,
    location: SourceLocation?,
): JsonPrimitive {
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) {
        throw CommandFailure("data get scale requires a numeric value", location)
    }
    return JsonPrimitive(value.asDouble * scale)
}

internal fun DatapackSandbox.executeDataRemove(
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
) {
    executeDataRemoveResult(tokens, location, context)
}

private fun DatapackSandbox.executeDataRemoveResult(
    tokens: List<CommandToken>,
    location: SourceLocation?,
    context: ExecutionContext,
): Int? {
    requireSize(tokens, 4, "data remove <storage|entity|block> <target> <path>", location)
    val (target, pathIndex) = parseDataTarget(tokens, 2, context, location)
    requireIndex(tokens, pathIndex, "data remove <target> <path>", location)
    val path = tokens[pathIndex].sourceText
    val before = dataTargetNbtValues(target, location).map { it.deepCopy() }
    var removed = 0
    mutateDataTarget(target, location) {
        removed = JsonPaths.removeCount(it, path)
        removed > 0
    }
    val after = dataTargetNbtValues(target, location).map { it.deepCopy() }
    return recordDataMutationOutputResult(
        "data remove",
        target,
        null,
        before,
        after,
        JsonObject().also { details ->
            details.addProperty("operation", "remove")
            details.addProperty("path", path)
        },
        removed,
    ).takeIf { it != 0 }
}

internal fun DatapackSandbox.parseDataTarget(
    tokens: List<CommandToken>,
    index: Int,
    context: ExecutionContext,
    location: SourceLocation?,
): Pair<DataTargetSpec, Int> {
    requireIndex(tokens, index, "data target", location)
    return when (tokens[index].text) {
        "storage" -> {
            requireIndex(tokens, index + 1, "data storage <id>", location)
            DataTargetSpec.Storage(ResourceLocation.parse(tokens[index + 1].text)) to index + 2
        }
        "entity" -> {
            requireIndex(tokens, index + 1, "data entity <target>", location)
            val selected = EntitySelectors.select(world, tokens[index + 1].text, context, location)
            if (selected.size > 1) throw CommandFailure("data entity requires exactly one target", location)
            DataTargetSpec.Entities(selected) to index + 2
        }
        "block" -> {
            requireSizeFrom(tokens, index, 4, "data block <x> <y> <z>", location)
            DataTargetSpec.Block(parseBlockPos(tokens, index + 1, context, location), context.dimension) to index + 4
        }
        else -> unsupportedFeature("Unsupported data target '${tokens[index].text}'", profile.id, location)
    }
}

internal fun DatapackSandbox.dataTargetNbtValues(
    target: DataTargetSpec,
    location: SourceLocation?,
): List<JsonObject> =
    when (target) {
        is DataTargetSpec.Storage -> listOf(world.storage(target.id))
        is DataTargetSpec.Entities -> target.entities.map { NbtSchemas.liveEntityNbt(it, world, profile, location) }
        is DataTargetSpec.Block -> {
            val block = world.terrain(target.dimension).requireBlock(target.pos)
            if (!NbtSchemas.hasBlockEntity(block, profile)) {
                throw CommandFailure("Block ${block.id} at ${target.pos} does not expose block entity NBT", location)
            }
            listOf(block.fullNbt(target.pos, profile, location))
        }
    }

internal fun DatapackSandbox.recordDataMutationOutput(
    command: String,
    target: DataTargetSpec,
    value: JsonElement?,
    before: List<JsonObject>,
    after: List<JsonObject>,
    details: JsonObject? = null,
) {
    recordDataMutationOutputResult(command, target, value, before, after, details)
}

private fun DatapackSandbox.recordDataMutationOutputResult(
    command: String,
    target: DataTargetSpec,
    value: JsonElement?,
    before: List<JsonObject>,
    after: List<JsonObject>,
    details: JsonObject? = null,
    changed: Int = before.zip(after).count { (old, new) -> old != new },
): Int {
    val targetNames = dataTargetNames(target)
    world.recordOutput(
        command,
        "data",
        targets = targetNames,
        text = changed.toString(),
        payload =
            JsonObject().also { payload ->
                payload.addProperty("targetKind", dataTargetKind(target))
                payload.addProperty("count", after.size)
                payload.addProperty("changed", changed)
                payload.add("targets", JsonArray().also { array -> targetNames.forEach { array.add(it) } })
                value?.let { payload.add("value", it.deepCopy()) }
                details?.let { payload.add("details", it) }
                payload.add(
                    "results",
                    JsonArray().also { results ->
                        after.forEachIndexed { index, afterValue ->
                            val beforeValue = before.getOrNull(index)
                            results.add(
                                JsonObject().also { entry ->
                                    entry.addProperty("target", targetNames.getOrElse(index) { index.toString() })
                                    beforeValue?.let { entry.add("before", it.deepCopy()) }
                                    entry.add("after", afterValue.deepCopy())
                                    entry.addProperty("changed", beforeValue != afterValue)
                                },
                            )
                        }
                    },
                )
            },
    )
    return changed
}

internal fun DatapackSandbox.dataTargetKind(target: DataTargetSpec): String =
    when (target) {
        is DataTargetSpec.Storage -> "storage"
        is DataTargetSpec.Entities -> "entity"
        is DataTargetSpec.Block -> "block"
    }

internal fun DatapackSandbox.dataTargetNames(target: DataTargetSpec): List<String> =
    when (target) {
        is DataTargetSpec.Storage -> listOf(target.id.toString())
        is DataTargetSpec.Entities -> target.entities.map { it.scoreHolder }
        is DataTargetSpec.Block -> listOf(target.pos.toString())
    }

internal fun DatapackSandbox.mutateDataTarget(
    target: DataTargetSpec,
    location: SourceLocation?,
    mutation: (JsonObject) -> Boolean,
) {
    when (target) {
        is DataTargetSpec.Storage -> {
            val storage = world.storage(target.id)
            val updated = storage.deepCopy()
            if (!mutation(updated)) return
            storage.entrySet().clear()
            updated.entrySet().forEach { (key, value) -> storage.add(key, value) }
        }
        is DataTargetSpec.Block -> {
            val block = world.terrain(target.dimension).requireBlock(target.pos)
            val updated = block.fullNbt(target.pos, profile, location)
            if (!mutation(updated)) return
            block.writeFullNbt(target.pos, profile, updated, location)
        }
        is DataTargetSpec.Entities ->
            target.entities.forEach { entity ->
                if (entity is SandboxPlayer) {
                    throw SandboxException(
                        DiagnosticCode.COMMAND_ERROR,
                        "Player NBT is read-only in this sandbox; use player events or movement commands",
                        location,
                    )
                }
                val updated = entity.fullNbt(profile, location)
                if (!mutation(updated)) return@forEach
                entity.writeFullNbt(profile, updated, location)
            }
    }
}
