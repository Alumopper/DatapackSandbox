package moe.afox.dpsandbox.core

import com.google.gson.JsonObject

/** Projections of the 26.3 vanilla data pack (misode/mcmeta, tag 26.3-data). */
internal object VanillaCommands263 {
    private fun read(name: String): JsonObject =
        requireNotNull(javaClass.getResourceAsStream("/vanilla/26.3/$name.json")).bufferedReader().use {
            JsonValues.parse(it.readText()).asJsonObject
        }

    val tags by lazy { read("tags") }
    val timelines by lazy { read("timelines") }
}

internal fun Datapack.containsTagMember(profile: VersionProfile, registry: String, tag: ResourceLocation, id: ResourceLocation, seen: Set<ResourceLocation> = emptySet()): Boolean {
    if (tag in seen) throw SandboxException(DiagnosticCode.COMMAND_ERROR, "Recursive $registry tag '$tag'")
    val local = tags[TagKey(registry, tag)] ?: tags[TagKey("${registry}s", tag)]

    fun matches(raw: String) =
        if (raw.startsWith('#')) {
            containsTagMember(profile, registry, ResourceLocation.parse(raw.drop(1)), id, seen + tag)
        } else {
            ResourceLocation.parse(raw) == id
        }
    if (local?.values?.any { matches(it.id) } == true) return true
    return local?.replace != true && profile.id == "26.3" && VanillaCommands263.tags.getAsJsonArray("$registry/$tag")?.any { matches(it.asString) } == true
}
