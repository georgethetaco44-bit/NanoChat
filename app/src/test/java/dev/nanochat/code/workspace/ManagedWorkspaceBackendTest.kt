package dev.nanochat.code.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ManagedWorkspaceBackendTest {
    @Test fun writeReadExistsAndDeletePrunesEmptyParents() = runTest {
        val root = Files.createTempDirectory("managed-ws-crud").toFile()
        try {
            val backend = ManagedWorkspaceBackend(1L, "Demo", root)
            assertFalse(backend.isExternalSaf)

            backend.writeFile("src/main/kotlin/App.kt", "fun main() = println(\"hi\")\n")
            backend.writeFile("README.md", "# Demo\n")

            assertTrue(backend.exists("src/main/kotlin/App.kt"))
            assertEquals("fun main() = println(\"hi\")\n", backend.readFile("src/main/kotlin/App.kt"))
            assertEquals(listOf("README.md", "src/main/kotlin/App.kt"), backend.listFiles().map { it.path })

            assertTrue(backend.deleteFile("src/main/kotlin/App.kt"))
            assertFalse(backend.exists("src/main/kotlin/App.kt"))
            assertNull(backend.readFile("src/main/kotlin/App.kt"))
            assertFalse("Empty parent dir should be pruned", File(root, "src").exists())
            assertTrue("Root dir must not be pruned", root.exists())
            assertFalse(backend.deleteFile("src/main/kotlin/App.kt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rejectsInvalidPathsHiddenWritesBinaryAndSymlinkEscapes() = runTest {
        val parent = Files.createTempDirectory("managed-ws-sec").toFile()
        val root = File(parent, "ws").apply { mkdirs() }
        val outside = File(parent, "secret.txt").apply { writeText("top-secret", Charsets.UTF_8) }
        try {
            val backend = ManagedWorkspaceBackend(2L, "Sec", root)

            for (bad in listOf("../secret.txt", "/etc/passwd", ".env", "src/.hidden/a.txt", "logo.png")) {
                try {
                    backend.writeFile(bad, "x")
                    fail("Expected writeFile to reject $bad")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
            }

            assertNull(backend.readFile("../secret.txt"))
            assertFalse(backend.exists("../secret.txt"))
            assertFalse(backend.deleteFile("../secret.txt"))

            // Binary file with null bytes is rejected on read.
            val binaryFile = File(root, "corrupt.txt")
            binaryFile.writeBytes(byteArrayOf(0x41, 0x00, 0x42))
            assertNull(backend.readFile("corrupt.txt"))

            // Symlink pointing outside root must be rejected on read/exists/list.
            val linkTarget = File(root, "escape.txt").toPath()
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(linkTarget, outside.toPath())
                true
            }.getOrDefault(false)
            if (symlinkCreated) {
                assertNull(backend.readFile("escape.txt"))
                assertFalse(backend.exists("escape.txt"))
                assertTrue(backend.listFiles().none { it.path == "escape.txt" })
            }
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test fun readFileBoundsOversizedTextFiles() = runTest {
        val root = Files.createTempDirectory("managed-ws-bound").toFile()
        try {
            val backend = ManagedWorkspaceBackend(3L, "Big", root)
            val huge = "A".repeat(CodePathPolicy.MAX_TEXT_FILE_BYTES + 4096)
            File(root, "big.txt").writeText(huge, Charsets.UTF_8)

            val content = backend.readFile("big.txt")
            assertNotNull(content)
            assertEquals(CodePathPolicy.MAX_TEXT_FILE_BYTES, content!!.length)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun listFindGrepSummaryAndIgnoredDirectories() = runTest {
        val root = Files.createTempDirectory("managed-ws-search").toFile()
        try {
            val backend = ManagedWorkspaceBackend(4L, "SearchApp", root)
            backend.writeFile("src/App.kt", "package demo\nfun greet() = \"Hello\"\n")
            backend.writeFile("src/util/Math.kt", "package demo.util\nfun add(a: Int, b: Int) = a + b\n")
            backend.writeFile("docs/guide.md", "# Guide\nHello world\n")

            // Create ignored dirs directly on disk.
            File(root, "build/gen.kt").apply {
                parentFile?.mkdirs()
                writeText("fun generated() = \"Hello\"\n")
            }
            File(root, "node_modules/pkg/index.js").apply {
                parentFile?.mkdirs()
                writeText("console.log('Hello')\n")
            }

            val visible = backend.listFiles()
            assertEquals(listOf("docs/guide.md", "src/App.kt", "src/util/Math.kt"), visible.map { it.path })

            val withIgnored = backend.listFiles(includeIgnored = true)
            assertTrue(withIgnored.any { it.path == "build/gen.kt" })
            assertTrue(withIgnored.any { it.path == "node_modules/pkg/index.js" })

            val prefixOnly = backend.listFiles(prefix = "src")
            assertEquals(listOf("src/App.kt", "src/util/Math.kt"), prefixOnly.map { it.path })

            val ktFiles = backend.findFiles("*.kt")
            assertEquals(listOf("src/App.kt", "src/util/Math.kt"), ktFiles)

            val literalHits = backend.grepFiles("hello", pathPrefix = "", isRegex = false, maxMatches = 10)
            assertEquals(2, literalHits.size)
            assertEquals("docs/guide.md", literalHits[0].path)
            assertEquals(2, literalHits[0].lineNumber)
            assertEquals("src/App.kt", literalHits[1].path)
            assertEquals(2, literalHits[1].lineNumber)

            val regexHits = backend.grepFiles("""fun\s+\w+\(""", pathPrefix = "src", isRegex = true, maxMatches = 10)
            assertEquals(2, regexHits.size)

            val summary = backend.workspaceSummary(maxEntries = 10, maxChars = 120)
            assertTrue(summary.length <= 120)
            assertTrue(summary.contains("SearchApp"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun exportAndImportZipRoundTripAndZipSlipDefense() = runTest {
        val sandbox = Files.createTempDirectory("managed-ws-zip").toFile()
        val srcDir = File(sandbox, "src").apply { mkdirs() }
        val dstDir = File(sandbox, "dst").apply { mkdirs() }
        try {
            val src = ManagedWorkspaceBackend(5L, "Src", srcDir)
            src.writeFile("main.py", "print('hello')\n")
            src.writeFile("pkg/helper.py", "def inc(x): return x + 1\n")
            File(srcDir, "build/ignored.txt").apply {
                parentFile?.mkdirs()
                writeText("skip me")
            }

            val exported = src.exportZip()
            val dst = ManagedWorkspaceBackend(6L, "Dst", dstDir)
            val importedCount = dst.importZip(exported)
            assertEquals(2, importedCount)
            assertEquals("print('hello')\n", dst.readFile("main.py"))
            assertEquals("def inc(x): return x + 1\n", dst.readFile("pkg/helper.py"))
            assertFalse(dst.exists("build/ignored.txt"))

            // Zip Slip attack must throw and leave parent untouched.
            val maliciousZip = createZip(
                mapOf(
                    "../evil.txt" to "pwned".toByteArray(),
                ),
            )
            try {
                dst.importZip(maliciousZip)
                fail("Expected Zip Slip archive to be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertFalse(File(sandbox, "evil.txt").exists())

            // Binary entries inside ZIP are skipped while text entries import cleanly.
            val mixedZip = createZip(
                mapOf(
                    "notes.txt" to "valid text".toByteArray(),
                    "pic.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
                    "nulls.txt" to byteArrayOf(0x61, 0x00, 0x62),
                    ".DS_Store" to "junk".toByteArray(),
                ),
            )
            assertEquals(1, dst.importZip(mixedZip))
            assertEquals("valid text", dst.readFile("notes.txt"))
            assertFalse(dst.exists("pic.png"))
            assertFalse(dst.exists("nulls.txt"))
        } finally {
            sandbox.deleteRecursively()
        }
    }

    @Test fun importZipEnforcesEntryLimit() = runTest {
        val root = Files.createTempDirectory("managed-ws-zip-limit").toFile()
        try {
            val backend = ManagedWorkspaceBackend(7L, "Limit", root)
            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                for (i in 0..5_000) {
                    zos.putNextEntry(ZipEntry("f$i.txt"))
                    zos.closeEntry()
                }
            }
            try {
                backend.importZip(baos.toByteArray())
                fail("Expected entry count limit exception")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun inMemoryWorkspaceBackendMatchesManagedBehavior() = runTest {
        val mem = InMemoryWorkspaceBackend(
            workspaceId = 99L,
            displayName = "Mem",
            initialFiles = mapOf("src/a.kt" to "val x = 1\n", "src2/b.kt" to "val y = 2\n"),
        )
        assertEquals(listOf("src/a.kt"), mem.listFiles(prefix = "src").map { it.path })
        mem.writeFile("docs/readme.md", "Hello Memory")
        assertTrue(mem.exists("docs/readme.md"))
        assertEquals(listOf("docs/readme.md"), mem.findFiles("*.md"))
        assertEquals(1, mem.grepFiles("memory").size)

        val zip = mem.exportZip()
        val copy = InMemoryWorkspaceBackend(displayName = "Copy")
        assertEquals(3, copy.importZip(zip))
        assertEquals("Hello Memory", copy.readFile("docs/readme.md"))
        assertTrue(copy.deleteFile("docs/readme.md"))
        assertFalse(copy.exists("docs/readme.md"))
    }

    private fun createZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
