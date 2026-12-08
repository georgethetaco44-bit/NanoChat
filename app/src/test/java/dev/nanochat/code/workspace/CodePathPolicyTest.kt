package dev.nanochat.code.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodePathPolicyTest {
    @Test fun normalizeRelativePathAcceptsCleanPathsAndNormalizesSlashes() {
        assertEquals("Main.kt", CodePathPolicy.normalizeRelativePath("Main.kt"))
        assertEquals("src/main/App.kt", CodePathPolicy.normalizeRelativePath("  src\\main\\App.kt  "))
        assertEquals("a/b/c.txt", CodePathPolicy.normalizeRelativePath("a/b/c.txt"))
        assertEquals(".github/workflows/ci.yml", CodePathPolicy.normalizeRelativePath(".github/workflows/ci.yml", allowHidden = true))
    }

    @Test fun normalizeRelativePathRejectsUnsafeAndInvalidPaths() {
        assertNull(CodePathPolicy.normalizeRelativePath(""))
        assertNull(CodePathPolicy.normalizeRelativePath("   "))
        assertNull(CodePathPolicy.normalizeRelativePath("/etc/passwd"))
        assertNull(CodePathPolicy.normalizeRelativePath("src/"))
        assertNull(CodePathPolicy.normalizeRelativePath("../escape.txt"))
        assertNull(CodePathPolicy.normalizeRelativePath("src/../../escape.txt"))
        assertNull(CodePathPolicy.normalizeRelativePath("./Main.kt"))
        assertNull(CodePathPolicy.normalizeRelativePath("src//Main.kt"))
        assertNull(CodePathPolicy.normalizeRelativePath("C:/Windows/win.ini"))
        assertNull(CodePathPolicy.normalizeRelativePath("C:\\Windows\\win.ini"))
        assertNull(CodePathPolicy.normalizeRelativePath("bad\u0000name.txt"))
        assertNull(CodePathPolicy.normalizeRelativePath("bad\nname.txt"))
        assertNull(CodePathPolicy.normalizeRelativePath(".env", allowHidden = false))
        assertNull(CodePathPolicy.normalizeRelativePath("src/.secret/key.txt", allowHidden = false))
        assertNull(CodePathPolicy.normalizeRelativePath("a".repeat(CodePathPolicy.MAX_PATH_CHARS + 1)))
    }

    @Test fun normalizePrefixHandlesRootNestedAndTraversal() {
        assertEquals("", CodePathPolicy.normalizePrefix(""))
        assertEquals("", CodePathPolicy.normalizePrefix("  /  "))
        assertEquals("src/main", CodePathPolicy.normalizePrefix("/src\\main/"))
        assertEquals(".github/workflows", CodePathPolicy.normalizePrefix(".github/workflows"))
        assertNull(CodePathPolicy.normalizePrefix("../outside"))
    }

    @Test fun hasIgnoredSegmentDetectsDefaultIgnoredDirectories() {
        assertTrue(CodePathPolicy.hasIgnoredSegment(".git/HEAD"))
        assertTrue(CodePathPolicy.hasIgnoredSegment("app/build/outputs/app.apk"))
        assertTrue(CodePathPolicy.hasIgnoredSegment("web/node_modules/pkg/index.js"))
        assertTrue(CodePathPolicy.hasIgnoredSegment("scripts/__pycache__/mod.pyc"))
        assertTrue(CodePathPolicy.hasIgnoredSegment(".gradle/caches/x"))
        assertFalse(CodePathPolicy.hasIgnoredSegment("src/main/Builder.kt"))
        assertFalse(CodePathPolicy.hasIgnoredSegment(".gitignore"))
        assertFalse(CodePathPolicy.hasIgnoredSegment("docs/readme.md"))
    }

    @Test fun isLikelyBinaryChecksExtensionAndNullBytes() {
        assertTrue(CodePathPolicy.isLikelyBinary("assets/logo.png"))
        assertTrue(CodePathPolicy.isLikelyBinary("docs/spec.PDF"))
        assertTrue(CodePathPolicy.isLikelyBinary("libs/native.so"))
        assertTrue(CodePathPolicy.isLikelyBinary("archive.zip"))
        assertFalse(CodePathPolicy.isLikelyBinary("src/Main.kt"))
        assertFalse(CodePathPolicy.isLikelyBinary("README.md", "Hello UTF-8\n".toByteArray()))
        assertTrue(CodePathPolicy.isLikelyBinary("data.txt", byteArrayOf(0x48, 0x65, 0x00, 0x6c)))
    }

    @Test fun globToRegexMatchesExpectedPatterns() {
        val ktGlob = CodePathPolicy.globToRegex("*.kt")
        assertTrue(ktGlob.matches("Main.kt"))
        assertTrue(ktGlob.matches("src/main/App.kt"))
        assertTrue(ktGlob.matches("src/MAIN/APP.KT"))
        assertFalse(ktGlob.matches("src/main/App.java"))

        val scopedGlob = CodePathPolicy.globToRegex("src/main/*.kt")
        assertTrue(scopedGlob.matches("src/main/App.kt"))
        assertFalse(scopedGlob.matches("src/main/sub/App.kt"))

        val deepGlob = CodePathPolicy.globToRegex("src/**/*.py")
        assertTrue(deepGlob.matches("src/tool.py"))
        assertTrue(deepGlob.matches("src/a/b/tool.py"))
        assertFalse(deepGlob.matches("tests/tool.py"))

        val escapedGlob = CodePathPolicy.globToRegex("a+b(1).txt")
        assertTrue(escapedGlob.matches("a+b(1).txt"))
        assertFalse(escapedGlob.matches("aab1.txt"))
    }
}
