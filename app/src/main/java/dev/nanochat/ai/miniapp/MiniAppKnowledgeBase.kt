package dev.nanochat.ai.miniapp

/** Kind of offline coding knowledge card stored in [MiniAppKnowledgeBase]. */
enum class EntryKind { API_CARD, ARCHETYPE, GOTCHA }

/** Single concise lexicon card, archetype blueprint, or failure-mode gotcha for mini-app generation. */
data class KnowledgeEntry(
    val id: String,
    val kind: EntryKind,
    val title: String,
    val tags: Set<String>,
    val keywords: Set<String>,
    val body: String,
)

/** Retrieved entries and formatted prompt snippet bounded by caller budget. */
data class RagResult(
    val entries: List<KnowledgeEntry>,
    val promptBlock: String,
    val matchedIds: List<String>,
)

/**
 * Offline, zero-dependency coding lexicon for Gemini Nano mini-app generation.
 * Documents the exact preloaded `NanoKit` runtime API surface, 8 mobile-first app archetypes,
 * and 6 high-frequency WebView failure-mode gotchas.
 */
object MiniAppKnowledgeBase {
    val apiCards: List<KnowledgeEntry> = listOf(
        KnowledgeEntry(
            id = "api_canvas_loop",
            kind = EntryKind.API_CARD,
            title = "NanoKit Canvas, Loop & Math",
            tags = setOf("canvas", "loop", "game", "draw", "pixel", "chart"),
            keywords = setOf(
                "canvas", "loop", "animation", "draw", "render", "rect", "circle",
                "line", "text", "pointer", "collide", "circlehit", "clamp", "math",
            ),
            body = "const g=NanoKit.canvas(elOrId,w,h)->{el,canvas,ctx,w,h,dpr,color(n,fb),clear(col?)," +
                "rect(x,y,rw,rh,col,r?),circle(cx,cy,r,col),line(x1,y1,x2,y2,col,lw?),text(s,x,y,opts?),pointer(cb)}. " +
                "lp=NanoKit.loop(dt=>...) auto-starts->{start(),stop(),pause(),resume(),running()}. " +
                "Math: collide(a,b),circleHit(a,b),clamp(v,mn,mx),lerp,rand,randInt,dist.",
        ),
        KnowledgeEntry(
            id = "api_controls_swipe",
            kind = EntryKind.API_CARD,
            title = "NanoKit Controls, Swipe & SFX",
            tags = setOf("game", "controls", "touch", "swipe", "audio", "sfx"),
            keywords = setOf(
                "controls", "dpad", "platformer", "lr", "arcade", "swipe",
                "touch", "sfx", "sound", "audio", "beep", "button",
            ),
            body = "Leave <div id=\"pad\"></div> EMPTY (no manual child buttons). Call pad=NanoKit.controls('pad','platformer'|'dpad'|'lr'|'arcade',onPressFn?) " +
                "(optional 3rd arg is a fn(id), NEVER a key-map object); read pad.left, pad.right, pad.jump (or pad.pressed(k)) directly in update() " +
                "(binds touch buttons AND Arrow/WASD/Space keys). NanoKit.swipe(el,dir=>...), NanoKit.sfx: beep/jump/coin/hit/win/click. " +
                "CSS: .nk-app .nk-card .nk-row .nk-hud .nk-btn .nk-btn-ghost .nk-pill .nk-msg .nk-controls.",
        ),
        KnowledgeEntry(
            id = "api_chart_fmt",
            kind = EntryKind.API_CARD,
            title = "NanoKit Chart, evalMath, Format & Store",
            tags = setOf("chart", "calculator", "finance", "timer", "tracker", "quiz", "store"),
            keywords = setOf(
                "chart", "bar", "line", "pie", "donut", "format", "fmt",
                "money", "num", "pct", "time", "store", "save", "progress",
                "evalmath", "scientific", "expression",
            ),
            body = "NanoKit.chart(cv,{type:'bar'|'line'|'pie'|'donut',labels,values,colors?,title?,format?}). " +
                "NanoKit.evalMath(expr,vars?,opts?) evaluates math safely offline (+-*/^(),sin/cos/tan/log/ln/sqrt/abs/pow,pi,e,{x},{deg:true}). " +
                "NanoKit.fmt: money(n,sym?),num(n,dec?),pct(n,dec?),time(sec). " +
                "NanoKit.store: get(k,fb?),set(k,v) (no JSON.stringify),remove(k). " +
                "CSS: .nk-app .nk-card .nk-row .nk-hud .nk-btn .nk-btn-ghost .nk-pill .nk-bar .nk-bar-fill .nk-msg .nk-controls.",
        ),
    )

