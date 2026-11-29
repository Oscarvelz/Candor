package com.oscarvelz.candor

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The AI model pack. Eight ONNX files, published as assets of the
 * models-v1 release of this app's own GitHub repo. The app downloads
 * them only when the user taps Download, verifies every file's
 * SHA-256 before it is used, and can delete the whole pack again.
 * Photos never leave the phone; only models come in.
 */
data class ModelFile(val file: String, val bytes: Long, val sha256: String, val label: String)

object Pack {
    const val ISNET = "isnet.onnx"
    const val MODNET = "modnet.onnx"
    const val MIGAN = "migan.onnx"
    const val SAM_ENC = "slimsam_encoder.onnx"
    const val SAM_DEC = "slimsam_decoder.onnx"
    const val REALESR = "realesr.onnx"
    const val YUNET = "yunet.onnx"
    const val DEPTH = "depth.onnx"

    private const val BASE = "https://github.com/Oscarvelz/Candor/releases/download/models-v1/"

    val FILES: List<ModelFile> = listOf(
        ModelFile(ISNET, 44229662L, "3b21a6706dc8d6e4ba9f5b31ebc6940f6c785b58862e27bb25daa9dd4424b87f", "Cutout, general"),
        ModelFile(MODNET, 12984781L, "25f165da9bfd30830a575f1f0490f1acd995975cb349bc02f3d79332e1fe5cf6", "Cutout, people"),
        ModelFile(MIGAN, 28079181L, "6f1f3530a1a2324b19752018ce756088b07973cda8d7d890034ace5c8a48c40b", "Remove, AI fill"),
        ModelFile(SAM_ENC, 8882165L, "cce23c7b2e5d4f330932738fb67ba518e04b0d99ccdd1cccd22a7da4e01f2971", "Tap select, encoder"),
        ModelFile(SAM_DEC, 4903810L, "cb90b279f549d2cab7fd6e20c38522438c65d84bdcca3d2a764cff7d857fdce2", "Tap select, decoder"),
        ModelFile(REALESR, 2445496L, "8dedfc4b8916f2426111561351bbd3c35d674214a3f5bc28190084cd15133a67", "Enhance, upscale"),
        ModelFile(YUNET, 232589L, "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4", "Face detection"),
        ModelFile(DEPTH, 27258801L, "fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d", "Portrait blur depth")
    )

    val TOTAL_BYTES: Long = FILES.sumOf { it.bytes }

    fun dir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }

    fun file(ctx: Context, name: String): File = File(dir(ctx), name)

    /** Present with the exact published size. The fingerprint is checked at download time. */
    fun has(ctx: Context, name: String): Boolean {
        val spec = FILES.firstOrNull { it.file == name } ?: return false
        val f = file(ctx, name)
        return f.exists() && f.length() == spec.bytes
    }

    fun readyCount(ctx: Context): Int = FILES.count { has(ctx, it.file) }

    fun allReady(ctx: Context): Boolean = readyCount(ctx) == FILES.size

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Download every missing file, in order, verifying each fingerprint
     * before keeping it. onProgress receives (label, filesDone, totalFiles,
     * overall fraction 0..1). Returns true when the whole pack is present
     * and verified at the end.
     */
    fun downloadAll(ctx: Context, onProgress: (String, Int, Int, Float) -> Unit): Boolean {
        val total = FILES.size
        var doneBytes = 0L
        FILES.forEachIndexed { idx, spec ->
            if (has(ctx, spec.file)) {
                doneBytes += spec.bytes
                onProgress(spec.label, idx + 1, total, doneBytes.toFloat() / TOTAL_BYTES)
                return@forEachIndexed
            }
            val tmp = File(dir(ctx), spec.file + ".part")
            tmp.delete()
            val conn = URL(BASE + spec.file).openConnection() as HttpURLConnection
            conn.connectTimeout = 30000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("Download failed for ${spec.label} (HTTP ${conn.responseCode})")
            }
            val md = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var fileBytes = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        fileBytes += n
                        onProgress(spec.label, idx, total, (doneBytes + fileBytes).toFloat() / TOTAL_BYTES)
                    }
                }
            }
            conn.disconnect()
            val digest = md.digest().joinToString("") { "%02x".format(it) }
            if (digest != spec.sha256 || tmp.length() != spec.bytes) {
                tmp.delete()
                throw IllegalStateException("Fingerprint mismatch for ${spec.label}; file discarded")
            }
            val dest = file(ctx, spec.file)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            doneBytes += spec.bytes
            onProgress(spec.label, idx + 1, total, doneBytes.toFloat() / TOTAL_BYTES)
        }
        return allReady(ctx)
    }

    fun deleteAll(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
        Ai.clearSessions()
    }
}
