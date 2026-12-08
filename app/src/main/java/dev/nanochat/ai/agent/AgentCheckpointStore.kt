package dev.nanochat.ai.agent

import android.content.Context
import dev.nanochat.ai.NanoMode
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Persists interrupted sequential agent checkpoints atomically as per-conversation JSON files. */
class AgentCheckpointStore(
    private val dir: File,
) {
    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    fun save(checkpoint: AgentCheckpoint) {
        if (checkpoint.conversationId <= 0L) return
        dir.mkdirs()
        val target = fileFor(checkpoint.conversationId)
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(encode(checkpoint), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun load(conversationId: Long): AgentCheckpoint? {
        if (conversationId <= 0L) return null
        val file = fileFor(conversationId)
        if (!file.exists() || !file.isFile) return null
        return runCatching { decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun delete(conversationId: Long) {
        if (conversationId <= 0L) return
        runCatching { fileFor(conversationId).delete() }
    }

    private fun fileFor(conversationId: Long): File = File(dir, "conv_$conversationId.json")

    companion object {
        private const val DIR_NAME = "agent_checkpoints"

        internal fun encode(cp: AgentCheckpoint): String = JSONObject()
            .put("conversationId", cp.conversationId)
            .put("userGoal", cp.userGoal)
            .apply { cp.backgroundContext?.let { put("backgroundContext", it) } }
            .put("mode", cp.mode.name)
            .put(
                "steps",
                JSONArray().apply {
                    for (s in cp.steps) {
                        put(
                            JSONObject()
                                .put("id", s.id)
                                .put("title", s.title)
                                .put("instructions", s.instructions)
                                .put("check", s.check)
                                .put("needsCode", s.needsCode)
                                .put("depth", s.depth)
                                .put("createsApp", s.createsApp),
                        )
                    }
                },
            )
            .put("nextStepIndex", cp.nextStepIndex)
            .put(
                "traces",
                JSONArray().apply {
                    for (t in cp.traces) {
                        put(
                            JSONObject()
                                .put("id", t.id)
                                .put("title", t.title)
                                .put("state", t.state.name)
                                .put("attempts", t.attempts)
                                .put("summary", t.summary)
                                .apply { t.error?.let { put("error", it) } }
                                .put("durationMs", t.durationMs),
                        )
                    }
                },
            )
            .put("verifiedNotes", JSONArray(cp.verifiedNotes))
            .apply { cp.compactedMemory?.let { put("compactedMemory", it) } }
            .put(
                "workspaceFiles",
                JSONObject().apply {
                    for ((k, v) in cp.workspaceFiles) put(k, v)
                },
            )
            .put("splitsUsed", cp.splitsUsed)
            .put("callsUsedSoFar", cp.callsUsedSoFar)
            .apply { if (cp.userImages.isNotEmpty()) put("userImages", JSONArray(cp.userImages)) }
            .put("createdAt", cp.createdAt)
            .toString()

        internal fun decode(json: String): AgentCheckpoint? {
            val obj = JSONObject(json)
            val convId = obj.optLong("conversationId", 0L)
            if (convId <= 0L) return null
            val stepsArr = obj.optJSONArray("steps") ?: return null
            val steps = buildList {
                for (i in 0 until stepsArr.length()) {
                    val s = stepsArr.optJSONObject(i) ?: continue
                    add(
                        AgentPlanStep(
                            id = s.optString("id", "${i + 1}"),
                            title = s.optString("title", "Step ${i + 1}"),
                            instructions = s.optString("instructions", ""),
                            check = s.optString("check", ""),
                            needsCode = s.optBoolean("needsCode", true),
                            depth = s.optInt("depth", 0),
                            createsApp = s.optBoolean("createsApp", false),
                        ),
                    )
                }
            }
            val tracesArr = obj.optJSONArray("traces") ?: JSONArray()
            val traces = buildList {
                for (i in 0 until tracesArr.length()) {
                    val t = tracesArr.optJSONObject(i) ?: continue
                    val stateName = t.optString("state", AgentStepState.PENDING.name)
                    val state = AgentStepState.entries.firstOrNull { it.name == stateName } ?: AgentStepState.PENDING
                    add(
                        AgentStepTrace(
                            id = t.optString("id", ""),
                            title = t.optString("title", ""),
                            state = state,
                            attempts = t.optInt("attempts", 0),
                            summary = t.optString("summary", ""),
                            error = if (t.isNull("error")) null else t.optString("error", "").takeIf { it.isNotEmpty() },
                            durationMs = t.optLong("durationMs", 0L),
                        ),
                    )
                }
            }
            val notesArr = obj.optJSONArray("verifiedNotes") ?: JSONArray()
            val notes = buildList {
                for (i in 0 until notesArr.length()) {
                    notesArr.optString(i, "").takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            val filesObj = obj.optJSONObject("workspaceFiles")
            val workspaceFiles = buildMap {
                if (filesObj != null) {
                    val keys = filesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!filesObj.isNull(k)) put(k, filesObj.optString(k, ""))
                    }
                }
            }
            val imagesArr = obj.optJSONArray("userImages")
            val userImages = buildList {
                if (imagesArr != null) {
                    for (i in 0 until imagesArr.length()) {
                        imagesArr.optString(i, "").takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            return AgentCheckpoint(
                conversationId = convId,
                userGoal = obj.optString("userGoal", ""),
                backgroundContext = if (obj.isNull("backgroundContext")) null else obj.optString("backgroundContext", "").takeIf { it.isNotEmpty() },
                mode = NanoMode.parse(obj.optString("mode", NanoMode.FULL.name)),
                steps = steps,
                nextStepIndex = obj.optInt("nextStepIndex", 0),
                traces = traces,
                verifiedNotes = notes,
                compactedMemory = if (obj.isNull("compactedMemory")) null else obj.optString("compactedMemory", "").takeIf { it.isNotEmpty() },
                workspaceFiles = workspaceFiles,
                splitsUsed = obj.optInt("splitsUsed", 0),
                callsUsedSoFar = obj.optInt("callsUsedSoFar", 0),
                userImages = userImages,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            )
        }
    }
}
