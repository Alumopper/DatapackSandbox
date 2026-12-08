package moe.afox.dpsandbox.cli

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import moe.afox.dpsandbox.core.AdvancementDefinition
import moe.afox.dpsandbox.core.CommandTokenizer
import moe.afox.dpsandbox.core.DatapackSandbox
import moe.afox.dpsandbox.core.EntitySelectors
import moe.afox.dpsandbox.core.ExecutionContext
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.SandboxException
import moe.afox.dpsandbox.core.SandboxPlayer
import moe.afox.dpsandbox.core.TagKey
import java.io.EOFException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class CostEstimationException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal data class CostKnobs(
    val entities: Int? = null,
    val nbtSize: Int? = null,
    val macroPool: Int? = null,
    val advState: String? = null,
    val entityKind: String? = null,
    val playerItems: Int? = null,
) {
    fun forWorld(sandbox: DatapackSandbox, command: String): CostKnobs {
        val players = sandbox.world.players
        val kind = entityKind ?: if (playerItems != null || players.isNotEmpty() && usesPlayers(sandbox, command)) "player" else null
        val inventorySize =
            if (kind == "player") {
                players.values.maxOfOrNull { player ->
                    player.inventory.count { item -> item.count > 0 && item.id != ResourceLocation("minecraft", "air") }
                } ?: 0
            } else {
                null
            }
        return CostKnobs(
            entities = entities ?: if (kind == "player") players.size else sandbox.world.entities.size,
            nbtSize = nbtSize ?: maxNbtSize(sandbox.world.storages.values),
            macroPool = macroPool ?: 1,
            advState = advState ?: inferAdvancementState(sandbox, command),
            entityKind = kind,
            playerItems = playerItems ?: inventorySize,
        )
    }

    fun toJson(phase6Scenarios: Boolean): JsonObject =
        JsonObject().apply {
            entities?.let { addProperty("entity_count", it) }
            nbtSize?.let { addProperty("nbt_size", it) }
            macroPool?.let { addProperty("macro_arg_pool_size", it) }
            advState?.let { addProperty("adv_initial_state", it) }
            if (phase6Scenarios) {
                entityKind?.let { addProperty("entity_kind", it) }
                playerItems?.let { addProperty("player_nbt_items", it) }
            }
        }

    private fun usesPlayers(sandbox: DatapackSandbox, command: String): Boolean {
        val pending = ArrayDeque(listOf(command))
        val visited = mutableSetOf<ResourceLocation>()
        val visitedTags = mutableSetOf<ResourceLocation>()
        while (pending.isNotEmpty()) {
            val text = pending.removeLast().trimStart().removePrefix("/")
            val tokens = runCatching { CommandTokenizer.tokenize(text).map { it.text } }.getOrDefault(emptyList())
            val start = tokens.getOrNull(tokens.indexOfLast { it == "run" } + 1)
            if (start in setOf("say", "me", "teammsg", "tm") && tokens.firstOrNull() == start) return true
            if (tokens.take(2) == listOf("random", "roll")) return true
            if (tokens.any { token ->
                    token.substringBefore('[') in setOf("@a", "@p", "@r") ||
                        token.startsWith('@') &&
                        PLAYER_TYPE_FILTER.containsMatchIn(token) ||
                        token in sandbox.world.players
                }
            ) {
                return true
            }
            if (tokens.any { it.substringBefore('[') == "@s" } &&
                tokens.zipWithNext().none { (first, second) -> first == "as" && second.substringBefore('[') in setOf("@e", "@n") }
            ) {
                return true
            }

            val functionIndex = tokens.indexOfLast { it == "function" }
            if (functionIndex < 0) continue
            val reference = tokens.getOrNull(functionIndex + 1) ?: continue
            val ids =
                when (reference) {
                    "#minecraft:load" -> sandbox.datapack.loadFunctions
                    "#minecraft:tick" -> sandbox.datapack.tickFunctions
                    else -> functionReferences(sandbox, reference, visitedTags)
                }
            ids.filter(visited::add).forEach { id ->
                sandbox.datapack.functions[id]
                    ?.lines
                    ?.forEach { pending.addLast(it.command) }
            }
        }
        return false
    }

    private fun functionReferences(
        sandbox: DatapackSandbox,
        reference: String,
        visitedTags: MutableSet<ResourceLocation>,
    ): List<ResourceLocation> {
        if (!reference.startsWith("#")) return listOfNotNull(runCatching { ResourceLocation.parse(reference) }.getOrNull())
        val id = runCatching { ResourceLocation.parse(reference.removePrefix("#")) }.getOrNull() ?: return emptyList()
        if (!visitedTags.add(id)) return emptyList()
        val tag = sandbox.datapack.tags[TagKey("function", id)] ?: sandbox.datapack.tags[TagKey("functions", id)]
        return tag?.values.orEmpty().flatMap { functionReferences(sandbox, it.id, visitedTags) }
    }

    private fun maxNbtSize(storages: Collection<JsonObject>): Int {
        var largest = 1
        val remaining = ArrayDeque<JsonElement>(storages)
        while (remaining.isNotEmpty()) {
            val (size, children) =
                when (val element = remaining.removeLast()) {
                    is JsonObject -> {
                        element.size() to element.asMap().values
                    }
                    is JsonArray -> {
                        element.size() to element
                    }
                    else -> continue
                }
            if (size >= 1_000_000) return 1_000_000
            largest = maxOf(largest, size)
            children.forEach { if (it.isJsonArray || it.isJsonObject) remaining.addLast(it) }
        }
        return largest
    }

    private fun inferAdvancementState(sandbox: DatapackSandbox, command: String): String {
        val granted =
            try {
                completedForTargets(sandbox, command)
            } catch (_: SandboxException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        return if (granted) "granted" else "ungranted"
    }

    private fun completedForTargets(sandbox: DatapackSandbox, command: String): Boolean {
        if (sandbox.world.players.isEmpty() || "advancement" !in command) return false
        val tokens = CommandTokenizer.tokenize(command.trimStart().removePrefix("/")).map { it.text }
        val start =
            when (tokens.firstOrNull()) {
                "advancement" -> 0
                "execute", "return" -> tokens.indexOfLast { it == "run" } + 1
                else -> return false
            }
        if (tokens.getOrNull(start) != "advancement" || tokens.getOrNull(start + 1) !in listOf("grant", "revoke")) return false
        val target = tokens.getOrNull(start + 2) ?: return false
        val selector = if (target == "@r" || target.startsWith("@r[")) "@a${target.drop(2)}" else target
        val players = EntitySelectors.select(sandbox.world, selector, ExecutionContext()).filterIsInstance<SandboxPlayer>()
        if (players.isEmpty()) return false
        val definitions = sandbox.datapack.advancements
        val mode = tokens.getOrNull(start + 3) ?: return false
        val id = tokens.getOrNull(start + 4)?.let { ResourceLocation.parse(it) }
        val criterion = tokens.getOrNull(start + 5)?.takeIf { mode == "only" }
        val relevant = advancementTargets(definitions, mode, id)
        return relevant.isNotEmpty() &&
            relevant.all { definition ->
                players.all { player ->
                    player.advancementProgress[definition.id]?.let { progress ->
                        if (criterion != null) progress.criteria[criterion] == true else progress.isDone(definition.requirements)
                    } == true
                }
            }
    }

    private fun advancementTargets(
        definitions: Map<ResourceLocation, AdvancementDefinition>,
        mode: String,
        id: ResourceLocation?,
    ): Collection<AdvancementDefinition> {
        if (mode == "everything") return definitions.values
        if (mode !in setOf("only", "from", "through", "until")) return emptyList()
        val root = id?.let(definitions::get) ?: return emptyList()
        val targets = linkedMapOf(root.id to root)
        if (mode == "through" || mode == "until") {
            var parent = root.parent
            while (parent != null) {
                val definition = definitions[parent] ?: return emptyList()
                if (targets.put(parent, definition) != null) return emptyList()
                parent = definition.parent
            }
        }
        if (mode == "through" || mode == "from") {
            val children = definitions.values.groupBy { it.parent }
            val pending = ArrayDeque(listOf(root.id))
            while (pending.isNotEmpty()) {
                children[pending.removeFirst()].orEmpty().forEach { child ->
                    if (targets.put(child.id, child) == null) pending.addLast(child.id)
                }
            }
        }
        return targets.values
    }

    private companion object {
        val PLAYER_TYPE_FILTER = Regex("""[\[,]\s*type\s*=\s*(?:minecraft:)?player\s*[,\]]""")
    }
}

internal data class ScReference(
    val command: String,
    val cycles: Double,
    val allocBytes: Double,
) {
    fun toJson(): JsonObject =
        JsonObject().apply {
            addProperty("command", command)
            addProperty("cycles", cycles)
            addProperty("allocBytes", allocBytes)
        }
}

internal class CostEstimate(
    val json: JsonObject,
) {
    private val cpu = json.getAsJsonObject("cycles")
    private val allocation = json.getAsJsonObject("alloc_bytes")
    val cycles: Double = cpu.get("point").asDouble
    val allocBytes: Double = allocation.get("point").asDouble
    val milliseconds: Double = cpu.get("baseline_ms_at_2304mhz")?.asDouble ?: cycles / CYCLES_PER_MS
    val sdCycles: Double? = cpu.numberOrNull("std")
    val sc: Double? = cpu.numberOrNull("sc")
    val sdSc: Double? = cpu.numberOrNull("std_sc")
    val allocSc: Double? = allocation.numberOrNull("sc")
    val scReference: ScReference? =
        json.get("sc_reference")?.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let { reference ->
            ScReference(reference.get("command").asString, reference.get("cycles").asDouble, reference.get("alloc_bytes").asDouble)
        }

    fun inline(repetitions: Int = 1, format: CostFormat = CostFormat.DEFAULT): String =
        "est_cost=${format.format(this, repetitions)}"

    fun detailed(): String =
        buildString {
            val scText = sc?.let { " | ${decimal(it, 2)} sc" }.orEmpty()
            val allocScText = allocSc?.let { " (${decimal(it, 2)} alloc_sc)" }.orEmpty()
            appendLine("Cycles  ${whole(cycles)} (${decimal(milliseconds, 6)} ms at 2.304 GHz$scText)")
            appendLine("  ${interval(cpu)}")
            appendLine("Allocated bytes  ${whole(allocBytes)}$allocScText")
            appendLine("  ${interval(allocation)}")
            json.get("expert_routing")?.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let { routing ->
                val cpuExpert = routing.getAsJsonObject("cycles")
                val allocExpert = routing.getAsJsonObject("alloc_bytes")
                if (cpuExpert != null && allocExpert != null) {
                    val cpuLabel = "${cpuExpert.get("expert").asString} [${cpuExpert.get("status").asString}]"
                    val allocLabel = "${allocExpert.get("expert").asString} [${allocExpert.get("status").asString}]"
                    appendLine("Expert routing  cycles=$cpuLabel  |  alloc_bytes=$allocLabel")
                }
            }
            json.get("enchant_profiles")?.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let { profiles ->
                appendLine()
                appendLine("Enchant CPU frequency profiles (same allocation estimate)")
                for (name in listOf("low_frequency", "high_frequency")) {
                    val profile = profiles.getAsJsonObject(name)
                    appendLine("  $name: ${decimal(profile.get("sc").asDouble, 2)} sc (${profile.get("support").asString})")
                }
            }
            appendLine()
            appendLine("Top 5 hotspot nodes")
            json.getAsJsonArray("top_hotspots").take(5).forEach { item ->
                val node = item.asJsonObject
                val operation =
                    node
                        .get("operation")
                        ?.takeUnless(JsonElement::isJsonNull)
                        ?.asString
                        .orEmpty()
                val label = operation.ifBlank { node.get("node_type").asString }
                val cpuShare = decimal(node.get("cycles_share_pct").asDouble, 2)
                val allocationShare = decimal(node.get("alloc_share_pct").asDouble, 2)
                appendLine("  ${node.get("node").asString}  $label  $cpuShare% cycles  $allocationShare% allocation")
            }
            val symbolic = json.get("symbolic")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
            if (symbolic != null) {
                appendLine()
                appendLine("Symbolic complexity (E entities, N NBT size, M macro pool, A advancement state)")
                val bounds = symbolic.getAsJsonObject("big_o")
                for (metric in listOf("cycles", "alloc_bytes")) {
                    appendLine("  $metric  ${bounds.get(metric).asString}")
                    symbolic
                        .get(metric)
                        .asString
                        .lineSequence()
                        .forEach { appendLine("  $it") }
                }
                symbolic.getAsJsonArray("coefficients")?.forEach { appendLine("  ${it.asString}") }
            }
        }.trimEnd()

    private fun interval(metric: JsonObject): String {
        val low = whole(metric.get("low_90").asDouble)
        val high = whole(metric.get("high_90").asDouble)
        return "Ensemble SD ${whole(metric.get("std").asDouble)}  |  90% interval $low–$high"
    }

    private fun JsonObject.numberOrNull(key: String): Double? = get(key)?.takeUnless(JsonElement::isJsonNull)?.asDouble

    companion object {
        const val CYCLES_PER_MS = 2_304_000.0

        fun whole(value: Double): String = String.format(Locale.ROOT, "%,.0f", value)

        fun decimal(value: Double, places: Int): String = String.format(Locale.ROOT, "%.${places}f", value)

        fun zero(symbolic: Boolean = false): CostEstimate =
            CostEstimate(
                JsonObject().apply {
                    val metric =
                        JsonObject().apply {
                            listOf("point", "std", "low_90", "high_90", "sc", "std_sc", "low_90_sc", "high_90_sc")
                                .forEach { addProperty(it, 0) }
                        }
                    add("cycles", metric)
                    add("alloc_bytes", metric.deepCopy())
                    add("top_hotspots", JsonArray())
                    if (symbolic) {
                        val complexity =
                            JsonObject().apply {
                                addProperty("cycles", "Cycles = 0")
                                addProperty("alloc_bytes", "Allocated bytes = 0")
                                add(
                                    "big_o",
                                    JsonObject().apply {
                                        addProperty("cycles", "O(1)")
                                        addProperty("alloc_bytes", "O(1)")
                                    },
                                )
                                add("coefficients", JsonArray())
                            }
                        add("symbolic", complexity)
                    }
                },
            )
    }
}

internal class CostEstimatorClient(
    private val bundle: Path? = null,
    private val python: String? = null,
    private val backend: String = "numpy",
) : AutoCloseable {
    private var nextId = 1L
    private var worker: Worker? = null
    private var closed = false

    @Synchronized
    fun estimate(
        command: String? = null,
        packs: List<Path> = emptyList(),
        entry: String? = null,
        knobs: CostKnobs = CostKnobs(),
        symbolic: Boolean = false,
        functions: Map<String, String> = emptyMap(),
    ): CostEstimate {
        check(!closed) { "Cost estimator is closed" }
        val id = nextId++
        val active = worker ?: startWorker().also { worker = it }
        val request =
            JsonObject().apply {
                addProperty("id", id)
                addProperty("command", command)
                add("packs", JsonArray().apply { packs.forEach { add(it.toAbsolutePath().normalize().toString()) } })
                addProperty("entry", entry)
                add("knobs", knobs.toJson(active.phase6Scenarios))
                addProperty("symbolic", symbolic)
                if (functions.isNotEmpty()) {
                    add("functions", JsonObject().apply { functions.forEach { (name, body) -> addProperty(name, body) } })
                }
            }
        val reply =
            try {
                active
                    .exchange("response", 10) {
                        active.input.write(request.toString())
                        active.input.newLine()
                        active.input.flush()
                        active.readObject()
                    }.also {
                        require(it.get("id").asLong == id && it.get("ok").asJsonPrimitive.isBoolean)
                    }
            } catch (error: RuntimeException) {
                throw resetWorker(active, "Could not read a CostFuzzer response", error)
            }
        if (!reply.get("ok").asBoolean) {
            throw CostEstimationException(reply.get("error")?.asString ?: "CostFuzzer could not estimate the command")
        }
        return try {
            reply.remove("id")
            reply.remove("ok")
            CostEstimate(reply)
        } catch (error: RuntimeException) {
            throw resetWorker(active, "Invalid CostFuzzer estimate", error)
        }
    }

    private fun startWorker(): Worker {
        val cwd = Path.of("").toAbsolutePath().normalize()
        val codeSource =
            runCatching {
                Path.of(
                    javaClass.protectionDomain.codeSource.location
                        .toURI(),
                )
            }.getOrNull()
        val repoRoot =
            sequenceOf(cwd, codeSource)
                .filterNotNull()
                .flatMap { path ->
                    generateSequence(path) { it.parent }
                }.firstOrNull { Files.isRegularFile(it.resolve("settings.gradle.kts")) && Files.isDirectory(it.resolve("cli")) } ?: cwd
        val sibling = Path.of("..", "DatapackSandbox-CostFuzzer")
        val unifiedBundle = sibling.resolve("dist/costfuzzer_unified_v1")
        val legacyBundle = sibling.resolve("dist/costfuzzer_v1")
        val candidates =
            listOf(
                repoRoot.resolve(unifiedBundle).normalize(),
                cwd.resolve(unifiedBundle).normalize(),
                repoRoot.resolve(legacyBundle).normalize(),
                cwd.resolve(legacyBundle).normalize(),
            )
        val directory =
            (
                bundle ?: System.getenv("DPS_COST_BUNDLE")?.takeIf(String::isNotBlank)?.let(Path::of)
                    ?: candidates.firstOrNull { Files.isRegularFile(it.resolve("predict_command.py")) } ?: candidates.first()
            ).toAbsolutePath()
                .normalize()
        val script = directory.resolve("predict_command.py")
        if (!Files.isRegularFile(script)) {
            throw CostEstimationException("CostFuzzer bundle missing at $directory. Set --cost-bundle or DPS_COST_BUNDLE.")
        }
        val executable =
            python ?: System.getenv("DPS_COST_PYTHON")?.takeIf(String::isNotBlank)
                ?: listOf(
                    repoRoot.resolve(sibling).resolve(".venv/Scripts/python.exe").normalize(),
                    repoRoot.resolve("../.tools/python-bin/python3.12.exe").normalize(),
                ).firstOrNull { Files.isRegularFile(it) }?.toString() ?: "python"
        val process =
            try {
                ProcessBuilder(executable, script.toString(), "--bundle", directory.toString(), "--serve", "--backend", backend)
                    .apply {
                        environment()["PYTHONIOENCODING"] = "UTF-8"
                        environment()["PYTHONDONTWRITEBYTECODE"] = "1"
                    }.start()
            } catch (error: IOException) {
                throw CostEstimationException("Could not start CostFuzzer with $executable. Set --cost-python or DPS_COST_PYTHON.", error)
            }
        val active = Worker(process)
        try {
            val ready = active.exchange("startup", 20, active::readObject)
            val schema = ready.get("schema").asInt
            require(ready.get("ready").asBoolean && schema in 2..10 && ready.get("backend").asString == backend) {
                "Expected a schema 2–10 $backend worker"
            }
            val fields = ready.getAsJsonArray("scenario_fields")?.map(JsonElement::getAsString).orEmpty()
            active.phase6Scenarios = schema >= 6 || ("entity_kind" in fields && "player_nbt_items" in fields)
        } catch (error: RuntimeException) {
            throw resetWorker(active, "Could not initialize CostFuzzer at $directory", error)
        }
        return active
    }

    private fun resetWorker(active: Worker, message: String, error: RuntimeException): CostEstimationException {
        worker = null
        active.shutdown(graceful = false)
        val stderr =
            active
                .stderr()
                .lineSequence()
                .lastOrNull { it.isNotBlank() }
                ?.trim()
        val details = listOfNotNull(error.message, stderr).filter(String::isNotBlank).distinct().joinToString(". ")
        return CostEstimationException(if (details.isBlank()) message else "$message. $details", error)
    }

    @Synchronized
    override fun close() {
        closed = true
        worker?.shutdown(graceful = true)
        worker = null
    }

    private class Worker(
        private val process: Process,
    ) {
        var phase6Scenarios = false
        val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
        private val output = process.inputStream.bufferedReader(Charsets.UTF_8)
        private val errorTail = StringBuilder()
        private val errorReader =
            Thread.startVirtualThread {
                runCatching {
                    process.errorStream.reader(Charsets.UTF_8).use { stream ->
                        val buffer = CharArray(1024)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count == -1) break
                            synchronized(errorTail) {
                                errorTail.append(buffer, 0, count)
                                if (errorTail.length > 2048) errorTail.delete(0, errorTail.length - 2048)
                            }
                        }
                    }
                }
            }

        fun readObject(): JsonObject =
            JsonParser.parseString(output.readLine() ?: throw EOFException("CostFuzzer closed its output")).asJsonObject

        fun <T> exchange(phase: String, seconds: Long, action: () -> T): T {
            val task = FutureTask(action)
            Thread.startVirtualThread(task)
            return try {
                task.get(seconds, TimeUnit.SECONDS)
            } catch (error: TimeoutException) {
                throw CostEstimationException("CostFuzzer $phase timed out after $seconds seconds", error)
            } catch (error: ExecutionException) {
                throw CostEstimationException(error.cause?.message ?: "CostFuzzer $phase failed", error.cause)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CostEstimationException("CostFuzzer $phase was interrupted", error)
            }
        }

        fun stderr(): String = synchronized(errorTail) { errorTail.toString().trim() }

        fun shutdown(graceful: Boolean) {
            if (graceful) runCatching { input.close() } else process.destroyForcibly()
            try {
                if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(500, TimeUnit.MILLISECONDS)
                }
                errorReader.join(100)
            } catch (_: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
            } finally {
                runCatching { input.close() }
                runCatching { output.close() }
            }
        }
    }
}
