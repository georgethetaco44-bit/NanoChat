package dev.nanochat.code.subagents

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent JSON store for custom user- and agent-defined subagents, merged with
 * [BUILT_IN_SUBAGENTS] into reactive [StateFlow]s.
 */
class SubagentStore(
    private val file: File,
) {
    constructor(context: Context) : this(File(context.filesDir, DEFAULT_FILE_NAME))

    private val mutex = Mutex()
    private val _customSubagents = MutableStateFlow<List<SubagentDefinition>>(emptyList())
    private val _allSubagents = MutableStateFlow<List<SubagentDefinition>>(BUILT_IN_SUBAGENTS)

    val customSubagents: StateFlow<List<SubagentDefinition>> = _customSubagents.asStateFlow()
    val allSubagents: StateFlow<List<SubagentDefinition>> = _allSubagents.asStateFlow()

    init {
        val loaded = readFromDisk(file)
        _customSubagents.value = loaded
        _allSubagents.value = BUILT_IN_SUBAGENTS + loaded
    }

    /** Looks up a built-in or custom subagent by handle (accepts optional leading `@` and any case). */
    fun findByHandle(rawHandle: String): SubagentDefinition? {
        val normalized = SubagentHandleValidator.normalize(rawHandle)
        if (normalized.isEmpty()) return null
        return _allSubagents.value.firstOrNull { it.handle == normalized }
    }

    /**
     * Validates and saves a custom subagent, creating or updating it atomically on disk.
     * Rejects invalid handle syntax, reserved built-in handles, and blank instructions.
     */
    suspend fun upsertCustom(def: SubagentDefinition): Result<SubagentDefinition> = mutex.withLock {
        val normalizedHandle = SubagentHandleValidator.normalize(def.handle)
        if (!SubagentHandleValidator.isValidFormat(normalizedHandle)) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "Invalid subagent handle '$normalizedHandle'. Must start with a letter and be 2-24 chars of a-z, 0-9, _ or -.",
                ),
            )
        }
        if (SubagentHandleValidator.isReservedBuiltIn(normalizedHandle)) {
            return@withLock Result.failure(
                IllegalArgumentException(
                    "Handle '@$normalizedHandle' is reserved for a built-in subagent.",
                ),
            )
        }
        val cleanInstructions = def.instructions.trim()
        if (cleanInstructions.isEmpty()) {
            return@withLock Result.failure(
                IllegalArgumentException("Subagent instructions cannot be empty."),
            )
        }

        val current = _customSubagents.value.toMutableList()
        val trimmedId = def.id.trim()
        val existingByIdIdx = if (trimmedId.isNotEmpty()) {
            current.indexOfFirst { it.id == trimmedId }
        } else {
            -1
        }
        val existingByHandleIdx = current.indexOfFirst { it.handle == normalizedHandle }

        if (existingByIdIdx >= 0 && existingByHandleIdx >= 0 && existingByIdIdx != existingByHandleIdx) {
            return@withLock Result.failure(
                IllegalArgumentException("A different custom subagent already uses '@$normalizedHandle'."),
            )
        }

        val targetIdx = when {
            existingByIdIdx >= 0 -> existingByIdIdx
            existingByHandleIdx >= 0 -> existingByHandleIdx
            else -> -1
        }
        val resolvedId = when {
            trimmedId.isNotEmpty() -> trimmedId
            targetIdx >= 0 -> current[targetIdx].id
            else -> UUID.randomUUID().toString()
        }
        val cleanDisplayName = def.displayName.trim().ifEmpty {
            normalizedHandle.replaceFirstChar { it.uppercaseChar() }
        }
        val cleanDescription = def.description.trim().ifEmpty {
            "Custom ${def.permissionTier.label.lowercase()} subagent."
        }

        val sanitized = SubagentDefinition(
            id = resolvedId,
            handle = normalizedHandle,
            displayName = cleanDisplayName,
            description = cleanDescription,
            instructions = cleanInstructions,
            permissionTier = def.permissionTier,
            modelChoice = def.modelChoice,
            maxToolRounds = def.maxToolRounds.coerceIn(1, MAX_TOOL_ROUNDS),
            builtIn = false,
        )

        if (targetIdx >= 0) {
            current[targetIdx] = sanitized
        } else {
            current += sanitized
        }

        val snapshot = current.toList()
        try {
            withContext(Dispatchers.IO) {
                writeToDiskAtomic(file, snapshot)
            }
        } catch (e: IOException) {
            return@withLock Result.failure(e)
        }

        _customSubagents.value = snapshot
        _allSubagents.value = BUILT_IN_SUBAGENTS + snapshot
        Result.success(sanitized)
    }

    /** Deletes a custom subagent by its [id]. Returns true if an entry was removed. */
    suspend fun deleteCustom(id: String): Boolean = mutex.withLock {
        val trimmedId = id.trim()
        if (trimmedId.isEmpty()) return@withLock false
        val current = _customSubagents.value
        val updated = current.filterNot { it.id == trimmedId }
        if (updated.size == current.size) return@withLock false

        withContext(Dispatchers.IO) {
            writeToDiskAtomic(file, updated)
        }
        _customSubagents.value = updated
        _allSubagents.value = BUILT_IN_SUBAGENTS + updated
        true
    }

    private fun readFromDisk(target: File): List<SubagentDefinition> {
        if (!target.exists() || !target.isFile || target.length() == 0L) return emptyList()
        return runCatching {
            val raw = target.readText(Charsets.UTF_8)
            val arr = JSONArray(raw)
            val seenHandles = HashSet<String>()
            val seenIds = HashSet<String>()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val handle = SubagentHandleValidator.normalize(obj.optString("handle", ""))
                    if (!SubagentHandleValidator.isValidFormat(handle)) continue
                    if (SubagentHandleValidator.isReservedBuiltIn(handle)) continue
                    if (!seenHandles.add(handle)) continue

                    val instructions = obj.optString("instructions", "").trim()
                    if (instructions.isEmpty()) continue

                    val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                    if (!seenIds.add(id)) continue

                    val displayName = obj.optString("displayName", "").trim()
                        .ifEmpty { handle.replaceFirstChar { it.uppercaseChar() } }
                    val description = obj.optString("description", "").trim()
                    val tier = SubagentPermissionTier.parse(obj.optString("permissionTier", ""))
                    val modelChoice = SubagentModelChoice.parse(obj.optString("modelChoice", ""))
                    val maxRounds = obj.optInt("maxToolRounds", DEFAULT_MAX_TOOL_ROUNDS)
                        .coerceIn(1, MAX_TOOL_ROUNDS)

                    add(
                        SubagentDefinition(
                            id = id,
                            handle = handle,
                            displayName = displayName,
                            description = description,
                            instructions = instructions,
                            permissionTier = tier,
                            modelChoice = modelChoice,
                            maxToolRounds = maxRounds,
                            builtIn = false,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeToDiskAtomic(target: File, list: List<SubagentDefinition>) {
        val absTarget = target.absoluteFile
        absTarget.parentFile?.mkdirs()
        val arr = JSONArray()
        for (def in list) {
            arr.put(
                JSONObject()
                    .put("id", def.id)
                    .put("handle", def.handle)
                    .put("displayName", def.displayName)
                    .put("description", def.description)
                    .put("instructions", def.instructions)
                    .put("permissionTier", def.permissionTier.name)
                    .put("modelChoice", def.modelChoice.name)
                    .put("maxToolRounds", def.maxToolRounds),
            )
        }
        val tmp = File("${absTarget.absolutePath}.tmp")
        try {
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(absTarget)) {
                tmp.copyTo(absTarget, overwrite = true)
                tmp.delete()
            }
        } catch (e: IOException) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "custom_subagents.json"
        private const val DEFAULT_MAX_TOOL_ROUNDS = 6
        private const val MAX_TOOL_ROUNDS = 10
    }
}
