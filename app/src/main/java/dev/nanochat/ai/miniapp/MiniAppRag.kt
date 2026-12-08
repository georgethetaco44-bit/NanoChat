package dev.nanochat.ai.miniapp

/**
 * Offline, zero-dependency RAG retriever over [MiniAppKnowledgeBase] tuned for
 * Gemini Nano mini-app generation, iterative edits, planner hints, and runtime/static error recovery.
 */
object MiniAppRag {
    const val PLANNER_HINT =
        "Offline NanoKit runtime is preloaded in app.html (HiDPI canvas, game loop, touch/swipe controls, " +
            "retro audio SFX, responsive charts, safe store) — plan UI/games/charts/timers as 1 single " +
            "creates_app=true step with no Python step."

    private const val REFERENCE_HEADER = "Reference Kit & Blueprint (NanoKit preloaded offline):"
    private const val ERROR_HEADER = "Fix Gotchas:"
    private const val MIN_RETRIEVE_BUDGET = 80
    private const val MIN_ERROR_BUDGET = 60

    private val WORD_SPLIT_REGEX = Regex("[^a-z0-9]+")

    private val PHRASE_REPLACEMENTS = listOf(
        "d-pad" to "dpad",
        "d pad" to "dpad",
        "hi-score" to "high score",
        "high-score" to "high score",
        "to-do" to "todo",
        "mini-app" to "miniapp",
        "web app" to "webapp",
    )

    private val TOKEN_SYNONYMS: Map<String, List<String>> = mapOf(
        "bricks" to listOf("brick", "breakout"),
        "brick" to listOf("brick", "breakout"),
        "mortgages" to listOf("mortgage", "loan"),
        "mortgage" to listOf("mortgage", "loan"),
        "loans" to listOf("loan"),
        "checklist" to listOf("todo"),
        "checklists" to listOf("todo"),
        "sketch" to listOf("draw"),
        "sketchpad" to listOf("draw", "pad"),
        "swatch" to listOf("pixel", "palette"),
        "swatches" to listOf("pixel", "palette"),
        "touch" to listOf("controls"),
        "joystick" to listOf("controls"),
        "sliders" to listOf("slider"),
        "calculators" to listOf("calculator"),
        "timers" to listOf("timer"),
        "games" to listOf("game"),
        "charts" to listOf("chart"),
        "graphs" to listOf("chart"),
        "graph" to listOf("chart"),
        "puzzles" to listOf("puzzle"),
        "quizzes" to listOf("quiz"),
        "drums" to listOf("drum"),
        "pixels" to listOf("pixel"),
        "coins" to listOf("coin"),
        "enemies" to listOf("enemy"),
        "paddles" to listOf("paddle"),
        "habits" to listOf("habit"),
        "tasks" to listOf("task"),
        "flashcards" to listOf("flashcard"),
        "beats" to listOf("beat"),
        "amortization" to listOf("loan", "mortgage", "chart"),
        "breaker" to listOf("breakout"),
    )

    private val GAME_ARCHETYPE_IDS = setOf(
        "arch_platformer",
        "arch_grid_arcade",
        "arch_paddle_reflex",
    )

    private val UI_APP_EXPLICIT_MARKERS = setOf(
        "app", "miniapp", "webapp", "html", "widget", "interactive",
        "ui", "dashboard", "game", "calculator", "chart", "timer",
        "stopwatch", "countdown", "pomodoro", "converter", "tracker",
        "quiz", "puzzle", "pixel", "draw", "paint", "sketch", "pad",
        "drum", "synth", "piano", "sequencer", "metronome", "flashcard",
        "todo", "board", "slider",
    )

    private val EDIT_INTENT_WORDS = setOf(
        "edit", "modify", "update", "fix", "add", "change", "improve", "refactor", "wire",
    )

    private val EDIT_UI_CONTEXT_WORDS = setOf(
        "ui", "layout", "button", "slider", "restart", "score", "canvas",
        "chart", "timer", "game", "app", "html", "color", "theme",
        "control", "controls", "touch", "sound", "sfx", "banner",
    )

