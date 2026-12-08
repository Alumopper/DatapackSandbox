package moe.afox.dpsandbox.core

private val PlayerEffect.lifetime get() = if (durationTicks == -1) Int.MAX_VALUE else durationTicks

internal fun SandboxEntity.mergeEffect(effect: PlayerEffect): Boolean {
    val active = if (this is SandboxPlayer) effectDetails else activeEffects
    val current = active[effect.id]
    val layers = (listOfNotNull(current) + hiddenEffects[effect.id].orEmpty()).toMutableList()
    val previous = layers.firstOrNull { it.amplifier == effect.amplifier }
    if (previous != null && previous.lifetime >= effect.lifetime && previous.hideParticles == effect.hideParticles) return false
    layers.remove(previous)
    layers += effect.copy(durationTicks = if (previous != null && previous.lifetime > effect.lifetime) previous.durationTicks else effect.durationTicks)
    val ranked = layers.sortedByDescending { it.amplifier }
    val kept = mutableListOf<PlayerEffect>()
    for (layer in ranked) if (layer.lifetime > (kept.lastOrNull()?.lifetime ?: -1)) kept += layer
    if (kept == listOfNotNull(current) + hiddenEffects[effect.id].orEmpty()) return false
    active[effect.id] = kept.first()
    if (kept.size > 1) hiddenEffects[effect.id] = kept.drop(1).toMutableList() else hiddenEffects.remove(effect.id)
    if (this is SandboxPlayer) effects.add(effect.id)
    return true
}

internal fun SandboxEntity.tickEffects() {
    val active = if (this is SandboxPlayer) effectDetails else activeEffects
    val iterator = active.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        val effect = entry.value
        if (effect.id.namespace == "minecraft") {
            when (effect.id.path) {
                "instant_health", "instant_damage" -> {
                    val undead = type.path in setOf("zombie", "zombie_villager", "husk", "drowned", "skeleton", "stray", "bogged", "wither_skeleton", "wither", "phantom", "zombified_piglin", "zombie_horse", "skeleton_horse")
                    val healing = (effect.id.path == "instant_health") != undead
                    val delta = (if (healing) 4.0 else -6.0) * Math.scalb(1.0, effect.amplifier)
                    val health = if (this is SandboxPlayer) health else nbt.get("Health")?.asDouble ?: 20.0
                    val result = (health + delta).coerceIn(0.0, attributes[ResourceLocation.parse("max_health")] ?: 20.0)
                    if (this is SandboxPlayer) this.health = result else nbt.addProperty("Health", result)
                }
                "saturation" -> if (this is SandboxPlayer) food = (food + effect.amplifier + 1).coerceAtMost(20)
            }
        }
        if (effect.durationTicks > 0) effect.durationTicks--
        val hidden = hiddenEffects[entry.key]
        hidden?.removeIf {
            if (it.durationTicks > 0) it.durationTicks--
            it.durationTicks == 0
        }
        if (effect.durationTicks == 0) {
            if (!hidden.isNullOrEmpty()) {
                entry.setValue(hidden.removeAt(0))
            } else {
                iterator.remove()
                if (this is SandboxPlayer) effects.remove(effect.id)
            }
        }
        if (hidden?.isEmpty() == true) hiddenEffects.remove(effect.id)
    }
}
