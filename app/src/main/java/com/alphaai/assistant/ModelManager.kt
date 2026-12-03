package com.alphaai.assistant

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Downloads and tracks the GGUF model files of each character.
 * Files live in <external-files>/models (app-private, no permission needed).
 */
class ModelManager(private val context: Context, private val prefs: Prefs) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    private fun modelsDir(): File {
        val base = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        base.mkdirs()
        return base
    }

    private fun key(persona: Persona, tier: ModelCatalog.Tier) =
        "${persona.name}_${tier.id}"

    private fun localFile(persona: Persona, tier: ModelCatalog.Tier, mf: ModelCatalog.ModelFile) =
        File(modelsDir(), "${persona.name.lowercase()}_${mf.fileName}")

    /** First file of the set: for multi-part GGUF this is the loadable entry. */
    fun modelEntryFile(persona: Persona, tier: ModelCatalog.Tier): File =
        localFile(persona, tier, tier.files.first())

    fun isDownloaded(persona: Persona, tier: ModelCatalog.Tier): Boolean {
        if (!prefs.isModelDownloaded(key(persona, tier))) return false
        // Re-verify on disk: files can be cleared by the system/user.
        val ok = tier.files.all { mf ->
            val f = localFile(persona, tier, mf)
            f.exists() && f.length() == mf.sizeBytes
        }
        if (!ok) prefs.setModelDownloaded(key(persona, tier), false)
        return ok
    }

    /** The tier actually downloaded for a persona, or null. */
    fun downloadedTier(persona: Persona): ModelCatalog.Tier? =
        ModelCatalog.tiersFor(persona).firstOrNull { isDownloaded(persona, it) }

    fun freeBytes(): Long = runCatching { StatFs(modelsDir().absolutePath).availableBytes }.getOrDefault(0L)

    fun modelsSizeBytes(): Long =
        modelsDir().listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun deleteModel(persona: Persona, tier: ModelCatalog.Tier) {
        tier.files.forEach { mf ->
            localFile(persona, tier, mf).delete()
            File(localFile(persona, tier, mf).absolutePath + ".part").delete()
        }
        prefs.setModelDownloaded(key(persona, tier), false)
    }

    fun deleteAllModels() {
        modelsDir().listFiles()?.forEach { it.delete() }
        prefs.clearDownloadedModels()
    }

    fun modelsStorageUsed(): Long = modelsSizeBytes()

    /**
     * Downloads all parts of [tier] for [persona]. Calls [onProgress] on the
     * main caller's dispatcher with (bytesDone, bytesTotal). Throws on failure.
     */
    suspend fun download(
        persona: Persona,
        tier: ModelCatalog.Tier,
        onProgress: (done: Long, total: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val repo = tier.repo
        val total = tier.totalBytes
        var done = 0L
        for (mf in tier.files) {
            val target = localFile(persona, tier, mf)
            if (target.exists() && target.length() == mf.sizeBytes) {
                done += mf.sizeBytes
                onProgress(done, total)
                continue
            }
            val part = File(target.absolutePath + ".part")
            if (part.exists() && part.length() == mf.sizeBytes) {
                part.renameTo(target)
                done += mf.sizeBytes
                onProgress(done, total)
                continue
            }
            downloadFile(mf.url(repo), part, mf.sizeBytes, done, total, onProgress)
            if (part.length() != mf.sizeBytes) {
                part.delete()
                throw ModelDownloadException("Incomplete download: ${mf.fileName}")
            }
            part.renameTo(target)
            done += mf.sizeBytes
            onProgress(done, total)
        }
        prefs.setModelDownloaded(key(persona, tier), true)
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
            if (!response.isSuccessful && response.code != 206) {
                throw ModelDownloadException("HTTP ${response.code} for $url")
            }
            val body = response.body ?: throw ModelDownloadException("Empty body for $url")
            // If the server ignored our Range header, restart from scratch.
            val resumed = response.code == 206 && existing > 0
            if (!resumed && existing > 0) out.delete()
            val append = resumed
            body.byteStream().use { input ->
                FileOutputStream(out, append).use { fos ->
                    val buffer = ByteArray(256 * 1024)
                    var written = if (append) existing else 0L
                    var lastReport = 0L
                    while (true) {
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
