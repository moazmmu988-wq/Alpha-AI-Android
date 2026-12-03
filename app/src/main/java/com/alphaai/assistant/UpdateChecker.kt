package com.alphaai.assistant

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * In-app update channel: checks the GitHub releases API for a newer
 * version, downloads the APK in the background and offers one-tap install.
 * Fully automatic once a day on app start, plus a manual check in More.
 */
object UpdateChecker {

    data class Update(
        val version: String,
        val apkUrl: String,
        val notes: String,
        val sizeBytes: Long
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private const val RELEASES_API =
        "https://api.github.com/repos/moazmmu988-wq/Alpha-AI-Android/releases/latest"

    /** Returns the latest published update, or null when none/unreachable. */
    suspend fun check(currentVersion: String): Update? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(RELEASES_API)
                .header("Accept", "application/vnd.github+json").build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val json = JSONObject(resp.body?.string() ?: return@runCatching null)
                val tag = json.optString("tag_name").removePrefix("v").trim()
                if (tag.isEmpty() || !isNewer(tag, currentVersion)) return@runCatching null
                val assets = json.optJSONArray("assets") ?: return@runCatching null
                var url: String? = null
                var size = 0L
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) {
                        url = a.optString("browser_download_url")
                        size = a.optLong("size")
                        break
                    }
                }
                val apkUrl = url ?: return@runCatching null
                Update(tag, apkUrl, json.optString("body").take(400), size)
            }
        }.getOrNull()
    }

    /** Numeric semver compare: "4.10" > "4.2". Ignores suffixes. */
    fun isNewer(latest: String, current: String): Boolean {
        fun parts(v: String) = v.split(Regex("[^0-9]+"))
            .filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: 0 }
        val a = parts(latest)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * Downloads the APK with the system DownloadManager into the app's
     * external files dir, then fires the install intent when it lands.
     */
    fun downloadAndInstall(context: Context, update: Update) {
        val appContext = context.applicationContext
        val dest = File(appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AlphaAI-update.apk")
        dest.delete()
        val request = DownloadManager.Request(Uri.parse(update.apkUrl))
            .setTitle("Alpha AI ${update.version}")
            .setDescription("Downloading update…")
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            .setDestinationUri(Uri.fromFile(dest))
            .setAllowedOverMetered(true)
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = dm.enqueue(request)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { appContext.unregisterReceiver(this) }
                installApk(appContext, dest)
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            appContext, receiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    /**
     * SHA-256 of the certificate our releases are signed with. An update that
     * is not signed by this key is refused before the installer sees it, so a
     * hijacked download or a swapped release asset cannot be installed.
     */
    private const val RELEASE_CERT_SHA256 =
        "FA14E842EA648276F2757F475D1052648EA02B63318F66EAF7E0DDCF4D9B1A7A"

    /** True when [file] is an APK signed with the release key. */
    private fun isSignedByReleaseKey(context: Context, file: File): Boolean = runCatching {
        val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: return@runCatching false
        val signers = info.signingInfo?.apkContentsSigners ?: return@runCatching false
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val hex = digest.digest(signers[0].toByteArray()).joinToString("") { "%02X".format(it) }
        hex.equals(RELEASE_CERT_SHA256, ignoreCase = true)
    }.getOrDefault(false)

    private fun installApk(context: Context, file: File) {
        if (!file.exists() || file.length() < 1_000_000L) return
        if (!isSignedByReleaseKey(context, file)) {
            // Never install something that is not our own build
            android.widget.Toast.makeText(
                context,
                "التحديث مرفوض: التوقيع مش بتاع Alpha AI. امسح الملف وجرب تاني.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            runCatching { file.delete() }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        }
    }
}
