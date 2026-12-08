package dev.nanochat.chat

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.tools.CalculatorTool
import dev.nanochat.ai.tools.DateTimeTool
import dev.nanochat.ai.tools.FetchUrlTool
import dev.nanochat.ai.tools.PythonTool
import dev.nanochat.ai.tools.UnitConverterTool
import dev.nanochat.ai.tools.WikiReadArticleTool
import dev.nanochat.ai.tools.WikiSearchTool
import dev.nanochat.ai.search.SearchTool
import dev.nanochat.ai.wiki.WikiArticlePage
import dev.nanochat.ai.wiki.WikiSearchEngine
import dev.nanochat.ai.wiki.WikiSearchHit
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.settings.Settings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGeneratorHistoryTest {
    private fun msg(
        id: Long,
        role: String,
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        attachments: List<AttachmentEntity> = emptyList(),
        actionCards: String? = null,
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1L,
            role = role,
            text = text,
            status = status,
            actionCards = actionCards,
        ),
        attachments = attachments,
    )

    private fun img(name: String, path: String) =
        AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = name, path = path)

    private fun doc(name: String, text: String, truncated: Boolean = false) =
        AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = name, text = text, truncated = truncated)

    @Test fun filtersErrorAndEmptyMessagesAndKeepsStoppedWithText() {
        val messages = listOf(
            msg(1, MessageEntity.ROLE_USER, "Hello"),
            msg(2, MessageEntity.ROLE_MODEL, "Failed partial", status = MessageEntity.STATUS_ERROR),
            msg(3, MessageEntity.ROLE_USER, "   "),
            msg(4, MessageEntity.ROLE_MODEL, "Stopped reply", status = MessageEntity.STATUS_STOPPED),
        )
        val turns = buildPromptHistory(messages, NanoMode.FULL, { it })
        assertEquals(2, turns.size)
        assertEquals(Role.USER, turns[0].role)
        assertEquals("Hello", turns[0].text)
        assertEquals(Role.MODEL, turns[1].role)
        assertEquals("Stopped reply", turns[1].text)
    }

    @Test fun enforcesNewestFourImageCapAndAnnotatesOmittedImages() {
        val messages = listOf(
            msg(
                1,
                MessageEntity.ROLE_USER,
                "First batch",
                attachments = listOf(img("1", "img1.jpg"), img("2", "img2.jpg"), img("3", "img3.jpg")),
            ),
            msg(2, MessageEntity.ROLE_MODEL, "Ack"),
            msg(
                3,
                MessageEntity.ROLE_USER,
                "Second batch",
                attachments = listOf(img("4", "img4.jpg"), img("5", "img5.jpg"), img("6", "img6.jpg")),
            ),
        )
        val turns = buildPromptHistory(messages, NanoMode.FULL, { "/resolved/$it" })
        assertEquals(3, turns.size)
        // Newest user turn gets all 3 of its images (3 <= 4).
        assertEquals(listOf("/resolved/img4.jpg", "/resolved/img5.jpg", "/resolved/img6.jpg"), turns[2].images)
        assertEquals("Second batch", turns[2].text)
        // Older user turn only gets 1 remaining image slot; 2 are omitted.
        assertEquals(listOf("/resolved/img1.jpg"), turns[0].images)
        assertTrue(turns[0].text.contains("[2 earlier image(s) omitted]"))
    }

    @Test fun defaultsImageOnlyTurnToDescribePromptAndSkipsMissingFiles() {
        val messages = listOf(
            msg(
                1,
                MessageEntity.ROLE_USER,
                "   ",
                attachments = listOf(img("missing", "gone.jpg"), img("present", "ok.jpg")),
            ),
        )
        val turns = buildPromptHistory(
            messages,
            NanoMode.FAST,
            resolveExistingImage = { path ->
                if (path == "ok.jpg") "/abs/ok.jpg" else null
            },
        )
        assertEquals(1, turns.size)
        assertEquals("Describe the attached image.", turns[0].text)
        assertEquals(listOf("/abs/ok.jpg"), turns[0].images)
    }

    @Test fun inlinesDocumentAttachmentsIntoUserTurnText() {
        val messages = listOf(
            msg(
                1,
                MessageEntity.ROLE_USER,
                "What does this say?",
                attachments = listOf(doc("notes.txt", "Important meeting at 3pm")),
            ),
        )
        val turns = buildPromptHistory(messages, NanoMode.FAST, { it })
        assertEquals(1, turns.size)
        assertTrue(turns[0].text.contains("Attached file \"notes.txt\":"))
        assertTrue(turns[0].text.contains("Important meeting at 3pm"))
        assertTrue(turns[0].text.endsWith("What does this say?"))
    }

    @Test fun attachesProjectImagesToFirstUserTurnUsingRemainingSlots() {
        val messages = listOf(
            msg(1, MessageEntity.ROLE_USER, "First question"),
            msg(2, MessageEntity.ROLE_MODEL, "First answer"),
            msg(
                3,
                MessageEntity.ROLE_USER,
                "Follow-up with two images",
                attachments = listOf(img("m1", "msg1.jpg"), img("m2", "msg2.jpg")),
            ),
        )
        val projectImages = listOf(
            "Diagram A" to "/proj/a.jpg",
            "Diagram B" to "/proj/b.jpg",
            "Diagram C" to "/proj/c.jpg",
        )

        // 2 message images leave 2 remaining slots out of MAX_IMAGES_PER_REQUEST (4).
        val turns = buildPromptHistory(messages, NanoMode.FULL, { "/resolved/$it" }, projectImages)
        assertEquals(3, turns.size)
        assertEquals(listOf("/proj/a.jpg", "/proj/b.jpg"), turns[0].images)
        assertTrue(turns[0].text.startsWith("[Notebook image sources attached: \"Diagram A\", \"Diagram B\"]\n"))
        assertTrue(turns[0].text.endsWith("First question"))
        assertEquals(listOf("/resolved/msg1.jpg", "/resolved/msg2.jpg"), turns[2].images)

        // When message attachments already consume all 4 slots, no project images or label are added.
        val fullMessageImages = listOf(
            msg(
                1,
                MessageEntity.ROLE_USER,
                "Four images here",
                attachments = listOf(img("1", "1.jpg"), img("2", "2.jpg"), img("3", "3.jpg"), img("4", "4.jpg")),
            ),
        )
        val cappedTurns = buildPromptHistory(fullMessageImages, NanoMode.FULL, { "/resolved/$it" }, projectImages)
        assertEquals(1, cappedTurns.size)
        assertEquals(4, cappedTurns[0].images.size)
        assertEquals("Four images here", cappedTurns[0].text)
    }

    @Test fun compactionFilterOmitsPreCutoffMessagesAndImagesFromPromptHistory() {
        val messages = listOf(
            msg(
                id = 10L,
                role = MessageEntity.ROLE_USER,
                text = "Old prompt 1",
                attachments = listOf(img("old1", "old1.jpg"), img("old2", "old2.jpg"), img("old3", "old3.jpg")),
            ),
            msg(id = 20L, role = MessageEntity.ROLE_MODEL, text = "Old reply 1"),
            msg(
                id = 30L,
                role = MessageEntity.ROLE_USER,
                text = "Active prompt 1",
                attachments = listOf(img("new1", "new1.jpg"), img("new2", "new2.jpg")),
            ),
            msg(id = 40L, role = MessageEntity.ROLE_MODEL, text = "Active reply 1"),
        )
        val projectImages = listOf("Ref A" to "/proj/a.jpg", "Ref B" to "/proj/b.jpg")

        val active = ContextCompactor.filterMessagesAfterCompaction(messages, compactedBeforeMessageId = 30L)
        val turns = buildPromptHistory(active, NanoMode.FULL, { "/resolved/$it" }, projectImages)

        assertEquals(2, turns.size)
        assertEquals(Role.USER, turns[0].role)
        assertEquals(Role.MODEL, turns[1].role)
        assertEquals("Active reply 1", turns[1].text)
        assertFalse(turns.any { it.text.contains("Old prompt 1") || it.text.contains("Old reply 1") })
        // Pre-cutoff images were excluded, leaving all 4 slots for 2 new images + 2 project images.
        assertEquals(
            listOf("/proj/a.jpg", "/proj/b.jpg", "/resolved/new1.jpg", "/resolved/new2.jpg"),
            turns[0].images,
        )
        assertTrue(turns[0].text.startsWith("[Notebook image sources attached: \"Ref A\", \"Ref B\"]\n"))
        assertTrue(turns[0].text.endsWith("Active prompt 1"))
    }

    @Test fun compactionFilterFallsBackToFullHistoryWhenCutoffMissing() {
        val messages = listOf(
            msg(1L, MessageEntity.ROLE_USER, "First question"),
            msg(2L, MessageEntity.ROLE_MODEL, "First answer"),
        )

        val active = ContextCompactor.filterMessagesAfterCompaction(messages, compactedBeforeMessageId = 999L)
        val turns = buildPromptHistory(active, NanoMode.FAST, { it })
        assertEquals(2, turns.size)
        assertEquals("First question", turns[0].text)
        assertEquals("First answer", turns[1].text)
    }

    @Test fun buildToolRegistryRespectsSettingsAndWebToggle() {
        val allOff = Settings(
            localToolsEnabled = false,
            urlFetchEnabled = false,
            deviceActionsEnabled = false,
            braveApiKey = "secret-key",
        )
        assertNull(buildToolRegistry(allOff, webSearchEnabled = false))

        val localOnly = Settings(
            localToolsEnabled = true,
            urlFetchEnabled = true,
            deviceActionsEnabled = false,
            braveApiKey = "secret-key",
        )
        val localReg = buildToolRegistry(localOnly, webSearchEnabled = false)
        assertNotNull(localReg)
        assertEquals(
            setOf(DateTimeTool.NAME, CalculatorTool.NAME, UnitConverterTool.NAME),
            localReg!!.declarations.map { it.name }.toSet(),
        )

        val webEnabledNoKey = Settings(
            localToolsEnabled = false,
            urlFetchEnabled = true,
            deviceActionsEnabled = false,
            braveApiKey = "   ",
        )
        val fetchOnly = buildToolRegistry(webEnabledNoKey, webSearchEnabled = true)
        assertNotNull(fetchOnly)
        assertEquals(listOf(FetchUrlTool.NAME), fetchOnly!!.declarations.map { it.name })

        val everythingOn = Settings(
            localToolsEnabled = true,
            urlFetchEnabled = true,
            deviceActionsEnabled = true,
            braveApiKey = "brave-key",
        )
        val fullReg = buildToolRegistry(everythingOn, webSearchEnabled = true)!!
        val names = fullReg.declarations.map { it.name }.toSet()
        assertTrue(DateTimeTool.NAME in names)
        assertTrue(CalculatorTool.NAME in names)
        assertTrue(UnitConverterTool.NAME in names)
        assertTrue(SearchTool.NAME in names)
        assertTrue(FetchUrlTool.NAME in names)
        assertTrue("createAlarm" in names)
        assertTrue("createTimer" in names)
        assertTrue("createCalendarEvent" in names)
        assertTrue("draftEmail" in names)
        assertTrue("draftSms" in names)
    }

    @Test fun buildToolRegistryIncludesOfflineWikiOnlyWhenAvailableAndEnabled() {
        val readyWiki = object : WikiSearchEngine {
            override val isAvailable: Boolean = true
            override suspend fun search(query: String, limit: Int): List<WikiSearchHit> = emptyList()
            override suspend fun readArticle(title: String, section: String?, offsetChars: Int, maxChars: Int): WikiArticlePage? = null
        }
        val unavailableWiki = object : WikiSearchEngine {
            override val isAvailable: Boolean = false
            override suspend fun search(query: String, limit: Int): List<WikiSearchHit> = emptyList()
            override suspend fun readArticle(title: String, section: String?, offsetChars: Int, maxChars: Int): WikiArticlePage? = null
        }

        val disabledSettings = Settings(
            localToolsEnabled = false,
            urlFetchEnabled = false,
            offlineWikiEnabled = false,
            deviceActionsEnabled = false,
        )
        assertNull(buildToolRegistry(disabledSettings, webSearchEnabled = false, wiki = readyWiki))

        val enabledSettings = disabledSettings.copy(offlineWikiEnabled = true)
        assertNull(buildToolRegistry(enabledSettings, webSearchEnabled = false, wiki = unavailableWiki))

        val wikiOnly = buildToolRegistry(enabledSettings, webSearchEnabled = false, wiki = readyWiki)!!
        assertEquals(
            setOf(WikiSearchTool.NAME, WikiReadArticleTool.NAME),
            wikiOnly.declarations.map { it.name }.toSet(),
        )
    }

    @Test fun buildToolRegistryExcludesPythonToolFromRegularChat() {
        val fakeSandbox = object : CodeSandbox {
            override suspend fun execute(request: CodeExecutionRequest) = CodeExecutionResult(ok = true)
        }
        val disabled = Settings(
            localToolsEnabled = false,
            urlFetchEnabled = false,
            offlineWikiEnabled = false,
            deviceActionsEnabled = false,
            codeExecutionEnabled = false,
        )
        assertNull(buildToolRegistry(disabled, webSearchEnabled = false, codeSandbox = fakeSandbox))

        val enabled = disabled.copy(codeExecutionEnabled = true)
        assertNull(buildToolRegistry(enabled, webSearchEnabled = false, codeSandbox = fakeSandbox))
        val withLocal = enabled.copy(localToolsEnabled = true)
        val reg = buildToolRegistry(withLocal, webSearchEnabled = false, codeSandbox = fakeSandbox)!!
        assertFalse(PythonTool.NAME in reg.declarations.map { it.name })
    }

    @Test fun seedPriorWorkspaceFilesUsesLatestMiniAppAndCarriesForwardAgentTraceFiles() {
        val olderFilesJson = JSONObject()
            .put("calc.py", "def add(a, b): return a + b")
            .put("data.csv", "x,y\n1,2")
            .toString()
        val newerFilesJson = JSONObject()
            .put("calc.py", "def add(a, b): return float(a) + float(b)")
            .put("helper.py", "VALUE = 42")
            .toString()

        val prior = listOf(
            msg(1L, MessageEntity.ROLE_USER, "Build calculator"),
            msg(
                2L,
                MessageEntity.ROLE_MODEL,
                "Built v1",
                actionCards = ActionCardsJson.encode(
                    listOf(
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Calc v1",
                            params = mapOf("html" to "<html><body>v1</body></html>"),
                        ),
                        ActionCard(
                            kind = ActionCardKind.AGENT_TRACE,
                            title = "Trace 1",
                            params = mapOf("files_json" to olderFilesJson),
                        ),
                    ),
                ),
            ),
            msg(3L, MessageEntity.ROLE_USER, "Fix bug"),
            msg(
                4L,
                MessageEntity.ROLE_MODEL,
                "Built v2",
                actionCards = ActionCardsJson.encode(
                    listOf(
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Calc v2",
                            params = mapOf(
                                "html" to "<html><body>v2</body></html>",
                                "filename" to "app.html",
                            ),
                        ),
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Widget",
                            params = mapOf(
                                "html" to "<html><body>widget</body></html>",
                                "filename" to "widget.html",
                            ),
                        ),
                        ActionCard(
                            kind = ActionCardKind.AGENT_TRACE,
                            title = "Trace 2",
                            params = mapOf("files_json" to newerFilesJson),
                        ),
                    ),
                ),
            ),
        )

        val seeded = seedPriorWorkspaceFiles(prior)
        assertEquals("<html><body>v2</body></html>", seeded[MiniAppHtml.DEFAULT_FILENAME])
        assertEquals("<html><body>widget</body></html>", seeded["widget.html"])
        assertEquals("def add(a, b): return float(a) + float(b)", seeded["calc.py"])
        assertEquals("VALUE = 42", seeded["helper.py"])
        assertEquals("x,y\n1,2", seeded["data.csv"])
    }

    @Test fun seedPriorWorkspaceFilesFiltersUnsafeFilenamesAndSkipsEmptyOrNonMatchingCards() {
        val unsafeTraceJson = JSONObject()
            .put("../x", "evil")
            .put(".hidden", "secret")
            .put("dir/sub.py", "nested")
            .put("", "empty-key")
            .put("blank.py", "   ")
            .put("null.py", JSONObject.NULL)
            .put("safe.py", "print('ok')")
            .toString()

        val prior = listOf(
            // User message action cards should be ignored even if present.
            msg(
                1L,
                MessageEntity.ROLE_USER,
                "User turn",
                actionCards = ActionCardsJson.encode(
                    listOf(
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Ignored",
                            params = mapOf("html" to "<html>user</html>"),
                        ),
                    ),
                ),
            ),
            msg(
                2L,
                MessageEntity.ROLE_MODEL,
                "Model turn",
                actionCards = ActionCardsJson.encode(
                    listOf(
                        ActionCard(
                            kind = ActionCardKind.ALARM,
                            title = "Alarm",
                            params = mapOf("hour" to "8"),
                        ),
                        ActionCard(
                            kind = ActionCardKind.SVG_CHART,
                            title = "Chart",
                            params = mapOf("svg" to "<svg/>", "filename" to "chart.svg"),
                        ),
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Empty App",
                            params = mapOf("html" to "   "),
                        ),
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Unsafe Filename Fallback",
                            params = mapOf(
                                "html" to "<html>safe fallback</html>",
                                "filename" to "../escape.html",
                            ),
                        ),
                        ActionCard(
                            kind = ActionCardKind.AGENT_TRACE,
                            title = "Malformed",
                            params = mapOf("files_json" to "{not-valid-json"),
                        ),
                        ActionCard(
                            kind = ActionCardKind.AGENT_TRACE,
                            title = "Filtered",
                            params = mapOf("files_json" to unsafeTraceJson),
                        ),
                    ),
                ),
            ),
        )

        val seeded = seedPriorWorkspaceFiles(prior)
        assertEquals(setOf(MiniAppHtml.DEFAULT_FILENAME, "safe.py"), seeded.keys)
        assertEquals("<html>safe fallback</html>", seeded[MiniAppHtml.DEFAULT_FILENAME])
        assertEquals("print('ok')", seeded["safe.py"])
        assertFalse("../x" in seeded)
        assertFalse(".hidden" in seeded)
        assertFalse("../escape.html" in seeded)
        assertFalse("chart.svg" in seeded)
    }

    @Test fun seedPriorWorkspaceFilesRespectsRecentWindowAndMaxFilesCap() {
        val oldMsg = msg(
            1L,
            MessageEntity.ROLE_MODEL,
            "Old turn",
            actionCards = ActionCardsJson.encode(
                listOf(
                    ActionCard(
                        kind = ActionCardKind.AGENT_TRACE,
                        title = "Old",
                        params = mapOf("files_json" to JSONObject().put("too_old.py", "x = 1").toString()),
                    ),
                ),
            ),
        )
        val padding = (2L..9L).map { idx ->
            msg(idx, MessageEntity.ROLE_MODEL, "Padding $idx")
        }
        val latest = msg(
            10L,
            MessageEntity.ROLE_MODEL,
            "Latest",
            actionCards = ActionCardsJson.encode(
                listOf(
                    ActionCard(
                        kind = ActionCardKind.AGENT_TRACE,
                        title = "Latest",
                        params = mapOf(
                            "files_json" to JSONObject()
                                .put("a.py", "a = 1")
                                .put("b.py", "b = 2")
                                .put("c.py", "c = 3")
                                .toString(),
                        ),
                    ),
                ),
            ),
        )

        val seeded = seedPriorWorkspaceFiles(listOf(oldMsg) + padding + latest, maxFiles = 2)
        assertFalse("too_old.py" in seeded)
        assertEquals(2, seeded.size)
        val expectedAll = mapOf("a.py" to "a = 1", "b.py" to "b = 2", "c.py" to "c = 3")
        assertTrue(seeded.entries.all { expectedAll[it.key] == it.value })
    }

    @Test fun extractAgentInputsForwardsUserImagesHandlesImageOnlyAndSeedsWorkspace() {
        val prevApp = "<!DOCTYPE html><html><body><button id=\"b\">1</button><script>document.getElementById('b')</script></body></html>"
        val messages = listOf(
            msg(1, MessageEntity.ROLE_USER, "Build calc"),
            msg(
                2,
                MessageEntity.ROLE_MODEL,
                "Built calc.",
                attachments = listOf(img("old.png", "old.jpg")),
                actionCards = ActionCardsJson.encode(
                    listOf(
                        ActionCard(
                            kind = ActionCardKind.MINI_APP,
                            title = "Calc",
                            params = mapOf("html" to prevApp, "filename" to "app.html"),
                        ),
                    ),
                ),
            ),
            msg(
                3,
                MessageEntity.ROLE_USER,
                "Fix bugs shown in screenshots",
                attachments = listOf(
                    img("1.png", "p1.jpg"),
                    img("missing.png", "missing.jpg"),
                    img("2.png", "p2.jpg"),
                    img("3.png", "p3.jpg"),
                    img("4.png", "p4.jpg"),
                    img("5.png", "p5.jpg"),
                    doc("notes.txt", "Check C button"),
                ),
            ),
        )

        val resolved = extractAgentInputs(
            messages = messages,
            backgroundContextPrompt = null,
            userStylePrompt = "Concise",
            projectImages = emptyList(),
            resolveExistingImage = { path -> if (path == "missing.jpg") null else "/abs/$path" },
        )
        assertEquals("Fix bugs shown in screenshots", resolved.goal)
        assertEquals(listOf("/abs/p1.jpg", "/abs/p2.jpg", "/abs/p3.jpg", "/abs/p4.jpg"), resolved.userImages)
        assertEquals(prevApp, resolved.initialFiles["app.html"])
        assertEquals("Check C button", resolved.initialFiles["notes.txt"])
        assertTrue(resolved.backgroundContext?.contains("[1 attached image(s)]") == true)

        val imageOnly = extractAgentInputs(
            messages = listOf(msg(1, MessageEntity.ROLE_USER, "   ", attachments = listOf(img("err.png", "err.jpg")))),
            backgroundContextPrompt = null,
            userStylePrompt = null,
            projectImages = emptyList(),
            resolveExistingImage = { "/abs/$it" },
        )
        assertEquals("Analyze the attached image(s) and address what they show.", imageOnly.goal)
        assertEquals(listOf("/abs/err.jpg"), imageOnly.userImages)
    }
}
