package dev.nanochat.code.agent

import dev.nanochat.code.workspace.InMemoryWorkspaceBackend
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSymbolIndexerTest {

    @Test
    fun buildIndexFromMapHandlesEmptyWorkspace() {
        assertEquals("(empty workspace)", WorkspaceSymbolIndexer.buildIndexFromMap(emptyMap()))
    }

    @Test
    fun buildIndexFromMapExtractsPythonTopLevelSymbolsAndEnforcesLimit() {
        val py = """
            class PhysicsEngine:
                def step_internal(self, dt):
                    pass

            class Particle(object):
                def move(self):
                    pass

            def init_world(width, height):
                def helper():
                    return 1
                return helper()

            def tick(dt):
                pass

            def collide(a, b):
                pass

            def reset():
                pass

            def extra_ignored():
                pass
        """.trimIndent()

        val index = WorkspaceSymbolIndexer.buildIndexFromMap(mapOf("physics.py" to py))
        assertTrue(index.startsWith("- physics.py (24 lines): "))
        assertTrue(index.contains("class PhysicsEngine"))
        assertTrue(index.contains("class Particle"))
        assertTrue(index.contains("def init_world(width, height)"))
        assertTrue(index.contains("def tick(dt)"))
        assertTrue(index.contains("def collide(a, b)"))
        assertTrue(index.contains("def reset()"))
        // Indented methods / nested functions and 7th top-level symbol must be excluded.
        assertFalse(index.contains("step_internal"))
        assertFalse(index.contains("move("))
        assertFalse(index.contains("helper"))
        assertFalse(index.contains("extra_ignored"))
    }

    @Test
    fun buildIndexFromMapExtractsHtmlMetadataWithCaps() {
        val idsHtml = (1..12).joinToString("\n") { i -> """<div id="el$i"></div>""" }
        val fnsJs = (1..8).joinToString("\n") { i -> "function fn$i() {}" }
        val html = """
            <!DOCTYPE html>
            <html>
            <head><title>Orbital Sim</title></head>
            <body>
            $idsHtml
            <script>
            NanoKit.canvas('el1');
            $fnsJs
            </script>
            </body>
            </html>
        """.trimIndent()

        val plainHtml = "<html><head><title>Plain App</title></head><body><button id=\"go\"></button></body></html>"

        val index = WorkspaceSymbolIndexer.buildIndexFromMap(
            mapOf(
                "z_plain.htm" to plainHtml,
                "a_orbit.html" to html,
            ),
        )
        val lines = index.lines()
        assertEquals(2, lines.size)
        // Sorted alphabetically: a_orbit.html comes first
        assertTrue(lines[0].startsWith("- a_orbit.html ("))
        assertTrue(lines[0].contains("Orbital Sim"))
        assertTrue(lines[0].contains("NanoKit"))
        assertTrue(lines[0].contains("el1"))
        assertTrue(lines[0].contains("el10"))
        assertFalse(lines[0].contains("el11"))
        assertTrue(lines[0].contains("fn1"))
        assertTrue(lines[0].contains("fn6"))
        assertFalse(index.contains("fn7"))

        assertTrue(lines[1].startsWith("- z_plain.htm (1 lines): "))
        assertTrue(lines[1].contains("Plain App"))
        assertFalse(lines[1].contains("NanoKit"))
        assertTrue(lines[1].contains("go"))
    }

    @Test
    fun buildIndexFromMapExtractsKotlinAndJsDeclarations() {
        val kt = """
            package sample

            interface Engine {
                fun start()
            }

            object Defaults

            data class Config(val fps: Int)

            class SimRunner : Engine {
                override fun start() {}
                private fun step() {}
                fun extraIgnored() {}
            }
        """.trimIndent()

        val js = """
            export class Renderer {}
            export function drawFrame(ctx) {}
            async function loadAssets() {}
        """.trimIndent()

        val index = WorkspaceSymbolIndexer.buildIndexFromMap(
            mapOf(
                "Sim.kt" to kt,
                "render.js" to js,
            ),
        )
        // Sorted alphabetically: Sim.kt before render.js
        assertTrue(index.indexOf("Sim.kt") < index.indexOf("render.js"))
        assertTrue(index.contains("interface Engine"))
        assertTrue(index.contains("fun start()"))
        assertTrue(index.contains("object Defaults"))
        assertTrue(index.contains("class Config"))
        assertTrue(index.contains("class SimRunner"))
        assertTrue(index.contains("fun step()"))
        assertFalse(index.contains("extraIgnored"))

        assertTrue(index.contains("class Renderer"))
        assertTrue(index.contains("function drawFrame()"))
        assertTrue(index.contains("function loadAssets()"))
    }

    @Test
    fun buildIndexRespectsMaxCharsAndReadsBackend() = runTest {
        val backend = InMemoryWorkspaceBackend(
            initialFiles = mapOf(
                "a.py" to "def alpha():\n    pass\n",
                "b.py" to "def beta():\n    pass\n",
                "c.py" to "def gamma():\n    pass\n",
                "d.py" to "def delta():\n    pass\n",
            ),
        )
        val full = WorkspaceSymbolIndexer.buildIndex(backend)
        assertTrue(full.contains("a.py"))
        assertTrue(full.contains("d.py"))

        val clamped = WorkspaceSymbolIndexer.buildIndexFromMap(
            files = mapOf(
                "a.py" to "def alpha_very_long_function_name_one():\n    pass\n",
                "b.py" to "def beta_very_long_function_name_two():\n    pass\n",
                "c.py" to "def gamma_very_long_function_name_three():\n    pass\n",
            ),
            maxChars = 90,
        )
        assertTrue(clamped.length <= 90)
        assertTrue(clamped.isNotEmpty())
    }

    @Test
    fun codePlanJsonRoundTripsNewFieldsAndDecodesLegacyJson() {
        val plan = CodePlan(
            id = "plan-1",
            title = "Build Particle Sandbox",
            summary = "Create interactive simulation",
            approved = true,
            designSpec = "Use canvas with 60fps requestAnimationFrame loop and touch controls.",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Create HTML shell",
                    details = "Add canvas and reset button",
                    files = listOf("app.html"),
                    status = CodePlanStep.STATUS_IN_PROGRESS,
                    note = "Started",
                    assignee = "miniapp",
                    acceptanceCheck = "MiniApp runtime check passes with zero console errors",
                ),
                CodePlanStep(
                    id = "2",
                    title = "Add physics tests",
                    assignee = "coder",
                    acceptanceCheck = "pytest passes",
                ),
            ),
        )

        val json = CodePlanJson.encodeJson(plan)
        val decoded = CodePlanJson.decodeJson(json)
        assertEquals(plan, decoded)

        val legacyJson = """
            {
              "id": "legacy-1",
              "title": "Legacy Plan",
              "summary": "Old schema without designSpec/assignee/acceptanceCheck",
              "approved": false,
              "steps": [
                {
                  "id": "1",
                  "title": "Edit main.py",
                  "details": "Fix math",
                  "files": ["main.py"],
                  "status": "pending",
                  "note": ""
                }
              ]
            }
        """.trimIndent()
        val legacyDecoded = CodePlanJson.decodeJson(legacyJson)
        assertNotNull(legacyDecoded)
        assertEquals("", legacyDecoded!!.designSpec)
        assertEquals(1, legacyDecoded.steps.size)
        assertEquals("", legacyDecoded.steps[0].assignee)
        assertEquals("", legacyDecoded.steps[0].acceptanceCheck)
    }

    @Test
    fun isPlanContinuationPromptClassifiesContinuationVsUnrelatedPrompts() {
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Implement the approved plan: Build Snake"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("continue"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Continue with step 2"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("RESUME"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Proceed please"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Finish the plan"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Carry out the plan now"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Go ahead"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("next step"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("Finish remaining items"))
        assertTrue(CodePlanJson.isPlanContinuationPrompt("please continue now"))

        assertFalse(CodePlanJson.isPlanContinuationPrompt(""))
        assertFalse(CodePlanJson.isPlanContinuationPrompt("   \n\t  "))
        assertFalse(CodePlanJson.isPlanContinuationPrompt("What does physics.py do?"))
        assertFalse(CodePlanJson.isPlanContinuationPrompt("How does foo work?"))
        assertFalse(CodePlanJson.isPlanContinuationPrompt("Add dark mode toggle"))
        assertFalse(
            CodePlanJson.isPlanContinuationPrompt(
                "Please explain how the physics loop works before we continue adding new features later",
            ),
        )
    }
}
