package com.kalidesk.app

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.StatFs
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
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import kotlin.random.Random

/** State of the XFCE + noVNC desktop stack. */
sealed interface DeskState {
    data object Idle : DeskState
    data class Installing(val progress: Float, val stage: String, val line: String) : DeskState
    data class Starting(val stage: String, val line: String) : DeskState
    data class Running(val url: String, val password: String) : DeskState
    data class Failed(val message: String) : DeskState
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context = app.applicationContext
    private val lock = Any()
    private val prefs = ctx.getSharedPreferences("kalidesk", Context.MODE_PRIVATE)

    val installer = Installer(ctx)
    val installed = MutableStateFlow(installer.isInstalled())
    val installState = MutableStateFlow<InstallState>(InstallState.Idle)
    val inTerminal = MutableStateFlow(false)
    val lastError = MutableStateFlow<String?>(null)
    val lastExit = MutableStateFlow<Int?>(null)

    val desk = MutableStateFlow<DeskState>(DeskState.Idle)
    val deskInstalled = MutableStateFlow(installer.isDesktopInstalled())

    @Volatile
    var onOutput: ((ByteArray) -> Unit)? = null

    @Volatile
    private var session: TerminalSession? = null

    @Volatile
    private var deskSession: TerminalSession? = null

    private val deskTail = ArrayDeque<String>()
    private val deskLock = Any()

    @Volatile
    private var wantDesktop = false

