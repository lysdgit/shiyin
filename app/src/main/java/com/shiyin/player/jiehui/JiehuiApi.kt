package com.shiyin.player.jiehui

import com.shiyin.player.bili.BiliApi
import com.shiyin.player.bili.SearchResult
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

/**
 * 解灰网站音源(自建服务,网易云风格接口,无需登录):
 * 搜索 /cloudsearch、封面 /song/detail、取链 /meting/?type=url(302 到音频流)。
 */
object JiehuiApi {

    const val BASE = "https://yy.lys.cn.eu.org"

    private val json = Json { ignoreUnknownKeys = true }

    /* ---------------- JSON 取值工具(同 BiliApi 风格) ---------------- */

    private fun JsonElement.o(key: String): JsonElement? = (this as? JsonObject)?.get(key)
    private fun JsonElement.a(key: String): JsonArray? = (this as? JsonObject)?.get(key) as? JsonArray
    private fun JsonElement.s(key: String): String? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content
    private fun JsonElement.l(key: String): Long? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()
    private fun JsonElement.items(): List<JsonElement> = (this as? JsonArray)?.toList() ?: emptyList()

    private suspend fun getJson(url: String): JsonElement = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", BiliApi.UA).build()
        BiliApi.http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: throw IOException("空响应")
            if (!resp.isSuccessful) throw IOException("解灰服务返回 ${resp.code}")
            json.parseToJsonElement(body)
        }
    }

    private fun encodeParam(v: String): String =
        URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    /* ---------------- 搜索 ---------------- */

    /**
     * 单曲搜索(一次返回 30 首,不分页)。
     * 原版歌常被翻唱挤到后面,客户端简单重排:歌名/歌手与搜索词匹配的优先。
     * 封面搜索接口不带直链,批量用 /song/detail 一次补齐(1 个请求)。
     */
    suspend fun search(keyword: String): SearchResult {
        val res = getJson("$BASE/cloudsearch?keywords=${encodeParam(keyword)}&limit=30")
        if ((res.l("code") ?: -1L) != 200L) throw IOException("解灰搜索失败")
        val result = res.o("result")
        val songs = result?.a("songs")?.items().orEmpty()
        val total = result?.l("songCount")?.toInt() ?: songs.size
        var tracks = songs.mapNotNull { formatSong(it) }
        tracks = rankTracks(tracks, keyword)
        tracks = fillCovers(tracks)
        return SearchResult(tracks, total, isEnd = true)
    }

    private fun formatSong(v: JsonElement): Track? {
        val id = v.l("id") ?: return null
        val artists = v.a("artists")?.items().orEmpty()
            .mapNotNull { it.s("name")?.takeIf { n -> n.isNotBlank() } }
        val album = v.o("album")
        return Track(
            source = "jiehui",
            songId = id,
            title = v.s("name") ?: "",
            author = artists.joinToString(" / "),
            cover = album?.s("picUrl"),
            duration = ((v.l("duration") ?: 0L) / 1000L).toInt(),
            pagesCount = 1,
            pubdate = (album?.l("publishTime") ?: 0L) / 1000L,
        )
    }

    /** 简单相关性排序:歌名完全/包含匹配、歌手匹配加分,同分保持服务端顺序 */
    private fun rankTracks(tracks: List<Track>, keyword: String): List<Track> {
        val tokens = keyword.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return tracks
        fun score(t: Track): Int {
            var sc = 0
            for (tok in tokens) {
                when {
                    t.title.equals(tok, ignoreCase = true) -> sc += 4
                    t.title.contains(tok, ignoreCase = true) -> sc += 2
                }
                if (t.author.contains(tok, ignoreCase = true)) sc += 3
            }
            // 翻唱/伴奏类标题通常带括号说明,轻微降权
            if (t.title.contains("原唱") || t.title.contains("伴奏") || t.title.contains("翻唱")) sc -= 2
            return sc
        }
        return tracks.sortedByDescending { score(it) }
    }

    /** 批量补封面:/song/detail?ids=1,2,3 一次拿全部 picUrl,失败原样返回 */
    private suspend fun fillCovers(tracks: List<Track>): List<Track> {
        val need = tracks.filter { it.cover.isNullOrBlank() && it.songId != null }
        if (need.isEmpty()) return tracks
        val covers = runCatching {
            val ids = need.joinToString(",") { it.songId.toString() }
            val res = getJson("$BASE/song/detail?ids=$ids")
            res.a("songs")?.items().orEmpty().mapNotNull { s ->
                val id = s.l("id") ?: return@mapNotNull null
                val pic = s.o("album")?.s("picUrl") ?: return@mapNotNull null
                id to pic
            }.toMap()
        }.getOrDefault(emptyMap())
        if (covers.isEmpty()) return tracks
        return tracks.map { t ->
            val pic = t.songId?.let { covers[it] }
            if (t.cover.isNullOrBlank() && !pic.isNullOrBlank()) t.copy(cover = pic) else t
        }
    }

    /** 播放/入歌单前补封面(对应 BiliApi.ensureMeta 的解灰版),失败原样返回 */
    suspend fun ensureCover(track: Track): Track {
        if (!track.isJiehui || !track.cover.isNullOrBlank()) return track
        return fillCovers(listOf(track)).firstOrNull() ?: track
    }

    /* ---------------- 歌词 ---------------- */

    /** 解灰歌词:/lyric?id= 返回 lrc.lyric(LRC 时间轴文本),解析为歌词行;失败返回空 */
    suspend fun getLyrics(songId: Long): List<LyricLine> {
        val res = runCatching { getJson("$BASE/lyric?id=$songId") }.getOrNull() ?: return emptyList()
        val lrc = res.o("lrc")?.s("lyric") ?: res.s("lrc") ?: return emptyList()
        val tag = Regex("""\[(\d+):(\d+(?:\.\d+)?)]""")
        val raw = mutableListOf<Pair<Long, String>>()
        for (line in lrc.lineSequence()) {
            val tags = tag.findAll(line).toList()
            if (tags.isEmpty()) continue
            val text = line.replace(tag, "").trim()
            if (text.isEmpty()) continue
            for (m in tags) {
                val ms = m.groupValues[1].toLong() * 60_000 +
                    (m.groupValues[2].toDouble() * 1000).toLong()
                raw.add(ms to text)
            }
        }
        val sorted = raw.sortedBy { it.first }
        return sorted.mapIndexed { i, (ms, text) ->
            LyricLine(ms, sorted.getOrNull(i + 1)?.first ?: (ms + 5000), text)
        }
    }

    /* ---------------- 取链 ---------------- */

    /**
     * 播放地址:/meting/?type=url&id=&br=&stream=1 返回 302 跳转到音频流,
     * stream=1 走站内代理(防防盗链、支持 Range),ExoPlayer 跟随重定向即可。
     * 音质沿用现有设置:low=128K / standard=192K / high=320K / lossless=无损(br=2000)。
     * retry=true 时带 retry=1 让服务端丢弃缓存重新探测(播放失败重试用)。
     */
    fun streamUrl(songId: Long, quality: String, retry: Boolean = false): String {
        val br = when (quality) {
            "low" -> "128"
            "standard" -> "192"
            "lossless" -> "2000"
            else -> "320"
        }
        val base = "$BASE/meting/?type=url&id=$songId&br=$br&stream=1"
        return if (retry) "$base&retry=1" else base
    }
}