    private data class NormalizedQuery(
        val text: String,
        val tokens: Set<String>,
    )

    /**
     * Retrieves the top matching archetype blueprint, relevant `NanoKit` API cards, and optional
     * gotchas for [goal], enforcing `promptBlock.length <= maxChars`.
     */
    fun retrieveForGoal(
        goal: String,
        hasExistingHtml: Boolean = false,
        maxChars: Int = 1_650,
    ): RagResult {
        if (maxChars < MIN_RETRIEVE_BUDGET) {
            return RagResult(emptyList(), "", emptyList())
        }
        val query = normalizeAndExpand(goal)
        if (query.tokens.isEmpty() && !hasExistingHtml) {
            return RagResult(emptyList(), "", emptyList())
        }

        val topArchetype = scoreEntries(MiniAppKnowledgeBase.archetypes, query).firstOrNull()
        val selectedApiCards = selectApiCards(topArchetype, query)
        val extraGotcha = selectGoalGotcha(topArchetype, query, hasExistingHtml)

        if (topArchetype == null && selectedApiCards.isEmpty() && !hasExistingHtml) {
            return RagResult(emptyList(), "", emptyList())
        }

        val prioritized = LinkedHashMap<String, KnowledgeEntry>()
        if (hasExistingHtml) {
            MiniAppKnowledgeBase.findById("gotcha_iterative_edit")?.let { prioritized[it.id] = it }
        }
        if (topArchetype != null) {
            prioritized[topArchetype.id] = topArchetype
        }
        for (card in selectedApiCards) {
            prioritized[card.id] = card
        }
        if (extraGotcha != null) {
            prioritized[extraGotcha.id] = extraGotcha
        }
        if (hasExistingHtml && prioritized.size == 1) {
            MiniAppKnowledgeBase.findById("gotcha_dom_ids")?.let { prioritized[it.id] = it }
        }

        return packWithinBudget(
            header = REFERENCE_HEADER,
            candidates = prioritized.values.toList(),
            maxChars = maxChars,
        )
    }

    /**
     * Retrieves up to 2 high-signal [EntryKind.GOTCHA] entries matching runtime or static
     * verification [feedback], bounded strictly to [maxChars].
     */
    fun retrieveForError(feedback: String, maxChars: Int = 600): RagResult {
        if (feedback.isBlank() || maxChars < MIN_ERROR_BUDGET) {
            return RagResult(emptyList(), "", emptyList())
        }

        val lower = feedback.lowercase()
        val scored = mutableListOf<Pair<KnowledgeEntry, Int>>()

        fun addScore(id: String, score: Int) {
            if (score <= 0) return
            val entry = MiniAppKnowledgeBase.findById(id) ?: return
            scored += entry to score
        }

        var domScore = 0
        if ("missing dom id" in lower || "declared html ids" in lower) domScore += 10
        if ("getelementbyid" in lower || "queryselector" in lower) domScore += 6
        if ("data-val" in lower || "data-action" in lower || "without ever handling" in lower) domScore += 10
        if ("null" in lower && ("property" in lower || "properties" in lower || "object" in lower || "reading" in lower)) domScore += 5
        addScore("gotcha_dom_ids", domScore)

        var alertStorageScore = 0
        if ("localstorage" in lower || "securityerror" in lower || "quotaexceeded" in lower) alertStorageScore += 10
        if ("unsafe-eval" in lower || "evalerror" in lower || "dynamic code evaluation" in lower || "new function" in lower || Regex("\\beval\\b").containsMatchIn(lower)) alertStorageScore += 10
        if (Regex("\\b(?:alert|confirm|prompt)\\b").containsMatchIn(lower)) alertStorageScore += 10
        if ("storage" in lower && "nanokit" !in lower) alertStorageScore += 4
        addScore("gotcha_alert_storage", alertStorageScore)

        var canvasScore = 0
        if ("canvas 2d" in lower || "fillstyle" in lower || "strokestyle" in lower || "var(--" in lower) canvasScore += 10
        if ("single solid color" in lower || "monochrome" in lower) canvasScore += 10
        if ("blank" in lower) canvasScore += 8
        if ("clearrect" in lower) canvasScore += 4
        addScore("gotcha_canvas_render", canvasScore)

        var nanoKitScore = 0
        if ("nanokit" in lower) nanoKitScore += 8
        if ("is not a function" in lower || "not a function" in lower) nanoKitScore += 7
        if ("typeerror" in lower || "undefined" in lower) nanoKitScore += 4
        addScore("gotcha_nanokit_api", nanoKitScore)

        var layoutScore = 0
        if ("horizontal overflow" in lower || "exceeds mobile viewport" in lower || "overflow" in lower) layoutScore += 10
        if ("no visible dom" in lower || "exercising controls" in lower) layoutScore += 10
        if ("display:none" in lower || "touchmove" in lower) layoutScore += 6
        addScore("gotcha_reactivity_layout", layoutScore)

        var iterScore = 0
        if ("requestanimationframe" in lower) iterScore += 9
        if ("already been declared" in lower || "duplicate" in lower) iterScore += 7
        if ("restart" in lower || "freeze" in lower) iterScore += 5
        addScore("gotcha_iterative_edit", iterScore)

        if (scored.isEmpty()) {
            return RagResult(emptyList(), "", emptyList())
        }

        val topEntries = scored
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.id }
            .take(2)

