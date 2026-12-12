package com.networkrelay.app

import android.content.Context
import com.norman.webviewup.lib.source.UpgradePathSource
import java.io.File

/**
 * Unpacks the bundled Chromium WebView APK from (compressed) app assets into WebViewUpgrade's
 * private workspace, once per app version and APK size. Unlike the library's UpgradeAssetSource, the asset
 * does not have to be stored uncompressed, which roughly halves the app download, and no second
 * copy is kept. Workspaces left by older app versions are deleted.
 */
internal class BundledChromiumSource(context: Context, private val assetName: String, private val size: Long, version: Long) :
    UpgradePathSource(context, "$assetName#$version#$size") {

    // Called by prepare() only when this version has not been unpacked successfully yet.
    override fun onPrepare(params: Any?) {
        Thread({
            try {
                val target = File(apkPath)
                val workspace = target.parentFile!!
                workspace.parentFile?.listFiles()?.filter { it != workspace }?.forEach { it.deleteRecursively() }
                workspace.deleteRecursively(); workspace.mkdirs()
                val partial = File(workspace, "base.apk.part")
                context.assets.open(assetName).use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 20)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n); copied += n
                            if (size > 0) process((copied.toFloat() / size).coerceAtMost(1f))
                        }
                        output.fd.sync()
                    }
                }
                check(partial.renameTo(target)) { "Could not write $target" }
                success()
            } catch (e: Throwable) {
                error(e)
            }
        }, "chromium-unpack").start()
    }
}
