package moe.afox.dpsandbox.core

import com.google.gson.JsonObject

internal data class WorldClock(
    var ticks: Long = 0,
    var rate: Double = 1.0,
    var fraction: Double = 0.0,
    var paused: Boolean = false,
) {
    fun advance() {
        if (paused) return
        fraction += rate
        val elapsed = fraction.toLong()
        ticks += elapsed
        fraction -= elapsed
    }

    fun toJson() =
        JsonObject().also {
            it.addProperty("ticks", ticks)
            it.addProperty("rate", rate)
            it.addProperty("paused", paused)
            it.addProperty("fraction", fraction)
        }
}
