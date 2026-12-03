package com.alphaai.assistant

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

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
            downloadFile(part.url(repo), partFile, part.sizeBytes, done, total, onProgress)
            if (partFile.length() != part.sizeBytes) {
                throw ModelDownloadException("Incomplete download: ${part.path}")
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

    private fun downloadFile(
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
