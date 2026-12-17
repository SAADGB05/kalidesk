package com.kalidesk.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kalidesk.app.AppViewModel
import com.kalidesk.app.core.InstallState
import java.util.Locale

@Composable
fun HomeScreen(
    vm: AppViewModel,
    installed: Boolean,
    state: InstallState,
    s: S,
    onToggleLang: () -> Unit,
    onEnter: () -> Unit,
    onShowLog: () -> Unit,
) {
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.install(uri)
    }

    val busy = state is InstallState.Copying ||
        state is InstallState.Extracting ||
        state is InstallState.Installing

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "KaliDesk",
                color = TextMain,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold
            )
            TextButton(onClick = onToggleLang) {
                Text("AR / EN", color = KaliBlue)
            }
        }
        Text(text = s.subtitle, color = TextDim, fontSize = 15.sp)

        Spacer(Modifier.height(8.dp))

        when {
            busy -> ProgressCard(state, s)

            installed -> Card(
                colors = CardDefaults.cardColors(containerColor = Surface1),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(s.readyTitle, color = Accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text(s.readyBody, color = TextDim, fontSize = 14.sp)
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = onEnter,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Text(s.enter, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    TextButton(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(s.replace, color = TextDim)
                    }
                }
            }

            else -> Card(
                colors = CardDefaults.cardColors(containerColor = Surface1),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(s.noRootfsTitle, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text(s.noRootfsBody, color = TextDim, fontSize = 14.sp)
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Text(s.pickFile, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (state is InstallState.Failed) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Surface1),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(s.failedTitle, color = androidx.compose.ui.graphics.Color(0xFFFF6B6B), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(state.message, color = TextMain, fontSize = 13.sp)
                    TextButton(onClick = { vm.clearFailure() }) {
                        Text(s.dismiss, color = KaliBlue)
                    }
                }
            }
        }

        TextButton(
            onClick = onShowLog,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(s.logTitle, color = TextDim, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ProgressCard(state: InstallState, s: S) {
    val label: String
    val done: Long
    val total: Long
    when (state) {
        is InstallState.Copying -> {
            label = s.copying; done = state.done; total = state.total
        }
        is InstallState.Extracting -> {
            label = s.extracting; done = state.done; total = state.total
        }
        else -> {
            label = s.installing; done = -1L; total = -1L
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = Surface1),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(label, color = TextMain, fontSize = 16.sp)
            if (done >= 0 && total > 0) {
                val frac = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth(),
                    color = KaliBlue
                )
                Text(
                    text = "${(frac * 100).toInt()}%  ·  ${mb(done)} / ${mb(total)}",
                    color = TextDim,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = KaliBlue)
            }
        }
    }
}

private fun mb(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
