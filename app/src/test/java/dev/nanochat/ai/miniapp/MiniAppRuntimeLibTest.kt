package dev.nanochat.ai.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppRuntimeLibTest {

    @Test
    fun storageAndErrorShimJsHasBalancedBrackets() {
        assertNull(MiniAppHtml.checkJsBracketBalance(MiniAppRuntimeLib.STORAGE_AND_ERROR_SHIM_JS))
        assertTrue(MiniAppRuntimeLib.STORAGE_AND_ERROR_SHIM_JS.contains("unhandledrejection"))
        assertTrue(MiniAppRuntimeLib.STORAGE_AND_ERROR_SHIM_JS.contains("localStorage"))
        assertTrue(MiniAppRuntimeLib.STORAGE_AND_ERROR_SHIM_JS.contains("sessionStorage"))
    }

    @Test
    fun nanoKitJsHasBalancedBrackets() {
        assertNull(MiniAppHtml.checkJsBracketBalance(MiniAppRuntimeLib.NANOKIT_JS))
    }

    @Test
    fun nanoKitJsContainsAllDeclaredTopLevelAndSubMembers() {
        val js = MiniAppRuntimeLib.NANOKIT_JS
        assertTrue(js.contains("window.NanoKit"))
        assertTrue(js.contains("onPress:"))
        assertTrue(js.contains("typeof keyOrFn === 'string' && typeof maybeFn === 'function'"))
        assertTrue(js.contains("NanoKit.controls.onPress: expected (fn) or (key, fn)"))
        assertTrue(js.contains("collide: collide"))
        assertTrue(js.contains("evalMath: evalMath"))
        assertTrue(js.contains("clientX:"))
        assertTrue(js.contains("Array.isArray(fallback)"))
        assertTrue("evalMath" in MiniAppRuntimeLib.TOP_LEVEL_MEMBERS)
        for (member in MiniAppRuntimeLib.TOP_LEVEL_MEMBERS) {
            assertTrue(
                "Missing top-level member '$member' in NANOKIT_JS",
                Regex("""\b$member\s*:""").containsMatchIn(js),
            )
        }
        for ((parent, children) in MiniAppRuntimeLib.SUB_MEMBERS) {
            assertTrue(parent in MiniAppRuntimeLib.TOP_LEVEL_MEMBERS)
            for (child in children) {
                assertTrue(
                    "Missing sub-member '$parent.$child' in NANOKIT_JS",
                    Regex("""\b$child\s*:""").containsMatchIn(js),
                )
            }
        }
    }

    @Test
    fun makeStandaloneExportLeavesPlainHtmlUntouched() {
        val plain = "<!DOCTYPE html><html><head><title>Plain</title></head><body><button onclick=\"alert(1)\">Hi</button></body></html>"
        assertEquals(plain, MiniAppRuntimeLib.makeStandaloneExport(plain))
    }

    @Test
    fun makeStandaloneExportUpgradesNanoKitAndNkClassHtmlAndIsIdempotent() {
        val withNanoKit = "<!DOCTYPE html><html><head><title>Game</title></head><body><canvas id=\"c\"></canvas><script>NanoKit.canvas('c', 320, 240);</script></body></html>"
        val exported = MiniAppRuntimeLib.makeStandaloneExport(withNanoKit)
        assertTrue(exported.contains("id=\"nanochat-export-theme\""))
        assertTrue(exported.contains("id=\"nanochat-shim\""))
        assertTrue(exported.contains("id=\"nanochat-nanokit\""))
        assertTrue(exported.contains(".nk-app"))
        assertTrue(exported.contains("window.NanoKit"))
        assertEquals(exported, MiniAppRuntimeLib.makeStandaloneExport(exported))

        val withNkClassNoHead = "<html><body><div class=\"nk-app\"><div class=\"nk-card\">Hi</div></div></body></html>"
        val exportedNoHead = MiniAppRuntimeLib.makeStandaloneExport(withNkClassNoHead)
        assertTrue(exportedNoHead.contains("<head>"))
        assertTrue(exportedNoHead.contains("id=\"nanochat-nanokit\""))
        assertEquals(exportedNoHead, MiniAppRuntimeLib.makeStandaloneExport(exportedNoHead))

        val fragment = "<div class=\"nk-hud\"><span>Score</span></div>"
        val exportedFragment = MiniAppRuntimeLib.makeStandaloneExport(fragment)
        assertTrue(exportedFragment.startsWith("<!DOCTYPE html><html><head>"))
        assertFalse(exportedFragment == fragment)
        assertEquals(exportedFragment, MiniAppRuntimeLib.makeStandaloneExport(exportedFragment))
    }
}
