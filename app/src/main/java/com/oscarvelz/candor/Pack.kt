package com.oscarvelz.candor

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The AI model pack: ONNX files kept in this app's own GitHub repo
 * (see the two addresses below). The everyday set runs every tool; the
 * best-quality set adds slower, stronger engines for the cutout, noise and
 * enlarging, and the tools use them by themselves once present. It downloads
 * only when the user taps Download, verifies every file's
 * SHA-256 before it is used, and can delete the whole pack again.
 * Photos never leave the phone; only models come in.
 */
data class ModelFile(val file: String, val bytes: Long, val sha256: String, val label: String, val home: String = Pack.V2, val parts: LongArray = longArrayOf(bytes))

object Pack {
    const val ISNET = "isnet.onnx"
    const val MODNET = "modnet.onnx"
    const val LAMA = "lama.onnx"
    const val SAM_ENC = "sam21s_encoder.onnx"
    const val SAM_DEC = "sam21s_decoder.onnx"
    const val REALESR = "realesr.onnx"
    const val YUNET = "yunet.onnx"
    const val DEPTH = "depth_v2s.onnx"
    const val NAFNET = "nafnet.onnx"
    const val BIREF = "birefnet_lite.onnx"
    const val PLKSR = "realplksr.onnx"
    const val SCUNET = "scunet.onnx"

    // Where the files live. V2 is one exact commit of the engines-v2 branch, so what is
    // fetched can never change; moving the files to a release means changing this line only.
    const val V1 = "https://github.com/Oscarvelz/Candor/releases/download/models-v1/"
    const val V2 = "https://raw.githubusercontent.com/Oscarvelz/Candor/e745c290791d43cbabc9cb54b6c67b7dfcd5a7cf/"

    /** Everyday set: every AI tool works with these. */
    val FILES: List<ModelFile> = listOf(
        ModelFile(ISNET, 44229662L, "3b21a6706dc8d6e4ba9f5b31ebc6940f6c785b58862e27bb25daa9dd4424b87f", "Cutout, quick", V1),
        ModelFile(MODNET, 12984781L, "25f165da9bfd30830a575f1f0490f1acd995975cb349bc02f3d79332e1fe5cf6", "Cutout, people", V1),
        ModelFile(REALESR, 2445496L, "8dedfc4b8916f2426111561351bbd3c35d674214a3f5bc28190084cd15133a67", "Enlarge, quick", V1),
        ModelFile(YUNET, 232589L, "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4", "Face detection", V1),
        ModelFile(SAM_ENC, 69425710L, "aa36302af8072cea910a52008b7840a37eb38e9c3cda58e66c5acd2ff39c6fd1", "Select, reading the photo"),
        ModelFile(SAM_DEC, 8399812L, "2eb04c83ecb76473c92a207d250ab6c9c1d7cb7b58516b1b9795b9dacb2085a9", "Select, answering the taps"),
        ModelFile(LAMA, 105948385L, "6ca879a760b5311de550d5967ea34b20fc45fc60db1499409d205a35f197b300", "Remove", V2, longArrayOf(60_000_000L, 45_948_385L)),
        ModelFile(DEPTH, 49782518L, "eb93ea702058e5d0f2ac042f685d83dc8fc486bc80b1c5169f1a650d74c4039d", "Portrait blur"),
        ModelFile(NAFNET, 59274042L, "b8c1df72435d85bfa1cd4ae72ee33e47959e5626bce5f98ebf6653c51eb53ccc", "Noise, quick")
    )

    /** Stronger and slower engines, fetched only if asked for. */
    val BEST: List<ModelFile> = listOf(
        ModelFile(BIREF, 93369028L, "9fdf0ff488c443c2f6cbc025f8c2ee128fb93915485da487031ee1434e3513be", "Cutout, best"),
        ModelFile(SCUNET, 59635659L, "91d91e14a611e03663e87419eff82da4d60fd76c414defbf3a1031ae09fa7318", "Noise, best"),
        ModelFile(PLKSR, 15111182L, "4084fe7ee43994086f9b3a48af874c0b55f536c0d36565df8b1b5bcd14879c5f", "Enlarge, best")
    )

    private val ALL = FILES + BEST

