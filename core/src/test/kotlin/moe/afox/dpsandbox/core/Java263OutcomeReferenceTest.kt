package moe.afox.dpsandbox.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** Expected results from the paired vanilla 26.3 CostFuzzer Pass B panel. */
class Java263OutcomeReferenceTest {
    @Test
    fun `append compute and append from storage produce the same ordered list`() {
        val storage = ResourceLocation.parse("demo:append")
        val target = "$storage stack_frame[0]"
        val provider = """{type:"minecraft:score",target:{type:"minecraft:fixed",name:"test"},score:"audit"}"""
        val routines =
            listOf(
                listOf(
                    "execute store result storage $target.tmp int 1 run scoreboard players get test audit",
                    "data modify storage $target.items append from storage $target.tmp",
                ),
                listOf("data modify storage $target.items append compute default integer $provider"),
            )
        for (append in routines) {
            val function =
                buildList {
                    add("data modify storage $target.items set value []")
                    add("scoreboard players set test audit 0")
                    repeat(32) {
                        add("scoreboard players add test audit 1")
                        addAll(append)
                    }
                }
            val sandbox =
                createFunctionSandboxFromString(
                    version = "26.3",
                    functionText = function.joinToString("\n"),
                    functionId = "demo:append",
                )
            sandbox.executeCommand("scoreboard objectives add audit dummy")
            sandbox.executeCommand("data modify storage $storage stack_frame set value [{items:[-1],tmp:0}]")
            sandbox.executeCommand("function demo:append")
            val frame =
                sandbox.world
                    .storage(storage)
                    .getAsJsonArray("stack_frame")[0]
                    .asJsonObject
            assertEquals((1..32).toList(), frame.getAsJsonArray("items").map { it.asInt })
        }
    }

