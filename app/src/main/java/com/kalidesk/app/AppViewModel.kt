package com.kalidesk.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kalidesk.app.core.InstallState
import com.kalidesk.app.core.Installer
import com.kalidesk.app.core.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context = app.applicationContext
    private val lock = Any()

    val installer = Installer(ctx)
    val installed = MutableStateFlow(installer.isInstalled())
    val installState = MutableStateFlow<InstallState>(InstallState.Idle)
    val inTerminal = MutableStateFlow(false)
    val lastError = MutableStateFlow<String?>(null)

    @Volatile
    var onOutput: ((ByteArray) -> Unit)? = null

    @Volatile
    private var session: TerminalSession? = null

    private fun busy(): Boolean = when (installState.value) {
        is InstallState.Copying, is InstallState.Extracting, is InstallState.Installing -> true
        else -> false
    }

    fun install(uri: Uri) {
        if (busy()) return
        viewModelScope.launch {
            installer.installFromUri(uri) { st ->
                installState.value = st
                if (st is InstallState.Done) installed.value = true
            }
        }
    }

    fun clearFailure() {
        if (installState.value is InstallState.Failed) installState.value = InstallState.Idle
    }

    fun enterTerminal(cols: Int, rows: Int): Boolean {
        synchronized(lock) {
            if (session != null) return true
            val s = TerminalSession(
                installer.rootfsDir.absolutePath,
                ctx.filesDir.absolutePath,
                cols,
                rows
            )
            if (!s.start()) {
                lastError.value = s.lastError()
                return false
            }
            session = s
            lastError.value = null
            inTerminal.value = true
            val t = Thread {
                val buf = ByteArray(8192)
                while (true) {
                    val n = s.read(buf)
                    if (n <= 0) break
                    onOutput?.invoke(buf.copyOf(n))
                }
                s.close()
                synchronized(lock) {
                    if (session === s) {
                        session = null
                        inTerminal.value = false
                    }
                }
            }
            t.isDaemon = true
            t.name = "kali-pty"
            t.start()
            return true
        }
    }

    fun write(bytes: ByteArray) {
        session?.write(bytes)
    }

    fun resize(cols: Int, rows: Int) {
        session?.resize(cols, rows)
    }

    fun leaveTerminal() {
        val s: TerminalSession?
        synchronized(lock) {
            s = session
            session = null
            inTerminal.value = false
        }
        s?.close()
    }

    override fun onCleared() {
        leaveTerminal()
        super.onCleared()
    }
}