        return packWithinBudget(
            header = ERROR_HEADER,
            candidates = topEntries,
            maxChars = maxChars,
        )
    }

    /**
     * Returns a concise 1-line planner hint when [goal] targets an interactive mini-app, game,
     * widget, chart, timer, or UI edit; otherwise returns an empty string.
     */
    fun plannerHint(goal: String): String {
        if (goal.isBlank()) return ""
        val lower = goal.lowercase()
        if ("app.html" in lower) return PLANNER_HINT

        val query = normalizeAndExpand(goal)
        if (query.tokens.isEmpty()) return ""

        val hasExplicitUiMarker = query.tokens.any { it in UI_APP_EXPLICIT_MARKERS }
        if (hasExplicitUiMarker) return PLANNER_HINT

        val hasEditUiIntent =
            query.tokens.any { it in EDIT_INTENT_WORDS } &&
                query.tokens.any { it in EDIT_UI_CONTEXT_WORDS }
        if (hasEditUiIntent) return PLANNER_HINT

        val matchedArchetype = scoreEntries(MiniAppKnowledgeBase.archetypes, query).firstOrNull()
        return if (matchedArchetype != null) PLANNER_HINT else ""
    }

    private fun normalizeAndExpand(raw: String): NormalizedQuery {
        var normalized = raw.lowercase().trim()
        for ((from, to) in PHRASE_REPLACEMENTS) {
            normalized = normalized.replace(from, to)
        }
        val baseTokens = normalized
            .split(WORD_SPLIT_REGEX)
            .filter { it.isNotEmpty() }

        val expanded = LinkedHashSet<String>(baseTokens.size * 2)
        for (token in baseTokens) {
            expanded += token
            TOKEN_SYNONYMS[token]?.let { syns ->
                expanded.addAll(syns)
            }
        }
        val expandedText = buildString {
            append(normalized)
            if (expanded.isNotEmpty()) {
                append(' ')
                append(expanded.joinToString(" "))
            }
        }
        return NormalizedQuery(text = expandedText, tokens = expanded)
    }

    private fun scoreEntries(
        entries: List<KnowledgeEntry>,
        query: NormalizedQuery,
    ): List<KnowledgeEntry> {
        if (query.tokens.isEmpty()) return emptyList()
        data class Scored(val entry: KnowledgeEntry, val score: Int, val exactMatches: Int)

        val results = mutableListOf<Scored>()
        for (entry in entries) {
            var score = 0
            var exact = 0
            for (kw in entry.keywords) {
                if (' ' in kw) {
                    if (kw in query.text) {
                        score += 4
                        exact++
                    }
                } else if (kw in query.tokens) {
                    score += 3
                    exact++
                } else if (kw.length >= 4 && query.tokens.any { it.length >= 4 && (it.contains(kw) || kw.contains(it)) }) {
                    score += 1
                }
            }
            for (tag in entry.tags) {
                if (tag in query.tokens) {
                    score += 2
                }
            }
            if (score > 0) {
                results += Scored(entry, score, exact)
            }
        }

        return results
            .sortedWith(compareByDescending<Scored> { it.score }.thenByDescending { it.exactMatches })
            .map { it.entry }
    }

    private fun selectApiCards(
        topArchetype: KnowledgeEntry?,
        query: NormalizedQuery,
    ): List<KnowledgeEntry> {
        val ids = LinkedHashSet<String>()
        when (topArchetype?.id) {
            in GAME_ARCHETYPE_IDS -> {
                ids += "api_canvas_loop"
                ids += "api_controls_swipe"
            }
            "arch_drawing_pixel" -> {
                ids += "api_canvas_loop"
            }
            "arch_calculator_chart", "arch_timer_tracker" -> {
                ids += "api_chart_fmt"
                if ("chart" in query.tokens || "canvas" in query.tokens) {
                    ids += "api_canvas_loop"
                }
            }
            "arch_audio_music" -> {
                ids += "api_controls_swipe"
                if ("sequencer" in query.tokens || "loop" in query.tokens || "canvas" in query.tokens) {
                    ids += "api_canvas_loop"
                }
            }
            "arch_quiz_puzzle" -> {
                ids += "api_chart_fmt"
                ids += "api_controls_swipe"
            }
            else -> {
                scoreEntries(MiniAppKnowledgeBase.apiCards, query)
                    .take(2)
                    .forEach { ids += it.id }
            }
        }
        return ids.mapNotNull { MiniAppKnowledgeBase.findById(it) }
    }

    private fun selectGoalGotcha(
        topArchetype: KnowledgeEntry?,
        query: NormalizedQuery,
        hasExistingHtml: Boolean,
    ): KnowledgeEntry? {
        if (hasExistingHtml) return null
        val id = when {
            topArchetype?.id in GAME_ARCHETYPE_IDS || topArchetype?.id == "arch_drawing_pixel" ->
                "gotcha_canvas_render"
            topArchetype?.id == "arch_timer_tracker" || topArchetype?.id == "arch_quiz_puzzle" ->
                "gotcha_alert_storage"
            topArchetype?.id == "arch_calculator_chart" ->
                if ("chart" in query.tokens) "gotcha_canvas_render" else "gotcha_reactivity_layout"
            topArchetype != null ->
                "gotcha_nanokit_api"
            else -> null
        }
        return id?.let { MiniAppKnowledgeBase.findById(it) }
    }

    private fun packWithinBudget(
        header: String,
        candidates: List<KnowledgeEntry>,
        maxChars: Int,
    ): RagResult {
        if (candidates.isEmpty() || maxChars <= header.length + 4) {
            return RagResult(emptyList(), "", emptyList())
        }

        val chosen = mutableListOf<KnowledgeEntry>()
        val sb = StringBuilder(header)

        for (entry in candidates) {
            val line = "\n${formatEntry(entry)}"
            if (sb.length + line.length <= maxChars) {
                sb.append(line)
                chosen += entry
            }
        }

        if (chosen.isEmpty()) {
            val first = candidates.first()
            val remaining = maxChars - sb.length - 1
            if (remaining >= 24) {
                sb.append('\n')
                sb.append(formatEntry(first).take(remaining))
                chosen += first
            } else {
                return RagResult(emptyList(), "", emptyList())
            }
        }

        return RagResult(
            entries = chosen,
            promptBlock = sb.toString(),
            matchedIds = chosen.map { it.id },
        )
    }

    private fun formatEntry(entry: KnowledgeEntry): String {
        val kindTag = when (entry.kind) {
            EntryKind.API_CARD -> "API"
            EntryKind.ARCHETYPE -> "ARCHETYPE"
            EntryKind.GOTCHA -> "GOTCHA"
        }
        return "[$kindTag:${entry.id}] ${entry.title}: ${entry.body}"
    }
}
