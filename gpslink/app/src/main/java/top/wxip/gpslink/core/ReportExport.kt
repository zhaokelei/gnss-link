package top.wxip.gpslink.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 报告导出 / 分享的统一入口（深度检测完整报告、环境体检诊断报告共用）。
 *
 * 旧实现把 `EXTRA_TEXT` 截断到 3000 字，同时又把 FileProvider 的 `.txt` 文件塞进 `EXTRA_STREAM`，
 * 接收方（微信、QQ、文件管理器等）要么只拿到截断文本，要么把 `text/plain` 的附件流当未知文件导致分享失败。
 * 现在拆成两条互不干扰的路径：
 *  - 分享纯文本：`ACTION_SEND` + `EXTRA_TEXT` 完整内容，不截断、不附带流；
 *  - 保存为文件：`ACTION_CREATE_DOCUMENT` 让用户自己选保存位置（下载/文档），再写入完整 UTF-8 文本。
 */
object ReportExport {
    /** startActivityForResult 的请求码：保存报告到用户选择的文件 */
    const val REQ_SAVE_REPORT = 4201

    /** 生成 `前缀-yyyyMMdd-HHmmss.txt` 形式的文件名 */
    fun fileName(prefix: String, nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "$prefix-$stamp.txt"
    }

    /** 纯文本分享：EXTRA_TEXT 为完整报告，不带 EXTRA_STREAM */
    fun shareTextIntent(subject: String, text: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }

    /** 保存为 .txt：系统文件选择器（SAF，Android 4.4+ 可用），用户决定保存位置 */
    fun createDocumentIntent(title: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, title)
        }

    /** 把文本写入 SAF 返回的 URI；成功返回 true */
    fun writeToUri(ctx: Context, uri: Uri, text: String): Boolean {
        return try {
            val out = ctx.contentResolver.openOutputStream(uri) ?: return false
            out.use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.flush()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
