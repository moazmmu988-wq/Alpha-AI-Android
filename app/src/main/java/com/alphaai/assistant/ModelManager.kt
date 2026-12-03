package com.alphaai.assistant

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Downloads and verifies on-device assets: the 4 chat models (ids m0..m3)
 * and the neural voice pack (ModelCatalog.VOICE_ID). Files live in the
 * app-private external files dir; every part is resumable via HTTP Range
 * and verified against its exact byte size from the catalog.
 */
class ModelManager(private val context: Context, private val prefs: Prefs) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    private fun baseDir(): File {
        val base = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        base.mkdirs()
        return base
    }

    fun targetLabel(targetId: String): String =
        ModelCatalog.modelById(targetId)?.displayName ?: ModelCatalog.VOICE_NAME

    fun targetTotalBytes(targetId: String): Long =
        ModelCatalog.modelById(targetId)?.totalBytes ?: ModelCatalog.VOICE_TOTAL_BYTES

    private fun partsFor(targetId: String): Pair<String, List<ModelCatalog.Part>> {
        val model = ModelCatalog.modelById(targetId)
        return if (model != null) model.repo to model.parts
        else ModelCatalog.VOICE_REPO to ModelCatalog.VOICE_PARTS
    }

    private fun localFile(targetId: String, partPath: String): File =
        File(baseDir(), "$targetId/$partPath")

    /** Loadable entry file of a chat model (the single GGUF). */
    fun modelFile(modelId: String): File =
        localFile(modelId, ModelCatalog.modelById(modelId)!!.parts.first().path)

    /** Directory that holds the downloaded voice pack. */
    fun voiceDir(): File = File(baseDir(), ModelCatalog.VOICE_ID)

    fun isDownloaded(targetId: String): Boolean {
        if (!prefs.isModelDownloaded(targetId)) return false
        val ok = partsFor(targetId).second.all { part ->
            val f = localFile(targetId, part.path)
            f.exists() && f.length() == part.sizeBytes
        }
        if (!ok) prefs.setModelDownloaded(targetId, false)
        return ok
    }

    /** The currently active chat model if it is actually on disk. */
    fun activeModel(): ModelCatalog.LocalModel? {
        val id = prefs.activeModelId ?: return null
        val model = ModelCatalog.modelById(id) ?: return null
        return if (isDownloaded(id)) model else null
    }

    /** Any downloaded chat model (used when the active one was deleted). */
    fun anyDownloadedModel(): ModelCatalog.LocalModel? =
        ModelCatalog.MODELS.firstOrNull { isDownloaded(it.id) }

    fun freeBytes(): Long =
        runCatching { StatFs(baseDir().absolutePath).availableBytes }.getOrDefault(0L)

    fun storageUsedBytes(): Long =
        baseDir().walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun deleteTarget(targetId: String) {
        File(baseDir(), targetId).deleteRecursively()
        prefs.setModelDownloaded(targetId, false)
        if (prefs.activeModelId == targetId) prefs.activeModelId = null
    }

    fun deleteAllModels() {
        baseDir().deleteRecursively()
        prefs.clearDownloadedModels()
        prefs.activeModelId = null
    }

    /**
     * Downloads every part of [targetId], resuming partial files. Calls
     * [onProgress] with (bytesDone, bytesTotal). Throws on failure.
     */
    suspend fun download(
        targetId: String,
        onProgress: (done: Long, total: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val (repo, parts) = partsFor(targetId)
        val total = parts.sumOf { it.sizeBytes }
        var done = 0L
        for (part in parts) {
            val target = localFile(targetId, part.path)
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() == part.sizeBytes) {
                done += part.sizeBytes
                onProgress(done, total)
                continue
            }
            val partFile = File(target.absolutePath + ".part")
            if (partFile.exists() && partFile.length() == part.sizeBytes) {
                partFile.renameTo(target)
                done += part.sizeBytes
                onProgress(done, total)
                continue
            }
            downloadParallel(part.url(repo), partFile, part.sizeBytes, done, total, onProgress)
            if (partFile.length() != part.sizeBytes) {
                throw ModelDownloadException("Incomplete download: ${part.path}")
            }
            // Integrity: a published SHA-256 must match before we trust it
            if (part.sha256.isNotBlank()) {
                val actual = sha256Of(partFile)
                if (!actual.equals(part.sha256, ignoreCase = true)) {
                    partFile.delete()
                    throw ModelDownloadException(
                        "Integrity check failed for ${part.path} - the file does not " +
                            "match the published SHA-256. Nothing was installed; please retry."
                    )
                }
            }
            partFile.renameTo(target)
            done += part.sizeBytes
            onProgress(done, total)
        }
        // Chat models: verify the file really is a GGUF before calling it
        // downloaded (a truncated/error-page download must not reach the engine).
        if (ModelCatalog.modelById(targetId) != null && !verifyGguf(targetId)) {
            deleteTarget(targetId)
            throw ModelDownloadException("Downloaded file is not a valid GGUF model - please retry")
        }
        prefs.setModelDownloaded(targetId, true)
    }

    /** Public health check: true when the model file passes the GGUF check. */
    fun isModelHealthy(targetId: String): Boolean =
        ModelCatalog.modelById(targetId) == null || verifyGguf(targetId)

    /**
     * Marks a corrupt model as not-downloaded so the engine never loads it,
     * and clears it from the active slot if it was active. The file stays on
     * disk until the user deletes it (Delete + Download = repair path).
     */
    fun setModelBroken(targetId: String) {
        prefs.setModelDownloaded(targetId, false)
        if (prefs.activeModelId == targetId) prefs.activeModelId = null
    }

    /** Checks the GGUF magic bytes at the start of the model file. */
    private fun verifyGguf(targetId: String): Boolean = runCatching {
        val file = modelFile(targetId)
        if (!file.exists() || file.length() < 4) return false
        file.inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == 4 &&
                magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    /** Deletes leftover .part files from interrupted downloads; returns freed bytes. */
    fun cleanupPartials(): Long {
        var freed = 0L
        baseDir().walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.forEach {
            freed += it.length()
            it.delete()
        }
        return freed
    }

    /**
     * Parallel, resumable download. Hugging Face supports HTTP ranges, so a
     * big model is fetched over several connections at once - typically 3-6x
     * faster on a phone line than a single stream. Each segment records how
     * far it got in a small sidecar file, so an interrupted download resumes
     * from the exact byte of every segment, not from the start.
     */
    private suspend fun downloadParallel(
        url: String,
        out: File,
        expected: Long,
        baseDone: Long,
        total: Long,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val segments = when {
            expected >= 1_000_000_000L -> 8
            expected >= 300_000_000L -> 6
            expected >= 50_000_000L -> 4
            else -> 1
        }
        if (segments == 1) {
            downloadSingle(url, out, expected, baseDone, total, onProgress)
            return
        }
        val segSize = (expected + segments - 1) / segments
        val metaFile = File(out.absolutePath + ".segments")
        // Reuse progress only when the target file is exactly the expected size
        if (!out.exists() || out.length() != expected) {
            out.parentFile?.mkdirs()
            RandomAccessFile(out, "rw").use { it.setLength(expected) }
            metaFile.delete()
        }
        val done = LongArray(segments) { 0L }
        if (metaFile.exists()) {
            runCatching {
                metaFile.readText().split(",").forEachIndexed { i, v ->
                    if (i < segments) done[i] = v.trim().toLongOrNull() ?: 0L
                }
            }
        }
        val written = AtomicLong(done.sum())
        var lastReport = written.get()
        fun persist() = runCatching {
            metaFile.writeText(done.joinToString(","))
        }

        // Probe once: if the server refuses ranges, fall back to one stream.
        val probeStart = (0 until segments).firstOrNull { done[it] < segmentLength(it, segSize, expected) } ?: 0
        val probe = client.newCall(
            Request.Builder().url(url)
                .header("Range", "bytes=${probeStart * segSize}-${probeStart * segSize + 1}")
                .build()
        ).execute()
        val rangesOk = probe.code == 206
        probe.close()
        if (!rangesOk) {
            metaFile.delete()
            out.delete()
            downloadSingle(url, out, expected, baseDone, total, onProgress)
            return
        }

        coroutineScope {
            (0 until segments).map { i ->
                async(Dispatchers.IO) {
                    val start = i * segSize
                    val end = minOf(start + segSize, expected) - 1
                    if (end < start) return@async
                    var offset = start + done[i]
                    if (offset > end) return@async
                    while (offset <= end) {
                        if (DownloadBus.isCancelRequested()) {
                            persist()
                            throw ModelDownloadException("Cancelled by user")
                        }
                        val req = Request.Builder().url(url)
                            .header("Range", "bytes=$offset-$end")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (resp.code != 206 && resp.code != 200) {
                                throw ModelDownloadException("HTTP ${resp.code} for segment $i")
                            }
                            val body = resp.body ?: throw ModelDownloadException("Empty body")
                            RandomAccessFile(out, "rw").use { raf ->
                                raf.seek(offset)
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(256 * 1024)
                                    while (offset <= end) {
                                        if (DownloadBus.isCancelRequested()) {
                                            persist()
                                            throw ModelDownloadException("Cancelled by user")
                                        }
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        val allowed = minOf(read.toLong(), end - offset + 1).toInt()
                                        raf.write(buffer, 0, allowed)
                                        offset += allowed
                                        done[i] = offset - start
                                        val now = written.addAndGet(allowed.toLong())
                                        if (now - lastReport > 2 * 1024 * 1024 || now >= expected) {
                                            lastReport = now
                                            persist()
                                            onProgress(baseDone + now, total)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        persist()
        metaFile.delete()
        if (out.length() != expected) {
            throw ModelDownloadException("Incomplete download after segments")
        }
        onProgress(baseDone + expected, total)
    }

    /** Streaming SHA-256 of a file (no full read into memory). */
    private fun sha256Of(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun segmentLength(i: Int, segSize: Long, expected: Long): Long {
        val start = i * segSize
        val end = minOf(start + segSize, expected)
        return (end - start).coerceAtLeast(0)
    }

    private fun downloadSingle(
        url: String,
        out: File,
        expected: Long,
        baseDone: Long,
        total: Long,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val existing = if (out.exists()) out.length() else 0L
        val requestBuilder = Request.Builder().url(url)
        if (existing in 1 until expected) {
            requestBuilder.header("Range", "bytes=$existing-")
        } else if (existing >= expected) {
            out.delete()
        }
        val request = requestBuilder.build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ModelDownloadException("HTTP ${response.code} for $url")
            }
            val body = response.body ?: throw ModelDownloadException("Empty body for $url")
            // If the server ignored our Range header (200 instead of 206),
            // restart the file from scratch.
            val resumed = response.code == 206 && existing > 0
            if (!resumed && existing > 0) out.delete()
            body.byteStream().use { input ->
                FileOutputStream(out, resumed).use { fos ->
                    val buffer = ByteArray(256 * 1024)
                    var written = if (resumed) existing else 0L
                    var lastReport = 0L
                    while (true) {
                        if (DownloadBus.isCancelRequested()) {
                            throw ModelDownloadException("Cancelled by user")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        fos.write(buffer, 0, read)
                        written += read
                        if (written - lastReport > 2 * 1024 * 1024 || written == expected) {
                            lastReport = written
                            onProgress(baseDone + written, total)
                        }
                    }
                    fos.flush()
                }
            }
        }
    }
}

class ModelDownloadException(message: String) : Exception(message)