    @Test
    fun `list append keeps earlier storage writes when a later path target fails`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        val storage = ResourceLocation.parse("demo:append")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val store = "execute store success score #success audit store result score #result audit run"
        val provider = """{type:"minecraft:constant",value:7}"""
        for ((initial, expected, result) in listOf(
            Triple("[{entries:[]},{entries:[]}]", "[{entries:[7]},{entries:[7]}]", 2),
            Triple("[{entries:[]},{entries:3}]", "[{entries:[7]},{entries:3}]", 0),
            Triple("[{entries:3},{entries:[]}]", "[{entries:3},{entries:[]}]", 0),
        )) {
            sandbox.executeCommand("data modify storage $storage groups set value $initial")
            sandbox.executeCommand("$store data modify storage $storage groups[].entries append compute default integer $provider")
            assertEquals(if (result == 0) 0 else 1, sandbox.world.getScore("#success", "audit"))
            assertEquals(result, sandbox.world.getScore("#result", "audit"))
            assertEquals(JsonValues.parse(expected), sandbox.world.storage(storage).get("groups"), initial)
        }
    }

    @Test
    fun `macro substitutes typed scalar arguments using vanilla numeric strings`() {
        val sandbox =
            createFunctionSandboxFromString(
                version = "26.3",
                functionText = "\$scoreboard players set #value audit \$(value)",
                functionId = "demo:scalar",
            )
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        for (argument in listOf("1b", "1s", "1L", "1.0f", "1.0d", "\"1\"", "true")) {
            sandbox.executeCommand("scoreboard players set #value audit 0")
            sandbox.executeCommand("function demo:scalar {value:$argument}")
            assertEquals(1, sandbox.world.getScore("#value", "audit"), argument)
        }
        sandbox.executeCommand("data modify storage demo:arguments args set value {value:2.0d}")
        sandbox.executeCommand("function demo:scalar with storage demo:arguments args")
        assertEquals(2, sandbox.world.getScore("#value", "audit"))
    }

    @Test
    fun `advancement commands resolve the execution player and count changed advancements`() {
        val pack = Files.createTempDirectory("dps-advancement-results")
        Files.writeString(pack.resolve("pack.mcmeta"), """{"pack":{"min_format":[121,0],"max_format":[121,0],"description":"test"}}""")
        val file = pack.resolve("data/demo/advancement/two_criteria.json")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """{"criteria":{"first":{"trigger":"minecraft:impossible"},"second":{"trigger":"minecraft:impossible"}},
                "requirements":[["first"],["second"]],"rewards":{"function":"demo:progress_reward"}}""",
        )
        val reward = pack.resolve("data/demo/function/progress_reward.mcfunction")
        Files.createDirectories(reward.parent)
        Files.writeString(reward, "scoreboard players add #rewards audit 1\n")
        val sandbox = createSandbox("26.3", listOf(pack))
        sandbox.createPlayer("Steve")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val store = "execute as Steve store success score #success audit store result score #result audit run"
        val id = "demo:two_criteria"
        for ((operation, success) in listOf(
            "grant @s only $id" to true,
            "grant @s only $id" to false,
            "revoke @s only $id" to true,
            "revoke @s only $id" to false,
            "grant @s only $id missing" to false,
        )) {
            val expected = if (success) 1 else 0
            sandbox.executeCommand("$store advancement $operation")
            assertEquals(expected, sandbox.world.getScore("#success", "audit"), operation)
            assertEquals(expected, sandbox.world.getScore("#result", "audit"), operation)
        }
        assertEquals(1, sandbox.world.getScore("#rewards", "audit"))
        sandbox.executeCommand("$store advancement grant @s only $id first")
        assertEquals(1, sandbox.world.getScore("#result", "audit"))
        assertEquals(1, sandbox.world.getScore("#rewards", "audit"))
        sandbox.executeCommand("$store advancement grant @s only $id second")
        assertEquals(1, sandbox.world.getScore("#result", "audit"))
        assertEquals(2, sandbox.world.getScore("#rewards", "audit"))
    }

    @Test
    fun `loot replace block counts written slots and clears slots beyond generated stacks`() {
        val pack = writeLootPack(Files.createTempDirectory("dps-loot-replace"))
        Files.writeString(
            pack.resolve("data/demo/loot_table/multi.json"),
            """
            {"type":"minecraft:command","pools":[
              {"rolls":1,"entries":[{"type":"minecraft:item","name":"minecraft:apple",
                "functions":[{"function":"minecraft:set_count","count":4}]}]},
              {"rolls":1,"entries":[{"type":"minecraft:item","name":"minecraft:stick",
                "functions":[{"function":"minecraft:set_count","count":3}]}]}
            ]}
            """.trimIndent(),
        )
        val sandbox = createSandbox("26.3", listOf(pack))
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val pos = "0 80 0"
        val store = "execute store success score #success audit store result score #result audit run"

        sandbox.executeCommand("setblock $pos minecraft:barrel")
        sandbox.executeCommand("item replace block $pos container.2 with minecraft:feather")
        sandbox.executeCommand("$store loot replace block $pos container.0 loot demo:multi")
        assertEquals(2, sandbox.world.getScore("#result", "audit"))
        sandbox.executeCommand("execute store result score #apple audit if items block $pos container.0 minecraft:apple")
        sandbox.executeCommand("execute store result score #stick audit if items block $pos container.1 minecraft:stick")
        assertEquals(4, sandbox.world.getScore("#apple", "audit"))
        assertEquals(3, sandbox.world.getScore("#stick", "audit"))

        sandbox.executeCommand("$store loot replace block $pos container.0 0 loot demo:multi")
        assertEquals(1, sandbox.world.getScore("#success", "audit"))
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
        sandbox.executeCommand("execute store result score #tail audit if items block $pos container.2 minecraft:feather")
        assertEquals(1, sandbox.world.getScore("#tail", "audit"))

        sandbox.executeCommand("$store loot replace block $pos container.0 3 loot demo:multi")
        assertEquals(3, sandbox.world.getScore("#result", "audit"))
        sandbox.executeCommand("execute store result score #tail audit if slots block $pos container.2")
        // The third slot remains addressable after its contents are cleared.
        assertEquals(1, sandbox.world.getScore("#tail", "audit"))
        sandbox.executeCommand("execute store result score #tail audit if items block $pos container.2 *")
        assertEquals(0, sandbox.world.getScore("#tail", "audit"))

        sandbox.executeCommand("setblock $pos minecraft:stone")
        sandbox.executeCommand("$store loot replace block $pos container.0 3 loot demo:multi")
        assertEquals(0, sandbox.world.getScore("#success", "audit"))
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
    }

    @Test
    fun `compute float multiplies with float precision before flooring`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val store = "execute store success score #success audit store result score #result audit run"
        for ((literal, scale, result) in listOf(Triple(0.7, 10, 7), Triple(-1.2, 5, -6), Triple(0.7, 0, 0))) {
            sandbox.executeCommand("""$store compute default float {type:"minecraft:constant",value:$literal} $scale""")
            assertEquals(1, sandbox.world.getScore("#success", "audit"), "$literal × $scale")
            assertEquals(result, sandbox.world.getScore("#result", "audit"), "$literal × $scale")
        }
    }

    @Test
    fun `compute entity uses the selected entity and an empty selection fails normally`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val target = "@e[type=minecraft:marker,tag=compute_target,limit=1]"
        val store = "execute store success score #success audit store result score #result audit run"
        val provider = """{type:"minecraft:score",target:"target_entity",score:"audit",fallback:0}"""
        sandbox.executeCommand("""summon minecraft:marker 0 80 0 {Tags:["compute_target"]}""")
        sandbox.executeCommand("scoreboard players set $target audit 7")
        sandbox.executeCommand("$store compute entity $target integer $provider")
        assertEquals(1, sandbox.world.getScore("#success", "audit"))
        assertEquals(7, sandbox.world.getScore("#result", "audit"))

        sandbox.executeCommand("kill $target")
        sandbox.executeCommand("$store compute entity $target integer $provider")
        assertEquals(0, sandbox.world.getScore("#success", "audit"))
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
    }

    @Test
    fun `schedule clear returns removed timers and absent timers fail`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val clear = "execute store success score #success audit store result score #result audit run schedule clear demo:empty"
        sandbox.executeCommand("schedule function demo:empty 2t append")
        sandbox.executeCommand("schedule function demo:empty 3t append")
        sandbox.executeCommand(clear)
        assertEquals(1, sandbox.world.getScore("#success", "audit"))
        assertEquals(2, sandbox.world.getScore("#result", "audit"))
        sandbox.executeCommand(clear)
        assertEquals(0, sandbox.world.getScore("#success", "audit"))
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
    }

    @Test
    fun `schedule rejects unavailable callbacks and a wrapped zero can succeed`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "\$say \$(line)", functionId = "demo:macro")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val store = "execute store success score #success audit store result score #result audit run"
        for (callback in listOf("demo:macro", "demo:missing")) {
            sandbox.executeCommand("$store schedule function $callback 1t")
            assertEquals(0, sandbox.world.getScore("#success", "audit"))
            assertEquals(0, sandbox.world.getScore("#result", "audit"))
        }
        assertEquals(emptyList(), sandbox.world.scheduledFunctions)

        val plain = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        plain.executeCommand("scoreboard objectives add audit dummy")
        plain.executeCommand("$store schedule function demo:empty 0t")
        assertEquals(0, plain.world.getScore("#success", "audit"))
        plain.world.setGameTime(Int.MAX_VALUE.toLong() - 1)
        plain.executeCommand("$store schedule function demo:empty 1t")
        assertEquals(1, plain.world.getScore("#success", "audit"))
        assertEquals(0, plain.world.getScore("#result", "audit"))
        assertEquals(
            Int.MAX_VALUE.toLong(),
            plain.world.scheduledFunctions
                .single()
                .dueTick,
        )
    }

    @Test
    fun `zero results retain success and missing score or path fails`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")

        fun inspect(command: String, successful: Int, result: Int) {
            sandbox.executeCommand("scoreboard players set #success audit 9")
            sandbox.executeCommand("scoreboard players set #result audit 9")
            sandbox.executeCommand("execute store success score #success audit store result score #result audit run $command")
            assertEquals(successful, sandbox.world.getScore("#success", "audit"), command)
            assertEquals(result, sandbox.world.getScore("#result", "audit"), command)
        }

        inspect("scoreboard players get #fixture audit", 0, 0)
        sandbox.executeCommand("scoreboard players set #fixture audit 0")
        inspect("scoreboard players get #fixture audit", 1, 0)
        inspect("data get storage demo:outcome value", 0, 0)
        sandbox.executeCommand("data modify storage demo:outcome value set value 0")
        inspect("data get storage demo:outcome value", 1, 0)
        inspect("data modify storage demo:outcome value set value 1", 1, 1)
        inspect("data modify storage demo:outcome value set value 1", 0, 0)
        assertEquals(
            1,
            sandbox.world
                .storage(ResourceLocation.parse("demo:outcome"))
                .get("value")
                .asInt,
        )
    }

    @Test
    fun `filtering every context skips the command side effect`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        sandbox.executeCommand("scoreboard players set #result audit 0")
        sandbox.executeCommand("execute as @e[tag=missing] run scoreboard players add #result audit 1")
        sandbox.executeCommand("execute if score #result audit matches 1 run scoreboard players add #result audit 1")
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
        sandbox.executeCommand("summon marker 0 80 0 {Tags:[\"present\"]}")
        sandbox.executeCommand("execute as @e[tag=present] run scoreboard players add #result audit 1")
        assertEquals(1, sandbox.world.getScore("#result", "audit"))
    }

    @Test
    fun `block macro runs without a callback and a missing block entity fails`() {
        val sandbox =
            createFunctionSandboxFromString(
                version = "26.3",
                functionText = "\$scoreboard players set #leaf audit \$(x)",
                functionId = "demo:block_macro",
            )
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        sandbox.executeCommand("scoreboard players set #success audit 9")
        sandbox.executeCommand("scoreboard players set #result audit 9")
        val store = "execute store success score #success audit store result score #result audit run"
        val call = "function demo:block_macro with block 128 85 0"

        sandbox.executeCommand("setblock 128 85 0 minecraft:barrel")
        sandbox.executeCommand("$store $call")
        assertEquals(128, sandbox.world.getScore("#leaf", "audit"))
        assertEquals(9, sandbox.world.getScore("#success", "audit"))
        assertEquals(9, sandbox.world.getScore("#result", "audit"))

        sandbox.executeCommand("scoreboard players set #leaf audit 0")
        sandbox.executeCommand("setblock 128 85 0 minecraft:stone")
        sandbox.executeCommand("$store $call")
        assertEquals(0, sandbox.world.getScore("#leaf", "audit"))
        assertEquals(0, sandbox.world.getScore("#success", "audit"))
        assertEquals(0, sandbox.world.getScore("#result", "audit"))
    }

    @Test
    fun `block item replacement succeeds for a barrel and fails for stone`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val replace = "item replace block 128 85 0 container.0 with minecraft:apple"
        val store = "execute store success score #success audit run"

        sandbox.executeCommand("setblock 128 85 0 minecraft:barrel")
        sandbox.executeCommand("$store $replace")
        assertEquals(1, sandbox.world.getScore("#success", "audit"))
        sandbox.executeCommand("execute if items block 128 85 0 container.0 minecraft:apple run scoreboard players set #apple audit 1")
        assertEquals(1, sandbox.world.getScore("#apple", "audit"))

        sandbox.executeCommand("setblock 128 85 0 minecraft:stone")
        sandbox.executeCommand("$store $replace")
        assertEquals(0, sandbox.world.getScore("#success", "audit"))
    }

    @Test
    fun `passenger forks follow the vehicle list order`() {
        val sandbox = createFunctionSandboxFromString(version = "26.3", functionText = "", functionId = "demo:empty")

        fun target(tag: String) = "@e[type=minecraft:armor_stand,tag=$tag,limit=1]"
        for (tag in listOf("vehicle", "first", "second")) {
            sandbox.executeCommand("""summon minecraft:armor_stand 0 80 0 {Tags:["$tag"]}""")
        }
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        sandbox.executeCommand("scoreboard players set ${target("first")} audit 10")
        sandbox.executeCommand("scoreboard players set ${target("second")} audit 20")
        sandbox.executeCommand("ride ${target("second")} mount ${target("vehicle")}")
        sandbox.executeCommand("ride ${target("first")} mount ${target("vehicle")}")
        sandbox.executeCommand("execute as ${target("vehicle")} on passengers run scoreboard players operation #last audit = @s audit")
        assertEquals(10, sandbox.world.getScore("#last", "audit"))
    }
}
