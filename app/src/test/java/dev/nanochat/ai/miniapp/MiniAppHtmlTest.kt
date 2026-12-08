package dev.nanochat.ai.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppHtmlTest {
    private val validLoanApp = """
        <!DOCTYPE html>
        <html>
        <head>
          <title>Loan Calculator</title>
          <style>
            body { background: var(--bg); color: var(--text); }
            .card { background: var(--surface); padding: 12px; border-radius: 12px; }
          </style>
        </head>
        <body>
          <div class="card">
            <h1>Monthly Loan Payment</h1>
            <label>Amount: <span id="amt-val"></span></label>
            <input id="amt" type="range" min="10000" max="500000" value="250000">
            <label>APR (%): <span id="apr-val"></span></label>
            <input id="apr" type="range" min="0" max="15" step="0.1" value="6.5">
            <label>Years: <span id="yrs-val"></span></label>
            <input id="yrs" type="range" min="1" max="30" value="30">
            <div id="monthly">$0.00</div>
            <div id="interest">$0.00</div>
          </div>
          <script>
            const fmt = (n) => `$${'$'}{n.toFixed(2)}`;
            function update() {
              const p = parseFloat(document.getElementById('amt').value);
              const apr = parseFloat(document.getElementById('apr').value);
              const years = parseInt(document.getElementById('yrs').value, 10);
              document.getElementById('amt-val').textContent = fmt(p);
              document.getElementById('apr-val').textContent = apr + '%';
              document.getElementById('yrs-val').textContent = years + ' yr';
              const n = years * 12;
              const r = apr / 100 / 12; // division chain test
              const m = r === 0 ? p / n : (p * r * Math.pow(1 + r, n)) / (Math.pow(1 + r, n) - 1);
              document.querySelector('#monthly').textContent = fmt(m);
              document.getElementById('interest').textContent = fmt(m * n - p);
              const clean = "123a.4".replace(/[^0-9.]/g, '');
              return clean;
            }
            ['amt', 'apr', 'yrs'].forEach((id) => {
              document.getElementById(id).addEventListener('input', update);
            });
            update();
          </script>
        </body>
        </html>
    """.trimIndent()

    @Test fun extractsFromFencedHtmlRawDoctypeAndFragment() {
        val fenced = "Here is your app:\n```html\n$validLoanApp\n```\nEnjoy!"
        val extractedFence = MiniAppHtml.extractHtml(fenced)
        assertNotNull(extractedFence)
        assertTrue(extractedFence!!.startsWith("<!DOCTYPE html>"))
        assertTrue(extractedFence.endsWith("</html>"))

        val rawDoc = "Intro text\n<!DOCTYPE html><html><body><input id=\"x\" type=\"range\"><script>document.getElementById('x')</script></body></html>\nTrailing"
        val extractedRaw = MiniAppHtml.extractHtml(rawDoc)
        assertNotNull(extractedRaw)
        assertTrue(extractedRaw!!.startsWith("<!DOCTYPE html>"))
        assertTrue(extractedRaw.endsWith("</html>"))

        val fragment = "<div><button id=\"b\">Go</button><script>document.getElementById('b')</script></div>"
        val extractedFrag = MiniAppHtml.extractHtml(fragment)
        assertEquals(fragment, extractedFrag)
    }

    @Test fun extractsTitleFromTitleTagOrHeadingFallback() {
        assertEquals("Loan Calculator", MiniAppHtml.extractTitle(validLoanApp))
        val h1Only = "<html><body><h2>Mortgage <b>Helper</b></h2><canvas id=\"c\"></canvas></body></html>"
        assertEquals("Mortgage Helper", MiniAppHtml.extractTitle(h1Only))
        assertEquals("Fallback", MiniAppHtml.extractTitle("<div><canvas></canvas></div>", "Fallback"))
    }

    @Test fun validatesLoanAppWithSlidersDivisionRegexAndTemplateLiterals() {
        val res = MiniAppHtml.validate("```html\n$validLoanApp\n```")
        assertTrue("Expected valid app but got errors: ${res.errors}", res.ok)
        assertEquals("Loan Calculator", res.title)
        assertTrue(res.declaredIds.containsAll(setOf("amt", "apr", "yrs", "monthly", "interest")))
        assertTrue(MiniAppHtml.looksLikeMiniApp(validLoanApp))
    }

    @Test fun rejectsExternalAssetsIframesAndNetworkApis() {
        val extScript = validLoanApp.replace("</head>", "<script src=\"https://cdn.example.com/lib.js\"></script></head>")
        assertFalse(MiniAppHtml.validate(extScript).ok)

        val extLink = validLoanApp.replace("</head>", "<link rel=\"stylesheet\" href=\"https://cdn.example.com/a.css\"></head>")
        assertFalse(MiniAppHtml.validate(extLink).ok)

        val withIframe = validLoanApp.replace("</body>", "<iframe src=\"about:blank\"></iframe></body>")
        assertFalse(MiniAppHtml.validate(withIframe).ok)

        val withFetch = validLoanApp.replace("update();", "fetch('https://example.com'); update();")
        assertFalse(MiniAppHtml.validate(withFetch).ok)

        val withXhr = validLoanApp.replace("update();", "new XMLHttpRequest(); update();")
        assertFalse(MiniAppHtml.validate(withXhr).ok)
    }

    @Test fun catchesMissingDomIdsAndAllowsDynamicallyCreatedIds() {
        val missingGetById = validLoanApp.replace(
            "document.getElementById('interest')",
            "document.getElementById('nonexistent_out')",
        )
        val missingRes = MiniAppHtml.validate(missingGetById)
        assertFalse(missingRes.ok)
        assertTrue(missingRes.errors.any { it.contains("nonexistent_out") })

        val missingQuery = validLoanApp.replace(
            "document.querySelector('#monthly')",
            "document.querySelector('#missing_query')",
        )
        val missingQueryRes = MiniAppHtml.validate(missingQuery)
        assertFalse(missingQueryRes.ok)
        assertTrue(missingQueryRes.errors.any { it.contains("missing_query") })

        val dynamicDomApp = """
            <!DOCTYPE html>
            <html><body>
              <div id="root"><button id="btn">Add</button></div>
              <script>
                const p = document.createElement('p');
                p.id = 'dyn_out';
                document.getElementById('root').appendChild(p);
                document.getElementById('btn').onclick = () => {
                  document.getElementById('dyn_out').textContent = 'ok';
                };
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(MiniAppHtml.validate(dynamicDomApp).ok)
    }

    @Test fun rejectsUnbalancedJsBracketsTruncatedTagsAndDeadControls() {
        val unbalancedBrace = validLoanApp.replace("update();", "if (true) { update();")
        val braceRes = MiniAppHtml.validate(unbalancedBrace)
        assertFalse(braceRes.ok)
        assertTrue(braceRes.errors.any { it.contains("Unclosed '{'") })

        val unclosedParen = validLoanApp.replace("parseInt(document.getElementById('yrs').value, 10)", "parseInt(document.getElementById('yrs').value, 10")
        assertFalse(MiniAppHtml.validate(unclosedParen).ok)

        val truncatedHtml = "<!DOCTYPE html><html><body><input type=\"range\"><script>const x = 1;"
        val truncRes = MiniAppHtml.validate(truncatedHtml)
        assertFalse(truncRes.ok)
        assertTrue(truncRes.errors.any { it.contains("truncated") || it.contains("<script>") })

        val deadControls = "<!DOCTYPE html><html><body><input type=\"range\" min=\"0\" max=\"10\"></body></html>"
        assertFalse(MiniAppHtml.validate(deadControls).ok)
    }

    @Test fun wrapForSandboxInjectsCspAndThemeVariablesAcrossShapes() {
        val theme = MiniAppThemeColors(
            isDark = true,
            backgroundHex = "#111318",
            surfaceHex = "#1A1C22",
            surfaceHighHex = "#24262E",
            onSurfaceHex = "#E2E2E9",
            onSurfaceVariantHex = "#C4C6D0",
            primaryHex = "#AAC7FF",
            onPrimaryHex = "#0A305F",
            outlineHex = "#44474E",
            errorHex = "#FFB4AB",
        )

        val wrappedFull = MiniAppHtml.wrapForSandbox(validLoanApp, theme)
        assertTrue(wrappedFull.contains("http-equiv=\"Content-Security-Policy\""))
        assertTrue(wrappedFull.contains("connect-src 'none'"))
        assertTrue(wrappedFull.contains("color-scheme: dark;"))
        assertTrue(wrappedFull.contains("--accent: #AAC7FF;"))

        val headlessDoc = "<!DOCTYPE html><html><body><button>Hi</button></body></html>"
        val wrappedHeadless = MiniAppHtml.wrapForSandbox(headlessDoc, theme.copy(isDark = false))
        assertTrue(wrappedHeadless.contains("<head>"))
        assertTrue(wrappedHeadless.contains("color-scheme: light;"))

        val fragment = "<div><canvas id=\"c\"></canvas></div>"
        val wrappedFrag = MiniAppHtml.wrapForSandbox(fragment, theme)
        assertTrue(wrappedFrag.startsWith("<!DOCTYPE html><html><head>"))
        assertTrue(wrappedFrag.endsWith("<body>$fragment</body></html>"))
        assertTrue(wrappedFrag.contains("canvas { touch-action: none"))
        assertTrue(wrappedFrag.contains("button { touch-action: manipulation"))
    }

    @Test fun rejectsCanvasCssVarColorsAndAllowsHexOrClearRect() {
        val fillVarCanvas = """
            <!DOCTYPE html><html><head><title>Canvas Game</title></head><body>
              <canvas id="c" width="300" height="200"></canvas>
              <script>
                const ctx = document.getElementById('c').getContext('2d');
                ctx.fillStyle = 'var(--surface)';
                ctx.fillRect(0, 0, 300, 200);
              </script>
            </body></html>
        """.trimIndent()
        val fillRes = MiniAppHtml.validate(fillVarCanvas)
        assertFalse(fillRes.ok)
        assertTrue(fillRes.errors.any { it.contains("Canvas 2D fillStyle/strokeStyle") })

        val strokeVarCanvas = fillVarCanvas.replace("ctx.fillStyle = 'var(--surface)';", "ctx.strokeStyle = \"var(--accent)\";")
        val strokeRes = MiniAppHtml.validate(strokeVarCanvas)
        assertFalse(strokeRes.ok)
        assertTrue(strokeRes.errors.any { it.contains("Canvas 2D fillStyle/strokeStyle") })

        val hexCanvas = """
            <!DOCTYPE html><html><head><title>Canvas Game</title></head><body>
              <canvas id="c" width="300" height="200"></canvas>
              <script>
                const ctx = document.getElementById('c').getContext('2d');
                ctx.clearRect(0, 0, 300, 200);
                ctx.fillStyle = '#16213e';
                ctx.fillRect(0, 0, 300, 200);
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(MiniAppHtml.validate(hexCanvas).ok)
    }

    @Test fun compactForPromptPreservesScriptTailAcrossStyleCollapseAndTailTrim() {
        assertEquals(validLoanApp, MiniAppHtml.compactForPrompt(validLoanApp, 20_000))

        val hugeCss = ".pad { color: #123456; }\n".repeat(250)
        val styledHtml = validLoanApp.replace("</style>", "\n$hugeCss</style>")
        val styleCollapsed = MiniAppHtml.compactForPrompt(styledHtml, 3_500)
        assertTrue(styleCollapsed.length <= 3_500)
        assertTrue(styleCollapsed.contains("/* CSS omitted"))
        assertTrue(styleCollapsed.contains("document.getElementById(id).addEventListener('input', update);"))

        val hugeBody = "<div>" + "a".repeat(5_000) + "</div>"
        val bigHtml = styledHtml.replace("</body>", "$hugeBody<script>/*TAIL_MARKER*/update();</script></body>")
        val tailPreserved = MiniAppHtml.compactForPrompt(bigHtml, 2_500)
        assertTrue(tailPreserved.length <= 2_500)
        assertTrue(tailPreserved.contains("<!-- ... omitted ... -->"))
        assertTrue(tailPreserved.contains("/*TAIL_MARKER*/update();"))
    }

    @Test fun stripLeakedHtmlBlocksRemovesFencesUnclosedBlocksAndBareDoctype() {
        val withFence = """
            Here is your updated game with touch controls.
            ```html
            <!DOCTYPE html><html><body><canvas id="c"></canvas></body></html>
            ```
            Use Left, Right, and Jump buttons to play.
        """.trimIndent()
        val strippedFence = MiniAppHtml.stripLeakedHtmlBlocks(withFence)
        assertFalse(strippedFence.contains("<!DOCTYPE html>", ignoreCase = true))
        assertTrue(strippedFence.contains("updated game"))
        assertTrue(strippedFence.contains("Use Left, Right, and Jump buttons"))

        val withUnclosedFence = "Built your app cleanly.\n```html\n<!DOCTYPE html><html><body><canvas></canvas>"
        val strippedUnclosed = MiniAppHtml.stripLeakedHtmlBlocks(withUnclosedFence)
        assertEquals("Built your app cleanly.", strippedUnclosed)

        val withBareDoctype = "Controls added.\n<!DOCTYPE html><html><body><button>Go</button></body></html>"
        assertEquals("Controls added.", MiniAppHtml.stripLeakedHtmlBlocks(withBareDoctype))
    }

    @Test fun rejectsBlockedDialogsImmediateRafCallAndUnknownNanoKitMembers() {
        val withAlert = """
            <!DOCTYPE html><html><head><title>App</title></head><body>
              <button id="b">Go</button>
              <script>document.getElementById('b').onclick = () => alert('Game Over');</script>
            </body></html>
        """.trimIndent()
        val alertRes = MiniAppHtml.validate(withAlert)
        assertFalse(alertRes.ok)
        assertTrue(alertRes.errors.any { it.contains("alert/confirm/prompt") })

        val withImmediateRaf = """
            <!DOCTYPE html><html><head><title>Game</title></head><body>
              <canvas id="c" width="300" height="200"></canvas>
              <script>
                function loop() { requestAnimationFrame(loop()); }
                loop();
              </script>
            </body></html>
        """.trimIndent()
        val rafRes = MiniAppHtml.validate(withImmediateRaf)
        assertFalse(rafRes.ok)
        assertTrue(rafRes.errors.any { it.contains("requestAnimationFrame(loop)") })

        val badNanoKit = """
            <!DOCTYPE html><html><head><title>Game</title></head><body>
              <canvas id="c" width="300" height="200"></canvas>
              <script>
                const g = NanoKit.canvas('c', 300, 200);
                NanoKit.sfx.jump();
                NanoKit.fakeMethod();
                NanoKit.sfx.explosion();
              </script>
            </body></html>
        """.trimIndent()
        val nkRes = MiniAppHtml.validate(badNanoKit)
        assertFalse(nkRes.ok)
        assertTrue(nkRes.errors.any { it.contains("NanoKit.fakeMethod") })
        assertTrue(nkRes.errors.any { it.contains("NanoKit.sfx method 'explosion'") })

        val validNanoKit = """
            <!DOCTYPE html><html><head><title>Game</title></head><body>
              <canvas id="c" width="300" height="200"></canvas>
              <div id="pad"></div>
              <script>
                const g = NanoKit.canvas('c', 300, 200);
                const keys = NanoKit.controls('pad', 'platformer', () => NanoKit.sfx.jump());
                NanoKit.loop(() => { g.clear('#111827'); g.rect(10, 10, 20, 20, '#38bdf8'); });
              </script>
            </body></html>
        """.trimIndent()
        val validNkRes = MiniAppHtml.validate(validNanoKit)
        assertTrue("Expected valid NanoKit app but got errors: ${validNkRes.errors}", validNkRes.ok)

        val wrapped = MiniAppHtml.wrapForSandbox(
            validNanoKit,
            MiniAppThemeColors(
                isDark = true,
                backgroundHex = "#111318",
                surfaceHex = "#1A1C22",
                surfaceHighHex = "#24262E",
                onSurfaceHex = "#E2E2E9",
                onSurfaceVariantHex = "#C4C6D0",
                primaryHex = "#AAC7FF",
                onPrimaryHex = "#0A305F",
                outlineHex = "#44474E",
                errorHex = "#FFB4AB",
            ),
        )
        assertTrue(wrapped.contains(".nk-app"))
        assertTrue(wrapped.contains("makeMemStorage"))
        assertTrue(wrapped.contains("window.NanoKit"))
    }

    @Test
    fun `validate rejects missing canvas id in NanoKit canvas`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Bad Canvas</title></head>
            <body>
            <canvas id="gameCanvas"></canvas>
            <script>
            var g = NanoKit.canvas('missingCanvas', 320, 240);
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Bad Canvas")
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("missingCanvas") })
    }

    @Test
    fun `validate rejects missing container id in NanoKit controls`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Bad Controls</title></head>
            <body>
            <canvas id="c"></canvas>
            <div id="controlsDiv"></div>
            <script>
            var g = NanoKit.canvas('c', 320, 240);
            NanoKit.controls('#missingPad', 'dpad');
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Bad Controls")
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("missingPad") })
    }

    @Test
    fun `validate accepts matching NanoKit ids with and without hash`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Good IDs</title></head>
            <body>
            <canvas id="c"></canvas>
            <div id="pad"></div>
            <script>
            var g = NanoKit.canvas('c', 320, 240);
            NanoKit.controls('#pad', 'dpad');
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Good IDs")
        assertTrue("Expected ok but got errors=${result.errors}", result.ok)
    }

    @Test
    fun `validate rejects sub-property calls on NanoKit functions like loop stop`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Bad Loop Stop</title></head>
            <body>
            <button id="pauseBtn">Pause</button>
            <script>
            NanoKit.loop(dt => {});
            document.getElementById('pauseBtn').onclick = () => NanoKit.loop.stop();
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Bad Loop Stop")
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("NanoKit.loop") })
    }

    @Test
    fun `validate rejects undeclared bare sfx calls`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Bare SFX</title></head>
            <body>
            <button id="hitBtn">Hit</button>
            <script>
            document.getElementById('hitBtn').onclick = () => sfx.hit();
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Bare SFX")
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("NanoKit.sfx") })
    }

    @Test
    fun `validate accepts declared sfx alias, NanoKit sfx, and loop handle stop`() {
        val raw = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Valid SFX and Loop</title></head>
            <body>
            <button id="b1">Play</button>
            <button id="b2">Stop</button>
            <script>
            const sfx = NanoKit.sfx;
            const lp = NanoKit.loop(dt => {});
            document.getElementById('b1').onclick = () => { sfx.hit(); NanoKit.sfx.win(); };
            document.getElementById('b2').onclick = () => lp.stop();
            </script>
            </body></html>
            ```
        """.trimIndent()
        val result = MiniAppHtml.validate(raw, fallbackTitle = "Valid SFX and Loop")
        assertTrue("Expected ok but got errors=${result.errors}", result.ok)
    }

    @Test
    fun `hasExecutableChange ignores whitespace and comments across html css and js`() {
        val base = """
            <!DOCTYPE html>
            <html><head><title>App</title><style>
            .box { color: red; }
            </style></head><body>
            <button id="b">Go</button>
            <script>
            let x = 1;
            function f() { return x + 1; }
            </script>
            </body></html>
        """.trimIndent()

        assertFalse(MiniAppHtml.hasExecutableChange(base, base))

        val commented = """
            <!DOCTYPE html>
            <html><head><title>App</title><style>
            /* css note */
            .box {   color:   red;  }
            </style></head><body>
            <!-- html comment -->
            <button id="b">Go</button>
            <script>
            // line comment
            let x = 1; /* inline note */
            function f() {
                return x + 1; // trailing comment
            }
            </script>
            </body></html>
        """.trimIndent()

        assertFalse(MiniAppHtml.hasExecutableChange(base, commented))
        assertTrue(MiniAppHtml.hasExecutableChange(base, base.replace("return x + 1;", "return x + 2;")))
        assertTrue(MiniAppHtml.hasExecutableChange(base, base.replace(">Go</button>", ">Jump</button>")))
    }

    @Test
    fun `summarizeEditDiff reports changed executable lines and skips comments`() {
        val before = """
            <!DOCTYPE html><html><body><button id="b">Jump</button><script>
            pad.onPress('jump', () => {});
            </script></body></html>
        """.trimIndent()
        val after = """
            <!DOCTYPE html><html><body><button id="b">Jump</button><script>
            // real fix comment should not count
            if (onGround) { vy = -8; }
            </script></body></html>
        """.trimIndent()
        val diff = MiniAppHtml.summarizeEditDiff(before, after, maxChars = 900)
        assertTrue(diff.contains("+1 / -1"))
        assertTrue(diff.contains("- pad.onPress('jump', () => {});"))
        assertTrue(diff.contains("+ if (onGround) { vy = -8; }"))
        assertFalse(diff.contains("real fix comment"))
    }

    @Test
    fun `validate rejects eval and Function calls while allowing NanoKit evalMath and obj eval`() {
        val withEval = """
            <!DOCTYPE html><html><head><title>Calc</title></head><body>
              <div id="out">0</div><button id="eq">=</button>
              <script>
                document.getElementById('eq').onclick = () => {
                  document.getElementById('out').textContent = String(eval('2*2'));
                };
              </script>
            </body></html>
        """.trimIndent()
        val evalRes = MiniAppHtml.validate(withEval)
        assertFalse(evalRes.ok)
        assertTrue(evalRes.errors.any { it.contains("eval/Function") })

        val withNewFunction = withEval.replace("eval('2*2')", "new Function('return 2*2')()")
        val newFnRes = MiniAppHtml.validate(withNewFunction)
        assertFalse(newFnRes.ok)
        assertTrue(newFnRes.errors.any { it.contains("eval/Function") })

        val withBareFunction = withEval.replace("eval('2*2')", "Function('return 2*2')()")
        val fnRes = MiniAppHtml.validate(withBareFunction)
        assertFalse(fnRes.ok)
        assertTrue(fnRes.errors.any { it.contains("eval/Function") })

        val withNanoKitEvalMath = withEval.replace("eval('2*2')", "NanoKit.evalMath('2*2')")
        val okRes = MiniAppHtml.validate(withNanoKitEvalMath)
        assertTrue("Expected NanoKit.evalMath to pass, got ${okRes.errors}", okRes.ok)

        val withMethodEval = """
            <!DOCTYPE html><html><head><title>Calc</title></head><body>
              <div id="out">0</div><button id="eq">=</button>
              <script>
                const solver = { eval: (s) => NanoKit.evalMath(s) };
                document.getElementById('eq').onclick = () => {
                  document.getElementById('out').textContent = String(solver.eval('2*2'));
                };
              </script>
            </body></html>
        """.trimIndent()
        val methodRes = MiniAppHtml.validate(withMethodEval)
        assertTrue("Expected solver.eval() to pass, got ${methodRes.errors}", methodRes.ok)
    }

    @Test
    fun `validate catches data-val action mismatch like Conversation 89 clear vs C`() {
        val brokenCalc = """
            <!DOCTYPE html><html><head><title>Scientific Calculator</title></head><body>
              <div id="display">0</div>
              <button class="nk-btn" data-val="7">7</button>
              <button class="nk-btn" data-val="clear">C</button>
              <script>
                const d = document.getElementById('display');
                document.querySelectorAll('.nk-btn').forEach(btn => {
                  btn.addEventListener('pointerdown', () => {
                    const val = btn.dataset.val;
                    if (val === 'C') d.textContent = '0';
                    else d.textContent += val;
                  });
                });
              </script>
            </body></html>
        """.trimIndent()
        val res = MiniAppHtml.validate(brokenCalc)
        assertFalse(res.ok)
        assertTrue(res.errors.any { it.contains("data-val=\"clear\"") })

        val fixedCalc = brokenCalc.replace("if (val === 'C')", "if (val === 'clear' || val === 'C')")
        val okRes = MiniAppHtml.validate(fixedCalc)
        assertTrue("Expected matched data-val='clear' to pass, got ${okRes.errors}", okRes.ok)

        val unusedDataAttr = """
            <!DOCTYPE html><html><head><title>Button</title></head><body>
              <button id="b" data-action="reset">Reset</button>
              <script>
                document.getElementById('b').onclick = () => {};
              </script>
            </body></html>
        """.trimIndent()
        assertTrue(MiniAppHtml.validate(unusedDataAttr).ok)
    }

    private fun controlsHtml(script: String): String = """
        <!DOCTYPE html>
        <html><head><title>Game</title></head>
        <body>
          <canvas id="c" width="360" height="240"></canvas>
          <div id="pad"></div>
          <script>
            $script
          </script>
        </body></html>
    """.trimIndent()

    @Test
    fun `validate rejects NanoKit controls with key-map object third argument`() {
        val html = controlsHtml(
            """
            const g = NanoKit.canvas('c', 360, 240);
            const pad = NanoKit.controls('pad', 'arcade', { left: { key: 'ArrowLeft' }, jump: { key: 'Space' } });
            NanoKit.loop(dt => { if (pad.left) {} g.clear('#123456'); });
            """.trimIndent(),
        )
        val res = MiniAppHtml.validate(html)
        assertFalse(res.ok)
        assertTrue(res.errors.any { it.contains("3rd argument must be an optional callback") })
    }

    @Test
    fun `validate rejects unwired NanoKit controls handle that is never read`() {
        val html = controlsHtml(
            """
            const g = NanoKit.canvas('c', 360, 240);
            const pad = NanoKit.controls('pad', 'platformer');
            const keys = { left: false, right: false, jump: false };
            NanoKit.loop(dt => { if (keys.left) {} g.clear('#123456'); });
            """.trimIndent(),
        )
        val res = MiniAppHtml.validate(html)
        assertFalse(res.ok)
        assertTrue(res.errors.any { it.contains("Control handle 'pad'") && it.contains("never read") })
    }

    @Test
    fun `validate accepts NanoKit controls handle that is read directly`() {
        val html = controlsHtml(
            """
            const g = NanoKit.canvas('c', 360, 240);
            const pad = NanoKit.controls('pad', 'platformer');
            NanoKit.loop(dt => {
              if (pad.left || pad.right || pad.jump) { g.clear('#123456'); }
            });
            """.trimIndent(),
        )
        val res = MiniAppHtml.validate(html)
        assertTrue(res.errors.toString(), res.ok)
    }

    @Test
    fun `validate accepts NanoKit controls with callback third argument even if handle unread`() {
        val html = controlsHtml(
            """
            const g = NanoKit.canvas('c', 360, 240);
            const pad = NanoKit.controls('pad', 'dpad', (dir) => { g.clear('#123456'); });
            """.trimIndent(),
        )
        val res = MiniAppHtml.validate(html)
        assertTrue(res.errors.toString(), res.ok)
    }
}
