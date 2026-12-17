package com.kalidesk.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kalidesk.app.AppViewModel
import com.kalidesk.app.core.Diag
import kotlinx.coroutines.delay

/** Turns decoded keystrokes into pty bytes, applying one-shot Ctrl/Alt. */
class InputEncoder(private val sink: (ByteArray) -> Unit) {
    val ctrl = mutableStateOf(false)
    val alt = mutableStateOf(false)

    @Synchronized
    fun send(text: String) {
        if (text.isEmpty()) return
        val out = StringBuilder()
        if (alt.value) out.append('\u001b')
        if (ctrl.value) {
            for (ch in text) {
                val lc = ch.lowercaseChar()
                out.append(
                    when {
                        lc in 'a'..'z' -> (lc.code - 'a'.code + 1).toChar()
                        ch == ' ' || ch == '@' -> '\u0000'
                        ch == '[' -> '\u001b'
                        ch == '\\' -> '\u001c'
                        ch == ']' -> '\u001d'
                        ch == '^' -> '\u001e'
                        ch == '_' -> '\u001f'
                        else -> ch
                    }
                )
            }
            ctrl.value = false
        } else {
            out.append(text)
        }
        if (alt.value) alt.value = false
        sink(out.toString().toByteArray(Charsets.UTF_8))
    }
}

/** Methods exposed to xterm.js as `window.kali`. Called on WebView's bridge thread. */
class TermBridge(
    private val main: Handler,
    private val onInput: (String) -> Unit,
    private val onResize: (Int, Int) -> Unit,
    private val onReady: () -> Unit,
    private val onFatal: (String) -> Unit,
) {
    @JavascriptInterface
    fun send(b64: String) {
        val text = try {
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            Diag.log("ERR", "bridge send decode: ${e.message}")
            return
        }
        main.post { onInput(text) }
    }

    @JavascriptInterface
    fun resize(cols: Int, rows: Int) {
        main.post { onResize(cols, rows) }
    }

    @JavascriptInterface
    fun ready() {
        main.post { onReady() }
    }

    @JavascriptInterface
    fun log(level: String, msg: String) {
        Diag.log("JS/$level", msg)
    }

    @JavascriptInterface
    fun fatal(msg: String) {
        Diag.log("JS/E", "fatal: $msg")
        main.post { onFatal(msg) }
    }
}

/** Holds the WebView without triggering snapshot recomposition. */
class WebHolder {
    var webView: WebView? = null
}

