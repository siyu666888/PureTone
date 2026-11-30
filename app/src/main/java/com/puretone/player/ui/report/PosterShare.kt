package com.puretone.player.ui.report

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import com.puretone.player.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 听歌报告海报分享（需求4 阶段2 6.6）。
 *
 * 渲染 → 写 cacheDir/posters/（免存储权限）→ 经系统分享面板导出 PNG。
 * 复用 [com.puretone.player.ui.DiagnosticExport] 的 FileProvider 模式，仅在
 * `res/xml/file_paths.xml` 多了 `posters` 一条 cache-path。
 *
 * 隐私（方案 6.7）：PNG 落在 cacheDir，随系统缓存清理；不写外部存储、不申请权限；
 * 分享文本附品牌口令「PureTone·纯净之音」（content.footer），不含可反推用户的标识。
 */
object PosterShare {

    private const val AUTHORITY_SUFFIX = ".fileprovider"
    private const val POSTER_DIR = "posters"
    /** D5：线程安全且无构造开销；D3：精确到毫秒避免同一秒内两次分享覆盖同文件 */
    private val TS_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")

    /** 渲染并写入 [Context.getCacheDir]/posters/，返回文件（IO 线程执行，不阻塞 UI） */
    suspend fun renderToFile(
        context: Context,
        content: PosterContent,
        theme: PosterTheme,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): File = withContext(ioDispatcher) {
            // F9：mkdirs/时间戳/文件组装与 compress 一起放进 IO——旧实现只有 render 和
            // compress 在 IO，目录重建与文件名拼接落在调用方主线程，与注释承诺不符。
            val bitmap = PosterRenderer.render(content, theme)
            try {
                val dir = File(context.cacheDir, POSTER_DIR).apply { mkdirs() }
                val ts = LocalDateTime.now().format(TS_FMT)
                val file = File(dir, "puretone_report_${content.data.type.name.lowercase(Locale.US)}_$ts.png")
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                file
            } finally {
                bitmap.recycle()
            }
        }

    /** 渲染并经系统分享面板分享 PNG（主线程拉起 chooser） */
    suspend fun share(context: Context, content: PosterContent, theme: PosterTheme) {
        val file = renderToFile(context, content, theme)
        withContext(Dispatchers.Main) {
            val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, content.footer)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, context.getString(R.string.pt_report_share_title))
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(chooser)
        }
    }
}
