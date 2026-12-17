package com.kalidesk.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kalidesk.app.core.Diag
import com.kalidesk.app.core.InstallState
import com.kalidesk.app.core.Installer
import com.kalidesk.app.core.NativeCore
import com.kalidesk.app.core.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    val lastExit = MutableStateFlow<Int?>(null)

    @Volatile
    var onOutput: ((ByteArray) -> Unit)? = null

    @Volatile
    private var session: TerminalSession? = null

    init {
        Diag.log("APP", "AppViewModel init, installed=${installed.value}")
        // Drains the Rust-side diagnostic log (~150 ms latency).
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                try {
                    val s = NativeCore.nativeDrainLog()
                    if (s.isNotEmpty()) Diag.log("NATIVE", s)
                } catch (_: Throwable) {
                    // Never let the poller die.
                }
                delay(150)
            }
        }
    }

    private fun busy(): Boolean = when (installState.value) {
        is InstallState.Copying, is InstallState.Extracting, is InstallState.Installing -> true
        else -> false
    }

    fun install(uri: Uri) {
        if (busy()) return
        Diag.log("APP", "install requested: $uri")
        viewModelScope.launch {
            installer.installFromUri(uri) { st ->
                installState.value = st
                when (st) {
                    is InstallState.Done -> {
                        installed.value = true
                        Diag.log("APP", "install done")
                    }
                    is InstallState.Failed -> Diag.log("ERR", "install failed: ${st.message}")
                    else -> {}
                }
            }
        }
    }

    fun clearFailure() {
        if (installState.value is InstallState.Failed) installState.value = InstallState.Idle
    }

    fun enterTerminal(cols: Int, rows: Int): Boolean {
        synchronized(lock) {
            if (session != null) {
                Diag.log("APP", "enterTerminal: session already running")
                return true
            }
            lastExit.value = null
            lastError.value = null
            Diag.log(
                "APP",
                "enterTerminal: rootfs=${installer.rootfsDir.absolutePath} files=${ctx.filesDir.absolutePath} cols=$cols rows=$rows"
            )
            val s = TerminalSession(
                installer.rootfsDir.absolutePath,
                ctx.filesDir.absolutePath,
                cols,
                rows
            )
            if (!s.start()) {
                val e = s.lastError()
                lastError.value = e
                Diag.log("ERR", "nativeStartSession failed: $e")
                return false
            }
            session = s
            lastError.value = null
            inTerminal.value = true
            Diag.log("APP", "proot session started")
            val t = Thread {
                val buf = ByteArray(8192)
                var total = 0L
                var chunks = 0
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) {
                        val e = NativeCore.nativeLastError()
                        lastError.value = e
                        Diag.log("ERR", "pty read failed: $e")
                        break
                    }
                    if (n == 0) break
                    total += n
                    chunks++
                    if (chunks == 1) Diag.log("APP", "first pty chunk delivered: $n bytes")
                    onOutput?.invoke(buf.copyOf(n))
                }
                val exit = s.exitInfo()
                lastExit.value = exit
                Diag.log("APP", "pty read loop ended: chunks=$chunks total=$total bytes exit=$exit")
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
        val s = session ?: return
        val r = s.write(bytes)
        if (r < 0) Diag.log("ERR", "pty write failed: ${NativeCore.nativeLastError()}")
    }

    fun resize(cols: Int, rows: Int) {
        val s = session ?: return
        val r = s.resize(cols, rows)
        if (r != 0) Diag.log("ERR", "pty resize failed (${NativeCore.nativeLastError()})")
    }

    fun leaveTerminal() {
        val s: TerminalSession?
        synchronized(lock) {
            s = session
            session = null
            inTerminal.value = false
        }
        Diag.log("APP", "leaveTerminal: hadSession=${s != null}")
        s?.close()
    }

    override fun onCleared() {
        leaveTerminal()
        super.onCleared()
    }
}