    val archetypes: List<KnowledgeEntry> = listOf(
        KnowledgeEntry(
            id = "arch_platformer",
            kind = EntryKind.ARCHETYPE,
            title = "2D Platformer Blueprint",
            tags = setOf("game", "canvas", "controls", "sfx", "platformer"),
            keywords = setOf(
                "platformer", "jump", "gravity", "coin", "enemy", "mario",
                "level", "run", "side", "scroller", "physics",
            ),
            body = "Layout: .nk-app > .nk-hud (score, lives, <button id=\"restartBtn\" class=\"nk-btn\">Restart</button>) + .nk-msg + <canvas id=\"c\"> + <div id=\"pad\"></div> (empty). " +
                "Setup: g=NanoKit.canvas('c',360,240), pad=NanoKit.controls('pad','platformer'), lp=NanoKit.loop(dt=>{...}). " +
                "Read pad.left, pad.right, pad.jump directly in update(). Include ground + 4+ stepped platforms, collectible coins[] (score+NanoKit.sfx.coin()), " +
                "a patrolling enemy (vx!=0, NanoKit.sfx.hit()), and a goal flag (NanoKit.sfx.win()). Restart resets state + calls lp.start().",
        ),
        KnowledgeEntry(
            id = "arch_grid_arcade",
            kind = EntryKind.ARCHETYPE,
            title = "Grid Arcade Blueprint",
            tags = setOf("game", "canvas", "controls", "swipe", "store", "grid"),
            keywords = setOf(
                "snake", "grid", "dpad", "high score", "highscore", "2048",
                "tetris", "minesweeper", "memory", "board", "tile",
            ),
            body = "Layout: .nk-app > .nk-hud (score, best via NanoKit.store.get/set, Restart) + .nk-msg + <canvas id=\"c\"> + <div id=\"pad\">. " +
                "Setup: g=NanoKit.canvas('c',320,320) (NEVER overwrite canvas.width/height after), pad=NanoKit.controls('pad','dpad',onPress), NanoKit.swipe('c',dir=>...). " +
                "Start moving immediately on load (do NOT start paused). Accumulate dt in NanoKit.loop(dt=>{acc+=dt;if(acc>=0.15){acc-=0.15;step();}draw();}) with distinct hex colors. NanoKit.sfx.coin()/hit(). Restart calls reset()+lp.start().",
        ),
        KnowledgeEntry(
            id = "arch_paddle_reflex",
            kind = EntryKind.ARCHETYPE,
            title = "Paddle & Reflex Arcade Blueprint",
            tags = setOf("game", "canvas", "controls", "sfx", "reflex"),
            keywords = setOf(
                "breakout", "brick", "pong", "paddle", "flappy", "dodge",
                "shooter", "ball", "arkanoid", "space", "invader",
            ),
            body = "Layout: .nk-app > .nk-hud (score, lives, Restart) + .nk-msg + <canvas id=\"c\"> + <div id=\"pad\">. " +
                "Setup: g=NanoKit.canvas('c',360,280), pad=NanoKit.controls('pad','lr') plus g.pointer(p=>...) for direct drag/tap. " +
                "Include <div id=\"pad\"></div> in HTML if calling NanoKit.controls('pad',...), or omit controls and use g.pointer only. " +
                "Size bricks dynamically bw=(g.w-pad*(cols+1))/cols so rows never clip. In NanoKit.loop(dt=>...), update ball/obstacles with NanoKit.clamp & collide/circleHit, NanoKit.sfx.hit()/coin()/win(). " +
                "Restart resets entities+score & calls lp.start().",
        ),
        KnowledgeEntry(
            id = "arch_calculator_chart",
            kind = EntryKind.ARCHETYPE,
            title = "Calculator & Live Chart Blueprint",
            tags = setOf("calculator", "chart", "fmt", "ui"),
            keywords = setOf(
                "calculator", "loan", "mortgage", "compound", "interest", "tip",
                "converter", "slider", "chart", "bar", "growth", "finance",
                "emi", "payment", "budget", "tax", "scientific", "expression",
                "table", "plot", "points", "keypad", "sin", "cos", "function",
            ),
            body = "Finance/slided UI: .nk-app>.nk-card range inputs + .nk-pill KPIs + NanoKit.chart('chart',...). " +
                "Scientific keypad & point-table plot: 4-col CSS grid, expr buffer (never overwrite after operator), " +
                "match data-val identically in HTML & JS (e.g. 'clear'/'C'), compute via NanoKit.evalMath(expr,{x}) " +
                "(NEVER eval()/Function()), build (x,f(x)) <table> rows cleanly, and guard NaN/0 divisors on load.",
        ),
        KnowledgeEntry(
            id = "arch_timer_tracker",
            kind = EntryKind.ARCHETYPE,
            title = "Timer & Habit/Task Tracker Blueprint",
            tags = setOf("timer", "tracker", "fmt", "store", "ui"),
            keywords = setOf(
                "pomodoro", "timer", "stopwatch", "countdown", "todo",
                "checklist", "task", "habit", "focus", "lap", "alarm",
            ),
            body = "Layout: .nk-app > .nk-card mode tabs (.nk-btn/.nk-btn-ghost), readout via NanoKit.fmt.time(sec), " +
                ".nk-bar>.nk-bar-fill progress width %, Start/Pause/Reset buttons, .nk-msg banner (never alert()). " +
                "Keep ONE handle const lp=NanoKit.loop(dt=>{acc+=dt;if(acc>=1){acc-=1;...}}) (accumulate dt>=1s for 1s ticks; call lp.pause()/lp.start(), NEVER NanoKit.loop.stop()), NanoKit.sfx.win()/click(), and NanoKit.store.get/set.",
        ),
        KnowledgeEntry(
            id = "arch_drawing_pixel",
            kind = EntryKind.ARCHETYPE,
            title = "Pixel & Drawing Pad Blueprint",
            tags = setOf("drawing", "pixel", "canvas", "palette", "ui"),
            keywords = setOf(
                "pixel", "draw", "paint", "sketch", "pad", "palette",
                "swatch", "swatches", "eraser", "undo", "art", "sprite",
            ),
            body = "Layout: .nk-app > .nk-row palette swatches (.nk-btn active state) + Eraser/Grid/Undo/Clear buttons + " +
                "<canvas id=\"c\"> (never display:none on canvas/container). Setup g=NanoKit.canvas('c',320,320); Clear resets immediately with an inline .nk-msg notice (NEVER call alert/confirm/prompt). " +
                "Keep grid[] array, undoStack[], showGrid flag, and draw(). " +
                "Map g.pointer(p=>{if(p.down)paint(p.x,p.y);}) to grid cells (Math.floor(p.x/cell), Math.floor(p.y/cell)). Toggle grid lines inside draw() " +
                "via g.line(...) instead of hiding the grid container; call draw() on load.",
        ),
        KnowledgeEntry(
            id = "arch_audio_music",
            kind = EntryKind.ARCHETYPE,
            title = "Audio & Step Sequencer Blueprint",
            tags = setOf("audio", "music", "sfx", "controls", "ui"),
            keywords = setOf(
                "drum", "synth", "piano", "music", "sequencer", "metronome",
                "beat", "audio", "bpm", "chord", "step",
            ),
            body = "Layout: .nk-app > .nk-card BPM slider + Play/Stop .nk-btn + step/pad grid (.nk-btn buttons with active highlight) " +
                "+ optional <canvas id=\"c\"> visualizer. Trigger audio cleanly on user gesture using NanoKit.sfx.beep(freq,dur,type,vol) " +
                "or click()/hit(); step sequencer via NanoKit.loop(dt=>...) with start()/stop(), saving pattern via NanoKit.store.get/set.",
        ),
        KnowledgeEntry(
            id = "arch_quiz_puzzle",
            kind = EntryKind.ARCHETYPE,
            title = "Quiz & Logic Puzzle Blueprint",
            tags = setOf("quiz", "puzzle", "store", "sfx", "ui"),
            keywords = setOf(
                "quiz", "trivia", "flashcard", "wordle", "puzzle", "sudoku",
                "guess", "question", "score", "word", "card",
            ),
            body = "Layout: .nk-app > .nk-hud (question/round, score, Restart) + .nk-bar>.nk-bar-fill progress + " +
                ".nk-card prompt & option/tile .nk-btn grid + .nk-msg banner (never alert()). Advance state cleanly on click, " +
                "disable answered options, play NanoKit.sfx.coin()/hit()/win(), save best score via NanoKit.store.get/set, and render initial view on load.",
        ),
    )

