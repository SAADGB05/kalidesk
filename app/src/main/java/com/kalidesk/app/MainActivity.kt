package com.kalidesk.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kalidesk.app.ui.DesktopScreen
import com.kalidesk.app.ui.HomeScreen
import com.kalidesk.app.ui.KaliTheme
import com.kalidesk.app.ui.Lang
import com.kalidesk.app.ui.LogOverlay
import com.kalidesk.app.ui.TerminalScreen
import com.kalidesk.app.ui.strings
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val installed by vm.installed.collectAsStateWithLifecycle()
            val installState by vm.installState.collectAsStateWithLifecycle()
            val desk by vm.desk.collectAsStateWithLifecycle()
            var screen by rememberSaveable { mutableStateOf("home") }
            var terminalFrom by rememberSaveable { mutableStateOf("home") }
            var showLog by rememberSaveable { mutableStateOf(false) }
            var lang by rememberSaveable {
                mutableStateOf(if (Locale.getDefault().language == "ar") Lang.AR else Lang.EN)
            }
            val s = remember(lang) { strings(lang) }

            KaliTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    when (screen) {
                        "terminal" -> TerminalScreen(vm, s) {
                            screen = if (terminalFrom == "desktop") "desktop" else "home"
                        }
                        "desktop" -> DesktopScreen(
                            vm = vm,
                            s = s,
                            onBack = {
                                vm.leaveDesktop()
                                screen = "home"
                            },
                            onTerminal = {
                                terminalFrom = "desktop"
                                screen = "terminal"
                            },
                            onShowLog = { showLog = true }
                        )
                        else -> HomeScreen(
                            vm = vm,
                            installed = installed,
                            state = installState,
                            desk = desk,
                            s = s,
                            onToggleLang = {
                                lang = if (lang == Lang.AR) Lang.EN else Lang.AR
                            },
                            onEnter = {
                                screen = "desktop"
                                vm.openDesktop()
                            },
                            onTerminal = {
                                terminalFrom = "home"
                                screen = "terminal"
                            },
                            onShowDesktop = { screen = "desktop" },
                            onShowLog = { showLog = true }
                        )
                    }
                }
                if (showLog) {
                    LogOverlay(s = s, onClose = { showLog = false })
                }
            }
        }
    }
}
