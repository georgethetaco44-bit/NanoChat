package dev.nanochat.ai.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppRagTest {

    @Test fun knowledgeBaseHasExpectedModularEntries() {
        assertEquals(3, MiniAppKnowledgeBase.apiCards.size)
        assertEquals(8, MiniAppKnowledgeBase.archetypes.size)
        assertEquals(6, MiniAppKnowledgeBase.gotchas.size)
        assertEquals(17, MiniAppKnowledgeBase.entries.map { it.id }.distinct().size)
    }

    @Test fun retrieveForGoalMatchesBenchmarkPromptsAndRespectsBudget() {
        data class Case(
            val prompt: String,
            val expectedArchetype: String,
            val expectedApiCards: List<String>,
            val extraSnippet: String? = null,
        )

        val cases = listOf(
            Case(
                prompt = "Build a Mario-style 2D platformer game with jump, gravity, coins, and enemies",
                expectedArchetype = "arch_platformer",
                expectedApiCards = listOf("api_canvas_loop", "api_controls_swipe"),
            ),
            Case(
                prompt = "Build a Snake game with d-pad touch controls and high score",
                expectedArchetype = "arch_grid_arcade",
                expectedApiCards = listOf("api_canvas_loop", "api_controls_swipe"),
            ),
            Case(
                prompt = "Create a Breakout bricks game with paddle, ball, and restart",
                expectedArchetype = "arch_paddle_reflex",
                expectedApiCards = listOf("api_canvas_loop", "api_controls_swipe"),
            ),
            Case(
                prompt = "Create a mortgages calculator with sliders and an amortization bar chart",
                expectedArchetype = "arch_calculator_chart",
                expectedApiCards = listOf("api_chart_fmt", "api_canvas_loop"),
            ),
            Case(
                prompt = "Build a Pomodoro focus timer with task checklist",
                expectedArchetype = "arch_timer_tracker",
                expectedApiCards = listOf("api_chart_fmt"),
            ),
            Case(
                prompt = "Make a pixel sketch pad with swatches, eraser, grid toggle, and undo",
                expectedArchetype = "arch_drawing_pixel",
                expectedApiCards = listOf("api_canvas_loop"),
                extraSnippet = "g.pointer",
            ),
            Case(
                prompt = "Build a beat drum step sequencer with BPM slider",
                expectedArchetype = "arch_audio_music",
                expectedApiCards = listOf("api_controls_swipe"),
            ),
            Case(
                prompt = "Create a trivia quiz with score and progress bar",
                expectedArchetype = "arch_quiz_puzzle",
                expectedApiCards = listOf("api_chart_fmt"),
            ),
        )

        val maxChars = 1_650
        for (c in cases) {
            val res = MiniAppRag.retrieveForGoal(c.prompt, hasExistingHtml = false, maxChars = maxChars)
            assertTrue("Expected non-empty promptBlock for: ${c.prompt}", res.promptBlock.isNotEmpty())
            assertTrue(
                "Prompt block exceeded $maxChars chars (${res.promptBlock.length}) for: ${c.prompt}",
                res.promptBlock.length <= maxChars,
            )
            assertTrue(
                "Expected ${c.expectedArchetype} in ${res.matchedIds} for: ${c.prompt}",
                c.expectedArchetype in res.matchedIds,
            )
            for (apiId in c.expectedApiCards) {
                assertTrue(
                    "Expected $apiId in ${res.matchedIds} for: ${c.prompt}",
                    apiId in res.matchedIds,
                )
            }
            if (c.extraSnippet != null) {
                assertTrue(
                    "Expected '${c.extraSnippet}' in promptBlock for: ${c.prompt}",
                    c.extraSnippet in res.promptBlock,
                )
            }
        }
    }

    @Test fun drawingArchetypeMentionsPointerMappingAndDrawGridToggle() {
        val res = MiniAppRag.retrieveForGoal("pixel paint pad with palette swatches")
        assertTrue("arch_drawing_pixel" in res.matchedIds)
        assertTrue(res.promptBlock.contains("g.pointer"))
        assertTrue(res.promptBlock.contains("draw()"))
        assertTrue(res.promptBlock.contains("display:none"))
    }

    @Test fun iterativeEditIncludesGotchaAndStaysUnderTightBudget() {
        val res = MiniAppRag.retrieveForGoal(
            goal = "Add a pause button and fix restart loop",
            hasExistingHtml = true,
            maxChars = 1_650,
        )
        assertTrue("gotcha_iterative_edit" in res.matchedIds)
        assertEquals("gotcha_iterative_edit", res.matchedIds.first())
        assertTrue(res.promptBlock.length <= 1_650)

        val tight = MiniAppRag.retrieveForGoal(
            goal = "Build a Mario platformer with coins",
            hasExistingHtml = true,
            maxChars = 500,
        )
        assertTrue("gotcha_iterative_edit" in tight.matchedIds)
        assertTrue(tight.promptBlock.length <= 500)

        val tooSmall = MiniAppRag.retrieveForGoal("Build a Snake game", maxChars = 60)
        assertTrue(tooSmall.entries.isEmpty())
        assertEquals("", tooSmall.promptBlock)
    }

    @Test fun nonAppGoalWithoutExistingHtmlReturnsEmptyResult() {
        val res = MiniAppRag.retrieveForGoal("compute first 50 primes", hasExistingHtml = false)
        assertTrue(res.entries.isEmpty())
        assertTrue(res.matchedIds.isEmpty())
        assertEquals("", res.promptBlock)
    }

    @Test fun retrieveForErrorMatchesAllObservedFailureClasses() {
        val errorCases = listOf(
            "Uncaught SecurityError: Failed to read 'localStorage' property" to "gotcha_alert_storage",
            "JavaScript references missing DOM id(s): score-el. Declared HTML ids: app." to "gotcha_dom_ids",
            "alert() is blocked in sandboxed WebView" to "gotcha_alert_storage",
            "TypeError: NanoKit.toast is not a function" to "gotcha_nanokit_api",
            "Canvas appears blank or single solid color (1 color)." to "gotcha_canvas_render",
            "Canvas 2D fillStyle/strokeStyle cannot use CSS var(--accent)." to "gotcha_canvas_render",
            "Horizontal overflow (48px) exceeds mobile viewport. Exercising controls produced no visible DOM or canvas change." to "gotcha_reactivity_layout",
            "Broken requestAnimationFrame stop flag after restart" to "gotcha_iterative_edit",
        )

        for ((feedback, expectedGotcha) in errorCases) {
            val res = MiniAppRag.retrieveForError(feedback, maxChars = 600)
            assertTrue("Expected $expectedGotcha in ${res.matchedIds} for: $feedback", expectedGotcha in res.matchedIds)
            assertTrue("Expected <= 2 entries for: $feedback", res.entries.size in 1..2)
            assertTrue("Exceeded maxChars for: $feedback", res.promptBlock.length <= 600)
        }
    }

    @Test fun plannerHintIdentifiesInteractiveAppsAndSkipsPurePythonMath() {
        val interactiveGoals = listOf(
            "Build a Snake game with d-pad controls",
            "Create a mortgage loan calculator with sliders and bar chart",
            "Make a Pomodoro timer with checklist",
            "Add a high score banner to app.html",
            "Fix the restart button in the game",
        )
        for (goal in interactiveGoals) {
            val hint = MiniAppRag.plannerHint(goal)
            assertTrue("Expected planner hint for: $goal", hint.contains("creates_app=true"))
        }

        val nonAppGoals = listOf(
            "compute first 50 primes",
            "find prime factors of 987654321",
            "explain how binary search works",
            "",
        )
        for (goal in nonAppGoals) {
            assertEquals("Expected empty planner hint for: $goal", "", MiniAppRag.plannerHint(goal))
        }
    }

    @Test fun knowledgeBaseHasNoBareSfxReferencesAndRoutesLoopSfxErrors() {
        val bareSfxRegex = Regex("""(?<![A-Za-z0-9_.])sfx\.""")
        for (entry in MiniAppKnowledgeBase.entries) {
            assertFalse(
                "Entry ${entry.id} still contains bare sfx. shorthand",
                bareSfxRegex.containsMatchIn(entry.body),
            )
        }

        val loopErr = MiniAppRag.retrieveForError(
            "NanoKit.loop is a function, not an object — store its returned handle",
            maxChars = 600,
        )
        assertTrue("Expected gotcha_nanokit_api for loop error, got ${loopErr.matchedIds}", "gotcha_nanokit_api" in loopErr.matchedIds)

        val sfxErr = MiniAppRag.retrieveForError(
            "Undefined 'sfx' reference — call NanoKit.sfx.jump()/coin()/hit()/win()/click()/beep() instead of bare sfx.*",
            maxChars = 600,
        )
        assertTrue("Expected gotcha_nanokit_api for sfx error, got ${sfxErr.matchedIds}", "gotcha_nanokit_api" in sfxErr.matchedIds)
    }

    @Test fun scientificCalculatorGoalAndEvalDataMismatchErrorsRouteProperlyWithinBudget() {
        val sciRes = MiniAppRag.retrieveForGoal(
            goal = "make me a scientific calculator . no graphing needed, plots can be shown as a table of points instead.",
            hasExistingHtml = false,
            maxChars = 1_650,
        )
        assertTrue("arch_calculator_chart" in sciRes.matchedIds)
        assertTrue("api_chart_fmt" in sciRes.matchedIds)
        assertTrue(sciRes.promptBlock.contains("NanoKit.evalMath"))
        assertTrue(sciRes.promptBlock.length <= 1_650)

        val evalErr = MiniAppRag.retrieveForError(
            "Dynamic code evaluation (eval/Function) is blocked by sandbox CSP ('unsafe-eval' is disabled).",
            maxChars = 600,
        )
        assertTrue("Expected gotcha_alert_storage for eval error, got ${evalErr.matchedIds}", "gotcha_alert_storage" in evalErr.matchedIds)
        assertTrue(evalErr.promptBlock.length <= 600)

        val dataErr = MiniAppRag.retrieveForError(
            "HTML defines data-val=\"clear\" on a control, but <script> reads data-val without ever handling \"clear\"",
            maxChars = 600,
        )
        assertTrue("Expected gotcha_dom_ids for data-val error, got ${dataErr.matchedIds}", "gotcha_dom_ids" in dataErr.matchedIds)
        assertTrue(dataErr.promptBlock.length <= 600)
    }
}