    val gotchas: List<KnowledgeEntry> = listOf(
        KnowledgeEntry(
            id = "gotcha_iterative_edit",
            kind = EntryKind.GOTCHA,
            title = "Iterative Edit & Loop Restart Safety",
            tags = setOf("edit", "loop", "restart", "state"),
            keywords = setOf(
                "edit", "modify", "update", "add", "fix", "change",
                "restart", "loop", "requestanimationframe", "dead",
            ),
            body = "Preserve all working HTML IDs, features, and event bindings during edits. " +
                "Keep ONE authoritative physics/game state object (no duplicate velocity/score vars). " +
                "Restart MUST call reset() AND lp.start() (never leave broken stop flags). " +
                "Match existing HTML element IDs (e.g. pass 'gameCanvas' if HTML uses id=\"gameCanvas\", never copy placeholder 'c' or missing 'pad').",
        ),
        KnowledgeEntry(
            id = "gotcha_dom_ids",
            kind = EntryKind.GOTCHA,
            title = "Exact DOM ID Matching",
            tags = setOf("dom", "id", "validation"),
            keywords = setOf(
                "missing dom id", "getelementbyid", "queryselector", "null",
                "declared html ids", "element",
            ),
            body = "Every document.getElementById('x') or querySelector('#x') in <script> MUST match an exact id=\"x\" " +
                "attribute in HTML (or element created dynamically with .id='x'). Never leave orphan ID lookups.",
        ),
        KnowledgeEntry(
            id = "gotcha_canvas_render",
            kind = EntryKind.GOTCHA,
            title = "Canvas Colors & Initial Draw",
            tags = setOf("canvas", "css", "render", "blank"),
            keywords = setOf(
                "canvas 2d", "fillstyle", "strokestyle", "var(", "blank",
                "single solid color", "monochrome", "clearrect",
            ),
            body = "NEVER pass 'var(--...)' directly to raw ctx.fillStyle or ctx.strokeStyle (Canvas ignores CSS vars). " +
                "Use NanoKit.canvas (g.color(name,fb)/rect/clear) or hex literals (#1e293b). Draw >=2 distinct colors on load.",
        ),
        KnowledgeEntry(
            id = "gotcha_alert_storage",
            kind = EntryKind.GOTCHA,
            title = "No eval, Blocking Dialogs, or Raw localStorage",
            tags = setOf("alert", "storage", "security", "webview", "eval"),
            keywords = setOf(
                "alert", "confirm", "prompt", "localstorage", "securityerror",
                "storage", "dialog", "eval", "evalerror", "unsafe-eval", "function",
            ),
            body = "NEVER call eval()/new Function() (throws EvalError under sandbox CSP) — use NanoKit.evalMath(expr,vars?). " +
                "NEVER call alert(), confirm(), or prompt() — show messages in .nk-msg. " +
                "Always use NanoKit.store.get/set/remove instead of raw localStorage.",
        ),
        KnowledgeEntry(
            id = "gotcha_nanokit_api",
            kind = EntryKind.GOTCHA,
            title = "Strict NanoKit API Surface",
            tags = setOf("nanokit", "api", "runtime"),
            keywords = setOf(
                "nanokit", "undefined", "is not a function", "typeerror", "helper",
            ),
            body = "Use ONLY exact NanoKit methods: canvas, loop, controls, swipe, sfx (beep,jump,coin,hit,win,click), " +
                "chart, evalMath, collide, circleHit, clamp, lerp, rand, randInt, dist, fmt (money,num,pct,time), store (get,set,remove). " +
                "Do not invent helpers. Always call full NanoKit.sfx.* (never unprefixed or g.sfx.*). Store loop handle const lp=NanoKit.loop(...); call lp.stop()/lp.start() (never NanoKit.loop.stop()).",
        ),
        KnowledgeEntry(
            id = "gotcha_reactivity_layout",
            kind = EntryKind.GOTCHA,
            title = "Visible Reactivity & Mobile Viewport Fit",
            tags = setOf("layout", "overflow", "mobile", "reactivity"),
            keywords = setOf(
                "overflow", "horizontal", "width", "no visible dom", "reactivity",
                "exercising controls", "touchmove", "pointer", "display:none",
            ),
            body = "Ensure every input/button visibly updates DOM text or canvas pixels on load and interaction (no dead handlers). " +
                "Use 100% fluid mobile widths (max-width:100%, no fixed >340px widths causing horizontal overflow) and pointer/NanoKit.controls.",
        ),
    )

    val entries: List<KnowledgeEntry> = apiCards + archetypes + gotchas

    private val entriesById: Map<String, KnowledgeEntry> = entries.associateBy { it.id }

    fun findById(id: String): KnowledgeEntry? = entriesById[id]
}
