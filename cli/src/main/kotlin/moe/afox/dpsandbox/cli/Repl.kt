package moe.afox.dpsandbox.cli

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import moe.afox.dpsandbox.core.BlockPos
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.ExecutionResult
import moe.afox.dpsandbox.core.ItemStack
import moe.afox.dpsandbox.core.JsonPaths
import moe.afox.dpsandbox.core.JsonValues
import moe.afox.dpsandbox.core.PlayerEffect
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxBlock
import moe.afox.dpsandbox.core.SandboxBossbar
import moe.afox.dpsandbox.core.SandboxEntity
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SandboxPlayer
import moe.afox.dpsandbox.core.SandboxTeam
import moe.afox.dpsandbox.core.SandboxWorld
import moe.afox.dpsandbox.core.SnapshotDiff
import moe.afox.dpsandbox.core.UnsupportedFeatureMode
import moe.afox.dpsandbox.core.createSandbox
import moe.afox.dpsandbox.core.toPlayerJson
import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.UserInterruptException
import org.jline.terminal.TerminalBuilder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

class Repl(
    private val version: String,
    private val packs: List<Path>,
    private val watch: Boolean = false,
    private val unsupportedFeatureMode: UnsupportedFeatureMode = UnsupportedFeatureMode.WARN,
    initialSandbox: DatapackSandbox? = null,
) : AutoCloseable {
    private var sandbox: DatapackSandbox = initialSandbox ?: createSandbox(version, packs, unsupportedFeatureMode = unsupportedFeatureMode)
    private var outputCursor = sandbox.world.outputs.size
    private var traceCursor = sandbox.world.traces.size
    private var traceEnabled = false
    private var costEnabled = false
    private var costClient = CostEstimatorClient()
    private var costKnobs = CostKnobs()
    private var costFormat = CostFormat.DEFAULT
    private var lastCommandLine: String? = null
    private var lastBeforeSnapshot: JsonObject? = null
    private var lastAfterSnapshot: JsonObject? = null
    private var packStamp = fingerprintPacks()

    constructor(sandbox: DatapackSandbox) : this(sandbox.profile.id, emptyList(), false, sandbox.unsupportedFeatureMode, sandbox)

    internal fun configureCost(
        enabled: Boolean,
        bundle: Path?,
        python: String?,
        knobs: CostKnobs,
        format: CostFormat,
    ): Repl {
        costClient.close()
        costClient = CostEstimatorClient(bundle, python)
        costEnabled = enabled
        costKnobs = knobs
        costFormat = format
        return this
    }

    fun run() {
        try {
            if (System.console() == null) {
                runDumb()
            } else {
                runInteractive()
            }
        } finally {
            close()
        }
    }

    override fun close() = costClient.close()

    private fun runInteractive() {
        TerminalBuilder.builder().system(true).build().use { terminal ->
            val completer = DpsCompleter { sandbox }
            val reader =
                LineReaderBuilder
                    .builder()
                    .terminal(terminal)
                    .completer(completer)
                    .highlighter(DpsHighlighter { sandbox.profile })
                    .variable(LineReader.HISTORY_FILE, Path.of(".dps_history"))
                    .option(LineReader.Option.AUTO_MENU, true)
                    .option(LineReader.Option.AUTO_LIST, true)
                    .option(LineReader.Option.AUTO_MENU_LIST, true)
                    .build()

            runCatching { DpsInlineHints.install(reader, completer) }

            terminal.writer().println(dashboard())
            terminal.writer().flush()

            while (true) {
                val line =
                    try {
                        reader.readLine(prompt())
                    } catch (_: UserInterruptException) {
                        terminal.writer().println()
                        terminal.writer().flush()
                        break
                    } catch (_: EndOfFileException) {
                        break
                    }
                if (!handle(line.trim())) break
            }
        }
    }

    private fun runDumb() {
        println(dashboard())
        while (true) {
            print(prompt())
            val line = readlnOrNull() ?: break
            val keepGoing = handle(line.trim())
            if (!keepGoing) break
        }
    }

    private fun prompt(): String = ReplPresentation.prompt(sandbox.profile.id, watch, traceEnabled, costEnabled)

    fun handle(line: String): Boolean {
        if (line.isBlank()) return true
        if (watch && !line.startsWith("reload")) reloadIfChanged()

        val parts = line.split(Regex("\\s+"))
        var keepGoing = true
        val outputBefore = sandbox.world.outputs.size
        val beforeSnapshot = sandbox.snapshotJson()
        var trackLast = false
        var estimate: String? = null
        try {
            when (parts[0]) {
                "exit", "quit" -> keepGoing = false
                "help" -> printHelp(parts.getOrNull(1))
                "status" -> println(dashboard())
                "reload" -> reload()
                "load" -> {
                    if (parts.getOrNull(1) == "fixture") {
                        trackLast = true
                        loadFixture(parts.getOrNull(2) ?: throw IllegalArgumentException("fixture file is required"))
                    } else {
                        trackLast = true
                        estimate = inlineCost("function #minecraft:load", empty = sandbox.datapack.loadFunctions.isEmpty())
                        printCommandResult("load", sandbox.runLoad(), outputBefore, estimate)
                    }
                }
                "tick" -> {
                    val count = parts.getOrNull(1)?.toIntOrNull() ?: 1
                    trackLast = true
                    estimate = inlineCost("function #minecraft:tick", count, sandbox.datapack.tickFunctions.isEmpty())
                    printCommandResult("tick $count", sandbox.runTicks(count), outputBefore, estimate)
                }
                "function" -> {
                    val id = parts.getOrNull(1) ?: throw IllegalArgumentException("function id is required")
                    trackLast = true
                    val command = if (parts.size == 2) "function $id" else line
                    estimate = inlineCost(command)
                    val result = if (parts.size == 2) sandbox.runFunction(id) else sandbox.executeCommand(command)
                    printCommandResult(command, result, outputBefore, estimate)
                }
                "player" -> {
                    val name = parts.getOrNull(1) ?: throw IllegalArgumentException("player name is required")
                    trackLast = true
                    sandbox.createPlayer(name)
                    printManualResult("player $name", "created/reused player")
                }
                "event" -> {
                    trackLast = true
                    runEvent(parts, outputBefore)
                }
                "trace" -> trace(parts.drop(1))
                "cost" -> cost(line.substring(4).trim())
                "diff" -> {
                    if (parts.getOrNull(1) == "last") printLastDiff() else println("Usage: diff last")
                }
                "rerun" -> {
                    if (parts.getOrNull(1) == "last") rerunLast() else println("Usage: rerun last")
                }
                "reset" -> {
                    if (parts.getOrNull(1) == "world") {
                        trackLast = true
                        resetWorld()
                    } else {
                        println("Usage: reset world")
                    }
                }
                "inspect" -> inspect(parts.drop(1))
                "snapshot" -> snapshot(parts.getOrNull(1))
                else -> {
                    trackLast = true
                    estimate = inlineCost(line)
                    printCommandResult(line, sandbox.executeCommand(line), outputBefore, estimate)
                }
            }
        } catch (error: SandboxException) {
            println(ConsoleStyle.diagnostic(error.render()) + estimate?.let { " ($it)" }.orEmpty())
        } catch (error: Exception) {
            println(ConsoleStyle.red("ERROR: ${error.message}") + estimate?.let { " ($it)" }.orEmpty())
        } finally {
            if (trackLast) {
                lastCommandLine = line
                lastBeforeSnapshot = beforeSnapshot
                lastAfterSnapshot = sandbox.snapshotJson()
            }
            printNewOutputs()
            printNewTraces()
        }
        return keepGoing
    }

    private fun printCommandResult(
        label: String,
        result: ExecutionResult,
        outputBefore: Int,
        estimate: String? = null,
    ) {
        val newOutputs = sandbox.world.outputs.size - outputBefore
        val outputText = if (newOutputs > 0) ", outputs=+$newOutputs" else ""
        val costText = estimate?.let { ", $it" }.orEmpty()
        println(ReplPresentation.success(label, "commands=${result.commandsExecuted}, gameTime=${sandbox.world.gameTime}$outputText$costText"))
    }

    private fun estimate(
        command: String,
        symbolic: Boolean = false,
    ): CostEstimate =
        costClient.estimate(
            command = command,
            packs = packs,
            knobs = costKnobs.forWorld(sandbox, command),
            symbolic = symbolic,
        )

    private fun inlineCost(
        command: String,
        repetitions: Int = 1,
        empty: Boolean = false,
    ): String? {
        if (!costEnabled || repetitions < 0) return null
        return try {
            val prediction = if (empty || repetitions == 0) CostEstimate.zero() else estimate(command)
            prediction.inline(repetitions, costFormat)
        } catch (error: CostEstimationException) {
            "est_cost=unavailable (${error.message})"
        }
    }

    private fun cost(input: String) {
        when {
            input == "on" || input == "off" -> {
                costEnabled = input == "on"
                printManualResult("cost $input", "state=$input")
            }
            input.isEmpty() || input == "status" -> printManualResult("cost status", "state=${if (costEnabled) "on" else "off"}")
            input.takeWhile { !it.isWhitespace() } == "format" -> changeCostFormat(input.drop("format".length).trim())
            else -> {
                val command =
                    when (input) {
                        "tick" -> "function #minecraft:tick"
                        "load" -> "function #minecraft:load"
                        else -> input
                    }
                val empty =
                    (input == "tick" && sandbox.datapack.tickFunctions.isEmpty()) ||
                        (input == "load" && sandbox.datapack.loadFunctions.isEmpty())
                try {
                    val prediction = if (empty) CostEstimate.zero(symbolic = true) else estimate(command, symbolic = true)
                    println(prediction.detailed())
                } catch (error: CostEstimationException) {
                    println(ReplPresentation.warning("Cost estimate unavailable. ${error.message}"))
                }
            }
        }
    }

    private fun changeCostFormat(input: String) {
        if (input.isNotEmpty()) {
            val quote = input.first()
            val spec =
                if (quote == '"' || quote == '\'') {
                    require(input.length >= 2 && input.last() == quote) { "Unclosed quote in cost format" }
                    input.substring(1, input.lastIndex)
                } else {
                    input
                }
            costFormat = CostFormat.parse(spec)
        }
        printManualResult("cost format", "format=${costFormat.spec}")
        if (input.isEmpty()) println(CostFormat.supportedFormats)
    }

    private fun printManualResult(
        label: String,
        detail: String,
    ) {
        println(ReplPresentation.success(label, detail))
    }

    private fun printHelp(command: String?) {
        val text =
            when (command) {
                null -> helpText()
                "reload" -> "reload - reload datapack files from disk while keeping the in-memory world state"
                "event" -> eventHelp()
                "trace" -> "trace <on|off|status> - print command trace events produced after trace is enabled"
                "cost" -> ReplPresentation.costHelp()
                "diff" -> "diff last - print the snapshot diff for the last executed world-changing command"
                "rerun" -> "rerun last - run the last executed world-changing command again"
                "reset" -> "reset world - replace the current world with a fresh sparse world"
                "load" -> "load - run #minecraft:load; load fixture <file> - apply a manifest-style world fixture JSON"
                "tellraw" -> "tellraw <targets> <message-json> - record a chat output event from a JSON text component"
                "title" -> "title <targets> <title|subtitle|actionbar|clear|reset|times> ... - record title output events"
                "inspect" -> inspectUsage()
                else -> "No detailed help for '$command'. Try TAB for available forms."
            }
        println(if (command == null) text else ReplPresentation.detailHelp(command, text))
    }

    private fun eventHelp(): String =
        """
        event player <name> <type> [id] [detail/action|x y z|pos=x,y,z]
        Injects a sandbox player behavior event. It is not a vanilla command; it drives advancement triggers, predicate context, and rewards.
        Examples:
          event player Steve item_used minecraft:carrot_on_a_stick
          event player Steve killed_entity minecraft:zombie
          event player Steve placed_block minecraft:oak_log 0 64 0
          event player Steve block_broken minecraft:oak_log pos=0,64,0
          event player Steve changed_dimension minecraft:overworld minecraft:the_nether
          event player Steve key_input key.jump
          event player Steve mouse_input left
        Use inspect player Steve, inspect advancement-progress Steve, inspect recipes Steve, and inspect outputs after dispatching events.
        """.trimIndent()

    private fun helpText(): String = ReplPresentation.help()

    private fun dashboard(): String =
        ReplPresentation.dashboard(
            version = sandbox.profile.id,
            packs = packs.size,
            watch = watch,
            trace = traceEnabled,
            gameTime = sandbox.world.gameTime,
            players = sandbox.world.players.size,
            entities = sandbox.world.entities.size,
            cost = costEnabled,
        )

    private fun inspectUsage(): String =
        "inspect <world|worldborder|score|storage|gamerule|random|schedule|forced-chunks|scoreboard|team|bossbar|entity|entities|block|blocks|biome|biomes|player|item|items|recipes|advancement-progress|loot|predicate|advancement|recipe|item_modifier|raw|tags|resources|registry [group]|outputs|event-traces>"

    private fun reload() {
        if (packs.isEmpty()) {
            println(ReplPresentation.warning("reload is unavailable because this REPL was created from an existing sandbox instance"))
            return
        }
        sandbox = createSandbox(version, packs, sandbox.world, unsupportedFeatureMode = unsupportedFeatureMode, limits = sandbox.limits)
        packStamp = fingerprintPacks()
        println(
            ConsoleStyle.green(
                "reloaded packs: functions=${sandbox.datapack.functions.size} loot=${sandbox.datapack.lootTables.size} predicates=${sandbox.datapack.predicates.size} advancements=${sandbox.datapack.advancements.size} recipes=${sandbox.datapack.recipes.size} itemModifiers=${sandbox.datapack.itemModifiers.size} raw=${sandbox.datapack.rawResources.values.sumOf {
                    it.size
                }} tags=${sandbox.datapack.tags.size}",
            ),
        )
    }

    private fun reloadIfChanged() {
        val current = fingerprintPacks()
        if (current > packStamp) {
            try {
                sandbox =
                    createSandbox(version, packs, sandbox.world, unsupportedFeatureMode = unsupportedFeatureMode, limits = sandbox.limits)
                packStamp = current
                println(ReplPresentation.warning("packs changed; reloaded"))
            } catch (error: SandboxException) {
                println(ConsoleStyle.diagnostic(error.render()))
            }
        }
    }

    private fun trace(args: List<String>) {
        when (args.firstOrNull() ?: "status") {
            "on" -> {
                traceEnabled = true
                traceCursor = sandbox.world.traces.size
                printManualResult("trace on", "new command trace events will be printed")
            }
            "off" -> {
                traceEnabled = false
                printManualResult("trace off", "trace printing disabled")
            }
            "status" -> {
                val state = if (traceEnabled) "on" else "off"
                printManualResult("trace status", "state=$state total=${sandbox.world.traces.size}")
            }
            else -> println("Usage: trace <on|off|status>")
        }
    }

    private fun printLastDiff() {
        val before = lastBeforeSnapshot
        val after = lastAfterSnapshot
        if (before == null || after == null) {
            println("<no previous command>")
            return
        }
        println(SnapshotDiff.render(SnapshotDiff.stateDiff(before, after)))
    }

    private fun rerunLast() {
        val command = lastCommandLine
        if (command == null) {
            println("<no previous command>")
            return
        }
        println(ConsoleStyle.dim("rerun: $command"))
        handle(command)
    }

    private fun resetWorld() {
        val world = SandboxWorld().also { it.createPlayer("Steve") }
        sandbox = DatapackSandbox(sandbox.profile, sandbox.datapack, world, sandbox.unsupportedFeatureMode, sandbox.limits)
        outputCursor = sandbox.world.outputs.size
        traceCursor = sandbox.world.traces.size
        printManualResult("reset world", "gameTime=${sandbox.world.gameTime}, players=${sandbox.world.players.keys.joinToString()}")
    }

    private fun loadFixture(fileName: String) {
        val file = Path.of(fileName)
        val root = parseJsonObject(Files.readString(file, StandardCharsets.UTF_8), "fixture $file")
        val world =
            when {
                !root.has("world") -> root
                root.get("world").isJsonObject -> root.getAsJsonObject("world")
                else -> throw IllegalArgumentException("fixture file contains non-object world")
            }
        ManifestWorldSetup.apply(world, sandbox, file.parent ?: Path.of("."))
        printManualResult("load fixture $file", "applied")
    }

    private fun parseJsonObject(
        raw: String,
        label: String,
    ): JsonObject =
        try {
            val parsed = JsonParser.parseString(raw)
            if (!parsed.isJsonObject) throw IllegalArgumentException("$label must be a JSON object")
            parsed.asJsonObject
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid JSON for $label: ${error.message}", error)
        }

    private fun inspect(args: List<String>) {
        when (args.firstOrNull()) {
            "world" -> inspectWorld()
            "worldborder", "world-border", "border" -> inspectWorldBorder()
            "score" -> {
                if (args.size >= 3) {
                    println(sandbox.world.getScore(args[1], args[2]))
                } else {
                    sandbox.world.scores.toSortedMap().forEach { (key, value) ->
                        println("${key.objective} ${key.target} = $value")
                    }
                }
            }
            "storage" -> {
                if (args.size >= 3) {
                    val value = sandbox.world.storages[ResourceLocation.parse(args[1])]?.let { JsonPaths.get(it, args[2]) }
                    println(value?.let(JsonValues::render) ?: "<missing>")
                } else {
                    sandbox.world.storages.toSortedMap().forEach { (id, value) ->
                        println("$id = ${JsonValues.render(value)}")
                    }
                }
            }
            "gamerule", "gamerules" -> {
                val name = args.getOrNull(1)
                if (name == null) {
                    sandbox.world.gamerules.toSortedMap().forEach { (rule, value) ->
                        println("gamerule $rule = $value")
                    }
                } else {
                    println(sandbox.world.gamerules[name] ?: "<missing>")
                }
            }
            "random", "random-sequence", "random-sequences" -> {
                val name = args.getOrNull(1)
                if (name == null) {
                    sandbox.world.randomSequences.toSortedMap().forEach { (sequence, state) ->
                        println("$sequence = $state")
                    }
                } else {
                    println(sandbox.world.randomSequences[name]?.toString() ?: "<missing>")
                }
            }
            "schedule", "scheduled", "scheduled-functions", "scheduled_functions" -> {
                sandbox.world.scheduledFunctions
                    .sortedWith(compareBy({ it.dueTick }, { it.id.toString() }))
                    .forEach { scheduled ->
                        val remaining = (scheduled.dueTick - sandbox.world.gameTime).coerceAtLeast(0)
                        println("scheduled ${scheduled.id} dueTick=${scheduled.dueTick} remaining=$remaining")
                    }
            }
            "forced-chunks", "forced_chunks", "forceload", "force-loaded", "force_loaded" -> {
                println("forcedChunks count=${sandbox.world.forcedChunks.size}")
                sandbox.world.forcedChunks.sorted().forEach { chunk ->
                    println("forcedChunk ${chunk.x},${chunk.z}")
                }
            }
            "scoreboard" -> inspectScoreboard(args)
            "team", "teams" -> inspectTeams(args)
            "bossbar", "bossbars" -> inspectBossbars(args)
            "entity", "entities" -> inspectEntities(args)
            "block", "blocks" -> inspectBlocks(args)
            "biome", "biomes" -> inspectBiomes(args)
            "player" -> {
                val name = args.getOrNull(1)
                val players = if (name == null) sandbox.world.players.values else listOf(sandbox.world.requirePlayer(name))
                players.forEach { println(JsonValues.render(it.toPlayerJson(sandbox.profile))) }
            }
            "item", "items", "inventory" -> inspectPlayerItems(args)
            "recipes", "recipe-book", "player-recipes" -> inspectPlayerRecipes(args)
            "advancement-progress", "advancements-progress", "player-advancements" -> inspectAdvancementProgress(args)
            "loot" ->
                sandbox.datapack.lootTables.keys
                    .forEach { println(it) }
            "predicate" ->
                sandbox.datapack.predicates.keys
                    .forEach { println(it) }
            "advancement" ->
                sandbox.datapack.advancements.keys
                    .forEach { println(it) }
            "recipe" ->
                sandbox.datapack.recipes.keys
                    .forEach { println(it) }
            "item_modifier", "item-modifier" ->
                sandbox.datapack.itemModifiers.keys
                    .forEach { println(it) }
            "raw", "raw_resource", "raw-resource" -> inspectRawResource(args)
            "tag", "tags" -> {
                val registryFilter = args.getOrNull(1)
                sandbox.datapack.tags
                    .toSortedMap()
                    .filterKeys { registryFilter == null || it.registry == registryFilter }
                    .forEach { (key, tag) ->
                        val values =
                            tag.values.joinToString(prefix = "[", postfix = "]") { value ->
                                if (value.required) value.id else "${value.id}?"
                            }
                        println("${key.registry} ${key.id} replace=${tag.replace} values=$values")
                    }
            }
            "resource", "resources" -> {
                val typeFilter = args.getOrNull(1)
                ResourceSummaryRenderer.print(sandbox.profile.id, ManifestRunner.summarizeResources(sandbox))
                inspectResourceIndex(typeFilter)
            }
            "registry" -> inspectRegistry(args)
            "outputs" -> OutputRenderer.print(sandbox.world.outputs)
            "event-traces", "event_traces", "player-event-traces", "player_event_traces" -> {
                sandbox.world.playerEventTraces.forEach { println(JsonValues.render(it.toJson())) }
            }
            else -> println("Usage: ${inspectUsage()}")
        }
    }

    private fun inspectWorld() {
        val world = sandbox.world
        val spawn = world.worldSpawn
        println(
            "world gameTime=${world.gameTime} dayTime=${world.dayTime} weather=${world.weather} weatherDuration=${world.weatherDuration} difficulty=${world.difficulty} defaultGameMode=${world.defaultGameMode} seed=${world.seed}",
        )
        println(
            "worldSpawn x=${spawn.position.x} y=${spawn.position.y} z=${spawn.position.z} dimension=${spawn.dimension} angle=${spawn.angle ?: "<unset>"} forced=${spawn.forced}",
        )
        println("tick rate=${world.tickRate} frozen=${world.tickFrozen}")
        printWorldBorder()
    }

    private fun inspectWorldBorder() {
        printWorldBorder()
    }

    private fun printWorldBorder() {
        val border = sandbox.world.worldBorder
        println(
            "worldBorder center=${border.centerX},${border.centerZ} size=${border.size} targetSize=${border.targetSize} lerpTimeSeconds=${border.lerpTimeSeconds} damageBuffer=${border.damageBuffer} damageAmount=${border.damageAmount} warningDistance=${border.warningDistance} warningTime=${border.warningTime}",
        )
    }

    private fun inspectScoreboard(args: List<String>) {
        when (args.getOrNull(1)) {
            null, "objectives" -> {
                sandbox.world.objectives.toSortedMap().forEach { (name, criteria) ->
                    val metadata = sandbox.world.scoreboardObjectiveMetadata[name]
                    println(
                        "objective $name criteria=$criteria displayName=${metadata?.displayName ?: name} renderType=${metadata?.renderType ?: "integer"} displayAutoUpdate=${metadata?.displayAutoUpdate ?: true}",
                    )
                }
                if (args.getOrNull(1) == null && sandbox.world.scoreboardDisplays.isNotEmpty()) {
                    sandbox.world.scoreboardDisplays.toSortedMap().forEach { (slot, objective) ->
                        println("display $slot = $objective")
                    }
                }
            }
            "displays", "display" -> {
                sandbox.world.scoreboardDisplays.toSortedMap().forEach { (slot, objective) ->
                    println("display $slot = $objective")
                }
            }
            else -> println("Usage: inspect scoreboard [objectives|displays]")
        }
    }

    private fun inspectTeams(args: List<String>) {
        val name = args.getOrNull(1)
        if (name != null) {
            val team = sandbox.world.teams[name]
            println(team?.let { renderTeam(it) } ?: "<missing>")
            return
        }
        sandbox.world.teams
            .toSortedMap()
            .values
            .forEach { println(renderTeam(it)) }
    }

    private fun renderTeam(team: SandboxTeam): String {
        val members = team.members.sorted().joinToString(prefix = "[", postfix = "]")
        val options =
            team.options
                .toSortedMap()
                .entries
                .joinToString(prefix = "[", postfix = "]") { "${it.key}=${it.value}" }
        return "team ${team.name} displayName=${team.displayName} members=$members options=$options"
    }

    private fun inspectBossbars(args: List<String>) {
        val id = args.getOrNull(1)?.let { ResourceLocation.parse(it) }
        if (id != null) {
            val bossbar = sandbox.world.bossbars[id]
            println(bossbar?.let { renderBossbar(it) } ?: "<missing>")
            return
        }
        sandbox.world.bossbars
            .toSortedMap()
            .values
            .forEach { println(renderBossbar(it)) }
    }

    private fun renderBossbar(bossbar: SandboxBossbar): String {
        val players = bossbar.players.sorted().joinToString(prefix = "[", postfix = "]")
        return "bossbar ${bossbar.id} name=${bossbar.name} value=${bossbar.value} max=${bossbar.max} color=${bossbar.color} style=${bossbar.style} visible=${bossbar.visible} players=$players"
    }

    private fun inspectBlocks(args: List<String>) {
        val pos = parseInspectBlockPos(args, startIndex = 1)
        if (pos != null) {
            val block = sandbox.world.block(pos)
            println(block?.let { renderBlock(pos, it) } ?: "block ${renderBlockPos(pos)} <missing>")
            return
        }
        if (args.firstOrNull() == "block") {
            println("Usage: inspect block <x> <y> <z>")
            return
        }
        sandbox.world.blocks
            .toSortedMap()
            .forEach { (blockPos, block) -> println(renderBlock(blockPos, block)) }
    }

    private fun renderBlock(
        pos: BlockPos,
        block: SandboxBlock,
    ): String {
        val properties =
            block.properties
                .toSortedMap()
                .entries
                .joinToString(prefix = "[", postfix = "]") { "${it.key}=${it.value}" }
        val biome =
            sandbox.world.biomes[pos]
                ?.let { " biome=$it" }
                .orEmpty()
        return "block ${renderBlockPos(pos)} id=${block.id} properties=$properties nbt=${JsonValues.render(block.nbt)}$biome"
    }

    private fun inspectBiomes(args: List<String>) {
        val pos = parseInspectBlockPos(args, startIndex = 1)
        if (pos != null) {
            val biome = sandbox.world.biomes[pos]
            println("biome ${renderBlockPos(pos)} ${biome?.let { "= $it" } ?: "<missing>"}")
            return
        }
        if (args.firstOrNull() == "biome") {
            println("Usage: inspect biome <x> <y> <z>")
            return
        }
        sandbox.world.biomes.toSortedMap().forEach { (blockPos, biome) ->
            println("biome ${renderBlockPos(blockPos)} = $biome")
        }
    }

    private fun parseInspectBlockPos(
        args: List<String>,
        startIndex: Int,
    ): BlockPos? {
        val first = args.getOrNull(startIndex) ?: return null
        if ("," in first) {
            val parts = first.split(',')
            if (parts.size == 3) {
                return BlockPos(
                    parts[0].toIntOrNull() ?: return null,
                    parts[1].toIntOrNull() ?: return null,
                    parts[2].toIntOrNull() ?: return null,
                )
            }
        }
        val x = args.getOrNull(startIndex)?.toIntOrNull() ?: return null
        val y = args.getOrNull(startIndex + 1)?.toIntOrNull() ?: return null
        val z = args.getOrNull(startIndex + 2)?.toIntOrNull() ?: return null
        return BlockPos(x, y, z)
    }

    private fun renderBlockPos(pos: BlockPos): String = "${pos.x},${pos.y},${pos.z}"

    private fun inspectEntities(args: List<String>) {
        val selector = args.getOrNull(1)
        val entities =
            if (selector == null) {
                sandbox.world.entities.sortedWith(compareBy<SandboxEntity> { it.type.toString() }.thenBy { it.uuid })
            } else {
                sandbox.world.entities
                    .filter { matchesEntityInspectSelector(it, selector) }
                    .sortedWith(compareBy<SandboxEntity> { it.type.toString() }.thenBy { it.uuid })
            }
        if (selector != null && entities.isEmpty()) {
            println("<missing>")
            return
        }
        entities.forEach { println(renderEntity(it)) }
    }

    private fun matchesEntityInspectSelector(
        entity: SandboxEntity,
        selector: String,
    ): Boolean =
        entity.uuid == selector ||
            entity.scoreHolder == selector ||
            entity.type.toString() == selector ||
            entity.tags.contains(selector) ||
            (entity is SandboxPlayer && entity.name == selector)

    private fun renderEntity(entity: SandboxEntity): String {
        val position = "${entity.position.x},${entity.position.y},${entity.position.z}"
        val tags = entity.tags.sorted().joinToString(prefix = "[", postfix = "]")
        val equipment =
            entity.equipment.toSortedMap().entries.joinToString(prefix = "[", postfix = "]") { (slot, item) ->
                "$slot=${renderItemStack(item)}"
            }
        val effects = entityEffects(entity).joinToString(prefix = "[", postfix = "]") { renderEffect(it) }
        val attributes =
            entity.attributes.toSortedMap().entries.joinToString(prefix = "[", postfix = "]") { (id, value) ->
                "$id=$value"
            }
        val modifiers =
            entity.attributeModifiers
                .toSortedMap()
                .flatMap { (attribute, values) ->
                    values.toSortedMap().values.map { modifier -> "$attribute/${modifier.id}=${modifier.amount}:${modifier.operation}" }
                }.joinToString(prefix = "[", postfix = "]")
        val passengers = entity.passengers.sorted().joinToString(prefix = "[", postfix = "]")
        val vehicle = entity.vehicle ?: "<none>"
        return "entity ${entity.scoreHolder} uuid=${entity.uuid} type=${entity.type} pos=$position dimension=${entity.dimension} yaw=${entity.yaw} pitch=${entity.pitch} health=${entityHealth(
            entity,
        )} tags=$tags equipment=$equipment effects=$effects attributes=$attributes modifiers=$modifiers vehicle=$vehicle passengers=$passengers"
    }

    private fun renderItemStack(item: ItemStack): String {
        val nbt = if (item.nbt.entrySet().isEmpty()) "" else " nbt=${JsonValues.render(item.nbt)}"
        val components = if (item.components.entrySet().isEmpty()) "" else " components=${JsonValues.render(item.components)}"
        return "${item.id}x${item.count}$components$nbt"
    }

    private fun entityEffects(entity: SandboxEntity): List<PlayerEffect> =
        if (entity is SandboxPlayer) {
            entity.effects.sorted().map { effect -> entity.effectDetails[effect] ?: PlayerEffect(effect) }
        } else {
            entity.activeEffects
                .toSortedMap()
                .values
                .toList()
        }

    private fun renderEffect(effect: PlayerEffect): String =
        "${effect.id}:amplifier=${effect.amplifier},duration=${effect.durationTicks},hideParticles=${effect.hideParticles}"

    private fun entityHealth(entity: SandboxEntity): String =
        if (entity is SandboxPlayer) {
            entity.health.toString()
        } else {
            entity
                .fullNbt(sandbox.profile)
                .get("Health")
                ?.takeIf { it.isJsonPrimitive }
                ?.asDouble
                ?.toString() ?: "<unset>"
        }

    private fun inspectPlayerItems(args: List<String>) {
        val name = args.getOrNull(1)
        val slot = args.getOrNull(2)
        val players =
            if (name == null) {
                sandbox.world.players.values
                    .sortedBy { it.name }
            } else {
                listOf(sandbox.world.requirePlayer(name))
            }
        players.forEach { player ->
            if (slot != null) {
                println(renderPlayerSlot(player, slot))
            } else {
                val selected = player.selectedItem?.let { renderItemStack(it) } ?: "<empty>"
                println(
                    "items ${player.name} selectedSlot=${player.selectedSlot} selected=$selected inventoryCount=${player.inventory.size} enderItemCount=${player.enderItems.size}",
                )
                player.inventory.forEachIndexed { index, item ->
                    println("item ${player.name} inventory.$index ${renderItemStack(item)}")
                }
                player.enderItems.forEachIndexed { index, item ->
                    println("item ${player.name} enderchest.$index ${renderItemStack(item)}")
                }
            }
        }
    }

    private fun renderPlayerSlot(
        player: SandboxPlayer,
        rawSlot: String,
    ): String {
        val resolved = resolvePlayerSlot(player, rawSlot)
        val canonical = resolved?.first ?: rawSlot
        val item = resolved?.second
        return "item ${player.name} $canonical ${item?.let { renderItemStack(it) } ?: "<empty>"}"
    }

    private fun resolvePlayerSlot(
        player: SandboxPlayer,
        rawSlot: String,
    ): Pair<String, ItemStack?>? {
        val normalized = rawSlot.lowercase()

        fun inventorySlot(
            index: Int,
            prefix: String = "inventory",
        ): Pair<String, ItemStack?> = "$prefix.$index" to player.inventory.getOrNull(index)

        fun enderSlot(index: Int): Pair<String, ItemStack?> = "enderchest.$index" to player.enderItems.getOrNull(index)

        normalized.toIntOrNull()?.let { return inventorySlot(it) }
        return when {
            normalized == "selected" || normalized == "hotbar.selected" || normalized == "weapon.mainhand" ->
                "hotbar.selected" to player.selectedItem
            normalized == "weapon.offhand" ->
                "weapon.offhand" to null
            normalized.startsWith("inventory.") -> normalized.substringAfter('.').toIntOrNull()?.let { inventorySlot(it) }
            normalized.startsWith("container.") -> normalized.substringAfter('.').toIntOrNull()?.let { inventorySlot(it, "container") }
            normalized.startsWith("hotbar.") -> normalized.substringAfter('.').toIntOrNull()?.let { inventorySlot(it, "hotbar") }
            normalized.startsWith("enderchest.") -> normalized.substringAfter('.').toIntOrNull()?.let { enderSlot(it) }
            normalized.startsWith("ender.") -> normalized.substringAfter('.').toIntOrNull()?.let { enderSlot(it) }
            else -> null
        }
    }

    private fun inspectPlayerRecipes(args: List<String>) {
        val name = args.getOrNull(1)
        val recipe = args.getOrNull(2)?.let { ResourceLocation.parse(it) }
        val players =
            if (name == null) {
                sandbox.world.players.values
                    .sortedBy { it.name }
            } else {
                listOf(sandbox.world.requirePlayer(name))
            }
        players.forEach { player ->
            if (recipe != null) {
                println("recipe ${player.name} $recipe unlocked=${recipe in player.recipes}")
            } else {
                val recipes = player.recipes.sorted().joinToString(prefix = "[", postfix = "]")
                println("recipes ${player.name} count=${player.recipes.size} values=$recipes")
            }
        }
    }

    private fun inspectAdvancementProgress(args: List<String>) {
        val name = args.getOrNull(1)
        val advancement = args.getOrNull(2)?.let { ResourceLocation.parse(it) }
        val players =
            if (name == null) {
                sandbox.world.players.values
                    .sortedBy { it.name }
            } else {
                listOf(sandbox.world.requirePlayer(name))
            }
        players.forEach { player ->
            val entries =
                player.advancementProgress
                    .toSortedMap()
                    .filterKeys { advancement == null || it == advancement }
            if (advancement != null && entries.isEmpty()) {
                println("advancement ${player.name} $advancement <missing>")
                return@forEach
            }
            entries.forEach { (id, progress) ->
                val definition = sandbox.datapack.advancements[id]
                val done = definition?.let { progress.isDone(it.requirements) } ?: progress.criteria.values.any { it }
                val criteria =
                    progress.criteria
                        .toSortedMap()
                        .entries
                        .joinToString(prefix = "[", postfix = "]") { "${it.key}=${it.value}" }
                println("advancement ${player.name} $id done=$done criteria=$criteria")
            }
        }
    }

    private fun inspectResourceIndex(typeFilter: String?) {
        sandbox.datapack.resourceIndex
            .filter { typeFilter == null || it.type == typeFilter }
            .forEach { entry ->
                val active = if (entry.active) "active" else "overridden"
                val overlay =
                    listOfNotNull(
                        entry.overrides?.let { "overrides=$it" },
                        entry.overriddenBy?.let { "overriddenBy=$it" },
                    ).joinToString(prefix = " ", separator = " ").takeIf { it.isNotBlank() }.orEmpty()
                println("${entry.type} ${entry.id} ${entry.behaviorLevel.id} $active pack=${entry.pack} file=${entry.file}$overlay")
            }
    }

    private fun inspectRegistry(args: List<String>) {
        val groupFilter = args.getOrNull(1)?.replace('-', '_')
        val selected = RegistryInspection.select(sandbox.profile, groupFilter)

        if (groupFilter != null && selected.isEmpty()) {
            println("<missing registry group $groupFilter>")
            return
        }

        val source = "profile:${sandbox.profile.id}"
        selected.forEach { group ->
            println("registry ${group.name} count=${group.entries.size} source=$source")
            group.entries.forEach { entry ->
                println("registry ${group.name} $entry source=$source")
            }
        }
    }

    private fun inspectRawResource(args: List<String>) {
        val kind = args.getOrNull(1)?.replace('-', '_')
        if (kind == null) {
            sandbox.datapack.rawResources.toSortedMap().forEach { (resourceKind, resources) ->
                println("$resourceKind ${resources.size}")
            }
            return
        }

        val resources = sandbox.datapack.rawResources[kind]
        if (resources == null) {
            println("<missing raw resource type $kind>")
            return
        }

        val id = args.getOrNull(2)?.let { ResourceLocation.parse(it) }
        if (id == null) {
            resources.toSortedMap().forEach { (resourceId, resource) ->
                println("$resourceId file=${resource.file}")
            }
            return
        }

        println(resources[id]?.let { JsonValues.render(it.root) } ?: "<missing>")
    }

    private fun runEvent(
        parts: List<String>,
        outputBefore: Int,
    ) {
        if (parts.getOrNull(1) != "player") {
            println("Usage: event player <name> <type> [id] [detail/action|x y z|pos=x,y,z]")
            return
        }
        val event =
            try {
                parsePlayerEventArgs(parts.drop(1), "event")
            } catch (error: SandboxException) {
                println(ConsoleStyle.diagnostic(error.render()))
                return
            }
        val player = sandbox.createPlayer(event.playerName)
        val updates = sandbox.handlePlayerEvent(event)
        val outputText = (sandbox.world.outputs.size - outputBefore).takeIf { it > 0 }?.let { ", outputs=+$it" }.orEmpty()
        val inputText = event.input?.let { ", input=${it.device}:${it.code}/${it.action}" }.orEmpty()
        val blockPosText = event.blockPos?.let { ", blockPos=${it.x},${it.y},${it.z}" }.orEmpty()
        printManualResult(
            "event player ${player.name} ${event.type}",
            "updates=${updates.size}, gameTime=${sandbox.world.gameTime}$inputText$blockPosText$outputText",
        )
        updates.forEach { println(it) }
    }

    private fun snapshot(file: String?) {
        val content = sandbox.snapshotString()
        if (file == null) {
            println(content)
        } else {
            Files.writeString(Path.of(file), content, StandardCharsets.UTF_8)
            println(ConsoleStyle.green("snapshot written: $file"))
        }
    }

    private fun printNewOutputs() {
        val newOutputs = sandbox.world.outputs.drop(outputCursor)
        outputCursor = sandbox.world.outputs.size
        OutputRenderer.print(newOutputs)
    }

    private fun printNewTraces() {
        if (!traceEnabled) return
        val newTraces = sandbox.world.traces.drop(traceCursor)
        traceCursor = sandbox.world.traces.size
        TraceRenderer.print(newTraces)
    }

    private fun fingerprintPacks(): Long =
        packs.maxOfOrNull { pack ->
            when {
                pack.isRegularFile() -> Files.getLastModifiedTime(pack).toMillis()
                pack.isDirectory() ->
                    Files.walk(pack).use { walk ->
                        walk
                            .filter { it.isRegularFile() }
                            .mapToLong { Files.getLastModifiedTime(it).toMillis() }
                            .max()
                            .orElse(0L)
                    }
                else -> 0L
            }
        } ?: 0L
}
