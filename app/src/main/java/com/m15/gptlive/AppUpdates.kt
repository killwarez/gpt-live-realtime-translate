package com.m15.gptlive

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val REPO = "killwarez/gpt-live-realtime-translate"
private const val MAX_SIZE = 150L * 1024 * 1024

internal data class ReleaseApk(val code: Long, val url: String, val size: Long, val digest: String)

internal fun latestApk(json: JSONObject, installed: Long): ReleaseApk? {
    if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
    val assets = json.getJSONArray("assets")
    return (0 until assets.length()).mapNotNull { i ->
        val asset = assets.getJSONObject(i)
        val name = asset.optString("name")
        val code = Regex("""GPT-Live-([0-9]+)\.apk""").matchEntire(name)
            ?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
        val url = asset.optString("browser_download_url")
        val size = asset.optLong("size")
        val digest = asset.optString("digest")
        if (code <= installed || size !in 1..MAX_SIZE ||
            !url.startsWith("https://github.com/$REPO/releases/download/") ||
            !url.endsWith("/$name") || !digest.matches(Regex("sha256:[a-f0-9]{64}"))
        ) return@mapNotNull null
        ReleaseApk(code, url, size, digest)
    }.maxByOrNull { it.code }
}

internal data class ReadyUpdate(val file: File, val version: String)

internal object AppUpdates {
    private val http = OkHttpClient.Builder().followSslRedirects(false)
        .callTimeout(3, TimeUnit.MINUTES).build()

    private fun <T> get(url: String, read: (ResponseBody) -> T): T {
        val request = Request.Builder().url(url).header("User-Agent", "GPT-Live-Android").build()
        return http.newCall(request).execute().use {
            check(it.isSuccessful) { "HTTP ${it.code}" }
            read(checkNotNull(it.body))
        }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28) {
        signingInfo?.apkContentsSigners
    } else signatures

    @Suppress("DEPRECATION")
    @Synchronized
    fun checkForUpdate(context: Context): ReadyUpdate? {
        try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                else PackageManager.GET_SIGNATURES
            val current = pm.getPackageInfo(context.packageName, flags)
            val code = PackageInfoCompat.getLongVersionCode(current)
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.filter { it.nameWithoutExtension.toLongOrNull()?.let { n -> n <= code } == true }
                ?.forEach { it.delete() }
            val apk = get("https://api.github.com/repos/$REPO/releases/latest") {
                latestApk(JSONObject(it.string()), code)
            } ?: return null
            val file = File(dir, "${apk.code}.apk")
            dir.listFiles()?.filter { it != file }?.forEach { it.delete() }
            if (!apk.matches(file)) {
                file.delete()
                val temp = File(dir, "download.part")
                try {
                    get(apk.url) { body ->
                        temp.outputStream().use { out ->
                            val input = body.byteStream()
                            val buffer = ByteArray(65536)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= apk.size)
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                    check(apk.matches(temp) && temp.renameTo(file))
                } finally {
                    temp.delete()
                }
            }
            val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags)
            val trusted = current.signers()?.toSet()
            if (candidate == null || candidate.packageName != current.packageName ||
                PackageInfoCompat.getLongVersionCode(candidate) != apk.code ||
                trusted.isNullOrEmpty() || candidate.signers()?.toSet() != trusted
            ) {
                file.delete()
                return null
            }
            return ReadyUpdate(file, candidate.versionName ?: apk.code.toString())
        } catch (e: Exception) {
            Log.w("AppUpdates", "Не удалось проверить или загрузить обновление", e)
            return null
        }
    }
}

internal fun ReleaseApk.matches(file: File): Boolean {
    if (!file.isFile || file.length() != size) return false
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return digest == "sha256:" + hash.digest().joinToString("") { "%02x".format(it) }
}
