package com.kalidesk.app.core

/** Callback invoked from Rust on the extracting thread. */
fun interface ProgressCallback {
    fun onProgress(done: Long, total: Long)
}

/**
 * JNI bridge to the Rust crate `kalidesk-core` (rust/src/lib.rs).
 * Method names and signatures must match the exported Java_* symbols.
 */
object NativeCore {
    init {
        System.loadLibrary("kalidesk_core")
    }

    external fun nativeExtract(archive: String, dest: String, cb: ProgressCallback): Int
    external fun nativeInstallProot(nativeLibDir: String, filesDir: String): Int
    external fun nativeStartSession(rootfs: String, filesDir: String, cols: Int, rows: Int): Long
    external fun nativeStartCommand(rootfs: String, filesDir: String, script: String): Long
    external fun nativeRead(handle: Long, buf: ByteArray): Int
    external fun nativeWrite(handle: Long, buf: ByteArray): Int
    external fun nativeResize(handle: Long, cols: Int, rows: Int): Int
    external fun nativeStop(handle: Long): Int
    external fun nativeLastError(): String
    external fun nativeSessionExit(handle: Long): Int
    external fun nativeDrainLog(): String
}
