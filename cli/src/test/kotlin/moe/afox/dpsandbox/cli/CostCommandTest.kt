package moe.afox.dpsandbox.cli

import com.google.gson.JsonParser
import moe.afox.dpsandbox.core.AdvancementProgress
import moe.afox.dpsandbox.core.ItemStack
import moe.afox.dpsandbox.core.ResourceLocation
import moe.afox.dpsandbox.core.VersionProfiles
import moe.afox.dpsandbox.core.createSandbox
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal fun writeCostWorkerFixture(bundle: Path, schema: Int = 5): List<String> {
    Files.createDirectories(bundle)
    Files.writeString(
        bundle.resolve("predict_command.py"),
        """
        import json
        import sys

        backend = sys.argv[sys.argv.index("--backend") + 1]
        print(json.dumps({"ready": True, "schema": $schema, "backend": backend}), flush=True)
        for sequence, line in enumerate(sys.stdin, 1):
            request = json.loads(line)
            if request.get("command") == "invalid":
                print(json.dumps({"id": request["id"], "ok": False, "error": "bad test command"}), flush=True)
                continue
            response = {
                "id": request["id"], "ok": True, "sequence": sequence, "request": request,
                "cycles": {"point": 14820, "std": 23, "low_90": 14700, "high_90": 15000, "sc": 1.5, "std_sc": 23 / 9880},
                "alloc_bytes": {"point": 4200, "std": 19, "low_90": 4100, "high_90": 4300, "sc": 2.1},
                "sc_reference": {"command": "scoreboard players add #x test 1", "cycles": 9880, "alloc_bytes": 2000},
                "top_hotspots": [{"node": "root", "operation": "測試", "node_type": "command",
                                  "cycles_share_pct": 100, "alloc_share_pct": 100}],
                "symbolic": None,
            }
            if request.get("symbolic"):
                response["symbolic"] = {"cycles": "c0 + c1 E", "alloc_bytes": "a0", "coefficients": ["c0 = 1"],
                                        "big_o": {"cycles": "O(E)", "alloc_bytes": "O(1)"}}
            if (request.get("command") or "").startswith("enchant "):
                response["enchant_profiles"] = {
                    "low_frequency": {"sc": 100.0, "support": "interpolated"},
                    "high_frequency": {"sc": 20.0, "support": "interpolated"},
                }
            print(json.dumps(response, ensure_ascii=False), flush=True)
        """.trimIndent(),
    )
    val cwd = Path.of("").toAbsolutePath().normalize()
    val siblingPython =
        generateSequence(cwd) { it.parent }
            .flatMap { root ->
                listOf("Scripts/python.exe", "bin/python").asSequence().map {
                    root.resolve("../DatapackSandbox-CostFuzzer/.venv/$it").normalize()
                }
            }.firstOrNull(Files::isRegularFile)
    val python =
        listOfNotNull(System.getenv("DPS_COST_PYTHON"), siblingPython?.toString(), "python", "python3")
            .firstOrNull { executable ->
                runCatching {
                    val process =
                        ProcessBuilder(executable, "--version")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start()
                    if (process.waitFor(3, TimeUnit.SECONDS)) {
                        process.exitValue() == 0
                    } else {
                        process.destroyForcibly()
                        false
                    }
                }.getOrDefault(false)
            }
    assumeTrue(python != null, "Python is required for the CostFuzzer worker protocol tests")
    return listOf("--cost-bundle", bundle.toString(), "--cost-python", checkNotNull(python))
}

class CostCommandTest : RunCommandTestSupport() {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `cost command prints detailed symbolic cost for Minecraft text`() {
        val options = writeCostWorkerFixture(temp.resolve("fixture bundle"))
        val output =
            captureStdout {
                main((listOf("cost", "--command", "say hello", "--backend", "onnx", "--symbolic") + options).toTypedArray())
            }
        assertContains(output, "Cycles  14,820 (0.006432 ms at 2.304 GHz")
        assertContains(output, "1.50 sc")
        assertTrue("90% interval 14,700–15,000" in output, output)
        assertContains(output, "Allocated bytes  4,200")
        assertContains(output, "2.10 alloc_sc")
        assertTrue("測試  100.00% cycles" in output, output)
        assertTrue("O(E)" in output && "c0 + c1 E" in output, output)
    }

    @Test
    fun `cost command prints preset and custom formats`() {
        val args = listOf("cost", "--command", "say hello") + writeCostWorkerFixture(temp.resolve("bundle"))
        val formats =
            mapOf(
                "sc" to "est_cost=1.50 sc",
                "compact" to "est_cost=1.50 sc (14.8k cyc, 4.1 KB)",
                "{sc} sc ({ms} ms)" to "est_cost=1.50 sc (0.0064 ms)",
            )
        for ((format, expected) in formats) {
            val output = captureStdout { main((args + listOf("--cost-format", format)).toTypedArray()) }
            assertEquals(expected, output.trim())
        }
    }

