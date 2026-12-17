package com.kalidesk.app.ui

import android.content.ClipData
import android.content.Context
import android.widget.Toast
import android.content.ClipboardManager as AndroidClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kalidesk.app.core.Diag

/** Full-screen diagnostics log with Copy / Clear / Close. */
@Composable
fun LogOverlay(s: S, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val lines by Diag.lines.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.scrollToItem(lines.size - 1)
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = s.logTitle,
                        color = TextMain,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        val cm =
                            ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? AndroidClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("KaliDesk log", Diag.dump()))
                        Toast.makeText(ctx, s.copied, Toast.LENGTH_SHORT).show()
                    }) { Text(s.copyLog, color = KaliBlue) }
                    TextButton(onClick = { Diag.clear() }) { Text(s.clearLog, color = TextDim) }
                    TextButton(onClick = onClose) { Text(s.close, color = TextMain) }
                }
                if (lines.isEmpty()) {
                    Text(
                        text = s.logEmpty,
                        color = TextDim,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(8.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(Surface1)
                            .padding(8.dp)
                    ) {
                        items(lines) { line ->
                            Text(
                                text = "${line.time} [${line.tag}] ${line.msg}",
                                color = logColor(line.tag),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 15.sp,
                                modifier = Modifier.padding(vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun logColor(tag: String): Color = when (tag) {
    "ERR", "JS/E" -> Color(0xFFFF6B6B)
    "JS/I", "APP" -> TextMain
    "NATIVE" -> Color(0xFF8AB4F8)
    else -> TextDim
}
