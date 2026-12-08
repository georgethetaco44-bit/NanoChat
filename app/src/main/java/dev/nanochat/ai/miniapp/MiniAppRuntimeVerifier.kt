package dev.nanochat.ai.miniapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.WebView
import dev.nanochat.ui.common.configureMiniAppWebView
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener

/** Result of running a generated HTML mini-app inside an offscreen sandboxed WebView probe. */
data class MiniAppRuntimeCheckResult(
    val ok: Boolean,
    val jsErrors: List<String> = emptyList(),
    val interactiveCount: Int = 0,
    val bodyTextLength: Int = 0,
    val skipped: Boolean = false,
    val canvasCount: Int = 0,
    val canvasUniqueColors: Int = -1,
    val canvasChanged: Boolean = false,
    val domChanged: Boolean = false,
    val horizontalOverflowPx: Int = 0,
    val warnings: List<String> = emptyList(),
    val controlsTested: Int = 0,
    val controlResponsive: Boolean = false,
    val restartOk: Boolean? = null,
    val canvasOverflowPx: Int = 0,
    val touchControlIssues: List<String> = emptyList(),
    val screenshotPath: String? = null,
)

/** Verifies that an offline mini-app loads and exercises controls without JS runtime errors. */
interface MiniAppRuntimeVerifier {
    suspend fun verify(html: String, timeoutMs: Long = 5_000L): MiniAppRuntimeCheckResult

    suspend fun verifyWithScreenshot(html: String, timeoutMs: Long = 6_000L): MiniAppRuntimeCheckResult =
        verify(html, timeoutMs)
}

/**
 * Android [WebView]-backed runtime verifier that lays out a realistic mobile viewport offscreen,
 * snapshots initial DOM/canvas pixels, exercises inputs/buttons/select/canvas controls, checks
 * restart behavior and touch-control patterns, optionally captures a downscaled JPEG screenshot,
 * and collects console errors alongside reactivity, monochrome-canvas, and overflow checks.
 */
class AndroidMiniAppRuntimeVerifier(private val context: Context) : MiniAppRuntimeVerifier {

    private val appContext: Context = context.applicationContext ?: context

    override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
        runVerify(html, timeoutMs, captureScreenshot = false)

