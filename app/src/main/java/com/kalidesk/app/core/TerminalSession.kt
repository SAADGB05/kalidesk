package com.kalidesk.app.core

import java.util.concurrent.atomic.AtomicBoolean

/** One PTY-backed proot shell. Thread-safe close(). */
class TerminalSession(
    private val rootfs: String,
    private val filesDir: String,
    private val cols: Int,
    private val rows: Int,
    private val script: String? = null,
) {
    @Volatile
    private var handle: Long = -1

    private val closed = AtomicBoolean(false)

    fun start(): Boolean {
        handle = if (script == null) {
            NativeCore.nativeStartSession(rootfs, filesDir, cols, rows)
        } else {
            NativeCore.nativeStartCommand(rootfs, filesDir, script)
        }
        return handle >= 0
    }

    /** Returns 0 on success, negative on error (see [NativeCore.nativeLastError]). */
    fun resize(cols: Int, rows: Int): Int {
        val h = handle
        if (h < 0) return -1
        return NativeCore.nativeResize(h, cols, rows)
    }

    /** Returns 0/positive on success, negative on error. */
    fun write(bytes: ByteArray): Int {
        val h = handle
        if (h < 0) return -1
        if (bytes.isEmpty()) return 0
        return NativeCore.nativeWrite(h, bytes)
    }

    /** Blocking read. Returns >0 bytes, 0 on EOF/closed, <0 on error. */
    fun read(buf: ByteArray): Int {
        val h = handle
        if (h < 0) return 0
        return NativeCore.nativeRead(h, buf)
    }

    /** Exit code of proot: 0..255, 128+signal, -1 while running, -2/-3 unknown. */
    fun exitInfo(): Int {
        val h = handle
        if (h < 0) return -3
        return NativeCore.nativeSessionExit(h)
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = -1
            if (h >= 0) {
                val r = NativeCore.nativeStop(h)
                if (r != 0) Diag.log("ERR", "nativeStop failed: ${NativeCore.nativeLastError()}")
            }
        }
    }

    fun lastError(): String = NativeCore.nativeLastError()
}
