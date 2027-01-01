package top.wxip.gpslink.core

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * 自更新检查（启动自动检测 / 后台定时提醒 / 手动检查共用）。
 *
 * 数据源与手动检查一致：读取官网 `update-log.txt` 头部的「最新版本 / 安装包」；
 * 只有远端版本大于当前版本且未被用户「跳过此版本」时 [Result.needUpdate] 才为 true。
 * 跳过的 tag 与通知去重记录保存在 `update` 偏好文件（与界面「跳过此版本」共用）。
 */
object UpdateChecker {
    private const val BASE_URL = "https://gps.iqiq.cn/download"
    private const val UA = "GNSS-Link-Updater/1.3.0"
    private const val PREFS = "update"
    private const val KEY_SKIPPED = "skipped_tag"
    private const val KEY_NOTIFIED = "notified_tag"

    data class Result(
        val ok: Boolean,
        val tag: String,
        val latest: String,
        val current: String,
        val size: Long,
        val apkName: String,
        val notes: String,
        val skipped: Boolean,
        val needUpdate: Boolean
    )

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (_: Throwable) {
        "0"
    }

    fun skippedTag(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SKIPPED, "") ?: ""

    fun skip(ctx: Context, tag: String) {
        if (tag.isBlank()) return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SKIPPED, tag).apply()
    }

    fun lastNotifiedTag(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_NOTIFIED, "") ?: ""

    fun markNotified(ctx: Context, tag: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_NOTIFIED, tag).apply()
    }

    /** 版本号逐段比较（1.5.10 > 1.5.9） */
    fun newerVersion(remote: String, current: String): Boolean {
        val numbers = { text: String ->
            Regex("(\\d+)").findAll(text).map { it.value.toIntOrNull() ?: 0 }.toList()
        }
        val a = numbers(remote)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 从更新日志正文里截出某个版本的说明段落，找不到返回空串 */
    fun extractNotes(log: String, version: String): String {
        val lines = log.lines()
        val start = lines.indexOfFirst { l -> Regex("^##\\s*v?$version\\b").containsMatchIn(l.trim()) }
        if (start < 0) return ""
        return lines.drop(start + 1)
            .takeWhile { l -> !Regex("^##\\s*v?\\d").containsMatchIn(l.trim()) }
            .joinToString("\n")
            .trim()
    }

    private fun open(url: String, readTimeout: Int = 20000, method: String = "GET"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12000
            this.readTimeout = readTimeout
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Pragma", "no-cache")
            instanceFollowRedirects = true
        }

    /** 检查更新（阻塞网络调用，必须在后台线程执行）；网络/解析失败返回 ok=false */
    fun fetch(ctx: Context): Result {
        val cur = currentVersion(ctx)
        val empty = Result(false, "", "", cur, 0L, "", "", false, false)
        return try {
            val conn = open("$BASE_URL/update-log.txt?t=${System.currentTimeMillis()}")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return empty
            val log = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val latest = Regex("最新版本[：:]\\s*([0-9][0-9.]*)")
                .find(log)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return empty
            val apkName = Regex("安装包[：:]\\s*(\\S+\\.apk)")
                .find(log)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "gnss-link-$latest.apk"
            val notes = extractNotes(log, latest)
            val size = runCatching {
                val head = open("$BASE_URL/$apkName", readTimeout = 12000, method = "HEAD")
                head.connect()
                val len = head.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                head.disconnect()
                len
            }.getOrDefault(0L)
            val tag = "v$latest"
            val skipped = skippedTag(ctx) == tag
            val need = newerVersion(latest, cur) && !skipped
            Result(true, tag, latest, cur, size, apkName, notes, skipped, need)
        } catch (_: Throwable) {
            empty
        }
    }
}
