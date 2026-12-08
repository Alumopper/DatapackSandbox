package moe.afox.dpsandbox.core

internal val OVERWORLD = ResourceLocation("minecraft", "overworld")

internal fun biomeCell(pos: BlockPos): BlockPos = BlockPos(pos.x and -4, pos.y and -4, pos.z and -4)

internal class DimensionTerrain {
    val blocks = linkedMapOf<BlockPos, SandboxBlock>()
    val forcedChunks = sortedSetOf<ChunkPos>()
    val biomes = linkedMapOf<BlockPos, ResourceLocation>()

    val importedChunks = mutableSetOf<ChunkPos>()

    fun biomeAt(pos: BlockPos): ResourceLocation? = biomes[pos] ?: biomes[biomeCell(pos)]

    fun block(pos: BlockPos): SandboxBlock? = blocks[pos]

    fun requireBlock(pos: BlockPos): SandboxBlock =
        block(pos) ?: throw CommandFailure("No block exists at $pos; the initial sandbox world is void")

    fun setBlock(pos: BlockPos, block: SandboxBlock?) {
        if (block == null || block.id == ResourceLocation("minecraft", "air")) blocks.remove(pos) else blocks[pos] = block
    }
}
