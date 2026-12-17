package com.kalidesk.app.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed interface InstallState {
    data object Idle : InstallState
    data class Copying(val done: Long, val total: Long) : InstallState
    data class Extracting(val done: Long, val total: Long) : InstallState
    data object Installing : InstallState
    data object Done : InstallState
    data class Failed(val message: String) : InstallState
}

class Installer(private val ctx: Context) {
    private val filesDir: File = ctx.filesDir
    val rootfsDir: File = File(filesDir, "rootfs")
    val archiveFile: File = File(filesDir, "rootfs.tar.xz")

    fun isInstalled(): Boolean =
        File(rootfsDir, "etc/os-release").exists() &&
            File(rootfsDir, "bin/bash").exists() &&
            File(filesDir, "usr/bin/proot").exists()

    fun isDesktopInstalled(): Boolean =
        isInstalled() && File(rootfsDir, "root/.kalidesk-desktop").exists()

    /** Copies the SAF-selected archive into app storage, extracts it, installs proot. */
    suspend fun installFromUri(uri: Uri, onState: (InstallState) -> Unit) = withContext(Dispatchers.IO) {
        try {
            onState(InstallState.Copying(0L, querySize(uri)))
            copyUri(uri) { done, total -> onState(InstallState.Copying(done, total)) }

            if (rootfsDir.exists()) rootfsDir.deleteRecursively()
            if (!rootfsDir.mkdirs()) error("cannot create ${rootfsDir.absolutePath}")

            val archiveLen = archiveFile.length()
            onState(InstallState.Extracting(0L, archiveLen))
            var lastReport = 0L
            val rc = NativeCore.nativeExtract(
                archiveFile.absolutePath,
                rootfsDir.absolutePath,
                ProgressCallback { done, total ->
                    if (done - lastReport >= 512 * 1024 || done >= total) {
                        lastReport = done
                        onState(InstallState.Extracting(done, total))
                    }
                }
            )
            if (rc != 0) error("extract failed (code $rc): ${NativeCore.nativeLastError()}")
            if (!File(rootfsDir, "etc/os-release").exists()) {
                error("archive extracted but has no etc/os-release - is it an arm64 Linux rootfs?")
            }

            onState(InstallState.Installing)
            val ins = NativeCore.nativeInstallProot(
                ctx.applicationInfo.nativeLibraryDir,
                filesDir.absolutePath
            )
            if (ins != 0) error("proot install failed (code $ins): ${NativeCore.nativeLastError()}")

            archiveFile.delete()
            onState(InstallState.Done)
        } catch (t: Throwable) {
            onState(InstallState.Failed(t.message ?: t.javaClass.simpleName))
        }
    }

    private fun copyUri(uri: Uri, onProgress: (Long, Long) -> Unit) {
        val total = querySize(uri)
        var last = 0L
        val input = ctx.contentResolver.openInputStream(uri) ?: error("cannot open the selected file")
        input.use { inp ->
            archiveFile.outputStream().use { out ->
                val buf = ByteArray(1 shl 20)
                var done = 0L
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done - last >= (1 shl 20)) {
                        last = done
                        onProgress(done, total)
                    }
                }
                onProgress(done, total)
            }
        }
    }

    private fun querySize(uri: Uri): Long = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }
}
