package moe.afox.dpsandbox.core

import java.nio.file.Path

internal data class PackInputs(
    val paths: List<Path>,
    val sources: List<FunctionSource> = emptyList(),
    val reload: ((List<Path>, List<FunctionSource>, VersionProfile) -> Datapack)? = null,
)

/** The host chooses which files a command can reload. Created packs live in the sandbox. */
internal class PackSelection(
    private val initial: Datapack,
) {
    private val inputs = initial.inputs
    private val files =
        inputs?.paths.orEmpty().associateBy { path ->
            val name = "file/${path.fileName}"
            if (inputs?.paths.orEmpty().count { it.fileName == path.fileName } > 1) path.toAbsolutePath().normalize().toString() else name
        }
    private val created = linkedMapOf<String, com.google.gson.JsonElement>()
    private var enabled = files.keys.toList()
    var loadPending = false

    fun copy(): PackSelection =
        PackSelection(initial).also {
            it.created.putAll(created)
            it.enabled = enabled.toList()
            it.loadPending = loadPending
        }

    fun names(filter: String): List<String> {
        val available = (files.keys + created.keys) - enabled.toSet()
        return when (filter) {
            "available" -> available.toList()
            "enabled" -> enabled
            else -> enabled + available
        }
    }

    fun execute(sandbox: DatapackSandbox, tokens: List<CommandToken>, location: SourceLocation?): Int {
        val action = if (tokens.first().text == "reload") "reload" else tokens.getOrNull(1)?.text

        fun invalid(): Nothing = throw SandboxException(DiagnosticCode.INPUT_FORMAT, "Invalid datapack arguments", location)
        val all = files.keys + created.keys
        var next = enabled
        when (action) {
            "reload" -> if (tokens.size != 1) invalid()
            "create" -> {
                if (tokens.size != 4) invalid()
                val id = tokens[2].text
                if (id.isBlank() || id in setOf(".", "..") || id.any { it == '/' || it == '\\' || it.isISOControl() }) invalid()
                val name = "file/$id"
                if (name in all) throw CommandFailure("Pack '$name' already exists", location)
                created[name] = TextComponents.parse(tokens[3].sourceText, location)
                sandbox.world.recordOutput("datapack create", "data", listOf(name), "1", created[name])
                return 1
            }
            "enable", "disable" -> {
                val name = tokens.getOrNull(2)?.text ?: invalid()
                if (name !in all) throw CommandFailure("Unknown pack '$name'", location)
                if (action == "disable") {
                    if (tokens.size != 3) invalid()
                    if (name !in enabled) throw CommandFailure("Pack '$name' is disabled", location)
                    next = enabled - name
                } else {
                    if (name in enabled) throw CommandFailure("Pack '$name' is enabled", location)
                    val mode = tokens.getOrNull(3)?.text
                    val index =
                        when (mode) {
                            null, "last" -> enabled.size
                            "first" -> 0
                            "before", "after" -> {
                                if (tokens.size != 5) invalid()
                                val other = enabled.indexOf(tokens[4].text)
                                if (other < 0) throw CommandFailure("Reference pack is not enabled", location)
                                other + if (mode == "after") 1 else 0
                            }
                            else -> invalid()
                        }
                    if (mode !in setOf("before", "after") && tokens.size > 4) invalid()
                    next = enabled.toMutableList().also { it.add(index, name) }
                }
            }
            else -> invalid()
        }
        val paths = next.mapNotNull(files::get)
        val sources = inputs?.sources.orEmpty()
        val resources =
            when {
                inputs == null -> initial
                paths.isEmpty() && sources.isEmpty() -> Datapack(emptyMap(), emptyList(), emptyList())
                paths.isEmpty() -> DatapackLoader.loadFunctionSources(sources, sandbox.profile)
                else -> checkNotNull(inputs.reload).invoke(paths, sources, sandbox.profile)
            }
        sandbox.installResources(resources)
        enabled = next
        loadPending = true
        sandbox.world.recordOutput(if (action == "reload") action else "datapack $action", "data", enabled, enabled.size.toString())
        return enabled.size
    }
}
