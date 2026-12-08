package dev.nanochat.code.agent

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class CodePlanStep(
    val id: String,
    val title: String,
    val details: String = "",
    val files: List<String> = emptyList(),
    /** "pending", "in_progress", "done", "skipped", or "failed". */
    val status: String = STATUS_PENDING,
    val note: String = "",
    /** Normalized subagent handle without `@` (for example `miniapp`, `coder`, `explore`, `reviewer`). */
    val assignee: String = "",
    val acceptanceCheck: String = "",
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_IN_PROGRESS = "in_progress"
        const val STATUS_DONE = "done"
        const val STATUS_SKIPPED = "skipped"
        const val STATUS_FAILED = "failed"
    }
}

data class CodePlan(
    val id: String,
    val title: String,
    val summary: String,
    val steps: List<CodePlanStep>,
    val approved: Boolean = false,
    val designSpec: String = "",
)

object CodePlanJson {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val CONTINUATION_PREFIXES = listOf(
        "implement the approved plan",
        "implement approved plan",
        "implement the plan",
        "finish the plan",
        "finish remaining",
        "carry out the plan",
        "execute the plan",
        "continue",
        "resume",
        "proceed",
        "go ahead",
        "next step",
    )
    private val SHORT_CONTINUATION_WORD_REGEX = Regex("""\b(?:continue|resume|proceed|finish)\b""")

    fun encodeToCardParams(plan: CodePlan): Map<String, String> = mapOf(
        "plan_id" to plan.id,
        "title" to plan.title,
        "summary" to plan.summary,
        "approved" to plan.approved.toString(),
        "plan_json" to encodeJson(plan),
    )

    fun decodeFromCardParams(params: Map<String, String>): CodePlan? {
        val raw = params["plan_json"]?.takeIf { it.isNotBlank() } ?: return null
        return decodeJson(raw)?.let { decoded ->
            val approvedParam = params["approved"]?.toBooleanStrictOrNull()
            if (approvedParam != null) decoded.copy(approved = approvedParam) else decoded
        }
    }

    fun encodeJson(plan: CodePlan): String {
        val stepsArr = JSONArray()
        for (s in plan.steps) {
            stepsArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("details", s.details)
                    .put("files", JSONArray(s.files))
                    .put("status", s.status)
                    .put("note", s.note)
                    .put("assignee", s.assignee)
                    .put("acceptanceCheck", s.acceptanceCheck),
            )
        }
        return JSONObject()
            .put("id", plan.id)
            .put("title", plan.title)
            .put("summary", plan.summary)
            .put("approved", plan.approved)
            .put("designSpec", plan.designSpec)
            .put("steps", stepsArr)
            .toString()
    }

    fun decodeJson(json: String): CodePlan? = runCatching {
        val obj = JSONObject(json)
        val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
        val steps = buildList {
            for (i in 0 until stepsArr.length()) {
                val s = stepsArr.optJSONObject(i) ?: continue
                val filesArr = s.optJSONArray("files")
                val files = if (filesArr != null) {
                    List(filesArr.length()) { idx -> filesArr.optString(idx, "") }.filter { it.isNotBlank() }
                } else {
                    emptyList()
                }
                add(
                    CodePlanStep(
                        id = s.optText("id", "${i + 1}").ifBlank { "${i + 1}" },
                        title = s.optText("title", "Step ${i + 1}").ifBlank { "Step ${i + 1}" },
                        details = s.optText("details"),
                        files = files,
                        status = s.optText("status", CodePlanStep.STATUS_PENDING).ifBlank {
                            CodePlanStep.STATUS_PENDING
                        },
                        note = s.optText("note"),
                        assignee = s.optText("assignee").trim().removePrefix("@"),
                        acceptanceCheck = s.optText("acceptanceCheck"),
                    ),
                )
            }
        }
        CodePlan(
            id = obj.optText("id"),
            title = obj.optText("title", "Implementation plan").ifBlank { "Implementation plan" },
            summary = obj.optText("summary"),
            steps = steps,
            approved = obj.optBoolean("approved", false),
            designSpec = obj.optText("designSpec"),
        )
    }.getOrNull()

    /**
     * Returns `true` when [text] looks like a user instruction approving, implementing, or
     * continuing an active implementation plan rather than asking an unrelated question.
     */
    fun isPlanContinuationPrompt(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val normalized = trimmed.lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")
        val matchesPrefix = CONTINUATION_PREFIXES.any { prefix ->
            normalized == prefix ||
                (normalized.startsWith(prefix) && !normalized[prefix.length].isLetterOrDigit())
        }
        if (matchesPrefix) return true
        return trimmed.length <= 40 && SHORT_CONTINUATION_WORD_REGEX.containsMatchIn(normalized)
    }

    private fun JSONObject.optText(key: String, fallback: String = ""): String =
        if (!has(key) || isNull(key)) fallback else optString(key, fallback)
}
