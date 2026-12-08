package moe.afox.dpsandbox.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

internal object FunctionMacroExpander {
    private val argumentPattern = Regex("\\$\\(([^)]+)\\)")
    private val decimalFormat =
        ThreadLocal.withInitial {
            DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT)).apply { maximumFractionDigits = 15 }
        }

    /** Resolve all substitutions before executing the first line. */
    fun instantiate(profile: VersionProfile, function: DatapackFunction, arguments: JsonObject?): DatapackFunction {
        if (!function.hasMacros) return function
        return function.copy(
            lines =
                function.lines.map { line ->
                    if (line.command.startsWith('$')) line.copy(command = expand(profile, function.id, line, arguments)) else line
                },
        )
    }

    fun expand(
        profile: VersionProfile,
        functionId: ResourceLocation,
        line: FunctionLine,
        arguments: JsonObject?,
    ): String {
        if (!line.command.startsWith('$')) return line.command
        val values =
            arguments ?: throw SandboxException(
                DiagnosticCode.COMMAND_ERROR,
                "Function '$functionId' requires macro arguments",
                line.location,
                profile.id,
            )
        return argumentPattern.replace(line.command.drop(1)) { match ->
            val name = match.groupValues[1]
            val value =
                values.get(name) ?: throw SandboxException(
                    DiagnosticCode.COMMAND_ERROR,
                    "Function '$functionId' macro argument '$name' is missing",
                    line.location,
                    profile.id,
                )
            stringify(profile, value)
        }
    }

    private fun stringify(profile: VersionProfile, value: JsonElement): String {
        if (value.isJsonPrimitive) {
            val scalar = value.asJsonPrimitive
            if (scalar.isString) return scalar.asString
            if (profile.id == "26.3") {
                if (scalar.isBoolean) return if (scalar.asBoolean) "1" else "0"
                val number = scalar.asNumber
                if (number is Float || number is Double) return decimalFormat.get().format(number.toDouble())
            }
        }
        return JsonValues.renderCompact(value)
    }
}
