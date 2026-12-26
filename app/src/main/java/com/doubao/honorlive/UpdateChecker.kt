package com.doubao.honorlive

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

internal data class UpdateInfo(
    val tagName: String,
    val versionCode: Int?,
    val versionName: String,
    val releaseName: String,
    val releaseNotes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkName: String?,
)

internal data class UpdateCheckOutcome(
    val info: UpdateInfo? = null,
    val available: Boolean = false,
    val error: String? = null,
)

/** 从 GitHub Release 检查新版本并交给系统 DownloadManager 下载 APK */
internal object UpdateChecker {
    private const val REPO = "SFour1977/io.github.sfour1977.honorlive"
    private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val WEB_LATEST = "https://github.com/$REPO/releases/latest"
    private const val WEB_TAG_PREFIX = "https://github.com/$REPO/releases/tag/"
    private const val WEB_ASSETS_PREFIX = "https://github.com/$REPO/releases/expanded_assets/"

    fun checkForUpdate(): UpdateCheckOutcome {
        val errors = mutableListOf<String>()
        var info: UpdateInfo? = null
        try {
            info = fetchFromApi()
        } catch (t: Throwable) {
            errors += "API: ${t.message ?: t.javaClass.simpleName}"
            try {
                info = fetchFromWeb()
            } catch (t2: Throwable) {
                errors += "网页: ${t2.message ?: t2.javaClass.simpleName}"
            }
        }
        if (info == null) {
            return UpdateCheckOutcome(error = errors.joinToString("；").ifBlank { "网络异常" })
        }
        return UpdateCheckOutcome(info = info, available = isNewer(info))
    }

    /** 返回保存到的相对路径（Download/HonorLockLive/...） */
    fun download(context: Context, info: UpdateInfo): String {
        val url = info.apkUrl ?: throw IllegalStateException("该 Release 没有可下载的 APK 资源")
        val rawName = info.apkName?.takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: "HonorLockIsland-${info.versionName}.apk"
        val safeName = rawName.replace(Regex("""[\\/:*?"<>|]"""), "_")
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("荣耀锁屏实况窗 ${info.versionName}")
            .setDescription("正在下载新版本 APK")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                "HonorLockLive/$safeName"
            )
        dm.enqueue(request)
        return "Download/HonorLockLive/$safeName"
    }

    private fun fetchFromApi(): UpdateInfo {
        val conn = open(API_LATEST, accept = "application/vnd.github+json")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(body)
            val tag = root.optString("tag_name").trim()
            if (tag.isEmpty()) throw IOException("Release 缺少 tag_name")
            val parsed = parseTag(tag)
            var apkName: String? = null
            var apkUrl: String? = null
            val assets = root.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    val url = a.optString("browser_download_url")
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                        if (apkUrl == null) {
                            apkName = name
                            apkUrl = url
                        }
                        if (name.contains(parsed.second, ignoreCase = true)) {
                            apkName = name
                            apkUrl = url
                            break
                        }
                    }
                }
            }
            return UpdateInfo(
                tagName = tag,
                versionCode = parsed.first,
                versionName = parsed.second,
                releaseName = root.optString("name").ifBlank { tag },
                releaseNotes = root.optString("body").trim(),
                pageUrl = root.optString("html_url").ifBlank { WEB_TAG_PREFIX + tag },
                apkUrl = apkUrl,
                apkName = apkName,
            )
        } finally {
            conn.disconnect()
        }
    }

    /** API 被限流时走公开 Releases 页面兜底，不依赖 GitHub API 配额 */
    private fun fetchFromWeb(): UpdateInfo {
        val tag = resolveLatestTagFromWeb()
        val parsed = parseTag(tag)
        val expanded = httpGet(WEB_ASSETS_PREFIX + Uri.encode(tag), accept = "text/html")
        val regex = Regex("""href="([^"]*/releases/download/[^"]+\.apk)"""", RegexOption.IGNORE_CASE)
        val path = regex.find(expanded)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
        val apkUrl = path?.let { if (it.startsWith("http")) it else "https://github.com$it" }
        val apkName = apkUrl?.substringAfterLast('/')?.let {
            try { URLDecoder.decode(it, "UTF-8") } catch (_: Throwable) { it }
        }
        return UpdateInfo(
            tagName = tag,
            versionCode = parsed.first,
            versionName = parsed.second,
            releaseName = tag,
            releaseNotes = "",
            pageUrl = WEB_TAG_PREFIX + tag,
            apkUrl = apkUrl,
            apkName = apkName,
        )
    }

    private fun resolveLatestTagFromWeb(): String {
        val conn = open(WEB_LATEST, accept = "text/html", followRedirects = false)
        try {
            val code = conn.responseCode
            val location = conn.getHeaderField("Location") ?: conn.getHeaderField("location")
            if (code in 300..399 && !location.isNullOrBlank()) {
                val raw = location.substringAfterLast("/releases/tag/").substringBefore('?').trimEnd('/')
                if (raw.isNotBlank()) {
                    return try { URLDecoder.decode(raw, "UTF-8") } catch (_: Throwable) { raw }
                }
            }
            throw IOException("无法解析最新 Release（HTTP $code）")
        } finally {
            conn.disconnect()
        }
    }

    private fun parseTag(tag: String): Pair<Int?, String> {
        val clean = tag.trim()
        val dash = clean.indexOf('-')
        val leading = if (dash > 0) clean.substring(0, dash).toIntOrNull() else clean.toIntOrNull()
        val name = if (leading != null && dash > 0) {
            clean.substring(dash + 1)
        } else {
            clean.removePrefix("v").ifBlank { clean }
        }
        return leading to name.ifBlank { clean }
    }

    private fun isNewer(info: UpdateInfo): Boolean {
        val latestCode = info.versionCode
        if (latestCode != null) return latestCode > BuildConfig.VERSION_CODE
        return compareVersionParts(info.versionName, BuildConfig.VERSION_NAME) > 0
    }

    private fun compareVersionParts(a: String, b: String): Int {
        val pa = versionParts(a)
        val pb = versionParts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun versionParts(v: String): List<Int> =
        Regex("""\d+""").findAll(v).mapNotNull { it.value.toIntOrNull() }.toList()

    private fun httpGet(url: String, accept: String): String {
        val conn = open(url, accept = accept)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(
        url: String,
        accept: String = "application/vnd.github+json",
        followRedirects: Boolean = true,
    ): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = followRedirects
        conn.setRequestProperty("User-Agent", "HonorLockIsland/${BuildConfig.VERSION_NAME} (Android)")
        conn.setRequestProperty("Accept", accept)
        return conn
    }
}