    init {
        Diag.log("APP", "AppViewModel init, installed=${installed.value} desktop=${deskInstalled.value}")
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

    // ---------------------------------------------------------------- rootfs

    fun install(uri: Uri) {
        if (busy()) return
        Diag.log("APP", "install requested: $uri")
        viewModelScope.launch {
            installer.installFromUri(uri) { st ->
                installState.value = st
                when (st) {
                    is InstallState.Done -> {
                        installed.value = true
                        deskInstalled.value = installer.isDesktopInstalled()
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

    // -------------------------------------------------------------- terminal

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

    // --------------------------------------------------------------- desktop

    fun openDesktop() {
        when (desk.value) {
            is DeskState.Running -> {
                Diag.log("APP", "openDesktop ignored, already running")
                return
            }
            is DeskState.Installing -> {
                // Already installing; just mark that the screen is watching.
                wantDesktop = true
                Diag.log("APP", "openDesktop: install already running")
                return
            }
            is DeskState.Starting -> {
                wantDesktop = true
                return
            }
            is DeskState.Failed -> {
                // Retry from scratch.
                stopDesktop()
            }
            else -> {}
        }
        wantDesktop = true
        if (!installer.isDesktopInstalled()) {
            startDesktopInstall()
        } else {
            startDesktop()
        }
    }

    /** User left the desktop screen. Stops VNC; lets an apt install finish. */
    fun leaveDesktop() {
        wantDesktop = false
        when (desk.value) {
            is DeskState.Installing, is DeskState.Idle -> {}
            else -> stopDesktop()
        }
    }

    fun retryDesktop() {
        stopDesktop()
        openDesktop()
    }

    fun stopDesktop() {
        val s: TerminalSession?
        synchronized(deskLock) {
            s = deskSession
            deskSession = null
        }
        Diag.log("APP", "stopDesktop: hadSession=${s != null}")
        s?.close()
        // Even if the proot session already died (SIGKILL), its Xvnc/xfce
        // children can survive; kill them and their stale files.
        killRootfsProcesses()
        cleanDesktopFiles()
        desk.value = DeskState.Idle
        synchronized(deskLock) { deskTail.clear() }
    }

    fun dismissDesktopFailure() {
        if (desk.value is DeskState.Failed) desk.value = DeskState.Idle
    }

    private fun freeBytes(): Long = try {
        val st = StatFs(ctx.filesDir.absolutePath)
        st.availableBytes
    } catch (_: Throwable) {
        -1L
    }

    private fun startDesktopInstall() {
        val free = freeBytes()
        Diag.log("APP", "desktop install: free=$free bytes")
        if (free in 0 until MIN_DESKTOP_FREE) {
            desk.value = DeskState.Failed(
                "مساحة غير كافية: المتاح ${gb(free)} والمطلوب ${gb(MIN_DESKTOP_FREE)}.\n" +
                    "Not enough space: ${gb(free)} free, ${gb(MIN_DESKTOP_FREE)} required."
            )
            return
        }

        val script = buildString {
            appendLine("export DEBIAN_FRONTEND=noninteractive")
            appendLine("export APT_LISTCHANGES_FRONTEND=none")
            appendLine("dpkg --configure -a >/dev/null 2>&1 || true")
            appendLine("echo '== KaliDesk: apt-get update =='")
            appendLine("apt-get update")
            appendLine("echo '== KaliDesk: installing XFCE + TigerVNC + noVNC =='")
            appendLine(
                "apt-get install -y --no-install-recommends " +
                    "xfce4 xfce4-terminal tigervnc-standalone-server tigervnc-common tigervnc-tools " +
                    "dbus dbus-x11 xauth x11-utils x11-xkb-utils xkb-data " +
                    "novnc fonts-dejavu-core xfonts-base librsvg2-common || exit 4"
            )
            appendLine("if ! command -v websockify >/dev/null 2>&1; then")
            appendLine("  apt-get install -y --no-install-recommends websockify || apt-get install -y --no-install-recommends python3-websockify || exit 5")
            appendLine("fi")
            appendLine("apt-get clean")
            appendLine("mkdir -p /root/.vnc")
            appendLine("touch /root/.kalidesk-desktop")
            appendLine("echo '== KaliDesk: desktop packages installed =='")
        }

        desk.value = DeskState.Installing(0.02f, "تحديث قوائم الحزم…", "")
        Diag.log("APP", "starting desktop package install")

        val s = TerminalSession(
            installer.rootfsDir.absolutePath,
            ctx.filesDir.absolutePath,
            120,
            40,
            script
        )
        if (!s.start()) {
            val e = s.lastError()
            Diag.log("ERR", "desktop install session failed: $e")
            desk.value = DeskState.Failed("تعذّر بدء التركيب: $e")
            return
        }
        synchronized(deskLock) {
            deskSession = s
            deskTail.clear()
        }

        val t = Thread {
            var progress = 0.02f
            var stage = "تحديث قوائم الحزم…"
            val pending = StringBuilder()
            var getCount = 0
            var setupCount = 0
            val buf = ByteArray(8192)

            fun onLine(raw: String) {
                val line = raw.trim()
                if (line.isEmpty()) return
                Diag.log("DESK", line)
                synchronized(deskLock) {
                    deskTail.addLast(line.take(300))
                    while (deskTail.size > 40) deskTail.removeFirst()
                }
                when {
                    line.startsWith("Get:") || line.startsWith("Ign:") -> {
                        getCount++
                        stage = "تنزيل الحزم…"
                        progress = maxOf(progress, 0.10f + (getCount * 0.002f).coerceAtMost(0.10f))
                    }
                    line.startsWith("Unpacking") -> {
                        stage = "فك الحزم…"
                        progress = maxOf(progress, 0.20f + (setupCount * 0.003f).coerceAtMost(0.10f))
                    }
                    line.startsWith("Setting up") || line.startsWith("Preparing to unpack") -> {
                        setupCount++
                        stage = "تثبيت الملفات…"
                        progress = maxOf(progress, 0.30f + (setupCount * 0.006f).coerceAtMost(0.62f))
                    }
                    line.startsWith("== KaliDesk: desktop packages installed") -> {
                        stage = "اكتمل التركيب"
                        progress = 0.99f
                    }
                }
                val st = desk.value
                if (st is DeskState.Installing) {
                    desk.value = DeskState.Installing(
                        progress.coerceIn(0.02f, 0.99f),
                        stage,
                        line.take(160)
                    )
                }
            }

            while (true) {
                val n = s.read(buf)
                if (n < 0) {
                    val e = NativeCore.nativeLastError()
                    Diag.log("ERR", "desktop install read failed: $e")
                    break
                }
                if (n == 0) break
                pending.append(String(buf, 0, n, Charsets.UTF_8))
                var idx: Int
                while (true) {
                    val nl = pending.indexOf("\n")
                    val cr = pending.indexOf("\r")
                    idx = when {
                        nl < 0 -> cr
                        cr < 0 -> nl
                        else -> minOf(nl, cr)
                    }
                    if (idx < 0) break
                    val line = pending.substring(0, idx)
                    pending.delete(0, idx + 1)
                    onLine(line)
                }
            }
            if (pending.isNotEmpty()) onLine(pending.toString())

            val exit = s.exitInfo()
            s.close()
            synchronized(deskLock) {
                if (deskSession === s) deskSession = null
            }
            Diag.log("APP", "desktop install ended exit=$exit marker=${installer.isDesktopInstalled()}")
            if (exit == 0 && installer.isDesktopInstalled()) {
                deskInstalled.value = true
                if (wantDesktop) {
                    startDesktop()
                } else {
                    desk.value = DeskState.Idle
                }
            } else {
                val tail = synchronized(deskLock) { deskTail.takeLast(6).joinToString("\n") }
                desk.value = DeskState.Failed(
                    "فشل تركيب سطح المكتب (رمز $exit).\n$tail"
                )
            }
        }
        t.isDaemon = true
        t.name = "kali-desk-install"
        t.start()
    }

    private fun startDesktop() {
        if (desk.value is DeskState.Running) return
        // Never let a leftover Xvnc/vncserver from an earlier (killed) session
        // block display :1 with "A VNC server is already running".
        killRootfsProcesses()
        cleanDesktopFiles()
        val rootfs = installer.rootfsDir
        val password = prefs.getString("vnc_pw", null)
            ?: randomPassword().also { prefs.edit().putString("vnc_pw", it).apply() }

        // vncpasswd/xstartup live in the new TigerVNC layout (~/.config/tigervnc);
        // a legacy ~/.vnc directory would make vncserver fail during migration.
        try {
            val pwFile = File(rootfs, "root/.config/tigervnc/vncpass")
            pwFile.parentFile?.mkdirs()
            pwFile.writeText(password + "\n")
            pwFile.setReadable(false, false)
            pwFile.setReadable(true, true)
            pwFile.setWritable(false, false)
        } catch (t: Throwable) {
            Diag.log("ERR", "cannot write vnc password file: ${t.message}")
            desk.value = DeskState.Failed("تعذّر تجهيز كلمة مرور VNC: ${t.message}")
            return
        }

        // xstartup: XFCE inside the TigerVNC session.
        try {
            val xs = File(rootfs, "root/.config/tigervnc/xstartup")
            xs.parentFile?.mkdirs()
            xs.writeText(
                """
                #!/bin/sh
                unset SESSION_MANAGER
                unset DBUS_SESSION_BUS_ADDRESS
                # proot cannot nest bwrap; glycin (GTK icon loader) needs this.
                export GLYCIN_DISABLE_SANDBOX=i-know-the-risks
                export XDG_RUNTIME_DIR=/tmp/runtime-root
                mkdir -p "${'$'}XDG_RUNTIME_DIR"
                chmod 700 "${'$'}XDG_RUNTIME_DIR"
                export XDG_SESSION_TYPE=x11
                export XDG_CURRENT_DESKTOP=XFCE
                if command -v dbus-launch >/dev/null 2>&1; then
                  exec dbus-launch --exit-with-session startxfce4
                else
                  exec startxfce4
                fi
                """.trimIndent() + "\n"
            )
            xs.setExecutable(true, false)
        } catch (t: Throwable) {
            Diag.log("ERR", "cannot write xstartup: ${t.message}")
            desk.value = DeskState.Failed("تعذّر تجهيز xstartup: ${t.message}")
            return
        }

        val script = buildString {
            appendLine("export HOME=/root USER=root DISPLAY=:1 XDG_RUNTIME_DIR=/tmp/runtime-root")
            appendLine("export GLYCIN_DISABLE_SANDBOX=i-know-the-risks")
            appendLine("mkdir -p /tmp/.X11-unix /root/.config/tigervnc \"\$XDG_RUNTIME_DIR\"")
            appendLine("chmod 1777 /tmp/.X11-unix")
            appendLine("chmod 700 \"\$XDG_RUNTIME_DIR\"")
            appendLine("if [ -f /root/.config/tigervnc/vncpass ]; then")
            appendLine("  vncpasswd -f < /root/.config/tigervnc/vncpass > /root/.config/tigervnc/passwd")
            appendLine("  rm -f /root/.config/tigervnc/vncpass")
            appendLine("fi")
            appendLine("chmod 600 /root/.config/tigervnc/passwd")
            appendLine("rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /root/.config/tigervnc/*.pid")
            appendLine("echo '== KaliDesk: starting Xvnc on 127.0.0.1:5901 =='")
            appendLine(
                "Xvnc :1 -geometry 1024x768 -depth 24 -SecurityTypes VncAuth " +
                    "-PasswordFile /root/.config/tigervnc/passwd -localhost -ac " +
                    "-nolisten tcp -rfbport 5901 &"
            )
            appendLine("XVNC_PID=\$!")
            appendLine("i=0")
            appendLine("until xdpyinfo -display :1 >/dev/null 2>&1; do")
            appendLine("  i=\$((i+1))")
            appendLine("  if [ \$i -gt 100 ]; then echo 'KaliDesk: Xvnc did not start'; kill -9 \$XVNC_PID 2>/dev/null; exit 5; fi")
            appendLine("  sleep 0.2")
            appendLine("done")
            appendLine("echo \"== KaliDesk: Xvnc ready (pid \$XVNC_PID), starting XFCE ==\"")
            appendLine("/root/.config/tigervnc/xstartup &")
            appendLine("echo '== KaliDesk: starting websockify on 127.0.0.1:6080 =='")
            appendLine("if command -v websockify >/dev/null 2>&1; then")
            appendLine("  exec websockify --web=/usr/share/novnc 127.0.0.1:6080 127.0.0.1:5901")
            appendLine("else")
            appendLine("  exec /usr/share/novnc/utils/novnc_proxy --vnc 127.0.0.1:5901 --listen 127.0.0.1:6080")
            appendLine("fi")
        }

        desk.value = DeskState.Starting("تشغيل Xvnc…", "")
        Diag.log("APP", "starting desktop stack (vnc 127.0.0.1:5901, ws 127.0.0.1:6080)")
        val s = TerminalSession(
            rootfs.absolutePath,
            ctx.filesDir.absolutePath,
            120,
            40,
            script
        )
        if (!s.start()) {
            val e = s.lastError()
            Diag.log("ERR", "desktop session failed: $e")
            desk.value = DeskState.Failed("تعذّر تشغيل سطح المكتب: $e")
            return
        }
        synchronized(deskLock) {
            deskSession = s
            deskTail.clear()
        }

        val t = Thread {
            val pending = StringBuilder()
            val buf = ByteArray(8192)
            fun onLine(raw: String) {
                val line = raw.trim()
                if (line.isEmpty()) return
                Diag.log("DESK", line)
                synchronized(deskLock) {
                    deskTail.addLast(line.take(300))
                    while (deskTail.size > 40) deskTail.removeFirst()
                }
                val st = desk.value
                if (st is DeskState.Starting) {
                    desk.value = DeskState.Starting(st.stage, line.take(160))
                }
            }
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                if (n == 0) break
                pending.append(String(buf, 0, n, Charsets.UTF_8))
                while (true) {
                    val nl = pending.indexOf("\n")
                    val cr = pending.indexOf("\r")
                    val idx = when {
                        nl < 0 -> cr
                        cr < 0 -> nl
                        else -> minOf(nl, cr)
                    }
                    if (idx < 0) break
                    val line = pending.substring(0, idx)
                    pending.delete(0, idx + 1)
                    onLine(line)
                }
            }
            Diag.log("APP", "desktop stack pty ended exit=${s.exitInfo()}")
        }
        t.isDaemon = true
        t.name = "kali-desk-log"
        t.start()

        viewModelScope.launch(Dispatchers.IO) {
            var waited = 0
            while (waited < 80) {
                val exit = s.exitInfo()
                if (exit != -1) {
                    val tail = synchronized(deskLock) { deskTail.takeLast(8).joinToString("\n") }
                    Diag.log("ERR", "desktop stack died exit=$exit")
                    s.close()
                    synchronized(deskLock) { if (deskSession === s) deskSession = null }
                    desk.value = DeskState.Failed(
                        "توقّف سطح المكتب قبل جاهزيته (رمز $exit).\n$tail"
                    )
                    return@launch
                }
                if (portOpen(6080)) {
                    val url = "http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=remote" +
                        "&reconnect=1&reconnect_delay=1000&view_only=0" +
                        "&password=" + URLEncoder.encode(password, "UTF-8")
                    Diag.log("APP", "noVNC ready at $url")
                    desk.value = DeskState.Running(url, password)
                    return@launch
                }
                delay(500)
                waited++
            }
            val tail = synchronized(deskLock) { deskTail.takeLast(8).joinToString("\n") }
            Diag.log("ERR", "noVNC did not open port 6080 within 40s")
            s.close()
            synchronized(deskLock) { if (deskSession === s) deskSession = null }
            desk.value = DeskState.Failed("لم يفتح noVNC المنفذ 6080 خلال 40 ثانية.\n$tail")
        }
    }

    private fun portOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
        true
    } catch (_: Throwable) {
        false
    }

    private fun randomPassword(): String {
        val chars = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = Random(System.nanoTime())
        return (1..14).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }

    private fun gb(bytes: Long): String =
        String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)

    override fun onCleared() {
        leaveTerminal()
        stopDesktop()
        super.onCleared()
    }

    companion object {
        /** XFCE + TigerVNC + noVNC need roughly 1.5 GB installed. */
        const val MIN_DESKTOP_FREE = 2_500_000_000L

        /** Processes that belong to the desktop stack, never to a shell session. */
        private val DESKTOP_EXES = setOf(
            "Xvnc", "Xtigervnc", "vncserver",
            "xfce4-session", "xfwm4", "xfdesktop", "xfce4-panel",
            "xfsettingsd", "xfce4-notifyd",
        )
    }

    /**
     * Kills leftover desktop processes (Xvnc, vncserver, websockify, XFCE) that
     * survived a previous proot session. Matching is done from the app process
     * (real pids, no proot pid translation) and only on executables that live
     * inside our rootfs, so the proot terminal session is never touched.
     */
    private fun killRootfsProcesses() {
        val rootfs = installer.rootfsDir.absolutePath + "/"
        var killed = 0
        var scanned = 0
        File("/proc").list()?.forEach { name ->
            val pid = name.toIntOrNull() ?: return@forEach
            if (pid <= 1 || pid == android.os.Process.myPid()) return@forEach
            scanned++
            val exe = try {
                android.system.Os.readlink("/proc/$pid/exe")
            } catch (_: Throwable) {
                null
            } ?: return@forEach
            if (!exe.startsWith(rootfs) && !exe.contains("/rootfs/")) return@forEach
            val base = exe.substringAfterLast('/')
            val cmd = try {
                File("/proc/$pid/cmdline").readBytes()
                    .toString(Charsets.UTF_8)
                    .replace('\u0000', ' ')
            } catch (_: Throwable) {
                ""
            }
            val match = base in DESKTOP_EXES ||
                (base.startsWith("python") && cmd.contains("websockify")) ||
                (base.startsWith("perl") && cmd.contains("vncserver"))
            if (!match) return@forEach
            Diag.log("APP", "killing leftover $base pid=$pid (${exe.substringAfter("rootfs")})")
            try {
                android.system.Os.kill(pid, android.system.OsConstants.SIGKILL)
                killed++
            } catch (_: Throwable) {
            }
        }
        Diag.log("APP", "killRootfsProcesses: scanned=$scanned killed=$killed")
    }

    /** Removes stale X lock/socket and TigerVNC pid files. */
    private fun cleanDesktopFiles() {
        val tmp = File(ctx.filesDir, "usr/tmp")
        val files = listOf(
            File(tmp, ".X1-lock"),
            File(tmp, ".X11-unix/X1"),
        )
        for (f in files) {
            if (f.exists() && f.delete()) Diag.log("APP", "removed stale ${f.absolutePath}")
        }
        File(installer.rootfsDir, "root/.config/tigervnc").listFiles()
            ?.filter { it.name.endsWith(".pid") }
            ?.forEach {
                if (it.delete()) Diag.log("APP", "removed stale ${it.name}")
            }
    }
}
