package moe.afox.dpsandbox.cli

import com.google.gson.JsonParser
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RunAndReplCostTest : RunCommandTestSupport() {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `run estimates lifecycle and direct operations and writes cost report`() {
        val pack = makePack()
        val report = temp.resolve("run.json")
        val output =
            captureStdout {
                main(
                    (
                        listOf(
                            "run",
                            "--pack",
                            pack.toString(),
                            "--load",
                            "--ticks",
                            "3",
                            "--function",
                            "demo:bump",
                            "--command",
                            "scoreboard players add #x test 2",
                            "--cost",
                            "--report-file",
                            report.toString(),
                        ) + writeCostWorkerFixture(temp.resolve("bundle"))
                    ).toTypedArray(),
                )
            }

        assertContains(output, "Estimated cost at 2.304 GHz")
        val total = output.lineSequence().single { it.trimStart().startsWith("Total ") }
        assertContains(total, "88,920 cyc")
        assertContains(total, "9.00 sc")
        val tick = output.lineSequence().single { "tick 3  est_cost=" in it }
        assertContains(tick, "44,460 cyc")
        assertContains(tick, "4.50 sc")
        val estimate = JsonParser.parseString(Files.readString(report)).asJsonObject.getAsJsonObject("costEstimate")
        assertTrue(estimate.get("complete").asBoolean)
        assertEquals(88920.0, estimate.get("cycles").asDouble)
        assertEquals(25200.0, estimate.get("allocatedBytes").asDouble)
        assertEquals(9.0, estimate.get("sc").asDouble)
        assertEquals(12.6, estimate.get("allocSc").asDouble, absoluteTolerance = 1e-12)
        val reference = estimate.getAsJsonObject("scReference")
        assertEquals("scoreboard players add #x test 1", reference.get("command").asString)
        assertEquals(9880.0, reference.get("cycles").asDouble)
        assertEquals(2000.0, reference.get("allocBytes").asDouble)
        val operations = estimate.getAsJsonArray("operations")
        assertEquals(4, operations.size())
        val tickEstimate = operations[1].asJsonObject
        assertEquals(3, tickEstimate.get("repetitions").asInt)
        assertEquals(4.5, tickEstimate.get("sc").asDouble)
        assertEquals(6.3, tickEstimate.get("allocSc").asDouble, absoluteTolerance = 1e-12)
    }

    @Test
    fun `run cost format enables estimates and formats total and operation`() {
        val args = listOf("run", "--command", "say hello", "--cost-format", "{sc} sc ({ms} ms)")
        val options = writeCostWorkerFixture(temp.resolve("bundle"))
        val output = captureStdout { main((args + options).toTypedArray()) }

        assertContains(output, "Total 1.50 sc (0.0064 ms)")
        assertContains(output, "say hello  est_cost=1.50 sc (0.0064 ms)")
    }

    @Test
    fun `26_3 inline predicate and compute execute with cost estimates`() {
        val args =
            listOf(
                "run",
                "--version",
                "26.3",
                "--cost-format",
                "sc",
                "--command",
                "compute default integer 5",
                "--command",
                "execute if predicate {type:\"minecraft:random_chance\",chance:1.0} run say inline-ok",
                "--command",
                "data modify storage probe:test value set compute default integer {type:\"minecraft:add\",inputs:[2,3]}",
                "--command",
                "data get storage probe:test value",
            ) + writeCostWorkerFixture(temp.resolve("bundle"), schema = 10)
        val output = captureStdout { main(args.toTypedArray()) }

        assertContains(output, "OK version=26.3")
        assertContains(output, "inline-ok")
        assertContains(output, "data get 5")
        assertEquals(4, output.lineSequence().count { "est_cost=1.50 sc" in it }, output)
    }

    @Test
    fun `repl shows cost modes and estimates without mutating the world`() {
        val pack = makePack()
        val input =
            """
            load
            scoreboard players add #x absent 1
            function demo:bump
            cost format sc
            tick 2
            cost format "{cycles_short} | {sc} sc"
            say format-check
            cost format
            cost status
            cost off
            cost scoreboard players add #x test 100
            scoreboard players add #x test 1
            inspect score #x test
            cost on
            exit
            """.trimIndent() + "\n"
        val output =
            captureStdout(stdin = input) {
                val args = listOf("repl", "--pack", pack.toString(), "--cost-format", "default")
                main((args + writeCostWorkerFixture(temp.resolve("bundle"))).toTypedArray())
            }

        assertContains(output, "cost       on")
        assertContains(output, "[cost] >")
        assertTrue(output.lineSequence().any { "OK load" in it && "est_cost=14,820 cyc" in it && "1.50 sc" in it }, output)
        assertTrue(output.lineSequence().any { "Unknown scoreboard objective 'absent'" in it && "est_cost=14,820 cyc" in it }, output)
        assertTrue(output.lineSequence().any { "OK function demo:bump" in it && "est_cost=14,820 cyc" in it }, output)
        assertContains(output, "OK cost format (format=sc)")
        val tick = output.lineSequence().single { "OK tick 2" in it }
        assertContains(tick, "est_cost=3.00 sc)")
        assertTrue(output.lineSequence().any { "OK say format-check" in it && "est_cost=14.8k | 1.50 sc" in it }, output)
        assertEquals(2, output.lineSequence().count { "OK cost format (format={cycles_short} | {sc} sc)" in it }, output)
        assertContains(output, "OK cost status (state=on)")
        assertContains(output, "OK cost off (state=off)")
        assertContains(output, "OK cost on (state=on)")
        assertContains(output, "Top")
        assertTrue(output.lineSequence().any { it.trimEnd().endsWith("> 4") }, output)
        val unestimated = output.lineSequence().single { "OK scoreboard players add #x test 1 (" in it }
        assertFalse("est_cost=" in unestimated, output)
    }

    @Test
    fun `missing bundle leaves repl commands usable`() {
        val pack = makePack()
        val output =
            captureStdout(stdin = "say hello\ncost say hello\nexit\n") {
                main(
                    arrayOf("repl", "--pack", pack.toString(), "--cost", "--cost-bundle", temp.resolve("missing").toString()),
                )
            }
        assertContains(output, "OK say hello")
        assertContains(output, "est_cost=unavailable")
        assertContains(output, "Cost estimate unavailable")
    }

    private fun makePack(): Path {
        val pack = writeDependencyPack(temp.resolve("pack"), "bump", "scoreboard players add #x test 1")
        Files.writeString(pack.resolve("data/demo/function/init.mcfunction"), "scoreboard objectives add test dummy")
        val tags = Files.createDirectories(pack.resolve("data/minecraft/tags/function"))
        Files.writeString(tags.resolve("load.json"), """{"values":["demo:init"]}""")
        Files.writeString(tags.resolve("tick.json"), """{"values":["demo:bump"]}""")
        return pack
    }
}
