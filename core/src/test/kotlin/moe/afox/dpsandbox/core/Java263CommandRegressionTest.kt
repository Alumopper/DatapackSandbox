package moe.afox.dpsandbox.core

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Java263CommandRegressionTest {
    private fun sandbox() =
        createFunctionSandboxFromString(
            version = "26.3",
            functionText = "",
            functionId = "audit:empty",
            unsupportedFeatureMode = UnsupportedFeatureMode.ERROR,
        )

    @Test
    fun `dimension isolation survives block data item operations and checkpoint restore`() {
        val s = sandbox()
        val nether = "execute in the_nether run "
        val pos = BlockPos(0, 64, 0)
        s.executeCommand("setblock 0 64 0 chest")
        s.executeCommand(nether + "setblock 0 64 0 chest")
        s.executeCommand(nether + "data modify block 0 64 0 Lock set value 'audit'")
        s.executeCommand(nether + "item fill block 0 64 0 container.* with stone")
        s.executeCommand(nether + "forceload add 48 48")
        s.executeCommand(nether + "fillbiome 0 64 0 0 64 0 forest")
        val checkpoint = s.world.checkpointCopy()
        s.executeCommand(nether + "setblock 0 64 0 air")
        s.world.restoreCheckpointState(checkpoint)
        s.executeCommand("execute in the_nether if block 0 64 0 chest{Lock:'audit'} if loaded 48 64 48 if biome 2 65 1 #minecraft:is_overworld if items block 0 64 0 container.26 stone run say nether")
        s.executeCommand("execute unless block 0 64 0 chest{Lock:'audit'} unless loaded 48 64 48 unless biome 0 64 0 forest unless items block 0 64 0 container.* stone run say overworld")
        assertEquals(
            listOf("nether", "overworld"),
            s.world.outputs
                .filter { it.command == "say" }
                .map { it.rawText },
        )
        assertEquals(
            "minecraft:chest",
            s.world
                .requireBlock(pos)
                .id
                .toString(),
        )
        val blocks = s.snapshotJson().getAsJsonArray("blocks")
        assertEquals(2, blocks.size())
        assertEquals(1, blocks.count { it.asJsonObject.get("dimension")?.asString == "minecraft:the_nether" })
    }

    @Test
    fun `filtered fill and overlapping clone move preserve excluded cells and air`() {
        val s = sandbox()

        fun block(x: Int) =
            s.world
                .block(BlockPos(x, 64, 0))
                ?.id
                ?.path
        s.executeCommand("fill 0 64 0 2 64 0 stone")
        s.executeCommand("setblock 1 64 0 dirt")
        s.executeCommand("fill 0 64 0 2 64 0 glass replace stone strict")
        assertEquals(listOf("glass", "dirt", "glass"), (0..2).map(::block))
        assertFailsWith<SandboxException> { s.executeCommand("clone 0 64 0 2 64 0 1 64 0") }
        s.executeCommand("clone 0 64 0 2 64 0 1 64 0 filtered glass move")
        assertEquals(listOf(null, "glass", null, "glass"), (0..3).map(::block))
        s.executeCommand("clone 0 64 0 0 64 0 3 64 0 replace")
        assertNull(block(3))
        s.executeCommand("clone 1 64 0 1 64 0 to the_end 1 64 0 strict")
        s.executeCommand("execute in the_end if block 1 64 0 glass run say copied")
        assertEquals(
            "copied",
            s.world.outputs
                .last()
                .rawText,
        )
        s.executeCommand("scoreboard objectives add audit dummy")
        for (cmd in listOf("setblock 1 64 0 glass", "setblock 1 64 0 stone keep")) {
            s.executeCommand("scoreboard players set result audit 7")
            s.executeCommand("execute store success score result audit run $cmd")
            assertEquals(0, s.world.getScore("result", "audit"))
        }
    }

    @Test
    fun `item sources map in order and count existing slots separately from item counts`() {
        val s = sandbox()
        s.executeCommand("setblock 0 64 0 hopper")
        s.executeCommand("item fill block 0 64 0 container.* with dirt")
        s.executeCommand("item replace entity Steve hotbar.0 with apple 3")
        s.executeCommand("item replace entity Steve hotbar.1 with stone")
        val slots = """[{type:slot_range,slots:"hotbar.0"},{type:slot_range,slots:"hotbar.1"}]"""
        for ((action, apples, dirt) in listOf(Triple("replace", 3, 3), Triple("fill", 9, 0), Triple("override", 3, 0))) {
            s.executeCommand("item $action block 0 64 0 container.* from entity Steve $slots")

            fun count(condition: String): Int {
                s.executeCommand("execute if $condition")
                return s.world.outputs
                    .last()
                    .text
                    .toInt()
            }
            assertEquals(5, count("slots block 0 64 0 container.*"))
            assertEquals(apples, count("items block 0 64 0 container.* apple"))
            assertEquals(dirt, count("items block 0 64 0 container.* dirt"))
        }
        assertFailsWith<SandboxException> { s.executeCommand("item replace entity Steve bogus.slot with wheat") }
    }

    @Test
    fun `ride forks only direct passengers and keeps the positioned command source`() {
        val s = sandbox()
        for (id in listOf("cart", "a", "b", "child")) s.executeCommand("""summon pig 0 0 0 {Tags:["$id"]}""")

        fun selector(tag: String) = "@e[tag=$tag,limit=1]"
        for ((rider, vehicle) in listOf("a" to "cart", "b" to "cart", "child" to "a")) {
            s.executeCommand("ride ${selector(rider)} mount ${selector(vehicle)}")
        }
        assertFailsWith<SandboxException> { s.executeCommand("ride ${selector("cart")} mount ${selector("child")}") }
        s.executeCommand("execute positioned 8 70 5 as ${selector("cart")} on passengers run tp ~ ~ ~")
        assertEquals(
            setOf("a", "b"),
            s.world.entities
                .filter { it.position == Position(8.0, 70.0, 5.0) }
                .flatMap { it.tags }
                .toSet(),
        )
        s.executeCommand("execute as ${selector("a")} on vehicle run tag @s add seen")
        assertTrue(
            "seen" in
                s.world.entities
                    .single { "cart" in it.tags }
                    .tags,
        )
        s.executeCommand("kill ${selector("cart")}")
        s.executeCommand("ride ${selector("a")} mount ${selector("b")}")
        s.executeCommand("execute as ${selector("a")} on vehicle run say mounted again")
        assertEquals(
            "mounted again",
            s.world.outputs
                .last { it.command == "say" }
                .rawText,
        )
    }

    @Test
    fun `reload rereads functions and resource priority follows enabled packs`(
        @TempDir root: Path,
    ) {
        fun pack(name: String): Path {
            val path = root.resolve(name)
            Files.createDirectories(path.resolve("data/audit/function"))
            Files.writeString(path.resolve("pack.mcmeta"), """{"pack":{"description":"audit","min_format":[121,0],"max_format":[121,0]}}""")
            Files.writeString(path.resolve("data/audit/function/message.mcfunction"), "say $name")
            return path
        }
        val first = pack("first")
        val second = pack("second")
        val s = createSandbox("26.3", listOf(first, second), unsupportedFeatureMode = UnsupportedFeatureMode.ERROR)

        fun message(): String {
            s.executeCommand("function audit:message")
            return s.world.outputs
                .last { it.command == "say" }
                .rawText
                .orEmpty()
        }
        assertEquals("second", message())
        s.executeCommand("datapack disable \"file/second\"")
        assertEquals("first", message())
        s.executeCommand("datapack enable \"file/second\" first")
        assertEquals("first", message())
        Files.writeString(first.resolve("data/audit/function/message.mcfunction"), "say updated")
        s.executeCommand("reload")
        assertEquals("updated", message())
        s.executeCommand("datapack create new \"Sandbox pack\"")
        s.executeCommand("datapack list available")
        assertTrue(
            s.world.outputs
                .last()
                .payload
                .toString()
                .contains("file/new"),
        )
        val predicate = first.resolve("data/audit/predicate/broken.json")
        Files.createDirectories(predicate.parent)
        Files.writeString(predicate, "{")
        assertFailsWith<SandboxException> { s.executeCommand("reload") }
        assertEquals("updated", message())
    }

    @Test
    fun `clear preserves slot indices and effects expire into the weaker layer`() {
        val s = sandbox()
        s.executeCommand("item replace entity Steve hotbar.0 with stone")
        s.executeCommand("item replace entity Steve hotbar.1 with apple")
        s.executeCommand("clear Steve stone")
        s.executeCommand("execute if items entity Steve hotbar.1 apple run say retained")
        assertEquals(
            "retained",
            s.world.outputs
                .last { it.command == "say" }
                .rawText,
        )
        s.executeCommand("effect give Steve speed infinite")
        s.executeCommand("effect give Steve speed 1 2")
        val player = s.world.requirePlayer("Steve")
        val speed = ResourceLocation.parse("speed")
        assertEquals(2, player.effectDetails.getValue(speed).amplifier)
        s.runTicks(20)
        assertEquals(-1, player.effectDetails.getValue(speed).durationTicks)
        assertEquals(0, player.effectDetails.getValue(speed).amplifier)
        player.health = 8.0
        s.executeCommand("effect give Steve instant_health")
        s.runTicks(1)
        assertEquals(12.0, player.health)
        assertNull(player.effectDetails[ResourceLocation.parse("instant_health")])
        s.executeCommand("execute as Steve run playsound block.note_block.pling")
        assertEquals(
            1,
            s.world.soundRequests
                .getValue("Steve")
                .size,
        )
        s.executeCommand("stopsound Steve * block.note_block.pling")
        assertTrue(s.world.soundRequests.isEmpty())
    }

    @Test
    fun `pet owners projectile origins and damage attackers refer to the appropriate entity`() {
        val s = sandbox()
        val player = s.world.requirePlayer("Steve")
        for (type in listOf("wolf", "arrow")) {
            s.executeCommand("""summon $type ~ ~ ~ {owner:"${player.uuid}"}""")
        }
        s.executeCommand("execute as @e[type=wolf] on owner run tag @s add pet_owner")
        s.executeCommand("execute as @e[type=wolf] on origin run tag @s add wrong_origin")
        s.executeCommand("execute as @e[type=arrow] on origin run tag @s add shooter")
        s.executeCommand("execute as @e[type=arrow] on owner run tag @s add wrong_owner")
        s.executeCommand("damage @e[type=wolf,limit=1] 1 minecraft:generic by Steve")
        s.executeCommand("execute as @e[type=wolf] on attacker run tag @s add attacker")
        s.executeCommand("""summon pig ~ ~ ~ {leash:{UUID:"${player.uuid}"}}""")
        s.executeCommand("execute as @e[type=pig] on leasher run tag @s add leasher")
        s.executeCommand("""summon zombified_piglin ~ ~ ~ {angry_at:"${player.uuid}"}""")
        s.executeCommand("execute as @e[type=zombified_piglin] on target run tag @s add target")
        s.executeCommand("summon oak_boat")
        s.executeCommand("ride Steve mount @e[type=oak_boat,limit=1]")
        s.executeCommand("execute as @e[type=oak_boat] on controller run tag @s add pilot")
        assertEquals(setOf("pet_owner", "shooter", "attacker", "leasher", "target", "pilot"), player.tags)
    }

    @Test
    fun `heightmaps and NBT path conditions use the selected blocks and values`() {
        val s = sandbox()
        s.executeCommand("setblock 1 64 1 stone")
        s.executeCommand("setblock 1 70 1 oak_leaves")
        val player = s.world.requirePlayer("Steve")
        for ((map, y) in listOf("world_surface" to 71, "motion_blocking_no_leaves" to 65)) {
            s.executeCommand("execute positioned 1 0 1 positioned over $map run tp Steve ~ ~ ~")
            assertEquals(y.toDouble(), player.position.y)
        }
        s.executeCommand("data merge storage audit:rows {rows:[{n:1},{n:2}]}")
        s.executeCommand("scoreboard objectives add audit dummy")
        s.executeCommand("execute store result score matches audit if data storage audit:rows rows[].n")
        assertEquals(2, s.world.getScore("matches", "audit"))
        s.executeCommand("data modify storage audit:rows rows[].n set value 9")
        s.executeCommand("execute store result score matches audit if data storage audit:rows rows[{n:9}]")
        assertEquals(2, s.world.getScore("matches", "audit"))
        s.executeCommand("data remove storage audit:rows rows[].n")
        s.executeCommand("execute unless data storage audit:rows rows[].n run say removed")
        assertEquals(
            "removed",
            s.world.outputs
                .last { it.command == "say" }
                .rawText,
        )
    }

    @Test
    fun `stopwatch uses millisecond clock samples and truncates a negative scaled result`() {
        val s = sandbox()
        var nanos = 900_000L
        s.world.monotonicNanos = { nanos }
        s.executeCommand("stopwatch create audit:boundary")
        s.executeCommand("scoreboard objectives add audit.success dummy")
        s.executeCommand("scoreboard objectives add audit.result dummy")
        val query = "execute store success score #success audit.success store result score #result audit.result run stopwatch query audit:boundary"

        nanos = 1_100_000L
        s.executeCommand("$query 1000")
        assertEquals(1, s.world.getScore("#result", "audit.result"))
        s.executeCommand("$query -250")
        assertEquals(1, s.world.getScore("#success", "audit.success"))
        assertEquals(0, s.world.getScore("#result", "audit.result"))
        s.executeCommand("execute if stopwatch audit:boundary 0.001 run say millisecond")
        assertEquals(
            "millisecond",
            s.world.outputs
                .last()
                .rawText,
        )

        s.executeCommand("stopwatch restart audit:boundary")
        nanos = 2_500_100_000L
        s.executeCommand("$query -1")
        assertEquals(-2, s.world.getScore("#result", "audit.result"))
    }

    @Test
    fun `entity NBT reads and filters follow the live passenger tree`() {
        val sandbox = sandbox()
        val parent = "@e[tag=parent,limit=1]"
        val child = "@e[tag=child,limit=1]"
        val grandchild = "@e[tag=grandchild,limit=1]"
        for (tag in listOf("parent", "child", "grandchild")) {
            sandbox.executeCommand("""summon minecraft:armor_stand 0 64 0 {Tags:["$tag"]}""")
        }
        sandbox.executeCommand("ride $child mount $parent")
        sandbox.executeCommand("ride $grandchild mount $child")
        sandbox.executeCommand("scoreboard objectives add audit dummy")
        val name = "Passengers[0].Passengers[0].Tags[0]"
        sandbox.executeCommand("execute store result score #len audit run data get entity $parent $name")
        assertEquals("grandchild".length, sandbox.world.getScore("#len", "audit"))
        sandbox.executeCommand("data modify storage audit:mount name set from entity $parent $name")
        assertEquals(
            "grandchild",
            sandbox.world
                .storage(ResourceLocation.parse("audit:mount"))
                .get("name")
                .asString,
        )

        val filter = """{Passengers:[{Passengers:[{Tags:["grandchild"]}]}]}"""
        sandbox.executeCommand("execute store success score #filter audit if entity @e[tag=parent,nbt=$filter]")
        assertEquals(1, sandbox.world.getScore("#filter", "audit"))
        val condition = """{type:"minecraft:entity_properties",entity:"this",predicate:{nbt:$filter}}"""
        sandbox.executeCommand("execute as $parent if predicate $condition run scoreboard players set #predicate audit 1")
        assertEquals(1, sandbox.world.getScore("#predicate", "audit"))

        sandbox.executeCommand("ride $grandchild dismount")
        sandbox.executeCommand("execute store success score #found audit if data entity $parent $name")
        assertEquals(0, sandbox.world.getScore("#found", "audit"))
        sandbox.executeCommand("execute store success score #filter audit if entity @e[tag=parent,nbt=$filter]")
        assertEquals(0, sandbox.world.getScore("#filter", "audit"))
    }

    @Test
    fun `time predicate reads the named clock and applies the period before evaluating providers`() {
        val s = sandbox()
        s.world.setGameTime(50)
        s.executeCommand("time of overworld set 13")
        s.executeCommand("time of the_end set 24013")
        s.executeCommand("scoreboard objectives add audit dummy")
        s.executeCommand("data modify storage audit:clock bound set value 13")
        val provider = """{"type":"minecraft:storage","storage":"audit:clock","path":"bound","fallback":0}"""

        fun result(value: String, period: Long? = 24000): Int {
            val fields = period?.let { """"period":$it,""" }.orEmpty()
            val check = """{"type":"minecraft:time_check","clock":"minecraft:the_end",$fields"value":$value}"""
            s.executeCommand("scoreboard players set #passed audit 0")
            s.executeCommand("execute if predicate $check run scoreboard players set #passed audit 1")
            return s.world.getScore("#passed", "audit")
        }

        assertEquals(1, result(provider))
        assertEquals(1, result("""{"min":$provider,"max":13}"""))
        assertEquals(1, result("24013", period = null))
        s.executeCommand("time of the_end set 24014")
        assertEquals(0, result(provider))
        assertEquals(0, result("""{"min":$provider,"max":13}"""))
    }

    @Test
    fun `clock pause rate and real time stopwatch use independent time sources`() {
        val s = sandbox()
        var nanos = 0L
        s.world.monotonicNanos = { nanos }
        s.executeCommand("stopwatch create audit:test")
        s.executeCommand("time of overworld set 48000")
        s.executeCommand("time rate 0.5")
        s.runTicks(4)
        s.executeCommand("time pause")
        s.runTicks(3)
        assertEquals(48002, s.world.clockTicks)
        nanos = 2_500_000_000
        s.executeCommand("execute if stopwatch audit:test 2..3 run say elapsed")
        assertEquals(
            "elapsed",
            s.world.outputs
                .last()
                .rawText,
        )
        s.executeCommand("time query day repetition")
        assertEquals(
            "2",
            s.world.outputs
                .last()
                .text,
        )
        s.executeCommand("gamerule minecraft:advance_time false")
        s.executeCommand("gamerule advance_time")
        assertEquals(
            "false",
            s.world.outputs
                .last()
                .text,
        )
        assertFailsWith<SandboxException> { s.executeCommand("gamerule random_tick_speed -1") }
    }
}