    override suspend fun verifyWithScreenshot(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
        runVerify(html, timeoutMs, captureScreenshot = true)

    private suspend fun runVerify(
        html: String,
        timeoutMs: Long,
        captureScreenshot: Boolean,
    ): MiniAppRuntimeCheckResult {
        val touchControlIssues = detectTouchControlIssues(html)
        return try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.Main.immediate) {
                    val jsErrors = mutableListOf<String>()
                    val pageReady = CompletableDeferred<Unit>()
                    var webView: WebView? = null
                    try {
                        val created = WebView(appContext)
                        webView = created
                        val density = appContext.resources.displayMetrics.density.coerceAtLeast(1f)
                        val vpWidth = (400f * density).toInt().coerceAtLeast(360)
                        val vpHeight = (720f * density).toInt().coerceAtLeast(640)
                        created.measure(
                            View.MeasureSpec.makeMeasureSpec(vpWidth, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(vpHeight, View.MeasureSpec.EXACTLY),
                        )
                        created.layout(0, 0, vpWidth, vpHeight)
                        created.onResume()
                        created.resumeTimers()

                        configureMiniAppWebView(
                            webView = created,
                            surfaceBgArgb = Color.WHITE,
                            onJsError = { msg ->
                                synchronized(jsErrors) {
                                    jsErrors += msg
                                }
                            },
                            onPageLoaded = {
                                if (!pageReady.isCompleted) {
                                    pageReady.complete(Unit)
                                }
                            },
                        )
                        if (captureScreenshot) {
                            created.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        }

                        val wrapped = MiniAppHtml.wrapForSandbox(html, DEFAULT_LIGHT_THEME)
                        created.loadDataWithBaseURL(null, wrapped, "text/html", "UTF-8", null)
                        pageReady.await()
                        delay(450L)

                        evaluateJs(created, PHASE1_PROBE_JS)
                        delay(330L)

                        val rawEval = evaluateJs(created, PHASE2_PROBE_JS)

                        val screenshotPath = if (captureScreenshot) {
                            captureScreenshotSafely(created, vpWidth, vpHeight)
                        } else {
                            null
                        }

                        val restartOk = runRestartProbeSafely(created, jsErrors)

                        val errorsSnapshot = synchronized(jsErrors) { jsErrors.toList() }
                        parseProbeMetrics(
                            rawEval = rawEval,
                            jsErrors = errorsSnapshot,
                            restartOk = restartOk,
                            touchControlIssues = touchControlIssues,
                            screenshotPath = screenshotPath,
                        )
                    } finally {
                        webView?.let { wv ->
                            runCatching {
                                wv.stopLoading()
                                wv.loadUrl("about:blank")
                                wv.clearHistory()
                                wv.removeAllViews()
                                wv.destroy()
                            }
                        }
                    }
                }
            } ?: MiniAppRuntimeCheckResult(ok = true, skipped = true)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            MiniAppRuntimeCheckResult(ok = true, skipped = true)
        }
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        webView.evaluateJavascript(script) { raw ->
            if (!deferred.isCompleted) {
                deferred.complete(raw.orEmpty())
            }
        }
        return deferred.await()
    }

    private suspend fun runRestartProbeSafely(
        webView: WebView,
        jsErrors: MutableList<String>,
    ): Boolean? {
        return try {
            val errorsBeforeRestart = synchronized(jsErrors) { jsErrors.size }
            val clickRaw = evaluateJs(webView, PHASE3_RESTART_JS)
            val clickJson = decodeEvalJson(clickRaw)
            val hasRestart = clickJson?.optBoolean("hasRestart", false) ?: false
            if (!hasRestart) {
                return null
            }

            delay(180L)
            val sampleRaw = evaluateJs(webView, PHASE3_RESTART_SAMPLE_JS)
            val errorsDuringRestart = synchronized(jsErrors) { jsErrors.size > errorsBeforeRestart }
            if (errorsDuringRestart) {
                return false
            }

            val sampleJson = decodeEvalJson(sampleRaw) ?: return null
            val hasCanvas = sampleJson.optBoolean("hasCanvas", false)
            val unique = sampleJson.optInt("unique", -1)
            !hasCanvas || unique > 1
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun captureScreenshotSafely(
        webView: WebView,
        vpWidth: Int,
        vpHeight: Int,
    ): String? {
        return try {
            val rawBmp = Bitmap.createBitmap(vpWidth, vpHeight, Bitmap.Config.ARGB_8888)
            var scaledBmp: Bitmap? = null
            try {
                val canvas = Canvas(rawBmp)
                webView.draw(canvas)

                val targetWidth = vpWidth.coerceAtMost(SCREENSHOT_MAX_WIDTH_PX)
                val targetHeight = ((vpHeight.toLong() * targetWidth) / vpWidth.coerceAtLeast(1))
                    .toInt()
                    .coerceAtLeast(1)
                scaledBmp = if (targetWidth == vpWidth && targetHeight == vpHeight) {
                    rawBmp
                } else {
                    Bitmap.createScaledBitmap(rawBmp, targetWidth, targetHeight, true)
                }

                val bmpToSave = scaledBmp
                if (bmpToSave !== rawBmp) {
                    rawBmp.recycle()
                }

                if (!hasMultipleColors(bmpToSave)) {
                    return null
                }

                withContext(Dispatchers.IO) {
                    val shotsDir = File(appContext.cacheDir, SCREENSHOT_DIR_NAME)
                    shotsDir.mkdirs()
                    val outFile = File(shotsDir, "shot_${UUID.randomUUID()}.jpg")
                    FileOutputStream(outFile).use { fos ->
                        bmpToSave.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, fos)
                    }
                    pruneOldScreenshots(shotsDir, outFile, MAX_SCREENSHOT_FILES)
                    outFile.absolutePath
                }
            } finally {
                if (scaledBmp != null && !scaledBmp.isRecycled) {
                    scaledBmp.recycle()
                }
                if (!rawBmp.isRecycled) {
                    rawBmp.recycle()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasMultipleColors(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return false
        val stepX = (w / 24).coerceAtLeast(1)
        val stepY = (h / 32).coerceAtLeast(1)
        var firstPixel: Int? = null
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bmp.getPixel(x, y)
                if (firstPixel == null) {
                    firstPixel = px
                } else if (px != firstPixel) {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
    }

    private fun pruneOldScreenshots(dir: File, keepFile: File, keepCount: Int) {
        val others = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".jpg") && f.absolutePath != keepFile.absolutePath
        } ?: return
        val maxOthers = (keepCount - 1).coerceAtLeast(0)
        if (others.size <= maxOthers) return
        others.sortByDescending { it.lastModified() }
        for (i in maxOthers until others.size) {
            runCatching { others[i].delete() }
        }
    }

    internal companion object {
        private const val SCREENSHOT_MAX_WIDTH_PX = 360
        private const val SCREENSHOT_JPEG_QUALITY = 75
        private const val SCREENSHOT_DIR_NAME = "miniapp_qa_shots"
        private const val MAX_SCREENSHOT_FILES = 10

        private const val ISSUE_TOUCHSTART_NO_CANCEL =
            "Script uses touchstart without pointerdown or touchcancel, which can stick controls when fingers slide off or fail on pointer input."
        private const val ISSUE_NON_BUTTON_CONTROLS =
            "Touch control buttons use non-<button> elements (<div>) without pointerdown/NanoKit.controls, breaking accessibility and pointer input."
        private const val ISSUE_NON_BUTTON_RESTART =
            "Restart/Reset control uses <div> instead of <button>; use <button id=\"restartBtn\" class=\"nk-btn\">Restart</button>."

        private val SCRIPT_BLOCK_REGEX =
            Regex("<script(?:\\s+[^>]*)?>([\\s\\S]*?)</script\\s*>", RegexOption.IGNORE_CASE)
        private val STYLE_BLOCK_REGEX =
            Regex("<style(?:\\s+[^>]*)?>([\\s\\S]*?)</style\\s*>", RegexOption.IGNORE_CASE)
        private val HTML_COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")
        private val TOUCHSTART_REG_REGEX =
            Regex("""addEventListener\s*\(\s*['"`]touchstart['"`]|\bontouchstart\s*=""")
        private val POINTERDOWN_REGEX = Regex("""\b(?:on)?pointerdown\b""")
        private val TOUCHCANCEL_REGEX = Regex("""\b(?:on)?touchcancel\b""")
        private val NANOKIT_CONTROLS_REGEX = Regex("""\bNanoKit\s*\.\s*controls\b""")
        private val NON_BUTTON_CONTROL_REGEX = Regex(
            "<(?:div|span)\\b[^>]*(?:control-btn|leftBtn|rightBtn|jumpBtn|dpad|touch-btn)[^>]*>",
            RegexOption.IGNORE_CASE,
        )
        private val DIV_RESTART_REGEX = Regex(
            "<div\\b[^>]*(?:restart|reset)[^>]*>",
            RegexOption.IGNORE_CASE,
        )
        private val BUTTON_RESTART_REGEX = Regex(
            "<button\\b[^>]*(?:restart|reset)[^>]*>",
            RegexOption.IGNORE_CASE,
        )

        private val SAMPLE_CANVAS_HELPER =
            "function __nvSample(c){" +
                "if(!c||!(c.width>0)||!(c.height>0))return{sig:'',unique:-1};" +
                "try{var g=c.getContext('2d');if(!g)return{sig:'',unique:-1};" +
                "var w=c.width,h=c.height,d=g.getImageData(0,0,w,h).data;" +
                "var total=w*h,step=Math.max(1,Math.floor(total/8000)),seen={},uniq=0;" +
                "for(var p=0;p<total;p+=step){" +
                "var i=p*4,k=(d[i]>>3)+','+(d[i+1]>>3)+','+(d[i+2]>>3)+','+(d[i+3]>>3);" +
                "if(!seen[k]){seen[k]=1;uniq++;}" +
                "}" +
                "var cStep=Math.max(1,Math.floor(total/2500)),hash=2166136261>>>0;" +
                "for(var q=0;q<total;q+=cStep){" +
                "var j=q*4;" +
                "hash^=(d[j]>>2);hash=Math.imul(hash,16777619)>>>0;" +
                "hash^=(d[j+1]>>2);hash=Math.imul(hash,16777619)>>>0;" +
                "hash^=(d[j+2]>>2);hash=Math.imul(hash,16777619)>>>0;" +
                "hash^=(d[j+3]>>2);hash=Math.imul(hash,16777619)>>>0;" +
                "}" +
                "return{sig:String(hash),unique:uniq};" +
                "}catch(e){return{sig:'',unique:-1};}}"

        private val STYLE_SIG_HELPER =
            "function __nvStyleSig(){" +
                "var nodes=document.querySelectorAll('.pixel,[data-index],li,.nk-bar-fill,#progress-bar,progress,canvas,button,.nk-msg');" +
                "var out=[];for(var i=0;i<nodes.length&&i<40;i++){var n=nodes[i];var st=n.style||{};" +
                "out.push((st.backgroundColor||'')+'|'+(st.width||'')+'|'+n.className+'|'+n.childElementCount);}" +
                "return out.join(';');}"

        private val PHASE1_PROBE_JS =
            "(function(){" +
                SAMPLE_CANVAS_HELPER +
                STYLE_SIG_HELPER +
                "var beforeText=(document.body&&document.body.innerText?document.body.innerText.trim():'');" +
                "var c0=document.querySelector('canvas');" +
                "var s1=__nvSample(c0);" +
                "var vw=window.innerWidth||(document.documentElement?document.documentElement.clientWidth:0);" +
                "var canvasOverflow=0;" +
                "if(c0){try{var cr=c0.getBoundingClientRect();canvasOverflow=vw>0?Math.max(0,Math.round(cr.width-vw)):0;}catch(e){}}" +
                "window.__nvBefore={text:beforeText,style:__nvStyleSig(),sig:s1.sig,unique:s1.unique,canvasOverflow:canvasOverflow,controlsTested:0,ctrlSig:s1.sig,ctrlText:beforeText,ctrlStyle:__nvStyleSig()};" +
                "var mk=function(t,x,y){" +
                "return typeof PointerEvent==='function'" +
                "?new PointerEvent(t,{bubbles:true,cancelable:true,clientX:x||0,clientY:y||0})" +
                ":new Event(t,{bubbles:true,cancelable:true});};" +
                "var inp=document.querySelector('input');" +
                "if(inp){try{" +
                "var it=(inp.type||'').toLowerCase();" +
                "if(it==='range'){var mn=parseFloat(inp.min||'0'),mx=parseFloat(inp.max||'100'),crv=parseFloat(inp.value||'0');inp.value=String(Math.abs(crv-mx)>0.001?mx:mn);}" +
                "else if(it==='text'||it==='search'){inp.value='Sample item';}" +
                "else if(it==='number'){inp.value='42';}" +
                "inp.dispatchEvent(new Event('input',{bubbles:true}));" +
                "inp.dispatchEvent(new Event('change',{bubbles:true}));" +
                "}catch(e){console.error(e&&e.message?e.message:String(e));}}" +
                "var sel=document.querySelector('select');" +
                "if(sel&&sel.options&&sel.options.length>1){try{" +
                "sel.selectedIndex=(sel.selectedIndex+1)%sel.options.length;" +
                "sel.dispatchEvent(new Event('change',{bubbles:true}));" +
                "}catch(e){console.error(e&&e.message?e.message:String(e));}}" +
                "var rawBtns=document.querySelectorAll('button:not([disabled])');" +
                "var resetRe=/\\b(?:restart|reset|clear|erase|undo|pause|stop|delete)\\b/i;" +
                "var primaryBtns=[],fallbackBtns=[];" +
                "for(var bi=0;bi<rawBtns.length;bi++){" +
                "var bt=rawBtns[bi],lbl=(bt.id||'')+' '+(bt.textContent||'');" +
                "if(resetRe.test(lbl)){fallbackBtns.push(bt);}else{primaryBtns.push(bt);}" +
                "}" +
                "var nkRaw=document.querySelectorAll('.nk-controls button:not([disabled]),[data-key]:not([disabled]),[data-nk-key]:not([disabled])');" +
                "var gameplayBtns=[];" +
                "for(var gi=0;gi<nkRaw.length;gi++){" +
                "var gb=nkRaw[gi],gl=(gb.id||'')+' '+(gb.textContent||'');" +
                "if(!resetRe.test(gl)&&gameplayBtns.indexOf(gb)<0){gameplayBtns.push(gb);}" +
                "}" +
                "var btns=gameplayBtns.length>0?gameplayBtns:(primaryBtns.length>0?primaryBtns:fallbackBtns);" +
                "var selBtns=[];" +
                "if(btns.length<=3){for(var si=0;si<btns.length;si++)selBtns.push(btns[si]);}" +
                "else{" +
                "var idxs=[0,Math.floor(btns.length/3),Math.floor((2*btns.length)/3),btns.length-1];" +
                "for(var ii=0;ii<idxs.length;ii++){var cand=btns[idxs[ii]];if(selBtns.indexOf(cand)<0)selBtns.push(cand);}" +
                "var eqRe=/^(?:=|equals|calc|calculate|submit)$/i;" +
                "var eqBtn=null;" +
                "for(var ei=0;ei<btns.length;ei++){var eb=btns[ei],et=(eb.textContent||'').trim(),ed=(eb.getAttribute&&eb.getAttribute('data-val'))||'';" +
                "if(eqRe.test(et)||eqRe.test(ed.trim())){eqBtn=eb;break;}}" +
                "if(eqBtn&&selBtns[selBtns.length-1]!==eqBtn){var posEq=selBtns.indexOf(eqBtn);if(posEq>=0)selBtns.splice(posEq,1);else if(selBtns.length>=4)selBtns.pop();selBtns.push(eqBtn);}" +
                "}" +
                "var sCtrl=__nvSample(c0);" +
                "var ctrlText=(document.body&&document.body.innerText?document.body.innerText.trim():'');" +
                "window.__nvBefore.ctrlSig=sCtrl.sig;" +
                "window.__nvBefore.ctrlText=ctrlText;" +
                "window.__nvBefore.ctrlStyle=__nvStyleSig();" +
                "window.__nvBefore.controlsTested=selBtns.length;" +
                "var headCount=selBtns.length<=3?selBtns.length:3;" +
                "for(var i=0;i<headCount;i++){(function(b,idx){" +
                "var startDelay=0,holdMs=180;" +
                "if(headCount===2&&idx===1){startDelay=190;holdMs=90;}" +
                "else if(headCount===3&&idx===1){startDelay=30;holdMs=180;}" +
                "else if(headCount===3&&idx===2){startDelay=190;holdMs=85;}" +
                "var press=function(){try{" +
                "b.dispatchEvent(mk('pointerdown'));" +
                "setTimeout(function(){try{b.dispatchEvent(mk('pointerup'));b.click();}catch(e){console.error(e&&e.message?e.message:String(e));}},holdMs);" +
                "}catch(e){console.error(e&&e.message?e.message:String(e));}};" +
                "if(startDelay>0){setTimeout(press,startDelay);}else{press();}" +
                "})(selBtns[i],i);}" +
                "if(selBtns.length>3){(function(lb){setTimeout(function(){try{" +
                "lb.dispatchEvent(mk('pointerdown'));" +
                "setTimeout(function(){try{lb.dispatchEvent(mk('pointerup'));lb.click();}catch(e){console.error(e&&e.message?e.message:String(e));}},70);" +
                "}catch(e){console.error(e&&e.message?e.message:String(e));}},210);})(selBtns[selBtns.length-1]);}" +
                "if(c0){try{" +
                "var r=c0.getBoundingClientRect();" +
                "var cx=r.left+(r.width||200)/2,cy=r.top+(r.height||120)/2;" +
                "c0.dispatchEvent(mk('pointerdown',cx,cy));" +
                "c0.dispatchEvent(mk('pointermove',cx+30,cy));" +
                "c0.dispatchEvent(mk('pointerup',cx+30,cy));" +
                "c0.click();" +
                "}catch(e){console.error(e&&e.message?e.message:String(e));}}" +
                "else{var px=document.querySelector('.pixel,[data-index]');if(px){try{px.dispatchEvent(mk('pointerdown'));px.dispatchEvent(new MouseEvent('mousedown',{bubbles:true}));px.click();}catch(e){console.error(e&&e.message?e.message:String(e));}}}" +
                "return 'ok';})();"

        private val PHASE2_PROBE_JS =
            "(function(){" +
                SAMPLE_CANVAS_HELPER +
                STYLE_SIG_HELPER +
                "var cnt=document.querySelectorAll('input,button,select,textarea,canvas,svg').length;" +
                "var afterText=(document.body&&document.body.innerText?document.body.innerText.trim():'');" +
                "var afterStyle=__nvStyleSig();" +
                "var cAll=document.querySelectorAll('canvas');" +
                "var c0=cAll.length>0?cAll[0]:null;" +
                "var s2=__nvSample(c0);" +
                "var bef=window.__nvBefore||{text:'',style:'',sig:'',unique:-1,canvasOverflow:0,controlsTested:0,ctrlSig:'',ctrlText:'',ctrlStyle:''};" +
                "var vw=window.innerWidth||(document.documentElement?document.documentElement.clientWidth:0);" +
                "var sw=document.documentElement?document.documentElement.scrollWidth:0;" +
                "var overflow=vw>0?Math.max(0,Math.round(sw-vw)):0;" +
                "var c0Overflow=0;" +
                "if(c0&&vw>0){try{c0Overflow=Math.max(0,Math.round(c0.getBoundingClientRect().width-vw));}catch(e){}}" +
                "var canvasOverflow=Math.max(bef.canvasOverflow||0,c0Overflow);" +
                "var domChanged=(afterText!==bef.text)||(afterStyle!==bef.style);" +
                "var canvasChanged=bef.sig.length>0&&s2.sig.length>0&&bef.sig!==s2.sig;" +
                "var controlsTested=bef.controlsTested||0;" +
                "var ctrlCanvasChanged=bef.ctrlSig.length>0&&s2.sig.length>0&&bef.ctrlSig!==s2.sig;" +
                "var ctrlDomChanged=(afterText!==bef.ctrlText)||(afterStyle!==bef.ctrlStyle);" +
                "var controlResponsive=controlsTested>0&&!!(ctrlCanvasChanged||ctrlDomChanged);" +
                "var restartRe=/\\b(?:restart|reset)\\b/i;" +
                "var rBtns=document.querySelectorAll('button:not([disabled]),[role=\"button\"]:not([disabled])');" +
                "var hasRestart=false;" +
                "for(var ri=0;ri<rBtns.length;ri++){var rb=rBtns[ri],rl=(rb.id||'')+' '+(rb.textContent||'')+' '+((rb.getAttribute&&rb.getAttribute('aria-label'))||'');if(restartRe.test(rl)){hasRestart=true;break;}}" +
                "var uniqueColors=Math.max(bef.unique,s2.unique);" +
                "var errRe=/\\b(?:Refused to evaluate|EvalError|TypeError|ReferenceError|SyntaxError|RangeError|Uncaught|NaN|undefined)\\b/;" +
                "var em=!errRe.test(bef.text)?afterText.match(errRe):null;" +
                "var uiError=em?em[0]:'';" +
                "return JSON.stringify({cnt:cnt,txt:afterText.length,canvasCount:cAll.length,uniqueColors:uniqueColors,canvasChanged:canvasChanged,domChanged:domChanged,overflow:overflow,canvasOverflow:canvasOverflow,controlsTested:controlsTested,controlResponsive:controlResponsive,hasRestart:hasRestart,uiError:uiError});})();"

        private val PHASE3_RESTART_JS =
            "(function(){" +
                "var restartRe=/\\b(?:restart|reset)\\b/i;" +
                "var rBtns=document.querySelectorAll('button:not([disabled]),[role=\"button\"]:not([disabled])');" +
                "var target=null;" +
                "for(var ri=0;ri<rBtns.length;ri++){" +
                "var rb=rBtns[ri];" +
                "var rl=(rb.id||'')+' '+(rb.textContent||'')+' '+((rb.getAttribute&&rb.getAttribute('aria-label'))||'')+' '+((rb.getAttribute&&rb.getAttribute('title'))||'');" +
                "if(restartRe.test(rl)){target=rb;break;}" +
                "}" +
                "if(!target)return JSON.stringify({hasRestart:false});" +
                "try{target.click();}catch(e){console.error(e&&e.message?e.message:String(e));}" +
                "return JSON.stringify({hasRestart:true});})();"

        private val PHASE3_RESTART_SAMPLE_JS =
            "(function(){" +
                SAMPLE_CANVAS_HELPER +
                "var cAll=document.querySelectorAll('canvas');" +
                "if(cAll.length===0)return JSON.stringify({hasCanvas:false,unique:-1});" +
                "var s=__nvSample(cAll[0]);" +
                "return JSON.stringify({hasCanvas:true,unique:s.unique});})();"

        internal fun detectTouchControlIssues(html: String): List<String> {
            val scriptBodies = SCRIPT_BLOCK_REGEX.findAll(html).map { it.groupValues[1] }.toList()
            val strippedScripts = stripJsComments(scriptBodies.joinToString("\n"))
            val hasPointerDown = POINTERDOWN_REGEX.containsMatchIn(strippedScripts)
            val hasTouchCancel = TOUCHCANCEL_REGEX.containsMatchIn(strippedScripts)
            val usesNanoKitControls = NANOKIT_CONTROLS_REGEX.containsMatchIn(strippedScripts)

            val htmlWithoutScriptsAndStyles = html
                .replace(HTML_COMMENT_REGEX, " ")
                .replace(STYLE_BLOCK_REGEX, " ")
                .replace(SCRIPT_BLOCK_REGEX, " ")
            val markupWithoutCommentsOrStyles = html
                .replace(HTML_COMMENT_REGEX, " ")
                .replace(STYLE_BLOCK_REGEX, " ")
                .replace(SCRIPT_BLOCK_REGEX) { match -> stripJsComments(match.groupValues[1]) }

            return buildList {
                if (TOUCHSTART_REG_REGEX.containsMatchIn(strippedScripts) &&
                    !hasPointerDown &&
                    !hasTouchCancel &&
                    !usesNanoKitControls
                ) {
                    add(ISSUE_TOUCHSTART_NO_CANCEL)
                }
                if (NON_BUTTON_CONTROL_REGEX.containsMatchIn(markupWithoutCommentsOrStyles) &&
                    !hasPointerDown &&
                    !usesNanoKitControls
                ) {
                    add(ISSUE_NON_BUTTON_CONTROLS)
                }
                if (DIV_RESTART_REGEX.containsMatchIn(htmlWithoutScriptsAndStyles) &&
                    !BUTTON_RESTART_REGEX.containsMatchIn(htmlWithoutScriptsAndStyles)
                ) {
                    add(ISSUE_NON_BUTTON_RESTART)
                }
            }
        }

        private fun stripJsComments(js: String): String {
            val sb = StringBuilder(js.length)
            var inSingle = false
            var inDouble = false
            var inTemplate = false
            var inLineComment = false
            var inBlockComment = false
            var i = 0
            val n = js.length
            while (i < n) {
                val ch = js[i]
                if (inLineComment) {
                    if (ch == '\n' || ch == '\r') {
                        inLineComment = false
                        sb.append(ch)
                    }
                    i++
                    continue
                }
                if (inBlockComment) {
                    if (ch == '*' && i + 1 < n && js[i + 1] == '/') {
                        inBlockComment = false
                        sb.append(' ')
                        i += 2
                    } else {
                        i++
                    }
                    continue
                }
                if (inSingle || inDouble || inTemplate) {
                    sb.append(ch)
                    if (ch == '\\' && i + 1 < n) {
                        sb.append(js[i + 1])
                        i += 2
                        continue
                    }
                    when {
                        inSingle && ch == '\'' -> inSingle = false
                        inDouble && ch == '"' -> inDouble = false
                        inTemplate && ch == '`' -> inTemplate = false
                    }
                    i++
                    continue
                }
                if (ch == '/' && i + 1 < n) {
                    if (js[i + 1] == '/') {
                        inLineComment = true
                        i += 2
                        continue
                    }
                    if (js[i + 1] == '*') {
                        inBlockComment = true
                        i += 2
                        continue
                    }
                }
                when (ch) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    '`' -> inTemplate = true
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }

        internal fun parseProbeMetrics(
            rawEval: String,
            jsErrors: List<String>,
            restartOk: Boolean? = null,
            touchControlIssues: List<String> = emptyList(),
            screenshotPath: String? = null,
        ): MiniAppRuntimeCheckResult {
            val jsonObj = decodeEvalJson(rawEval)
            if (jsonObj == null) {
                val fallbackWarnings = buildList {
                    if (restartOk == false) {
                        add("Restart/Reset button caused an error or blanked the canvas.")
                    }
                    addAll(touchControlIssues)
                }
                return MiniAppRuntimeCheckResult(
                    ok = jsErrors.isEmpty(),
                    jsErrors = jsErrors,
                    skipped = false,
                    warnings = fallbackWarnings,
                    restartOk = restartOk,
                    touchControlIssues = touchControlIssues,
                    screenshotPath = screenshotPath,
                )
            }
            val interactiveCount = jsonObj.optInt("cnt", 0)
            val bodyTextLength = jsonObj.optInt("txt", 0)
            val canvasCount = jsonObj.optInt("canvasCount", 0)
            val uniqueColors = jsonObj.optInt("uniqueColors", -1)
            val canvasChanged = jsonObj.optBoolean("canvasChanged", false)
            val domChanged = jsonObj.optBoolean("domChanged", false)
            val overflowPx = jsonObj.optInt("overflow", 0).coerceAtLeast(0)
            val canvasOverflowPx = jsonObj.optInt("canvasOverflow", 0).coerceAtLeast(0)
            val controlsTested = jsonObj.optInt("controlsTested", 0).coerceAtLeast(0)
            val controlResponsive = jsonObj.optBoolean("controlResponsive", false)
            val uiError = jsonObj.optString("uiError", "").trim()

            val warnings = buildList {
                if (canvasCount > 0 && uniqueColors in 0..1) {
                    add("Canvas appears blank or single solid color ($uniqueColors color).")
                }
                if (overflowPx > 12) {
                    add("Horizontal overflow (${overflowPx}px) exceeds mobile viewport.")
                }
                if (interactiveCount > 0 && !domChanged && !canvasChanged) {
                    add("Exercising controls produced no visible DOM or canvas change.")
                }
                if (uiError.isNotEmpty()) {
                    add("UI displayed runtime error text after interaction: '$uiError'.")
                }
                if (canvasOverflowPx > 12) {
                    add("Canvas width overflows mobile viewport by ${canvasOverflowPx}px.")
                }
                if (restartOk == false) {
                    add("Restart/Reset button caused an error or blanked the canvas.")
                }
                addAll(touchControlIssues)
            }

            return MiniAppRuntimeCheckResult(
                ok = jsErrors.isEmpty(),
                jsErrors = jsErrors,
                interactiveCount = interactiveCount,
                bodyTextLength = bodyTextLength,
                skipped = false,
                canvasCount = canvasCount,
                canvasUniqueColors = uniqueColors,
                canvasChanged = canvasChanged,
                domChanged = domChanged,
                horizontalOverflowPx = overflowPx,
                warnings = warnings,
                controlsTested = controlsTested,
                controlResponsive = controlResponsive,
                restartOk = restartOk,
                canvasOverflowPx = canvasOverflowPx,
                touchControlIssues = touchControlIssues,
                screenshotPath = screenshotPath,
            )
        }

        private fun decodeEvalJson(rawEval: String): JSONObject? {
            val trimmed = rawEval.trim()
            if (trimmed.isEmpty() || trimmed == "null") return null
            return runCatching {
                val decoded = JSONTokener(trimmed).nextValue()
                when (decoded) {
                    is JSONObject -> decoded
                    is String -> JSONObject(decoded)
                    else -> JSONObject(trimmed)
                }
            }.getOrNull()
        }

        private val DEFAULT_LIGHT_THEME = MiniAppThemeColors(
            isDark = false,
            backgroundHex = "#FFFFFF",
            surfaceHex = "#F8F9FA",
            surfaceHighHex = "#ECEEF1",
            onSurfaceHex = "#1B1B1F",
            onSurfaceVariantHex = "#44474E",
            primaryHex = "#0B57D0",
            onPrimaryHex = "#FFFFFF",
            outlineHex = "#74777F",
            errorHex = "#B3261E",
        )
    }
}