    @Test
    fun `cost command prints both enchant frequency profiles`() {
        val options = writeCostWorkerFixture(temp.resolve("enchant-bundle"), 10)
        val output =
            captureStdout {
                main((listOf("cost", "--command", "enchant @a minecraft:sharpness 5") + options).toTypedArray())
            }
        assertContains(output, "low_frequency: 100.00 sc (interpolated)")
        assertContains(output, "high_frequency: 20.00 sc (interpolated)")
    }

    @Test
    fun `cost command rejects unknown format placeholder`() {
        val result = runCliProcess("cost", "--command", "say hello", "--cost-format", "{unknown}")

        assertNotEquals(0, result.exitCode, result.output)
        assertContains(result.output, "Invalid cost format placeholder '{unknown}'")
        CostFormat.supportedFormats.lineSequence().forEach { assertContains(result.output, it) }
    }

    @Test
    fun `cost pack forwards entry and knobs and emits parseable JSON`() {
        val options = writeCostWorkerFixture(temp.resolve("bundle"))
        val pack = writeDependencyPack(temp.resolve("pack"), "reward", "say test reward\n")
        val args =
            listOf(
                "cost",
                "--pack",
                pack.toString(),
                "--function",
                "demo:reward",
                "--entities",
                "20",
                "--nbt-size",
                "16",
                "--macro-pool",
                "3",
                "--adv-state",
                "granted",
                "--json",
                "--cost-format",
                "sc",
            )
        val output = captureStdout { main((args + options).toTypedArray()) }
        val result = JsonParser.parseString(output).asJsonObject
        val request = result.getAsJsonObject("request")
        assertEquals(14820, result.getAsJsonObject("cycles").get("point").asInt)
        assertEquals(1.5, result.getAsJsonObject("cycles").get("sc").asDouble)
        assertEquals(2.1, result.getAsJsonObject("alloc_bytes").get("sc").asDouble)
        assertEquals(9880.0, result.getAsJsonObject("sc_reference").get("cycles").asDouble)
        assertEquals("1.50 sc", result.get("formatted").asString)
        assertEquals("demo:reward", request.get("entry").asString)
        assertEquals(pack.toString(), request.getAsJsonArray("packs")[0].asString)
        assertTrue(request.get("command").isJsonNull)
        val knobs = request.getAsJsonObject("knobs")
        assertEquals(20, knobs.get("entity_count").asInt)
        assertEquals(16, knobs.get("nbt_size").asInt)
        assertEquals(3, knobs.get("macro_arg_pool_size").asInt)
        assertEquals("granted", knobs.get("adv_initial_state").asString)
    }

    @Test
    fun `worker persists after a failed estimate`() {
        val bundle = temp.resolve("worker")
        val options = writeCostWorkerFixture(bundle)
        CostEstimatorClient(bundle, options.last()).use { estimator ->
            assertEquals(
                1,
                estimator
                    .estimate(command = "say 喵")
                    .json
                    .get("sequence")
                    .asInt,
            )
            val error = assertFailsWith<CostEstimationException> { estimator.estimate(command = "invalid") }
            assertEquals("bad test command", error.message)
            val next = estimator.estimate(command = "say 喵 again")
            assertEquals(3, next.json.get("sequence").asInt)
            assertEquals(
                "say 喵 again",
                next.json
                    .getAsJsonObject("request")
                    .get("command")
                    .asString,
            )
        }
    }

    @Test
    fun `cost passes player scenario options to schema 6 through 10 workers`() {
        for ((schema, items) in listOf(6 to 36, 7 to 0, 8 to 12, 9 to 36, 10 to 12)) {
            val args =
                listOf(
                    "cost",
                    "--command",
                    "data get entity @s Health",
                    "--entity-kind",
                    "player",
                    "--player-items",
                    "$items",
                    "--json",
                ) + writeCostWorkerFixture(temp.resolve("bundle-$schema"), schema)
            val output = captureStdout { main(args.toTypedArray()) }
            val knobs =
                JsonParser
                    .parseString(output)
                    .asJsonObject
                    .getAsJsonObject("request")
                    .getAsJsonObject("knobs")
            assertEquals("player", knobs.get("entity_kind").asString)
            assertEquals(items, knobs.get("player_nbt_items").asInt)
        }
    }

    @Test
    fun `world reads occupied player slots before an estimate and honors overrides`() {
        val pack = writeDependencyPack(temp.resolve("player-pack"), "inspect", "data get entity @s Pos[0]\n")
        val sandbox = createSandbox(VersionProfiles.default.id, listOf(pack))
        val player = sandbox.createPlayer("Alex")
        player.inventory += ItemStack(ResourceLocation.parse("minecraft:iron_sword"))
        player.inventory += ItemStack(ResourceLocation.parse("minecraft:air"))
        player.inventory += ItemStack(ResourceLocation.parse("minecraft:bread"), count = 16)
        val before = sandbox.snapshotString()

        val direct = CostKnobs().forWorld(sandbox, "execute as @a run data get entity @s Inventory")
        assertEquals("player", direct.entityKind)
        assertEquals(sandbox.world.players.size, direct.entities)
        assertEquals(2, direct.playerItems)
        assertEquals(2, CostKnobs().forWorld(sandbox, "function demo:inspect").playerItems)
        assertEquals(36, CostKnobs(playerItems = 36).forWorld(sandbox, "data get entity Alex Health").playerItems)
        assertEquals(before, sandbox.snapshotString())
    }

