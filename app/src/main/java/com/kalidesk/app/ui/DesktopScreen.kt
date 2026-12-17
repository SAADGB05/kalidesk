package com.kalidesk.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.StatFs
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kalidesk.app.AppViewModel
import com.kalidesk.app.DeskState
import com.kalidesk.app.core.Diag
import java.util.Locale

fun showDesktopKeyboard(wv: WebView) {
    wv.requestFocus()
    wv.evaluateJavascript(
        "(function(){try{" +
            "if(window.UI&&UI.rfb&&UI.rfb.focus){UI.rfb.focus();return 'rfb-focus';}" +
            "var el=document.getElementById('noVNC_keyboardinput');if(el){el.focus();return 'kbd-input';}" +
            "var c=document.getElementById('noVNC_canvas');if(c){c.focus();return 'canvas';}" +
            "return 'none';}catch(e){return 'err:'+e;}})()"
    ) { r -> Diag.log("IME", "desktop js focus -> $r") }
    val imm = wv.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    wv.postDelayed({
        val ok = imm?.showSoftInput(wv, InputMethodManager.SHOW_IMPLICIT) ?: false
        Diag.log("IME", "desktop showSoftInput -> $ok")
    }, 80)
}

@Composable
fun DesktopScreen(
    vm: AppViewModel,
    s: S,
    onBack: () -> Unit,
    onTerminal: () -> Unit,
    onShowLog: () -> Unit,
) {
    val state by vm.desk.collectAsStateWithLifecycle()
    val webHolder = remember { WebHolder() }
    var webError by remember { mutableStateOf<String?>(null) }
    var webLoading by remember { mutableStateOf(true) }

    BackHandler { onBack() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .onSizeChanged { Diag.log("LAYOUT", "desktop column ${it.width}x${it.height}") }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Surface1)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) {
                Text("‹ " + s.back, color = TextMain)
            }
            Text(
                text = s.deskTitle,
                color = TextMain,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            if (state is DeskState.Running) {
                TextButton(onClick = {
                    webHolder.webView?.let { showDesktopKeyboard(it) }
                }) {
                    Text("⌨", color = TextMain, fontSize = 18.sp)
                }
                TextButton(onClick = {
                    webError = null
                    webLoading = true
                    Diag.log("DESK", "manual reload of noVNC page")
                    webHolder.webView?.reload()
                }) {
                    Text(s.deskReload, color = TextDim, fontSize = 13.sp)
                }
            }
            TextButton(onClick = onTerminal) {
                Text(s.deskTerminal, color = KaliBlue, fontSize = 13.sp)
            }
            TextButton(onClick = onShowLog) {
                Text(s.logBtn, color = KaliBlue, fontSize = 13.sp)
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (val st = state) {
                is DeskState.Running -> {
                    VncView(
                        url = st.url,
                        holder = webHolder,
                        onLoading = { webLoading = it },
                        onError = { webError = it }
                    )
                    if (webError != null) {
                        DesktopMessage(
                            title = s.deskFailedTitle,
                            detail = webError!!,
                            s = s,
                            primary = s.retry,
                            onPrimary = {
                                webError = null
                                webLoading = true
                                webHolder.webView?.reload()
                            },
                            onLog = onShowLog
                        )
                    } else if (webLoading) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Bg)
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = KaliBlue)
                            Text(
                                text = s.loadingTerm,
                                color = TextDim,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }
                }

                is DeskState.Installing -> SetupPanel(st, s, onLog = onShowLog)

                is DeskState.Starting -> SetupPanel(st, s, onLog = onShowLog)

                is DeskState.Failed -> DesktopMessage(
                    title = s.deskFailedTitle,
                    detail = st.message,
                    s = s,
                    primary = s.retry,
                    onPrimary = { vm.retryDesktop() },
                    onLog = onShowLog
                )

                DeskState.Idle -> DesktopMessage(
                    title = s.deskTitle,
                    detail = s.deskStarting,
                    s = s,
                    primary = s.enter,
                    onPrimary = { vm.openDesktop() },
                    onLog = onShowLog
                )
            }
        }

        if (state is DeskState.Running) {
            Text(
                text = s.deskHint,
                color = TextDim,
                fontSize = 11.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Surface1)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun SetupPanel(state: DeskState.Installing, s: S, onLog: () -> Unit) {
    val ctx = LocalContext.current
    val free = remember {
        try {
            StatFs(ctx.filesDir.absolutePath).availableBytes
        } catch (_: Throwable) {
            -1L
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = Surface1),
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(s.deskInstallTitle, color = Accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(s.deskInstallBody, color = TextDim, fontSize = 13.sp, lineHeight = 19.sp)
            if (free >= 0) {
                Text(
                    text = s.deskFree.replace("%s", String.format(Locale.US, "%.2f GB", free / 1073741824.0)),
                    color = TextDim,
                    fontSize = 12.sp
                )
            }
            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                color = KaliBlue
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(state.stage, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text("${(state.progress * 100).toInt()}%", color = KaliBlue, fontSize = 13.sp)
            }
            if (state.line.isNotEmpty()) {
                Text(
                    text = state.line,
                    color = TextDim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            TextButton(onClick = onLog) {
                Text(s.viewLog, color = KaliBlue)
            }
        }
    }
}

@Composable
private fun SetupPanel(state: DeskState.Starting, s: S, onLog: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Surface1),
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(s.deskTitle, color = Accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(s.deskStarting, color = TextMain, fontSize = 14.sp)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = KaliBlue)
            if (state.line.isNotEmpty()) {
                Text(
                    text = state.line,
                    color = TextDim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            TextButton(onClick = onLog) {
                Text(s.viewLog, color = KaliBlue)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VncView(
    url: String,
    holder: WebHolder,
    onLoading: (Boolean) -> Unit,
    onError: (String?) -> Unit,
) {
    val loadedUrl = remember { arrayOfNulls<String>(1) }
    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { Diag.log("LAYOUT", "novnc webview ${it.width}x${it.height}") },
        factory = { c ->
            Diag.log("WEBVIEW", "creating desktop WebView")
            WebView(c).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                settings.setSupportZoom(false)
                settings.useWideViewPort = false
                settings.loadWithOverviewMode = false
                settings.textZoom = 100
                settings.mediaPlaybackRequiresUserGesture = false
                setBackgroundColor(AndroidColor.parseColor("#0B0F14"))
                isFocusable = true
                isFocusableInTouchMode = true
                overScrollMode = View.OVER_SCROLL_NEVER
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        Diag.log("WEBVIEW", "desktop onPageStarted $url")
                        onLoading(true)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        Diag.log("WEBVIEW", "desktop onPageFinished $url")
                        onLoading(false)
                        view?.evaluateJavascript(
                            "(function(){try{return 'title='+document.title+' UI='+typeof UI+' rfb='+(window.UI&&UI.rfb?'yes':'no')+' canvas='+!!document.getElementById('noVNC_canvas');}catch(e){return 'err:'+e;}})()"
                        ) { r -> Diag.log("WEBVIEW", "noVNC probe: $r") }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        val u = request?.url?.toString() ?: "?"
                        val main = request?.isForMainFrame ?: false
                        Diag.log("ERR", "desktop WebView error $u main=$main: ${error?.errorCode} ${error?.description}")
                        if (main) {
                            onLoading(false)
                            onError("WebView: ${error?.description} ($u)")
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        val crash = detail?.didCrash() ?: false
                        Diag.log("ERR", "desktop WebView render process gone (didCrash=$crash)")
                        if (holder.webView === view) holder.webView = null
                        onError("WebView renderer stopped (didCrash=$crash)")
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
                holder.webView = this
                loadedUrl[0] = url
                Diag.log("WEBVIEW", "loadUrl $url")
                loadUrl(url)
            }
        },
        update = { wv ->
            if (loadedUrl[0] != url) {
                Diag.log("WEBVIEW", "update: loadUrl $url (was ${wv.url})")
                loadedUrl[0] = url
                wv.loadUrl(url)
            }
        },
        onRelease = { wv ->
            Diag.log("WEBVIEW", "releasing desktop WebView")
            if (holder.webView === wv) holder.webView = null
            wv.stopLoading()
            wv.destroy()
        }
    )
}

@Composable
private fun DesktopMessage(
    title: String,
    detail: String,
    s: S,
    primary: String,
    onPrimary: () -> Unit,
    onLog: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = title, color = Accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text(
            text = detail,
            color = Color(0xFFFF6B6B),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontFamily = FontFamily.Monospace
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onPrimary) { Text(primary) }
            TextButton(onClick = onLog) { Text(s.viewLog, color = KaliBlue) }
        }
    }
}