    fun megabytes(set: List<ModelFile>): Int = Math.round(set.sumOf { it.bytes } / 1_000_000f)

    fun dir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }

    fun file(ctx: Context, name: String): File = File(dir(ctx), name)

    /** Present with the exact published size. The fingerprint is checked at download time. */
    fun has(ctx: Context, name: String): Boolean {
        val spec = ALL.firstOrNull { it.file == name } ?: return false
        val f = file(ctx, name)
        return f.exists() && f.length() == spec.bytes
    }

    fun readyCount(ctx: Context, set: List<ModelFile> = FILES): Int = set.count { has(ctx, it.file) }

    fun allReady(ctx: Context, set: List<ModelFile> = FILES): Boolean = readyCount(ctx, set) == set.size

    /** Files of an older pack that nothing reads any more. */
    private fun sweep(ctx: Context) { val names = ALL.map { it.file }.toSet(); dir(ctx).listFiles()?.forEach { if (it.name.removeSuffix(".part") !in names) it.delete() } }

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

    /** What is still to come of [set], counting what an interrupted download already brought. */
    fun missing(ctx: Context, set: List<ModelFile>): Int = Math.round(set.filter { !has(ctx, it.file) }.sumOf { it.bytes - half(ctx, it).length().coerceAtMost(it.bytes) } / 1_000_000f)

    private fun half(ctx: Context, f: ModelFile) = File(dir(ctx), f.file + ".part")

    /**
     * Fetch every missing file of [set], in order, checking each fingerprint
     * before keeping it. What arrived before a cut stays on the phone and the
     * next try goes on from there. [onProgress] hears (label, files done, all
     * files, overall 0..1). True when the whole set is present at the end.
     */
    fun download(ctx: Context, set: List<ModelFile>, onProgress: (String, Int, Int, Float) -> Unit): Boolean {
        sweep(ctx)
        val total = set.size; val all = set.sumOf { it.bytes }.toFloat()
        var done = 0L
        set.forEachIndexed { idx, spec ->
            if (!has(ctx, spec.file)) {
                val tmp = half(ctx, spec)
                fetch(spec, tmp) { onProgress(spec.label, idx, total, (done + it) / all) }
                if (tmp.length() != spec.bytes || sha256(tmp) != spec.sha256) { tmp.delete(); throw IllegalStateException("Fingerprint mismatch for ${spec.label}; file discarded") }
                val dest = file(ctx, spec.file)
                if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            }
            done += spec.bytes
            onProgress(spec.label, idx + 1, total, done / all)
        }
        return allReady(ctx, set)
    }

    private fun fetch(spec: ModelFile, tmp: File, onBytes: (Long) -> Unit) {
        if (tmp.length() > spec.bytes) tmp.delete()
        var tries = 0; val buf = ByteArray(1 shl 16)
        while (tmp.length() < spec.bytes) {
            val have = tmp.length()
            // A file too large for one piece lies in several, end to end.
            var k = 0; var start = 0L
            while (have >= start + spec.parts[k]) start += spec.parts[k++]
            val name = if (spec.parts.size == 1) spec.file else "${spec.file}.part$k"
            val conn = URL(spec.home + name).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 30000; conn.readTimeout = 60000
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (have > start) conn.setRequestProperty("Range", "bytes=${have - start}-")
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("Download failed for ${spec.label} (HTTP $code)")
                // A server that ignores the range sends the piece whole: drop what we had of it.
                if (have > start && code != 206) java.io.RandomAccessFile(tmp, "rw").use { it.setLength(start) }
                var left = start + spec.parts[k] - tmp.length()
                conn.inputStream.use { i -> FileOutputStream(tmp, true).use { o ->
                    while (left > 0) { val n = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) throw java.io.IOException("cut short"); o.write(buf, 0, n); left -= n; onBytes(start + spec.parts[k] - left) } } }
                tries = 0
            } catch (e: java.io.IOException) {
                if (tmp.length() > have) tries = 0
                if (++tries >= 4) throw java.io.IOException("The connection was lost. What arrived is kept; try again to go on.")
                Thread.sleep(800L * tries)
            } finally { conn.disconnect() }
        }
    }

    fun deleteAll(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
        Ai.clearSessions()
    }
}
