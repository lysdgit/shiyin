package com.shiyin.player.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.data.Track
import com.shiyin.player.jiehui.JiehuiApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 下载当前歌曲到系统 Download 目录。
 * B站:playurl 解析音频流(带 Referer);在线音乐:本地取链(当前音质)。
 * 先 prepare() 探文件大小给用户确认,确认后 download() 真正下载并回调进度。
 * Android 10+ 走 MediaStore Downloads(免存储权限);更低版本写公共 Download 目录
 * (需 WRITE_EXTERNAL_STORAGE,Manifest 已声明 maxSdk 28)。
 */
object Downloader {

    data class DownloadInfo(
        val url: String,
        val headers: Map<String, String>,
        val sizeBytes: Long?, // null = 大小未知
        val mimeType: String?,
        val extension: String,
        val fileName: String,
        val title: String,
    )

    fun qualityLabel(quality: String): String = when (quality) {
        "low" -> "流畅"
        "standard" -> "标准"
        "lossless" -> "无损"
        else -> "高音质"
    }

    fun formatSize(bytes: Long?): String {
        if (bytes == null || bytes <= 0) return "大小未知"
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1) String.format("%.1f MB", mb)
        else String.format("%.0f KB", bytes / 1024.0)
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().ifBlank { "未命名" }

    private fun extensionOf(url: String, mimeType: String?, fallback: String): String {
        when (mimeType?.substringBefore(";")?.trim()?.lowercase()) {
            "audio/mpeg", "audio/mp3" -> return "mp3"
            "audio/flac", "audio/x-flac" -> return "flac"
            "audio/mp4", "audio/x-m4a", "audio/m4a" -> return "m4a"
            "audio/ogg" -> return "ogg"
            "audio/wav", "audio/x-wav" -> return "wav"
            "audio/aac" -> return "aac"
        }
        val path = url.substringBefore("?").lowercase()
        for (ext in listOf("flac", "mp3", "m4a", "ogg", "wav", "aac")) {
            if (path.endsWith(".$ext")) return ext
        }
        // B站 DASH 音频是 .m4s(AAC/MP4 容器),存成 .m4a 播放器才认
        if (path.endsWith(".m4s")) return "m4a"
        return fallback
    }

    private fun mimeOf(extension: String): String = when (extension) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        else -> "audio/*"
    }

    /** Range: bytes=0-0 探大小与类型,不下正文;探不到大小返回 null,不抛错 */
    private fun probe(url: String, headers: Map<String, String>): Pair<Long?, String?> {
        return try {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=0-0")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            BiliApi.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null to null
                val mime = resp.header("Content-Type")
                // 206 时总大小在 Content-Range: bytes 0-0/12345
                val total = resp.header("Content-Range")
                    ?.substringAfter("/")?.toLongOrNull()?.takeIf { it > 0 }
                    ?: resp.header("Content-Length")?.toLongOrNull()
                        ?.takeIf { resp.code == 200 && it > 1 }
                total to mime
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null to null
        }
    }

    /** 解析下载地址并探大小;解析失败抛 IOException(带具体原因) */
    suspend fun prepare(track: Track, quality: String): DownloadInfo = withContext(Dispatchers.IO) {
        var (url, headers0, fallbackExt) = if (track.isJiehui) {
            val songId = track.songId ?: throw IOException("这首歌没有歌曲 id,无法下载")
            val resolved = JiehuiApi.resolveStreamUrl(songId, quality)
            Triple(
                resolved,
                JiehuiApi.playbackHeaders(resolved),
                if (quality == "lossless") "flac" else "mp3",
            )
        } else {
            val meta = BiliApi.ensureMeta(track)
            val bvid = meta.bvid?.takeIf { it.isNotBlank() }
                ?: throw IOException("这首歌没有 BV 号,无法下载")
            val cid = meta.cid?.takeIf { it > 0 }
                ?: throw IOException("拿不到视频分P信息,无法下载")
            val src = BiliApi.resolveAudio(bvid, cid, quality)
            Triple(
                src.url,
                mapOf(
                    "Referer" to "https://www.bilibili.com/video/$bvid",
                    "User-Agent" to BiliApi.UA,
                    "Accept" to "*/*",
                ),
                "m4a",
            )
        }
        if (url.isBlank()) throw IOException("这首歌暂时无法下载")
        var headers = headers0
        var (size, mime) = probe(url, headers)
        if (track.isJiehui && size == null && mime == null) {
            // 缓存的已解析地址可能已过期:失效后重新解析再探一次
            val songId = track.songId
            if (songId != null) {
                url = JiehuiApi.resolveStreamUrl(songId, quality, force = true)
                headers = JiehuiApi.playbackHeaders(url)
                val retryProbe = probe(url, headers)
                size = retryProbe.first
                mime = retryProbe.second
            }
        }
        val ext = extensionOf(url, mime, fallbackExt)
        // 文件名保持原有顺序:歌名 - 歌手(B站等无歌手时只用标题)
        val base = if (track.author.isBlank()) sanitize(track.title)
        else "${sanitize(track.title)} - ${sanitize(track.author)}"
        DownloadInfo(url, headers, size, mimeOf(ext), ext, "$base.$ext", track.title)
    }

    /**
     * 真正下载到 Download 目录,onProgress(已下载字节, 总字节或 null)。
     * 成功返回文件名;失败抛 IOException(带具体原因),并清理半成品。
     */
    suspend fun download(
        context: Context,
        info: DownloadInfo,
        onProgress: (Long, Long?) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(info.url)
            .apply { info.headers.forEach { (k, v) -> header(k, v) } }
            .build()
        BiliApi.http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException(
                    when (resp.code) {
                        403 -> "下载被拒绝(403),链接可能已过期,请重试"
                        404 -> "没有可用音源(404),这首歌暂时下不了"
                        else -> "下载失败,服务器返回 ${resp.code}"
                    }
                )
            }
            val body = resp.body ?: throw IOException("下载失败,服务器没有返回内容")
            val total = body.contentLength().takeIf { it > 0 } ?: info.sizeBytes
            val input = body.byteStream()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, info.fileName)
                    put(MediaStore.Downloads.MIME_TYPE, info.mimeType ?: "audio/*")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("无法在 Download 目录创建文件")
                try {
                    val out = resolver.openOutputStream(uri)
                        ?: throw IOException("无法写入 Download 目录")
                    out.use { copyWithProgress(input, it, total, onProgress) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                var file = File(dir, info.fileName)
                var n = 1
                while (file.exists()) {
                    file = File(dir, info.fileName.replaceBeforeLast(".", "${info.fileName.substringBeforeLast(".")} ($n)"))
                    n++
                }
                try {
                    FileOutputStream(file).use { copyWithProgress(input, it, total, onProgress) }
                } catch (e: Exception) {
                    runCatching { file.delete() }
                    throw e
                }
            }
            info.fileName
        }
    }

    private suspend fun copyWithProgress(
        input: java.io.InputStream,
        out: OutputStream,
        total: Long?,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        var lastReport = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read < 0) break
            out.write(buf, 0, read)
            done += read
            if (done - lastReport >= 256 * 1024) {
                lastReport = done
                withContext(Dispatchers.Main) { onProgress(done, total) }
            }
        }
        out.flush()
        withContext(Dispatchers.Main) { onProgress(done, total) }
    }
}
