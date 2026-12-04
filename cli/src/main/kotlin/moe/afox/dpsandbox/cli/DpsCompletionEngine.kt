package moe.afox.dpsandbox.cli

import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.engine.EngineCommandCompletion
import moe.afox.dpsandbox.engine.EngineCompletionEnvironment

class DpsCompletionEngine(
    private val sandbox: () -> DatapackSandbox,
) {
    fun suggestions(
        buffer: String,
        cursor: Int = buffer.length,
    ): List<CompletionSuggestion> = rangedSuggestions(buffer, cursor).map(RangedCompletionSuggestion::suggestion)

    internal fun rangedSuggestions(
        buffer: String,
        cursor: Int = buffer.length,
    ): List<RangedCompletionSuggestion> {
        val boundedCursor = cursor.coerceIn(0, buffer.length)
        val context = CompletionContext.parse(buffer, boundedCursor)
        val box = sandbox()
        if (context.first.isNotBlank() && box.profile.commands.hasRoot(context.first)) {
            return EngineCommandCompletion
                .complete(buffer, boundedCursor, box.completionEnvironment())
                .map { candidate ->
                    RangedCompletionSuggestion(
                        suggestion =
                            CompletionSuggestion(
                                value = candidate.value,
                                description = candidate.description,
                                group = candidate.group,
                                appendSpace = candidate.appendSpace,
                                behaviorLevel = CommandBehaviorLevel.MODELED,
                            ),
                        start = candidate.start,
                        end = candidate.end,
                    )
                }
        }
        val start = (boundedCursor - context.prefix.length).coerceAtLeast(0)
        return legacySuggestions(buffer, boundedCursor).map { RangedCompletionSuggestion(it, start, boundedCursor) }
    }

    private fun legacySuggestions(
        buffer: String,
        cursor: Int = buffer.length,
    ): List<CompletionSuggestion> {
        val context = CompletionContext.parse(buffer, cursor)
        val words = context.words
        val first = context.first
        val box = sandbox()
        val rootCommands = DpsCommandCatalog.rootCommands(box.profile)
        val options =
            when {
                first.isBlank() || context.wordIndex == 0 -> rootCommands
                first == "help" -> rootCommands
                first == "load" && context.wordIndex == 1 -> listOf("fixture").suggest("load actions", appendSpace = true)
                first == "function" && context.wordIndex == 1 ->
                    box.datapack.functions.keys
                        .mapResource("functions")
                first == "trace" && context.wordIndex == 1 -> listOf("on", "off", "status").suggest("trace modes")
                first == "cost" && context.wordIndex == 1 ->
                    listOf("on", "off", "status", "format", "function", "tick", "load").suggest("cost actions")
                first == "cost" && words.getOrNull(1) == "format" && context.wordIndex == 2 ->
                    CostFormat.presetNames.suggest("cost formats")
                first == "cost" && words.getOrNull(1) == "function" && context.wordIndex == 2 ->
                    box.datapack.functions.keys
                        .mapResource("functions")
                first == "diff" && context.wordIndex == 1 -> listOf("last").suggest("diff targets")
                first == "rerun" && context.wordIndex == 1 -> listOf("last").suggest("rerun targets")
                first == "reset" && context.wordIndex == 1 -> listOf("world").suggest("reset targets")
                first == "inspect" -> inspectSuggestions(words, context)
                first == "player" && context.wordIndex == 1 -> playerTargets(includeSelectors = false).suggest("players")
                first == "event" -> eventSuggestions(words, context)
                first in chatTargetCommands && context.wordIndex == 1 -> playerTargets().suggest("players/selectors", appendSpace = true)
                first == "title" -> titleSuggestions(context)
                first == "tellraw" -> tellrawSuggestions(context)
                first == "particle" -> particleSuggestions(context)
                first == "playsound" -> playSoundSuggestions(context)
                first == "scoreboard" -> scoreboardSuggestions(words, context)
                first == "execute" -> executeSuggestions(words, context)
                first in setOf("tp", "teleport") -> teleportSuggestions(context)
                first == "setblock" && context.wordIndex == 4 ->
                    box.profile.registryView.blocks
                        .mapResource("blocks")
                first == "fill" -> fillSuggestions(context)
                first == "data" -> dataSuggestions(words, context)
                first == "tag" -> tagSuggestions(context)
                first == "summon" && context.wordIndex == 1 ->
                    box.profile.registryView.entityTypes
                        .mapResource("entity types")
                first == "kill" && context.wordIndex == 1 -> entityTargets().suggest("entities/selectors")
                first == "advancement" -> advancementSuggestions(words, context)
                first == "attribute" -> attributeSuggestions(words, context)
                first == "schedule" -> scheduleSuggestions(context)
                first == "bossbar" -> bossbarSuggestions(words, context)
                first == "clear" -> clearSuggestions(context)
                first == "clone" -> cloneSuggestions(words, context)
                first == "damage" -> damageSuggestions(context)
                first == "defaultgamemode" -> if (context.wordIndex == 1) gameModes.suggest("game modes") else emptyList()
                first == "difficulty" -> if (context.wordIndex == 1) difficulties.suggest("difficulties") else emptyList()
                first == "effect" -> effectSuggestions(context)
                first == "enchant" -> enchantSuggestions(context)
                first in setOf("experience", "xp") -> experienceSuggestions(context)
                first == "fillbiome" -> fillBiomeSuggestions(words, context)
                first == "forceload" -> forceloadSuggestions(context)
                first == "gamemode" -> gamemodeSuggestions(context)
                first == "gamerule" -> gameruleSuggestions(context)
                first == "give" -> giveSuggestions(context)
                first == "item" -> itemSuggestions(words, context)
                first == "place" -> placeSuggestions(words, context)
                first == "random" -> randomSuggestions(context)
                first == "recipe" -> recipeSuggestions(context)
                first == "ride" -> rideSuggestions(context)
                first == "rotate" -> rotateSuggestions(context)
                first == "spawnpoint" -> spawnpointSuggestions(context)
                first == "spectate" -> spectateSuggestions(context)
                first == "spreadplayers" -> spreadPlayersSuggestions(context)
                first == "team" -> teamSuggestions(words, context)
                first == "time" -> timeSuggestions(words, context)
                first == "trigger" -> triggerSuggestions(context)
                first == "weather" -> weatherSuggestions(context)
                first == "worldborder" -> worldborderSuggestions(words, context)
                else -> emptyList()
            }
        return context.filter(options)
    }

    private fun DatapackSandbox.completionEnvironment(): EngineCompletionEnvironment {
        val registries = profile.registryView

        fun resources(kind: String): List<String> =
            datapack.rawResources[kind]
                .orEmpty()
                .keys
                .map { it.toString() }
                .sorted()
        return EngineCompletionEnvironment(
            roots = profile.commands.roots.sorted(),
            blocks = registries.blocks.map { it.toString() }.sorted(),
            items = registries.items.map { it.toString() }.sorted(),
            entities = registries.entityTypes.map { it.toString() }.sorted(),
            functions =
                datapack.functions.keys
                    .map { it.toString() }
                    .sorted(),
            functionTags =
                datapack.tags.keys
                    .filter { it.registry == "function" || it.registry == "functions" }
                    .map { it.id.toString() }
                    .sorted(),
            objectives = world.objectives.keys.sorted(),
            scoreHolders = (world.players.keys + world.scores.keys.map { it.target }).distinct().sorted(),
            storages =
                world.storages.keys
                    .map { it.toString() }
                    .sorted(),
            tags =
                world.entities
                    .flatMap { it.tags }
                    .distinct()
                    .sorted(),
            gamerules = world.gamerules.keys.sorted(),
            biomes = registries.biomes.map { it.toString() }.sorted(),
            damageTypes = registries.damageTypes.map { it.toString() }.sorted(),
            enchantments = registries.enchantments.map { it.toString() }.sorted(),
            effects = registries.effects.map { it.toString() }.sorted(),
            dimensions = registries.dimensions.map { it.toString() }.sorted(),
            advancements =
                datapack.advancements.keys
                    .map { it.toString() }
                    .sorted(),
            recipes =
                datapack.recipes.keys
                    .map { it.toString() }
                    .sorted(),
            structures = resources("worldgen/structure"),
            configuredFeatures = resources("worldgen/configured_feature"),
            templatePools = resources("worldgen/template_pool"),
        )
    }

    fun inlineHint(
        buffer: String,
        cursor: Int = buffer.length,
    ): String {
        val context = CompletionContext.parse(buffer, cursor)
        if (context.words.isEmpty()) {
            return "[load tick function inspect help]"
        }

        if (context.wordIndex == 0 && !context.endsWithWhitespace) {
            val exact =
                DpsCommandCatalog.rootCommands(sandbox().profile).firstOrNull {
                    it.value == context.prefix.removePrefix("/")
                }
            if (exact != null) {
                return DpsCommandCatalog.usageSuffix(exact.value)
            }
        }

        val costFormatCommand = context.first == "cost" && context.words.getOrNull(1) == "format"
        if (costFormatCommand && context.wordIndex == 1) return " [preset|template]"
        val candidates = suggestions(buffer, cursor)
        val suggestions = if (costFormatCommand) candidates else candidates.take(6)
        if (suggestions.isEmpty()) return ""

        val values =
            suggestions.map {
                if (context.wordIndex == 0) it.value.removePrefix("/") else it.value
            }
        return values.joinToString(prefix = "[", postfix = "]", separator = " ")
    }

    fun multilineHints(
        buffer: String,
        cursor: Int = buffer.length,
    ) = DpsMultilineHints.describe(buffer, cursor, sandbox().profile)

    private fun eventSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("player").suggest("event target", appendSpace = true)
            2 -> playerTargets(includeSelectors = false).suggest("players", appendSpace = true)
            3 -> eventTypes.suggest("event types", appendSpace = true)
            4 ->
                when (words.getOrNull(3)) {
                    "item_used", "item_consumed", "inventory_changed", "item_picked_up" ->
                        sandbox().profile.registryView.items.mapResource(
                            "items",
                        )
                    "entity_interacted", "killed_entity", "entity_killed", "player_killed_entity", "entity_killed_player" ->
                        sandbox()
                            .profile.registryView.entityTypes
                            .mapResource(
                                "entity types",
                            )
                    "damage", "death" ->
                        sandbox()
                            .profile.registryView.damageTypes
                            .mapResource("damage types")
                    "placed_block", "block_placed", "broke_block", "block_broken", "broken_block" ->
                        sandbox()
                            .profile.registryView.blocks
                            .mapResource(
                                "blocks",
                            )
                    "changed_dimension" ->
                        sandbox()
                            .profile.registryView.dimensions
                            .mapResource("dimensions")
                    "recipe_unlocked" -> listOf("minecraft:bread", "minecraft:stick").suggest("recipes")
                    "key_input", "key_pressed", "key_released" -> commonKeys.suggest("keys")
                    "mouse_input", "mouse_clicked", "mouse_released", "mouse_moved" -> mouseButtons.suggest("mouse buttons")
                    else -> emptyList()
                }
            5 ->
                when (words.getOrNull(3)) {
                    "changed_dimension" ->
                        sandbox()
                            .profile.registryView.dimensions
                            .mapResource("dimensions")
                    in inputEventTypes -> inputActions.suggest("input actions")
                    else -> emptyList()
                }
            else -> emptyList()
        }

    private fun inspectSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> inspectTargets.suggest("inspect targets", appendSpace = true)
            words.getOrNull(1) == "player" -> playerTargets(includeSelectors = false).suggest("players")
            words.getOrNull(1) == "storage" -> storageTargets().suggest("storages")
            words.getOrNull(1) in setOf("gamerule", "gamerules") && context.wordIndex == 2 ->
                gameruleNames().suggest("gamerules")
            words.getOrNull(1) in setOf("random", "random-sequence", "random-sequences") && context.wordIndex == 2 ->
                randomSequenceNames().suggest("random sequences")
            words.getOrNull(1) == "scoreboard" && context.wordIndex == 2 ->
                listOf("objectives", "displays").suggest("scoreboard sections")
            words.getOrNull(1) in setOf("team", "teams") && context.wordIndex == 2 -> teamNames().suggest("teams")
            words.getOrNull(1) in setOf("bossbar", "bossbars") && context.wordIndex == 2 -> bossbarIds().suggest("bossbars")
            words.getOrNull(1) in setOf("recipes", "recipe-book", "player-recipes") && context.wordIndex == 2 ->
                playerTargets(includeSelectors = false).suggest("players", appendSpace = true)
            words.getOrNull(1) in setOf("recipes", "recipe-book", "player-recipes") && context.wordIndex == 3 ->
                recipeIds().suggest("recipes")
            words.getOrNull(1) in setOf("advancement-progress", "advancements-progress", "player-advancements") && context.wordIndex == 2 ->
                playerTargets(includeSelectors = false).suggest("players", appendSpace = true)
            words.getOrNull(1) in setOf("advancement-progress", "advancements-progress", "player-advancements") && context.wordIndex == 3 ->
                advancementProgressIds().suggest("advancements")
            words.getOrNull(1) in setOf("entity", "entities") && context.wordIndex == 2 ->
                entityInspectTargets().suggest("entities")
            words.getOrNull(1) in setOf("block", "blocks") && context.wordIndex == 2 ->
                blockInspectTargets().suggest("blocks")
            words.getOrNull(1) in setOf("biome", "biomes") && context.wordIndex == 2 ->
                biomeInspectTargets().suggest("biomes")
            words.getOrNull(1) in setOf("item", "items", "inventory") && context.wordIndex == 2 ->
                playerTargets(includeSelectors = false).suggest("players", appendSpace = true)
            words.getOrNull(1) in setOf("item", "items", "inventory") && context.wordIndex == 3 ->
                itemInspectSlots().suggest("item slots")
            words.getOrNull(1) == "raw" && context.wordIndex == 2 -> rawResourceKinds().suggest("raw resource types", appendSpace = true)
            words.getOrNull(1) == "raw" && context.wordIndex == 3 -> rawResourceIds(words.getOrNull(2)).suggest("raw resources")
            words.getOrNull(1) in setOf("resource", "resources") && context.wordIndex == 2 -> resourceIndexTypes().suggest("resource types")
            words.getOrNull(1) == "registry" && context.wordIndex == 2 -> RegistryInspection.groupNames.suggest("registry groups")
            else -> emptyList()
        }

    private fun titleSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> playerTargets().suggest("players/selectors", appendSpace = true)
            2 -> listOf("clear", "reset", "title", "subtitle", "actionbar", "times").suggest("title actions", appendSpace = true)
            3 ->
                when (context.words.getOrNull(2)) {
                    "title", "subtitle", "actionbar" -> textComponentTemplates.suggest("text components")
                    "times" -> titleTimes.suggest("fade-in ticks", appendSpace = true)
                    else -> emptyList()
                }
            4 -> if (context.words.getOrNull(2) == "times") titleTimes.suggest("stay ticks", appendSpace = true) else emptyList()
            5 -> if (context.words.getOrNull(2) == "times") titleTimes.suggest("fade-out ticks") else emptyList()
            else -> emptyList()
        }

    private fun tellrawSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> playerTargets().suggest("players/selectors", appendSpace = true)
            2 -> textComponentTemplates.suggest("text components")
            else -> emptyList()
        }

    private fun particleSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> particleTypes.suggest("particles", appendSpace = true)
            in 2..4 -> coordinateValues.suggest("position", appendSpace = true)
            in 5..7 -> deltaValues.suggest("spread", appendSpace = true)
            8 -> speedValues.suggest("speed", appendSpace = true)
            9 -> particleCounts.suggest("particle count", appendSpace = true)
            10 -> listOf("normal", "force").suggest("visibility", appendSpace = true)
            11 -> playerTargets().suggest("players/selectors")
            else -> emptyList()
        }

    private fun playSoundSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> soundsOrFallback().suggest("sounds", appendSpace = true)
            2 -> soundSources.suggest("sound sources", appendSpace = true)
            3 -> playerTargets().suggest("players/selectors", appendSpace = true)
            else -> emptyList()
        }

    private fun scoreboardSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("objectives", "players").suggest("scoreboard groups", appendSpace = true)
            words.getOrNull(1) == "objectives" && context.wordIndex == 2 ->
                listOf("add", "remove", "list", "modify", "setdisplay").suggest("objective actions", appendSpace = true)
            words.getOrNull(1) == "objectives" && words.getOrNull(2) == "modify" && context.wordIndex == 3 ->
                scoreboardObjectives().suggest("objectives", appendSpace = true)
            words.getOrNull(1) == "objectives" && words.getOrNull(2) == "modify" && context.wordIndex == 4 ->
                scoreboardObjectiveFields.suggest("objective fields", appendSpace = true)
            words.getOrNull(1) == "objectives" &&
                words.getOrNull(2) == "modify" &&
                words.getOrNull(4) == "rendertype" &&
                context.wordIndex == 5 ->
                listOf("integer", "hearts").suggest("render types")
            words.getOrNull(1) == "objectives" &&
                words.getOrNull(2) == "modify" &&
                words.getOrNull(4) == "displayautoupdate" &&
                context.wordIndex == 5 ->
                booleans.suggest("booleans")
            words.getOrNull(1) == "objectives" && words.getOrNull(2) == "setdisplay" && context.wordIndex == 3 ->
                scoreboardDisplaySlots.suggest("display slots", appendSpace = true)
            words.getOrNull(1) == "objectives" && words.getOrNull(2) == "setdisplay" && context.wordIndex == 4 ->
                scoreboardObjectives().suggest("objectives")
            words.getOrNull(1) == "players" && context.wordIndex == 2 ->
                listOf(
                    "set",
                    "add",
                    "display",
                    "remove",
                    "get",
                    "reset",
                    "list",
                    "enable",
                    "operation",
                ).suggest("player score actions", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "display" && context.wordIndex == 3 ->
                listOf("name", "numberformat").suggest("display fields", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "display" && context.wordIndex == 4 ->
                scoreTargets().suggest("score holders", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "display" && context.wordIndex == 5 ->
                if (words.getOrNull(3) == "name") {
                    textComponentTemplates.suggest("display names")
                } else {
                    listOf("blank", "fixed", "styled").suggest("number formats")
                }
            words.getOrNull(1) == "players" && words.getOrNull(2) != "display" && context.wordIndex == 3 ->
                scoreTargets().suggest("score holders", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) != "display" && context.wordIndex == 4 ->
                scoreboardObjectives().suggest("objectives", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "operation" && context.wordIndex == 5 ->
                listOf("=", "+=", "-=", "*=", "/=", "%=", "<", ">", "><").suggest("score operations", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "operation" && context.wordIndex == 6 ->
                scoreTargets().suggest("source score holders", appendSpace = true)
            words.getOrNull(1) == "players" && words.getOrNull(2) == "operation" && context.wordIndex == 7 ->
                scoreboardObjectives().suggest("source objectives")
            else -> emptyList()
        }

    private fun executeSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> {
        val runIndex = words.indexOfLast { it == "run" }
        if (runIndex >= 1) {
            val nestedBuffer =
                buildString {
                    append(words.drop(runIndex + 1).joinToString(" "))
                    if (context.endsWithWhitespace) append(' ')
                }
            return suggestions(nestedBuffer)
        }
        val conditionIndex = words.take(context.wordIndex).indexOfLast { it == "if" || it == "unless" }
        if (conditionIndex >= 1 && words.getOrNull(conditionIndex + 1) == "score") {
            when (context.wordIndex - conditionIndex) {
                2 -> return scoreTargets().suggest("score holders", appendSpace = true)
                3 -> return scoreboardObjectives().suggest("objectives", appendSpace = true)
                4 -> return listOf("<", "<=", "=", ">", ">=", "matches").suggest("score comparisons", appendSpace = true)
                5 ->
                    return if (words.getOrNull(conditionIndex + 4) == "matches") {
                        listOf("0", "0..", "..0", "0..10").suggest("score ranges", appendSpace = true)
                    } else {
                        scoreTargets().suggest("source score holders", appendSpace = true)
                    }
                6 -> return scoreboardObjectives().suggest("source objectives", appendSpace = true)
            }
        }
        val storeIndex = words.take(context.wordIndex).indexOfLast { it == "store" }
        if (storeIndex >= 1 && words.getOrNull(storeIndex + 2) == "score") {
            when (context.wordIndex - storeIndex) {
                3 -> return scoreTargets().suggest("score holders", appendSpace = true)
                4 -> return scoreboardObjectives().suggest("objectives", appendSpace = true)
            }
        }
        val previous = words.getOrNull(context.wordIndex - 1)
        val beforePrevious = words.getOrNull(context.wordIndex - 2)
        return when {
            previous in setOf("as", "at") -> entityTargets().suggest("entities/selectors", appendSpace = true)
            previous == "align" -> listOf("x", "xy", "xyz", "xz", "y", "yz", "z").suggest("axes", appendSpace = true)
            previous == "anchored" -> listOf("eyes", "feet").suggest("anchors", appendSpace = true)
            previous == "facing" -> (listOf("entity") + coordinateValues).suggest("facing targets", appendSpace = true)
            beforePrevious == "facing" && previous == "entity" -> entityTargets().suggest("entities/selectors", appendSpace = true)
            previous == "on" ->
                listOf("attacker", "controller", "leasher", "origin", "owner", "passengers", "target", "vehicle")
                    .suggest("entity relations", appendSpace = true)
            previous == "positioned" -> (listOf("as", "over") + coordinateValues).suggest("positions", appendSpace = true)
            beforePrevious == "positioned" && previous == "as" -> entityTargets().suggest("entities/selectors", appendSpace = true)
            previous == "rotated" -> (listOf("as") + coordinateValues).suggest("rotations", appendSpace = true)
            beforePrevious == "rotated" && previous == "as" -> entityTargets().suggest("entities/selectors", appendSpace = true)
            previous == "summon" ->
                sandbox()
                    .profile.registryView.entityTypes
                    .mapResource("entity types")
            previous == "run" -> DpsCommandCatalog.rootCommands(sandbox().profile)
            previous in
                setOf(
                    "if",
                    "unless",
                )
            ->
                listOf(
                    "entity",
                    "score",
                    "data",
                    "block",
                    "blocks",
                    "predicate",
                    "function",
                    "dimension",
                    "biome",
                    "loaded",
                ).suggest("conditions", appendSpace = true)
            beforePrevious in
                setOf(
                    "if",
                    "unless",
                ) &&
                previous == "entity" -> entityTargets().suggest("entities/selectors", appendSpace = true)
            beforePrevious in
                setOf(
                    "if",
                    "unless",
                ) &&
                previous == "predicate" ->
                sandbox()
                    .datapack.predicates.keys
                    .mapResource("predicates")
            beforePrevious in setOf("if", "unless") && previous == "function" -> functionConditionTargets().suggest("functions/tags")
            beforePrevious in
                setOf(
                    "if",
                    "unless",
                ) &&
                previous == "dimension" ->
                sandbox()
                    .profile.registryView.dimensions
                    .mapResource("dimensions")
            words.getOrNull(context.wordIndex - 4) == "biome" ->
                sandbox()
                    .profile.registryView.biomes
                    .mapResource("biomes")
            previous == "in" ->
                sandbox()
                    .profile.registryView.dimensions
                    .mapResource("dimensions")
            previous == "store" -> listOf("result", "success").suggest("store modes", appendSpace = true)
            beforePrevious == "store" && previous in setOf("result", "success") ->
                listOf("score", "storage", "entity", "block", "bossbar").suggest("store targets", appendSpace = true)
            context.wordIndex >= 1 ->
                listOf(
                    "as",
                    "at",
                    "positioned",
                    "align",
                    "anchored",
                    "facing",
                    "in",
                    "rotated",
                    "on",
                    "summon",
                    "store",
                    "if",
                    "unless",
                    "run",
                ).suggest("execute subcommands", appendSpace = true)
            else -> emptyList()
        }
    }

    private fun teleportSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        if (context.wordIndex == 1 ||
            context.wordIndex == 2
        ) {
            entityTargets().suggest("entities/selectors", appendSpace = true)
        } else {
            emptyList()
        }

    private fun fillSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            7 ->
                sandbox()
                    .profile.registryView.blocks
                    .mapResource("blocks")
            8 -> listOf("replace", "keep", "destroy", "hollow", "outline").suggest("fill modes", appendSpace = true)
            else -> emptyList()
        }

    private fun dataSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("modify", "merge", "get", "remove").suggest("data actions", appendSpace = true)
            context.wordIndex == 2 -> listOf("storage", "entity", "block").suggest("data targets", appendSpace = true)
            words.getOrNull(2) == "entity" && context.wordIndex == 3 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            words.getOrNull(2) == "storage" && context.wordIndex == 3 -> storageTargets().suggest("storages", appendSpace = true)
            words.getOrNull(
                context.wordIndex - 1,
            ) in setOf("set", "merge", "append", "prepend") -> listOf("value", "from", "string").suggest("data source", appendSpace = true)
            words.getOrNull(
                context.wordIndex - 2,
            ) == "insert" -> listOf("value", "from", "string").suggest("data source", appendSpace = true)
            words.getOrNull(
                context.wordIndex - 1,
            ) in setOf("from", "string") -> listOf("storage", "entity", "block").suggest("data source targets", appendSpace = true)
            else -> emptyList()
        }

    private fun tagSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            2 -> listOf("add", "remove", "list").suggest("tag actions", appendSpace = true)
            else -> knownTags().suggest("tags")
        }

    private fun advancementSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("grant", "revoke", "test").suggest("advancement actions", appendSpace = true)
            context.wordIndex == 2 -> playerTargets().suggest("players/selectors", appendSpace = true)
            words.getOrNull(1) == "test" && context.wordIndex == 3 ->
                sandbox()
                    .datapack.advancements.keys
                    .mapResource("advancements")
            context.wordIndex == 3 ->
                listOf(
                    "only",
                    "everything",
                    "from",
                    "through",
                    "until",
                ).suggest("advancement modes", appendSpace = true)
            context.wordIndex == 4 ->
                sandbox()
                    .datapack.advancements.keys
                    .mapResource("advancements")
            else -> emptyList()
        }

    private fun scheduleSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("function", "clear").suggest("schedule actions", appendSpace = true)
            2 ->
                sandbox()
                    .datapack.functions.keys
                    .mapResource("functions")
            4 -> listOf("append", "replace").suggest("schedule modes", appendSpace = true)
            else -> emptyList()
        }

    private fun attributeSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            context.wordIndex == 2 -> attributes.suggest("attributes", appendSpace = true)
            context.wordIndex == 3 -> listOf("get", "base", "modifier").suggest("attribute actions", appendSpace = true)
            context.wordIndex == 4 &&
                words.getOrNull(
                    3,
                ) == "base" -> listOf("get", "set", "reset").suggest("attribute base actions", appendSpace = true)
            context.wordIndex == 4 &&
                words.getOrNull(
                    3,
                ) == "modifier" -> listOf("add", "remove", "value").suggest("attribute modifier actions", appendSpace = true)
            else -> emptyList()
        }

    private fun bossbarSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("add", "remove", "list", "get", "set").suggest("bossbar actions", appendSpace = true)
            context.wordIndex == 2 &&
                words.getOrNull(
                    1,
                ) in setOf("remove", "get", "set") -> bossbarIds().suggest("bossbars", appendSpace = true)
            context.wordIndex == 3 && words.getOrNull(1) == "get" -> listOf("value", "max", "visible", "players").suggest("bossbar fields")
            context.wordIndex == 3 &&
                words.getOrNull(
                    1,
                ) == "set" ->
                listOf(
                    "name",
                    "value",
                    "max",
                    "color",
                    "style",
                    "visible",
                    "players",
                ).suggest("bossbar fields", appendSpace = true)
            context.wordIndex == 4 && words.getOrNull(3) == "color" -> bossbarColors.suggest("bossbar colors")
            context.wordIndex == 4 && words.getOrNull(3) == "style" -> bossbarStyles.suggest("bossbar styles")
            context.wordIndex == 4 && words.getOrNull(3) == "visible" -> booleans.suggest("booleans")
            context.wordIndex == 4 && words.getOrNull(3) == "players" -> playerTargets().suggest("players/selectors")
            else -> emptyList()
        }

    private fun clearSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> playerTargets().suggest("players/selectors", appendSpace = true)
            2 ->
                sandbox()
                    .profile.registryView.items
                    .mapResource("items")
            else -> emptyList()
        }

    private fun cloneSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when (context.wordIndex) {
            10 -> listOf("replace", "masked", "filtered").suggest("clone masks", appendSpace = true)
            11 -> listOf("normal", "force", "move").suggest("clone modes", appendSpace = true)
            12 ->
                if (words.getOrNull(10) == "filtered") {
                    sandbox()
                        .profile.registryView.blocks
                        .mapResource("blocks")
                } else {
                    emptyList()
                }
            else -> emptyList()
        }

    private fun damageSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            3 ->
                sandbox()
                    .profile.registryView.damageTypes
                    .mapResource("damage types")
            else -> emptyList()
        }

    private fun effectSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("give", "clear").suggest("effect actions", appendSpace = true)
            2 -> playerTargets().suggest("players/selectors", appendSpace = true)
            3 ->
                sandbox()
                    .profile.registryView.effects
                    .mapResource("effects")
            6 -> booleans.suggest("booleans")
            else -> emptyList()
        }

    private fun enchantSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> playerTargets().suggest("players/selectors", appendSpace = true)
            2 ->
                sandbox()
                    .profile.registryView.enchantments
                    .mapResource("enchantments")
            else -> emptyList()
        }

    private fun fillBiomeSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when (context.wordIndex) {
            7 ->
                sandbox()
                    .profile.registryView.biomes
                    .mapResource("biomes")
            8 -> listOf("replace").suggest("fillbiome filters", appendSpace = true)
            9 ->
                if (words.getOrNull(8) == "replace") {
                    sandbox()
                        .profile.registryView.biomes
                        .mapResource("biomes")
                } else {
                    emptyList()
                }
            else -> emptyList()
        }

    private fun forceloadSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("add", "remove", "query").suggest("forceload actions", appendSpace = true)
            2 -> if (context.words.getOrNull(1) == "remove") listOf("all").suggest("forceload targets") else emptyList()
            else -> emptyList()
        }

    private fun gamemodeSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> gameModes.suggest("game modes", appendSpace = true)
            2 -> playerTargets().suggest("players/selectors")
            else -> emptyList()
        }

    private fun experienceSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("add", "set", "query").suggest("xp actions", appendSpace = true)
            2 -> playerTargets().suggest("players/selectors", appendSpace = true)
            4 -> listOf("points", "levels").suggest("xp units")
            else -> emptyList()
        }

    private fun gameruleSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> commonGamerules.suggest("gamerules", appendSpace = true)
            2 -> booleans.suggest("booleans")
            else -> emptyList()
        }

    private fun giveSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> playerTargets().suggest("players/selectors", appendSpace = true)
            2 ->
                sandbox()
                    .profile.registryView.items
                    .mapResource("items")
            else -> emptyList()
        }

    private fun placeSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("feature", "jigsaw", "structure", "template").suggest("place kinds", appendSpace = true)
            words.getOrNull(1) == "feature" && context.wordIndex == 2 ->
                (rawResourceIds("worldgen/placed_feature") + rawResourceIds("worldgen/configured_feature"))
                    .distinct()
                    .sorted()
                    .suggest("features")
            words.getOrNull(1) == "jigsaw" && context.wordIndex == 2 ->
                rawResourceIds("worldgen/template_pool").suggest("template pools")
            words.getOrNull(1) == "structure" && context.wordIndex == 2 ->
                rawResourceIds("worldgen/structure").suggest("structures")
            else -> emptyList()
        }

    private fun itemSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 -> listOf("replace", "modify").suggest("item actions", appendSpace = true)
            context.wordIndex == 2 -> listOf("entity", "block").suggest("item targets", appendSpace = true)
            words.getOrNull(2) == "entity" && context.wordIndex == 3 -> playerTargets().suggest("players/selectors", appendSpace = true)
            words.getOrNull(2) == "entity" && context.wordIndex == 4 -> inventorySlots.suggest("slots", appendSpace = true)
            words.getOrNull(2) == "block" && context.wordIndex == 6 -> inventorySlots.suggest("slots", appendSpace = true)
            words.getOrNull(
                2,
            ) == "block" &&
                context.wordIndex == 7 &&
                words.getOrNull(
                    1,
                ) == "modify" ->
                sandbox()
                    .datapack.itemModifiers.keys
                    .mapResource("item modifiers")
            words.getOrNull(
                2,
            ) == "block" &&
                context.wordIndex == 7 &&
                words.getOrNull(
                    1,
                ) == "replace" -> listOf("with").suggest("item source", appendSpace = true)
            words.getOrNull(
                2,
            ) == "block" &&
                context.wordIndex == 8 &&
                words.getOrNull(
                    1,
                ) == "replace" ->
                sandbox()
                    .profile.registryView.items
                    .mapResource("items")
            words.getOrNull(
                2,
            ) == "entity" &&
                context.wordIndex == 5 &&
                words.getOrNull(
                    1,
                ) == "modify" ->
                sandbox()
                    .datapack.itemModifiers.keys
                    .mapResource("item modifiers")
            words.getOrNull(
                2,
            ) == "entity" &&
                context.wordIndex == 5 &&
                words.getOrNull(
                    1,
                ) == "replace" -> listOf("with").suggest("item source", appendSpace = true)
            words.getOrNull(
                2,
            ) == "entity" &&
                context.wordIndex == 6 &&
                words.getOrNull(
                    1,
                ) == "replace" ->
                sandbox()
                    .profile.registryView.items
                    .mapResource("items")
            else -> emptyList()
        }

    private fun randomSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("value", "roll", "reset").suggest("random actions", appendSpace = true)
            else -> emptyList()
        }

    private fun recipeSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("give", "take").suggest("recipe actions", appendSpace = true)
            2 -> playerTargets().suggest("players/selectors", appendSpace = true)
            3 -> listOf("*", "minecraft:bread", "minecraft:stick").suggest("recipes")
            else -> emptyList()
        }

    private fun rideSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            2 -> listOf("mount", "dismount").suggest("ride actions", appendSpace = true)
            3 -> entityTargets().suggest("vehicles")
            else -> emptyList()
        }

    private fun rotateSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        if (context.wordIndex == 1) entityTargets().suggest("entities/selectors", appendSpace = true) else emptyList()

    private fun spawnpointSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        if (context.wordIndex == 1) playerTargets().suggest("players/selectors", appendSpace = true) else emptyList()

    private fun spectateSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> entityTargets().suggest("entities/selectors", appendSpace = true)
            2 -> playerTargets().suggest("players/selectors")
            else -> emptyList()
        }

    private fun spreadPlayersSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            5 -> booleans.suggest("booleans", appendSpace = true)
            6 -> entityTargets().suggest("entities/selectors")
            else -> emptyList()
        }

    private fun teamSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("add", "remove", "list", "join", "leave", "empty", "modify").suggest("team actions", appendSpace = true)
            2 -> teamNames().suggest("teams", appendSpace = true)
            3 ->
                if (words.getOrNull(1) ==
                    "modify"
                ) {
                    teamOptions.suggest("team options", appendSpace = true)
                } else {
                    playerTargets(includeSelectors = false).suggest("members")
                }
            else -> emptyList()
        }

    private fun timeSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 -> listOf("set", "add", "query").suggest("time actions", appendSpace = true)
            2 ->
                when (words.getOrNull(1)) {
                    "set" -> listOf("day", "noon", "night", "midnight").suggest("time presets")
                    "query" -> listOf("daytime", "gametime", "day").suggest("time queries")
                    else -> emptyList()
                }
            else -> emptyList()
        }

    private fun triggerSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        when (context.wordIndex) {
            1 ->
                sandbox()
                    .world.objectives.keys
                    .suggest("objectives", appendSpace = true)
            2 -> listOf("add", "set").suggest("trigger actions", appendSpace = true)
            else -> emptyList()
        }

    private fun weatherSuggestions(context: CompletionContext): List<CompletionSuggestion> =
        if (context.wordIndex == 1) listOf("clear", "rain", "thunder").suggest("weather states") else emptyList()

    private fun worldborderSuggestions(
        words: List<String>,
        context: CompletionContext,
    ): List<CompletionSuggestion> =
        when {
            context.wordIndex == 1 ->
                listOf(
                    "add",
                    "center",
                    "damage",
                    "get",
                    "set",
                    "warning",
                ).suggest("worldborder actions", appendSpace = true)
            context.wordIndex == 2 &&
                words.getOrNull(
                    1,
                ) == "damage" -> listOf("amount", "buffer").suggest("worldborder damage fields", appendSpace = true)
            context.wordIndex == 2 &&
                words.getOrNull(
                    1,
                ) == "warning" -> listOf("distance", "time").suggest("worldborder warning fields", appendSpace = true)
            else -> emptyList()
        }

    private fun playerTargets(includeSelectors: Boolean = true): List<String> {
        val players =
            sandbox()
                .world.players.keys
                .toList()
        return if (includeSelectors) selectors + players else players
    }

    private fun entityTargets(): List<String> {
        val box = sandbox()
        return selectors + box.world.players.keys + box.world.entities.map { it.uuid }
    }

    private fun scoreTargets(): List<String> =
        (
            playerTargets(includeSelectors = false) +
                sandbox()
                    .world.scores.keys
                    .map { it.target }
        ).distinct()

    private fun scoreboardObjectives(): List<String> =
        sandbox()
            .world.objectives.keys
            .toList()

    private fun storageTargets(): List<String> =
        sandbox()
            .world.storages.keys
            .map { it.toString() }

    private fun rawResourceKinds(): List<String> =
        sandbox()
            .datapack.rawResources.keys
            .toList()

    private fun rawResourceIds(kind: String?): List<String> =
        kind
            ?.replace('-', '_')
            ?.let { sandbox().datapack.rawResources[it] }
            .orEmpty()
            .keys
            .map { it.toString() }

    private fun resourceIndexTypes(): List<String> =
        sandbox()
            .datapack.resourceIndex
            .map { it.type }
            .distinct()

    private fun functionConditionTargets(): List<String> {
        val pack = sandbox().datapack
        val functions = pack.functions.keys.map { it.toString() }
        val tags =
            pack.tags.keys
                .filter { it.registry == "function" || it.registry == "functions" }
                .map { "#${it.id}" }
        return (functions + tags).distinct().sorted()
    }

    private fun knownTags(): List<String> =
        sandbox()
            .world.entities
            .flatMap { it.tags }
            .distinct()

    private fun bossbarIds(): List<String> =
        sandbox()
            .world.bossbars.keys
            .map { it.toString() }
            .sorted()

    private fun teamNames(): List<String> =
        sandbox()
            .world.teams.keys
            .sorted()

    private fun recipeIds(): List<String> {
        val box = sandbox()
        return (
            box.datapack.recipes.keys
                .map { it.toString() } +
                box.world.players.values
                    .flatMap { player -> player.recipes.map { it.toString() } } +
                listOf("minecraft:bread", "minecraft:stick")
        ).distinct().sorted()
    }

    private fun advancementProgressIds(): List<String> {
        val box = sandbox()
        return (
            box.datapack.advancements.keys
                .map { it.toString() } +
                box.world.players.values
                    .flatMap { player -> player.advancementProgress.keys.map { it.toString() } }
        ).distinct().sorted()
    }

    private fun entityInspectTargets(): List<String> =
        sandbox()
            .world.entities
            .flatMap { entity ->
                buildList {
                    add(entity.uuid)
                    add(entity.scoreHolder)
                    add(entity.type.toString())
                    addAll(entity.tags)
                }
            }.distinct()
            .sorted()

    private fun itemInspectSlots(): List<String> =
        (inventorySlots + listOf("selected", "hotbar.selected", "enderchest.0", "enderchest.1")).distinct().sorted()

    private fun blockInspectTargets(): List<String> =
        sandbox()
            .world.blocks.keys
            .map { "${it.x},${it.y},${it.z}" }
            .sorted()

    private fun biomeInspectTargets(): List<String> =
        sandbox()
            .world.biomes.keys
            .map { "${it.x},${it.y},${it.z}" }
            .sorted()

    private fun randomSequenceNames(): List<String> =
        sandbox()
            .world.randomSequences.keys
            .sorted()

    private fun gameruleNames(): List<String> = (sandbox().world.gamerules.keys + commonGamerules).distinct().sorted()

    private fun soundsOrFallback(): List<String> =
        listOf("minecraft:entity.player.levelup", "minecraft:block.note_block.pling", "minecraft:ui.button.click")

    private fun Iterable<ResourceLocation>.mapResource(group: String): List<CompletionSuggestion> =
        map { CompletionSuggestion(it.toString(), group = group) }

    private fun Iterable<String>.suggest(
        group: String,
        appendSpace: Boolean = false,
    ): List<CompletionSuggestion> = map { CompletionSuggestion(it, group = group, appendSpace = appendSpace) }

    companion object {
        private val selectors = listOf("@a", "@s", "@p", "@n", "@e")
        private val inspectTargets =
            listOf(
                "world",
                "worldborder",
                "score",
                "storage",
                "gamerule",
                "random",
                "schedule",
                "forced-chunks",
                "scoreboard",
                "team",
                "bossbar",
                "entity",
                "entities",
                "block",
                "blocks",
                "biome",
                "biomes",
                "player",
                "item",
                "items",
                "recipes",
                "advancement-progress",
                "loot",
                "predicate",
                "advancement",
                "recipe",
                "item_modifier",
                "raw",
                "tags",
                "resources",
                "registry",
                "outputs",
                "event-traces",
            )
        private val chatTargetCommands = setOf("tellraw", "msg", "tell", "w", "stopsound")
        private val soundSources =
            listOf("master", "music", "record", "weather", "block", "hostile", "neutral", "player", "ambient", "voice")
        private val textComponentTemplates = listOf("{\"text\":\"\"}", "{\"text\":\"Ready\",\"color\":\"green\"}")
        private val titleTimes = listOf("10", "20", "60", "70")
        private val coordinateValues = listOf("~", "0", "^0")
        private val deltaValues = listOf("0", "0.25", "0.5", "1")
        private val speedValues = listOf("0", "0.02", "0.1", "1")
        private val particleCounts = listOf("1", "8", "16", "32", "64")
        private val particleTypes =
            listOf(
                "minecraft:flame",
                "minecraft:small_flame",
                "minecraft:smoke",
                "minecraft:large_smoke",
                "minecraft:cloud",
                "minecraft:crit",
                "minecraft:enchanted_hit",
                "minecraft:end_rod",
                "minecraft:portal",
                "minecraft:reverse_portal",
                "minecraft:happy_villager",
                "minecraft:angry_villager",
                "minecraft:heart",
                "minecraft:soul",
                "minecraft:soul_fire_flame",
                "minecraft:dust",
                "minecraft:block",
                "minecraft:block_marker",
                "minecraft:falling_dust",
                "minecraft:item",
            )
        private val eventTypes =
            listOf(
                "tick",
                "item_used",
                "item_consumed",
                "inventory_changed",
                "item_picked_up",
                "key_input",
                "key_pressed",
                "key_released",
                "mouse_input",
                "mouse_clicked",
                "mouse_released",
                "mouse_moved",
                "entity_interacted",
                "damage",
                "death",
                "killed_entity",
                "entity_killed",
                "player_killed_entity",
                "entity_killed_player",
                "location",
                "changed_dimension",
                "placed_block",
                "block_placed",
                "broke_block",
                "block_broken",
                "broken_block",
                "recipe_unlocked",
                "effects_changed",
            )
        private val inputEventTypes =
            setOf("key_input", "key_pressed", "key_released", "mouse_input", "mouse_clicked", "mouse_released", "mouse_moved")
        private val inputActions = listOf("press", "release", "click", "move", "scroll")
        private val commonKeys =
            listOf("key.forward", "key.back", "key.left", "key.right", "key.jump", "key.sneak", "key.sprint", "key.use", "key.attack")
        private val mouseButtons = listOf("left", "right", "middle", "scroll")
        private val booleans = listOf("true", "false")
        private val gameModes = listOf("survival", "creative", "adventure", "spectator")
        private val scoreboardObjectiveFields = listOf("displayname", "rendertype", "displayautoupdate")
        private val scoreboardDisplaySlots = listOf("list", "sidebar", "below_name", "sidebar.team.red", "sidebar.team.blue")
        private val difficulties = listOf("peaceful", "easy", "normal", "hard")
        private val attributes =
            listOf(
                "minecraft:armor",
                "minecraft:attack_damage",
                "minecraft:generic.max_health",
                "minecraft:generic.movement_speed",
                "minecraft:generic.attack_damage",
                "minecraft:generic.armor",
                "minecraft:generic.scale",
                "minecraft:max_health",
                "minecraft:movement_speed",
                "minecraft:scale",
            )
        private val bossbarColors = listOf("pink", "blue", "red", "green", "yellow", "purple", "white")
        private val bossbarStyles = listOf("progress", "notched_6", "notched_10", "notched_12", "notched_20")
        private val commonGamerules =
            listOf("doDaylightCycle", "doMobSpawning", "doWeatherCycle", "keepInventory", "randomTickSpeed", "sendCommandFeedback")
        private val inventorySlots =
            listOf(
                "weapon.mainhand",
                "weapon.offhand",
                "hotbar.0",
                "hotbar.1",
                "hotbar.2",
                "container.0",
                "armor.head",
                "armor.chest",
                "armor.legs",
                "armor.feet",
            )
        private val teamOptions =
            listOf(
                "displayName",
                "color",
                "friendlyFire",
                "seeFriendlyInvisibles",
                "nametagVisibility",
                "deathMessageVisibility",
                "collisionRule",
                "prefix",
                "suffix",
            )
    }
}
