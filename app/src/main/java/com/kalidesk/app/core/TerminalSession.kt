package com.kalidesk.app.core

import java.util.concurrent.atomic.AtomicBoolean

/** One PTY-backed proot shell. Thread-safe close(). */
class TerminalSession(
    private val rootfs: String,
    private val filesDir: String,
    private val cols: Int,
    private val rows: Int,
) {
    @Volatile
    private var handle: Long = -1

    private val closed = AtomicBoolean(false)

    fun start(): Boolean {
        handle = NativeCore.nativeStartSession(rootfs, filesDir, cols, rows)
        return handle >= 0
    }

    fun resize(cols: Int, rows: Int) {
        val h = handle
        if (h >= 0) NativeCore.nativeResize(h, cols, rows)
    }

    fun write(bytes: ByteArray) {
        val h = handle
        if (h >= 0 && bytes.isNotEmpty()) NativeCore.nativeWrite(h, bytes)
    }

    /** Blocking read. Returns >0 bytes, 0 on EOF/closed, <0 on error. */
    fun read(buf: ByteArray): Int {
        val h = handle
        if (h < 0) return 0
        return NativeCore.nativeRead(h, buf)
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = -1
            if (h >= 0) NativeCore.nativeStop(h)
        }
    }

    fun lastError(): String = NativeCore.nativeLastError()
}
