package com.kalidesk.app.ui

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kalidesk.app.AppViewModel
import com.kalidesk.app.core.NativeCore

/** Turns decoded keystrokes into pty bytes, applying one-shot Ctrl/Alt. */
class InputEncoder(private val sink: (ByteArray) -> Unit) {
    val ctrl = mutableStateOf(false)
    val alt = mutableStateOf(false)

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
    private val onInput: (String) -> Unit,
    private val onResize: (Int, Int) -> Unit,
    private val onReady: () -> Unit,
) {
    @JavascriptInterface
    fun send(b64: String) {
        val text = try {
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        onInput(text)
    }

    @JavascriptInterface
    fun resize(cols: Int, rows: Int) {
        onResize(cols, rows)
    }

    @JavascriptInterface
    fun ready() {
        onReady()
    }
}

/** Holds the WebView without triggering snapshot recomposition. */
class WebHolder {
    var webView: WebView? = null
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TerminalScreen(vm: AppViewModel, s: S, onExit: () -> Unit) {
    val main = remember { Handler(Looper.getMainLooper()) }
    val encoder = remember { InputEncoder { bytes -> vm.write(bytes) } }
    val ready = remember { mutableStateOf(false) }
    val started = remember { mutableStateOf(false) }
    val cols = remember { mutableStateOf(80) }
    val rows = remember { mutableStateOf(24) }
    val webHolder = remember { WebHolder() }
    var error by remember { mutableStateOf<String?>(null) }
    val inTerminal by vm.inTerminal.collectAsStateWithLifecycle()

    val bridge = remember {
        TermBridge(
            onInput = { text -> encoder.send(text) },
            onResize = { c, r ->
                if (c > 0 && r > 0) {
                    cols.value = c
                    rows.value = r
                    vm.resize(c, r)
                }
            },
            onReady = { main.post { ready.value = true } },
        )
    }

    fun leave() {
        vm.onOutput = null
        vm.leaveTerminal()
        onExit()
    }

    BackHandler { leave() }

    LaunchedEffect(ready.value) {
        if (ready.value && !started.value) {
            started.value = true
            val wv = webHolder.webView
            if (wv != null) {
                vm.onOutput = { bytes ->
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    wv.post { wv.evaluateJavascript("window.kaliWrite('$b64')", null) }
                }
            }
            if (!vm.enterTerminal(cols.value, rows.value)) {
                error = NativeCore.nativeLastError()
                started.value = false
            }
        }
    }

    LaunchedEffect(inTerminal) {
        if (started.value && !inTerminal) {
            started.value = false
            vm.onOutput = null
            onExit()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            vm.onOutput = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .safeDrawingPadding()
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
            TextButton(onClick = { vm.write(byteArrayOf(0x0c)) }) {
                Text("^L", color = TextDim)
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    WebView(c).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = true
                        setBackgroundColor(AndroidColor.parseColor("#0B0F14"))
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true
                        }
                        addJavascriptInterface(bridge, "kali")
                        loadUrl("file:///android_asset/terminal/index.html")
                        webHolder.webView = this
                    }
                }
            )
            error?.let { msg ->
                Text(
                    text = msg,
                    color = Color(0xFFFF6B6B),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                        .background(Surface1, RoundedCornerShape(8.dp))
                        .padding(16.dp)
                )
            }
        }

        ExtraKeysBar(
            ctrl = encoder.ctrl.value,
            alt = encoder.alt.value,
            onCtrl = { encoder.ctrl.value = !encoder.ctrl.value },
            onAlt = { encoder.alt.value = !encoder.alt.value },
            onKey = { seq -> vm.write(seq.toByteArray(Charsets.UTF_8)) },
        )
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