    @Test
    fun `world knobs count entities and the largest nested NBT container`() {
        val pack = writeDependencyPack(temp.resolve("world-pack"), "test", "say test\n")
        val sandbox = createSandbox(VersionProfiles.default.id, listOf(pack))
        sandbox.createPlayer("Alex")
        sandbox.world.storages[ResourceLocation.parse("demo:work")] =
            JsonParser.parseString("""{"root":{"nested":[1,2,3,4,5]}}""").asJsonObject
        assertEquals(CostKnobs(2, 5, 1, "ungranted"), CostKnobs().forWorld(sandbox, "scoreboard players get #x test"))
        assertEquals(sandbox.world.players.size, CostKnobs().forWorld(sandbox, "say test").entities)
        assertEquals("player", CostKnobs().forWorld(sandbox, "random roll 1..10").entityKind)
        assertEquals("player", CostKnobs().forWorld(sandbox, "me waves").entityKind)
        assertEquals("player", CostKnobs().forWorld(sandbox, "teammsg hello").entityKind)
        val explicit = CostKnobs(20, 128, 3, "granted")
        assertEquals(explicit, explicit.forWorld(sandbox, "scoreboard players get #x test"))
    }

    @Test
    fun `world knobs resolve nested custom function tags`() {
        val pack = writeDependencyPack(temp.resolve("tag-pack"), "inspect", "data get entity @s Inventory")
        val tags = Files.createDirectories(pack.resolve("data/demo/tags/function"))
        Files.writeString(tags.resolve("inner.json"), """{"values":["demo:inspect"]}""")
        Files.writeString(tags.resolve("outer.json"), """{"values":["#demo:inner"]}""")
        val sandbox = createSandbox(VersionProfiles.default.id, listOf(pack))
        sandbox.createPlayer("Alex")
        assertEquals("player", CostKnobs().forWorld(sandbox, "function #demo:outer").entityKind)
    }

    @Test
    fun `world knobs read advancement progress across tree modes without changing state`() {
        val pack = writeDependencyPack(temp.resolve("advancement-pack"), "reward", "say test reward\n")
        val directory = Files.createDirectories(pack.resolve("data/demo/advancement"))
        Files.writeString(directory.resolve("parent.json"), """{"criteria":{"ready":{"trigger":"minecraft:impossible"}}}""")
        Files.writeString(
            directory.resolve("child.json"),
            """{"parent":"demo:parent","criteria":{"ready":{"trigger":"minecraft:impossible"}}}""",
        )
        val sandbox = createSandbox(VersionProfiles.default.id, listOf(pack))
        val player = sandbox.createPlayer("Alex")
        player.advancementProgress[ResourceLocation.parse("demo:parent")] = AdvancementProgress(linkedMapOf("ready" to true))
        val before = sandbox.snapshotString()
        val criterion = "advancement grant @a[name=Alex,sort=random] only demo:parent ready"
        assertEquals("granted", CostKnobs().forWorld(sandbox, criterion).advState)
        assertEquals("granted", CostKnobs().forWorld(sandbox, "advancement grant @r[name=Alex] only demo:parent").advState)
        assertEquals("ungranted", CostKnobs().forWorld(sandbox, "advancement grant Alex from demo:parent").advState)
        assertEquals(before, sandbox.snapshotString())
    }

    @Test
    fun `detailed output renders expert routing metadata when present`() {
        val payload =
            JsonParser
                .parseString(
                    """
                    {
                      "cycles": {"point": 322854, "std": 23550, "low_90": 288262, "high_90": 361596, "sc": 32.68},
                      "alloc_bytes": {"point": 242925, "std": 5170, "low_90": 234710, "high_90": 251427, "sc": 121.46},
                      "top_hotspots": [{"node": "root", "operation": "data", "node_type": "command", "cycles_share_pct": 100, "alloc_share_pct": 100}],
                      "expert_routing": {
                        "cycles": {"expert": "phase115_entity_nbt_cost_v1", "status": "audited_diagnostic"},
                        "alloc_bytes": {"expert": "phase115_entity_nbt_cost_v1", "status": "audited_diagnostic"}
                      }
                    }
                    """.trimIndent(),
                ).asJsonObject
        val output = CostEstimate(payload).detailed()
        assertContains(
            output,
            "Expert routing  cycles=phase115_entity_nbt_cost_v1 [audited_diagnostic]  |  alloc_bytes=phase115_entity_nbt_cost_v1 [audited_diagnostic]",
        )
    }
}