private fun preview(text: String): String {
    val sb = StringBuilder()
    for (ch in text.take(32)) {
        if (ch.code < 32 || ch.code == 127) sb.append("\\x%02x".format(ch.code)) else sb.append(ch)
    }
    return sb.toString()
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TerminalScreen(vm: AppViewModel, s: S, onExit: () -> Unit) {
    val main = remember { Handler(Looper.getMainLooper()) }
    val encoder = remember { InputEncoder { bytes -> vm.write(bytes) } }
    val webHolder = remember { WebHolder() }
    val cols = remember { mutableStateOf(80) }
    val rows = remember { mutableStateOf(24) }
    val sendCount = remember { intArrayOf(0) }

    var ready by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var hadSession by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf<String?>(null) }
    var fatalJs by remember { mutableStateOf<String?>(null) }
    var timedOut by remember { mutableStateOf(false) }
    var pageGen by remember { mutableStateOf(0) }
    var restartTick by remember { mutableStateOf(0) }
    var logOpen by remember { mutableStateOf(false) }

    val inTerminal by vm.inTerminal.collectAsStateWithLifecycle()
    val lastError by vm.lastError.collectAsStateWithLifecycle()
    val lastExit by vm.lastExit.collectAsStateWithLifecycle()

    fun attachOutput() {
        val wv = webHolder.webView ?: return
        vm.onOutput = { bytes ->
            if (bytes.isNotEmpty()) {
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                wv.post { wv.evaluateJavascript("window.kaliWrite && window.kaliWrite('$b64')", null) }
            }
        }
    }

    val bridge = remember {
        TermBridge(
            main = main,
            onInput = { text ->
                sendCount[0]++
                if (sendCount[0] <= 3) Diag.log("BRIDGE", "send #${sendCount[0]}: ${preview(text)}")
                encoder.send(text)
            },
            onResize = { c, r ->
                if (c > 0 && r > 0) {
                    if (cols.value != c || rows.value != r) {
                        Diag.log("BRIDGE", "resize cols=$c rows=$r")
                    }
                    cols.value = c
                    rows.value = r
                    vm.resize(c, r)
                }
            },
            onReady = {
                Diag.log("BRIDGE", "ready() from JS")
                ready = true
                timedOut = false
                attachOutput()
            },
            onFatal = { msg ->
                Diag.log("ERR", "JS fatal: $msg")
                fatalJs = msg
            },
        )
    }

    fun leave() {
        leaving = true
        Diag.log("APP", "leave() requested by user")
        vm.onOutput = null
        vm.leaveTerminal()
        onExit()
    }

    fun retryPage() {
        Diag.log("APP", "retry: reloading WebView page")
        fatalJs = null
        startError = null
        ended = false
        hadSession = false
        started = false
        ready = false
        timedOut = false
        pageGen++
    }

    fun retrySession() {
        Diag.log("APP", "retry: starting a new session")
        startError = null
        ended = false
        hadSession = false
        started = false
        restartTick++
    }

    BackHandler { leave() }

    // If the WebView page never reports ready, surface the failure instead of
    // showing a black screen forever.
    LaunchedEffect(pageGen) {
        timedOut = false
        delay(7000)
        if (!ready && fatalJs == null) {
            timedOut = true
            Diag.log("ERR", "timeout: term.js did not call ready() within 7s")
            webHolder.webView?.evaluateJavascript(
                "(window.__kaliState ? window.__kaliState() : 'no-state-fn Terminal=' + typeof Terminal + ' FitAddon=' + typeof FitAddon + ' kali=' + typeof window.kali)",
                { r -> Diag.log("WEBVIEW", "timeout probe: $r") }
            )
        }
    }

    // Start (or attach to) the proot session once the terminal UI is up.
    LaunchedEffect(ready, restartTick) {
        if (ready && !started && fatalJs == null) {
            started = true
            if (webHolder.webView == null) {
                Diag.log("ERR", "webView reference is null; cannot start session")
            }
            attachOutput()
            Diag.log("APP", "starting session cols=${cols.value} rows=${rows.value}")
            if (vm.enterTerminal(cols.value, rows.value)) {
                hadSession = true
                ended = false
                startError = null
                Diag.log("APP", "session started ok")
            } else {
                startError = vm.lastError.value ?: "unknown start error"
                started = false
                Diag.log("ERR", "session start failed: $startError")
            }
        }
    }

    LaunchedEffect(inTerminal) {
        if (inTerminal) {
            hadSession = true
            ended = false
        } else if (started && hadSession && !leaving) {
            started = false
            ended = true
            Diag.log("ERR", "session ended: exit=${vm.lastExit.value} err=${vm.lastError.value}")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            vm.onOutput = null
            Diag.log("APP", "TerminalScreen disposed")
        }
    }

    val overlayMsg: String? = when {
        fatalJs != null -> s.jsFailed + "\n" + fatalJs
        timedOut && !ready -> s.jsTimeout
        startError != null -> s.startFailed + "\n" + startError
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .safeDrawingPadding()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Surface1)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { leave() }) {
                Text("‹ " + s.back, color = TextMain)
            }
            Text(
                text = s.terminalTitle,
                color = TextMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { logOpen = true }) {
                Text(s.logBtn, color = KaliBlue)
            }
            TextButton(onClick = { vm.write(byteArrayOf(0x0c)) }) {
                Text("^L", color = TextDim)
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (overlayMsg != null) {
                ErrorPanel(
                    msg = overlayMsg,
                    s = s,
                    onRetry = { retryPage() },
                    onLog = { logOpen = true }
                )
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { c ->
                        Diag.log("WEBVIEW", "creating WebView")
                        WebView.setWebContentsDebuggingEnabled(true)
                        WebView(c).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = true
                            settings.allowContentAccess = true
                            settings.builtInZoomControls = false
                            settings.displayZoomControls = false
                            settings.textZoom = 100
                            setBackgroundColor(AndroidColor.parseColor("#0B0F14"))
                            isFocusable = true
                            isFocusableInTouchMode = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean = true

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    Diag.log("WEBVIEW", "onPageStarted $url")
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    Diag.log("WEBVIEW", "onPageFinished $url")
                                    view?.evaluateJavascript(
                                        "(window.__kaliState ? window.__kaliState() : 'probe Terminal=' + typeof Terminal + ' FitAddon=' + typeof FitAddon + ' kaliWrite=' + typeof window.kaliWrite + ' kali=' + typeof window.kali)",
                                        { r -> Diag.log("WEBVIEW", "onPageFinished probe: $r") }
                                    )
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    Diag.log(
                                        "ERR",
                                        "WebView error ${request?.url}: ${error?.errorCode} ${error?.description}"
                                    )
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    val crash = detail?.didCrash() ?: false
                                    Diag.log("ERR", "WebView render process gone (didCrash=$crash)")
                                    if (webHolder.webView === view) webHolder.webView = null
                                    fatalJs = "WebView renderer stopped (didCrash=$crash)"
                                    return true
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                    if (consoleMessage != null) {
                                        Diag.log(
                                            "CONSOLE",
                                            "${consoleMessage.messageLevel()} ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                                        )
                                    }
                                    return true
                                }
                            }
                            setOnTouchListener { v, ev ->
                                val a = ev.actionMasked
                                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_UP) {
                                    v.requestFocus()
                                    val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                                        as? InputMethodManager
                                    imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                                    evaluateJavascript(
                                        "window.kaliFocus ? window.kaliFocus() : 'no-focus-fn'"
                                    ) { r ->
                                        if (a == MotionEvent.ACTION_UP) Diag.log("TOUCH", "focus -> $r")
                                    }
                                }
                                false
                            }
                            addJavascriptInterface(bridge, "kali")
                            webHolder.webView = this
                            Diag.log("WEBVIEW", "loadUrl file:///android_asset/terminal/index.html")
                            loadUrl("file:///android_asset/terminal/index.html")
                        }
                    },
                    onRelease = { wv ->
                        Diag.log("WEBVIEW", "releasing WebView")
                        if (webHolder.webView === wv) {
                            webHolder.webView = null
                            vm.onOutput = null
                        }
                        wv.stopLoading()
                        wv.destroy()
                    }
                )
            }
        }

        if (ended) {
            EndedBanner(
                s = s,
                exit = lastExit,
                err = lastError,
                onRetry = { retrySession() },
                onLog = { logOpen = true }
            )
        }

        ExtraKeysBar(
            ctrl = encoder.ctrl.value,
            alt = encoder.alt.value,
            onCtrl = { encoder.ctrl.value = !encoder.ctrl.value },
            onAlt = { encoder.alt.value = !encoder.alt.value },
            onKey = { seq -> vm.write(seq.toByteArray(Charsets.UTF_8)) },
        )
    }

    if (logOpen) {
        LogOverlay(s = s, onClose = { logOpen = false })
    }
}

@Composable
private fun ErrorPanel(msg: String, s: S, onRetry: () -> Unit, onLog: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = msg,
            color = Color(0xFFFF6B6B),
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onRetry) { Text(s.retry) }
            TextButton(onClick = onLog) { Text(s.viewLog, color = KaliBlue) }
        }
    }
}

@Composable
private fun EndedBanner(s: S, exit: Int?, err: String?, onRetry: () -> Unit, onLog: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface1)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = s.sessionEnded,
                    color = TextMain,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                val detail = when {
                    !err.isNullOrBlank() -> err
                    exit != null -> s.exitInfo.replace("%s", exit.toString())
                    else -> s.exitInfo.replace("%s", "?")
                }
                Text(text = detail, color = TextDim, fontSize = 12.sp)
            }
            TextButton(onClick = onLog) { Text(s.viewLog, color = KaliBlue) }
            Button(onClick = onRetry) { Text(s.retry) }
        }
    }
}

@Composable
private fun ExtraKeysBar(
    ctrl: Boolean,
    alt: Boolean,
    onCtrl: () -> Unit,
    onAlt: () -> Unit,
    onKey: (String) -> Unit,
) {
    val keys = listOf(
        "ESC" to "\u001b",
        "TAB" to "\t",
        "↑" to "\u001b[A",
        "↓" to "\u001b[B",
        "←" to "\u001b[D",
        "→" to "\u001b[C",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface1)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        KeyChip("CTRL", active = ctrl, onClick = onCtrl)
        KeyChip("ALT", active = alt, onClick = onAlt)
        keys.forEach { (label, seq) ->
            KeyChip(label, active = false, onClick = { onKey(seq) })
        }
    }
}

@Composable
private fun KeyChip(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) KaliBlue else Surface2)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = TextMain, fontSize = 14.sp)
    }
}
