package com.shiyin.player.jiehui

import com.shiyin.player.bili.BiliApi
import com.shiyin.player.bili.SearchResult
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.LyricQuality
import com.shiyin.player.data.LyricResult
import com.shiyin.player.data.LyricTrack
import com.shiyin.player.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** 解灰专辑(专辑搜索/歌手专辑列表共用) */
data class JiehuiAlbum(
    val id: Long,
    val name: String,
    val artist: String,
    val cover: String?,
    val publishTime: Long, // 毫秒
    val size: Int, // 曲数
)

/** 解灰歌手 */
data class JiehuiArtist(
    val id: Long,
    val name: String,
    val avatar: String?,
    val albumSize: Int,
    val musicSize: Int,
    val alias: String,
)

data class JiehuiAlbumResult(val items: List<JiehuiAlbum>, val numResults: Int, val isEnd: Boolean)
data class JiehuiArtistResult(val items: List<JiehuiArtist>, val numResults: Int, val isEnd: Boolean)

/** 粘贴导入的网易云歌单 */
data class JiehuiPlaylist(
    val id: Long,
    val name: String,
    val cover: String?,
    val tracks: List<Track>,
)

/**
 * 解灰音源:搜索类查询优先直连网易云官方免登录接口(music.163.com/api/...,
 * 解灰站本就是转发网易云,字段同构,直连更快),官方失败/被风控时自动回退
 * 解灰站同名接口保证可用;真正播放取链只走解灰站 /meting/?type=url
 * (302 到音频流,含音质与 stream 代理)。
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

    private suspend fun getJson(url: String, referer: String? = null): JsonElement = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", BiliApi.UA)
            .apply { if (referer != null) header("Referer", referer) }
            .build()
        BiliApi.http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: throw IOException("空响应")
            if (!resp.isSuccessful) throw IOException("解灰服务返回 ${resp.code}")
            json.parseToJsonElement(body)
        }
    }

    private fun encodeParam(v: String): String =
        URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    /**
     * 封面 URL 统一升级 https:网易云官方 detail 返回的 album.picUrl 是
     * http://p*.music.126.net 明文,Android 默认禁 cleartext,Coil 加载会被拦
     * (专辑/歌手搜索图是 https 所以正常,单曲补齐图全挂就是这个原因)。
     * music.126.net 支持 https,直接换协议即可。
     */
    private fun String?.https(): String? =
        this?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it
        }

    /* ---------------- 网易云官方优先、解灰站回退 ---------------- */

    private const val NETEASE = "https://music.163.com"

    /**
     * 官方接口风控冷却:被限流/风控(code=-460、403、429)后 5 分钟内
     * 直接走解灰站,不再每次搜索都先撞一次官方拖慢速度;其他失败冷却 60 秒。
     */
    @Volatile
    private var neteaseBlockedUntil = 0L

    /**
     * 记录一次网易云官方失败并进入冷却(搜索/详情/封面 detail 直查共用
     * 同一状态):风控码冷却 5 分钟,其他失败(含请求异常时 code=null)
     * 冷却 60 秒;code=200 不算失败,不进冷却。取 max 避免并发的普通
     * 失败把已有的风控长冷却缩短。
     */
    private fun noteNeteaseFailure(code: Long?) {
        if (code == 200L) return
        val risk = code == -460L || code == 403L || code == 429L
        val until = System.currentTimeMillis() + if (risk) 300_000L else 60_000L
        if (until > neteaseBlockedUntil) neteaseBlockedUntil = until
    }

    /**
     * 先查网易云官方(带 Referer),code=200 才采用;失败/风控/格式不对
     * 自动回退解灰站原接口。validate 供歌单等需要额外完整性校验的场景用,
     * 校验不过同样回退。
     */
    private suspend fun getJsonPreferNetease(
        neteaseUrl: String,
        jiehuiUrl: String,
        validate: (JsonElement) -> Boolean = { (it.l("code") ?: -1L) == 200L },
    ): JsonElement {
        if (System.currentTimeMillis() >= neteaseBlockedUntil) {
            val res = try {
                getJson(neteaseUrl, referer = "$NETEASE/")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (res != null && validate(res)) return res
            // code=200 但完整性校验不过(如歌单曲目截断/无歌词)不算风控,不进冷却
            noteNeteaseFailure(res?.l("code"))
        }
        return getJson(jiehuiUrl)
    }

    /* ---------------- 搜索 ---------------- */

    /**
     * 单曲搜索(一次返回 30 首,不分页)。
     * 原版歌常被翻唱挤到后面,客户端简单重排:歌名/歌手与搜索词匹配的优先。
     * 封面搜索接口不带直链,批量用 /song/detail 一次补齐(1 个请求)。
     */
    suspend fun search(keyword: String): SearchResult {
        val res = getJsonPreferNetease(
            "$NETEASE/api/cloudsearch/pc?s=${encodeParam(keyword)}&type=1&limit=30&offset=0",
            "$BASE/cloudsearch?keywords=${encodeParam(keyword)}&limit=30",
        )
        if ((res.l("code") ?: -1L) != 200L) throw IOException("解灰搜索失败")
        val result = res.o("result")
        val songs = result?.a("songs")?.items().orEmpty()
        val total = result?.l("songCount")?.toInt() ?: songs.size
        var tracks = songs.mapNotNull { formatSong(it) }
        tracks = rankTracks(tracks, keyword)
        tracks = fillCovers(tracks)
        return SearchResult(tracks, total, isEnd = true)
    }

    /** 专辑搜索(type=10,和网站单曲/专辑切换一致),每页 30,offset 分页 */
    suspend fun searchAlbums(keyword: String, page: Int): JiehuiAlbumResult {
        val offset = (page - 1) * 30
        val res = getJsonPreferNetease(
            "$NETEASE/api/cloudsearch/pc?s=${encodeParam(keyword)}&type=10&limit=30&offset=$offset",
            "$BASE/cloudsearch?keywords=${encodeParam(keyword)}&type=10&limit=30&offset=$offset",
        )
        if ((res.l("code") ?: -1L) != 200L) throw IOException("解灰专辑搜索失败")
        val result = res.o("result")
        val albums = result?.a("albums")?.items().orEmpty().mapNotNull { formatAlbum(it) }
        val total = result?.l("albumCount")?.toInt() ?: albums.size
        val hasMore = result?.s("hasMore") == "true"
        return JiehuiAlbumResult(fillAlbumCovers(albums), total, isEnd = !hasMore || albums.isEmpty())
    }

    /** 歌手搜索(type=100),每页 30,offset 分页 */
    suspend fun searchArtists(keyword: String, page: Int): JiehuiArtistResult {
        val offset = (page - 1) * 30
        val res = getJsonPreferNetease(
            "$NETEASE/api/cloudsearch/pc?s=${encodeParam(keyword)}&type=100&limit=30&offset=$offset",
            "$BASE/cloudsearch?keywords=${encodeParam(keyword)}&type=100&limit=30&offset=$offset",
        )
        if ((res.l("code") ?: -1L) != 200L) throw IOException("解灰歌手搜索失败")
        val result = res.o("result")
        val artists = result?.a("artists")?.items().orEmpty().mapNotNull { formatArtist(it) }
        val total = result?.l("artistCount")?.toInt() ?: artists.size
        val hasMore = result?.s("hasMore") == "true"
        return JiehuiArtistResult(artists, total, isEnd = !hasMore || artists.isEmpty())
    }

    /** 歌手专辑列表:/artist/album?id=&limit=50,offset 分页,more 表示还有下一页 */
    suspend fun artistAlbums(artistId: Long, page: Int): JiehuiAlbumResult {
        val offset = (page - 1) * 50
        val res = getJsonPreferNetease(
            "$NETEASE/api/artist/albums/$artistId?limit=50&offset=$offset",
            "$BASE/artist/album?id=$artistId&limit=50&offset=$offset",
        )
        if ((res.l("code") ?: -1L) != 200L) throw IOException("获取歌手专辑失败")
        val albums = res.a("hotAlbums")?.items().orEmpty().mapNotNull { formatAlbum(it) }
        val total = res.o("artist")?.l("albumSize")?.toInt() ?: albums.size
        val more = res.s("more") == "true"
        return JiehuiAlbumResult(fillAlbumCovers(albums), total, isEnd = !more || albums.isEmpty())
    }

    /**
     * 专辑曲目:/album?id= 返回 album + songs[](mp3Url 是占位不可播,
     * 播放仍走 meting 取链)。返回专辑信息 to 曲目列表,封面用专辑图补齐。
     */
    suspend fun albumTracks(albumId: Long): Pair<JiehuiAlbum?, List<Track>> {
        val res = getJsonPreferNetease("$NETEASE/api/album/$albumId", "$BASE/album?id=$albumId")
        if ((res.l("code") ?: -1L) != 200L) throw IOException("获取专辑曲目失败")
        val album = res.o("album")?.let { formatAlbum(it) }
        val songs = res.a("songs")?.items().orEmpty()
            .ifEmpty { res.o("album")?.a("songs")?.items().orEmpty() }
        var tracks = songs.mapNotNull { formatSong(it) }
        tracks = if (!album?.cover.isNullOrBlank()) {
            tracks.map { if (it.cover.isNullOrBlank()) it.copy(cover = album.cover) else it }
        } else {
            // 专辑本身没封面时逐首补(网易云官方优先),别整页空白
            fillCovers(tracks)
        }
        return album to tracks
    }

    /* ---------------- 粘贴歌单导入(同网站搜索框粘贴歌单链接) ---------------- */

    /**
     * 从粘贴文本解析网易云歌单 id:完整链接(music.163.com/playlist?id=、
     * #/playlist?id=)、163cn.tv 短链(跟随重定向取最终地址)、纯数字 id。
     * 解析不到返回 null。
     */
    suspend fun parsePlaylistId(text: String): Long? {
        val t = text.trim()
        // 纯数字 id
        if (t.matches(Regex("""\d{3,}"""))) return t.toLongOrNull()
        extractPlaylistId(t)?.let { return it }
        // 短链:请求后看重定向到的最终地址(OkHttp 默认跟随重定向)
        val short = Regex("""https?://163cn\.tv/[A-Za-z0-9]+""").find(t)?.value
            ?: Regex("""163cn\.tv/[A-Za-z0-9]+""").find(t)?.value?.let { "https://$it" }
            ?: return null
        val finalUrl = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(short).header("User-Agent", BiliApi.UA).build()
                BiliApi.http.newCall(req).execute().use { it.request.url.toString() }
            }.getOrNull()
        } ?: return null
        return extractPlaylistId(finalUrl)
    }

    private fun extractPlaylistId(text: String): Long? {
        // playlist?id=123 / playlist/123 两种形态
        Regex("""playlist[/?#&]id=(\d+)""").find(text)?.let { return it.groupValues[1].toLongOrNull() }
        Regex("""playlist/(\d+)""").find(text)?.let { return it.groupValues[1].toLongOrNull() }
        return null
    }

    /**
     * 导入整个歌单:/playlist/detail?id= 返回 playlist{name,coverImgUrl,
     * trackCount,tracks[]}(曲目含 ar/al/dt)。私密歌单服务端回 needCookie,
     * 抛带准确说明的 IOException。大歌单分片格式化并回调进度,不卡 UI。
     */
    suspend fun importPlaylist(
        text: String,
        onProgress: (loaded: Int, total: Int) -> Unit = { _, _ -> },
    ): JiehuiPlaylist {
        val id = parsePlaylistId(text)
            ?: throw IOException("没识别到歌单链接,请粘贴网易云歌单链接或歌单 ID")
        onProgress(0, 0)
        // 官方 v3 歌单详情优先;曲目不完整(只有 trackIds、tracks 被截断)时回退解灰站拿全量
        val res = getJsonPreferNetease(
            "$NETEASE/api/v3/playlist/detail?id=$id&n=100000&s=8",
            "$BASE/playlist/detail?id=$id",
            validate = { r ->
                val pl = r.o("playlist") ?: r.o("result")
                val trackCount = pl?.l("trackCount") ?: 0L
                val got = pl?.a("tracks")?.items()?.size ?: 0
                (r.l("code") ?: -1L) == 200L && pl != null && got > 0 && got >= trackCount
            },
        )
        if (res.s("needCookie") == "true") {
            throw IOException("这是私密歌单,需要网易云登录态才能读取,拾音暂不支持填 Cookie,请改用公开歌单")
        }
        if ((res.l("code") ?: -1L) != 200L) {
            throw IOException(res.s("msg") ?: "歌单加载失败,可能不存在或已被删除")
        }
        val pl = res.o("playlist") ?: res.o("result")
            ?: throw IOException("歌单加载失败,可能不存在或已被删除")
        val songs = pl.a("tracks")?.items().orEmpty()
        val total = pl.l("trackCount")?.toInt() ?: songs.size
        val cover = pl.s("coverImgUrl").https()
        val tracks = mutableListOf<Track>()
        // 分片格式化+让出主线程,几千首的大歌单也有进度、不卡 UI
        for ((i, chunk) in songs.chunked(200).withIndex()) {
            chunk.mapNotNullTo(tracks) { formatSong(it) }
            onProgress(tracks.size, total)
            if (i < songs.size / 200) kotlinx.coroutines.yield()
        }
        // 缺封面的先按歌曲补详细封面(大歌单只做批量,不逐首重试免得打爆服务),
        // 仍补不到才用歌单封面兜底,避免整单都是同一张图
        var filled = fillCovers(tracks, thorough = tracks.size <= 300)
        if (!cover.isNullOrBlank()) {
            filled = filled.map { if (it.cover.isNullOrBlank()) it.copy(cover = cover) else it }
        }
        // 按歌曲 id 去重,保持歌单顺序
        val deduped = filled.distinctBy { it.key }
        if (deduped.isEmpty()) throw IOException("歌单里没有可导入的歌曲")
        return JiehuiPlaylist(
            id = id,
            name = pl.s("name")?.takeIf { it.isNotBlank() } ?: "导入歌单",
            cover = cover,
            tracks = deduped,
        )
    }

    private fun formatAlbum(v: JsonElement): JiehuiAlbum? {
        val id = v.l("id") ?: return null
        val artists = v.a("artists")?.items().orEmpty()
            .mapNotNull { it.s("name")?.takeIf { n -> n.isNotBlank() } }
        return JiehuiAlbum(
            id = id,
            name = v.s("name") ?: "",
            artist = artists.joinToString(" / ").ifBlank { v.o("artist")?.s("name") ?: "" },
            cover = v.s("picUrl").https() ?: v.s("blurPicUrl").https(),
            publishTime = v.l("publishTime") ?: 0L,
            size = v.l("size")?.toInt() ?: 0,
        )
    }

    private fun formatArtist(v: JsonElement): JiehuiArtist? {
        val id = v.l("id") ?: return null
        val alias = (v.a("alias") ?: v.a("alia"))?.items().orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { n -> n.isNotBlank() } }
        return JiehuiArtist(
            id = id,
            name = v.s("name") ?: "",
            avatar = v.s("img1v1Url").https() ?: v.s("picUrl").https(),
            albumSize = v.l("albumSize")?.toInt() ?: 0,
            musicSize = v.l("musicSize")?.toInt() ?: 0,
            alias = alias.joinToString(" / "),
        )
    }

    private fun formatSong(v: JsonElement): Track? {
        val id = v.l("id") ?: return null
        // 搜索结果用 artists/album/duration,专辑曲目等老接口可能用 ar/al/dt,都兼容
        val artists = (v.a("artists") ?: v.a("ar"))?.items().orEmpty()
            .mapNotNull { it.s("name")?.takeIf { n -> n.isNotBlank() } }
        val album = v.o("album") ?: v.o("al")
        return Track(
            source = "jiehui",
            songId = id,
            title = v.s("name") ?: "",
            author = artists.joinToString(" / "),
            cover = album?.s("picUrl").https() ?: album?.s("blurPicUrl").https(),
            albumId = album?.l("id")?.takeIf { it > 0 },
            duration = ((v.l("duration") ?: v.l("dt") ?: 0L) / 1000L).toInt(),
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

    /**
     * 已按歌曲 id 核对过的正确封面(songId -> detail 封面),播放校验命中不再请求。
     * fillCovers 逐首重试会并发写入,必须用 ConcurrentHashMap;条数设上限,
     * 超限时清掉一部分(无序缓存,任意淘汰即可),避免长期运行无界增长。
     */
    private val verifiedCovers = ConcurrentHashMap<Long, String>()

    private const val VERIFIED_COVERS_MAX = 500

    private fun cacheVerifiedCovers(got: Map<Long, String>) {
        if (got.isEmpty()) return
        verifiedCovers.putAll(got)
        if (verifiedCovers.size > VERIFIED_COVERS_MAX) {
            val excess = verifiedCovers.size - VERIFIED_COVERS_MAX / 2
            // ConcurrentHashMap 的 keySet 迭代是弱一致的,边遍历边删安全
            verifiedCovers.keys.take(excess).forEach { verifiedCovers.remove(it) }
        }
    }

    /** 封面校验失败冷却(songId -> 失败时间戳),10 分钟内不重复请求 */
    private val coverVerifyFailedAt = mutableMapOf<Long, Long>()

    /**
     * 批量补封面。根源:搜索接口 album 只有 picId 没有 picUrl,封面全靠 detail 补;
     * 而 detail 批量请求会丢歌(返回 songs 少于请求 ids),旧逻辑只发一次批量、
     * 缺失的不重试,丢的那几首就一直没封面。
     * 现在分层补:网易云官方 detail 批量 -> 解灰站 detail 批量 -> 逐首单查重试
     * -> 按专辑 id 查 /album 取图。逐首/专辑阶段限并发 4,大歌单 thorough=false
     * 时只做批量阶段,避免请求打爆服务。
     */
    private suspend fun fillCovers(tracks: List<Track>, thorough: Boolean = true): List<Track> {
        val need = tracks.filter { it.cover.isNullOrBlank() && it.songId != null }
        if (need.isEmpty()) return tracks
        val covers = mutableMapOf<Long, String>()
        var missing = need.mapNotNull { it.songId }.distinct()

        // 1) 网易云官方批量(封面本来就来自网易云,优先直查)
        covers += neteaseDetailCovers(missing)
        missing = missing.filter { it !in covers }
        // 2) 解灰站批量备选
        if (missing.isNotEmpty()) {
            covers += jiehuiDetailCovers(missing)
            missing = missing.filter { it !in covers }
        }
        // 3) 批量丢歌的逐首单查重试(两边各试一次),限并发
        if (thorough && missing.isNotEmpty()) {
            val sem = Semaphore(4)
            val singles = coroutineScope {
                missing.map { id ->
                    async {
                        sem.withPermit {
                            val pic = neteaseDetailCovers(listOf(id))[id]
                                ?: jiehuiDetailCovers(listOf(id))[id]
                            pic?.let { id to it }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            covers += singles
            missing = missing.filter { it !in covers }
        }
        // 4) 仍缺失且知道专辑 id 的,查专辑图兜底(同专辑只查一次)
        if (thorough && missing.isNotEmpty()) {
            val albumOf = need.filter { it.songId in missing && it.albumId != null }
                .associate { it.songId!! to it.albumId!! }
            val sem = Semaphore(4)
            val albumPics = coroutineScope {
                albumOf.values.distinct().map { albumId ->
                    async { sem.withPermit { albumId to albumCover(albumId) } }
                }.awaitAll().mapNotNull { (a, pic) -> pic?.let { a to it } }.toMap()
            }
            for ((songId, albumId) in albumOf) {
                albumPics[albumId]?.let { covers[songId] = it }
            }
        }
        if (covers.isEmpty()) return tracks
        return tracks.map { t ->
            val pic = t.songId?.let { covers[it] }
            if (t.cover.isNullOrBlank() && !pic.isNullOrBlank()) t.copy(cover = pic) else t
        }
    }

    /**
     * 网易云官方免登录 detail:ids=[1,2] 批量,返回 歌曲id->album.picUrl;失败返回空。
     * 与搜索共用风控冷却:冷却期内不直查(调用方随即回退解灰站 detail),
     * 直查被风控/失败也写入同一冷却,不再每次补封面都先撞一次官方。
     */
    private suspend fun neteaseDetailCovers(ids: List<Long>): Map<Long, String> {
        if (ids.isEmpty()) return emptyMap()
        val out = mutableMapOf<Long, String>()
        for (chunk in ids.chunked(50)) {
            if (System.currentTimeMillis() < neteaseBlockedUntil) break
            val joined = chunk.joinToString(",")
            val res = try {
                getJson(
                    "$NETEASE/api/song/detail/?id=${chunk.first()}&ids=[$joined]",
                    referer = "$NETEASE/",
                )
            } catch (e: CancellationException) {
                throw e // 切歌/取消搜索时不能吞掉,否则旧请求结果还会回写
            } catch (_: Exception) {
                noteNeteaseFailure(null)
                continue
            }
            val code = res.l("code")
            // 无 code 字段但带 songs 的响应仍按原样解析,不误判为风控
            if (code != null && code != 200L) {
                noteNeteaseFailure(code)
                continue
            }
            val got = parseDetailCovers(res)
            cacheVerifiedCovers(got)
            out += got
        }
        return out
    }

    /** 解灰站 detail 批量备选,分批 50;失败返回已拿到的部分 */
    private suspend fun jiehuiDetailCovers(ids: List<Long>): Map<Long, String> {
        if (ids.isEmpty()) return emptyMap()
        val out = mutableMapOf<Long, String>()
        for (chunk in ids.chunked(50)) {
            val res = try {
                getJson("$BASE/song/detail?ids=${chunk.joinToString(",")}")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            val got = parseDetailCovers(res)
            cacheVerifiedCovers(got)
            out += got
        }
        return out
    }

    /**
     * detail 响应解析:songs[].album/al.picUrl(兼容两套字段名,空串不算)。
     * 严格按返回歌曲自身 id 建映射(批量丢歌/乱序也不会按下标错配封面),
     * 同 id 重复时以第一条为准。
     */
    private fun parseDetailCovers(res: JsonElement): Map<Long, String> {
        val out = mutableMapOf<Long, String>()
        for (song in res.a("songs")?.items().orEmpty()) {
            val id = song.l("id") ?: continue
            if (id in out) continue
            val album = song.o("album") ?: song.o("al")
            val pic = album?.s("picUrl").https() ?: album?.s("blurPicUrl").https() ?: continue
            out[id] = pic
        }
        return out
    }

    /** 封面地址比对基准:统一 https 并去掉尺寸参数(?param=...),只比图片本身 */
    private fun coverBase(url: String?): String =
        url.https()?.substringBefore('?')?.trim().orEmpty()

    /** 专辑封面兜底:网易云官方 /api/album/<id> 优先,解灰站 /album 备选;失败返回 null */
    private suspend fun albumCover(albumId: Long): String? {
        val res = try {
            getJsonPreferNetease("$NETEASE/api/album/$albumId", "$BASE/album?id=$albumId")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val album = res.o("album") ?: return null
        return album.s("picUrl").https() ?: album.s("blurPicUrl").https()
    }

    /** 专辑列表缺封面时按专辑 id 逐个补(限并发 4,最多补一页),失败原样返回 */
    private suspend fun fillAlbumCovers(albums: List<JiehuiAlbum>): List<JiehuiAlbum> {
        val need = albums.filter { it.cover.isNullOrBlank() }.take(30)
        if (need.isEmpty()) return albums
        val sem = Semaphore(4)
        val pics = coroutineScope {
            need.map { a -> async { sem.withPermit { a.id to albumCover(a.id) } } }
                .awaitAll().mapNotNull { (id, pic) -> pic?.let { id to it } }.toMap()
        }
        if (pics.isEmpty()) return albums
        return albums.map { a ->
            val pic = pics[a.id]
            if (a.cover.isNullOrBlank() && !pic.isNullOrBlank()) a.copy(cover = pic) else a
        }
    }

    /**
     * 播放/入歌单前补封面(对应 BiliApi.ensureMeta 的解灰版),失败原样返回。
     * 已存歌单里 cover 为空的旧曲目也走这里懒补齐,不改存量数据格式。
     */
    suspend fun ensureCover(track: Track, verify: Boolean = true): Track {
        if (!track.isJiehui) return track
        // 已存的 http 明文封面先升级 https,否则 Coil 被 cleartext 拦一直不显示
        val upgraded = track.cover.https()
        val base = if (upgraded == track.cover) track else track.copy(cover = upgraded)
        val songId = track.songId ?: return base
        val coolingDown =
            System.currentTimeMillis() - (coverVerifyFailedAt[songId] ?: 0L) < 10 * 60 * 1000L
        if (!verify) {
            // 批量入队只补缺失,不逐首校验(播放到该曲时再校验,避免大歌单请求打爆);
            // 失败冷却期内空封面也不重查,免得反复入队反复打 detail
            return if (!base.cover.isNullOrBlank() || coolingDown) base
            else fillCovers(listOf(base)).firstOrNull() ?: base
        }
        // 播放时再核对一次:已有封面可能是歌单导入/专辑图兜底的错图,
        // 按 songId 查 detail,以 detail 封面为准。核对结果缓存,同曲不重复请求;
        // 查不到时保留现有封面,10 分钟冷却后再试。
        verifiedCovers[songId]?.let { correct ->
            return if (coverBase(base.cover) == coverBase(correct)) base
            else base.copy(cover = correct)
        }
        // 冷却对空封面同样生效:期内直接原样返回,不再走 fillCovers 重查
        // (旧逻辑空封面绕过冷却,每次播放都重新打一轮 detail)
        if (coolingDown) return base
        val correct = neteaseDetailCovers(listOf(songId))[songId]
            ?: jiehuiDetailCovers(listOf(songId))[songId]
        if (correct.isNullOrBlank()) {
            coverVerifyFailedAt[songId] = System.currentTimeMillis()
            // 本次失败后只再做一轮含专辑图兜底的补齐;之后进入冷却,
            // 上面的 coolingDown 分支保证期内不再重查
            return if (!base.cover.isNullOrBlank()) base
            else fillCovers(listOf(base)).firstOrNull() ?: base
        }
        return if (coverBase(base.cover) == coverBase(correct)) base
        else base.copy(cover = correct)
    }

    /* ---------------- 歌词 ---------------- */

    /**
     * 歌词:解灰站 /lyric 优先(用户要求显示解灰网站那边得到的歌词;
     * 此前网易云官方优先时解灰歌词整批显示不出来),解灰站拿不到/为空
     * 再查网易云官方 /api/song/lyric 备选。两边都返回 lrc.lyric
     * (LRC 时间轴文本),解析为歌词行;都失败返回空(UI 显示「无字幕」)。
     */
    suspend fun getLyrics(songId: Long): List<LyricLine> = getLyricsResult(songId).lines

    /**
     * 带质量版:解灰站成功=FULL;解灰站失败/为空降级网易云=DEGRADED
     * (LyricsStore 只短 TTL 缓存,之后会重试解灰站);都失败=EMPTY。
     */
    suspend fun getLyricsResult(songId: Long): LyricResult {
        val fromJiehui = fetchLyrics("$BASE/lyric?id=$songId", referer = null)
        if (fromJiehui.isNotEmpty()) {
            return LyricResult(
                fromJiehui.first().lines, LyricQuality.FULL, "jiehui",
                tracks = fromJiehui, defaultTrackId = "original",
            )
        }
        val fromNetease = fetchLyrics(
            "$NETEASE/api/song/lyric?id=$songId&lv=-1&kv=-1&tv=-1",
            referer = "$NETEASE/",
        )
        if (fromNetease.isNotEmpty()) {
            return LyricResult(
                fromNetease.first().lines, LyricQuality.DEGRADED, "netease-fallback",
                tracks = fromNetease, defaultTrackId = "original",
            )
        }
        return LyricResult.EMPTY
    }

    /**
     * 单个歌词接口请求+解析全部轨道:原文 lrc、翻译 tlyric、罗马音
     * romalrc(非空才保留);默认原文。失败/无歌词返回空,取消必须往外抛。
     */
    private suspend fun fetchLyrics(url: String, referer: String?): List<LyricTrack> {
        val res = try {
            getJson(url, referer = referer)
        } catch (e: CancellationException) {
            throw e // 切歌取消旧请求,不能吞掉后拿旧歌词覆盖新歌
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        if ((res.l("code") ?: 200L) != 200L) return emptyList()
        val tracks = mutableListOf<LyricTrack>()
        parseLrc(res.o("lrc")?.s("lyric") ?: res.s("lrc")).takeIf { it.isNotEmpty() }
            ?.let { tracks.add(LyricTrack("original", "原文", it)) }
        if (tracks.isEmpty()) return emptyList() // 无原文不拿翻译/罗马音顶替
        parseLrc(res.o("tlyric")?.s("lyric")).takeIf { it.isNotEmpty() }
            ?.let { tracks.add(LyricTrack("translation", "翻译", it)) }
        parseLrc(res.o("romalrc")?.s("lyric")).takeIf { it.isNotEmpty() }
            ?.let { tracks.add(LyricTrack("roma", "罗马音", it)) }
        return tracks
    }

    /** LRC 时间轴文本解析为歌词行;空/纯时间戳文本返回空 */
    private fun parseLrc(lrc: String?): List<LyricLine> {
        if (lrc.isNullOrBlank()) return emptyList()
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
    private fun brOf(quality: String): String = when (quality) {
        "low" -> "128"
        "standard" -> "192"
        "lossless" -> "2000"
        else -> "320"
    }

    fun streamUrl(songId: Long, quality: String, retry: Boolean = false): String {
        val base = "$BASE/meting/?type=url&id=$songId&br=${brOf(quality)}&stream=1"
        return if (retry) "$base&retry=1" else base
    }

    /* ---------------- 已解析播放地址缓存(只缓存地址,不缓存音频) ---------------- */

    private data class ResolvedUrl(val url: String, val expiresAt: Long)

    /**
     * songId|br -> 已解析地址(meting 302 的 Location,stream=1 时为站内代理地址)。
     * 歌单循环播放时命中缓存直接打开代理地址,不再每次请求 meting 重新取链;
     * 音频本身不落盘、不占本地空间。地址内含的真实直链可能带时效签名,
     * 缓存 2 小时,播放失败重试(force)时立即失效并带 retry=1 重新解析。
     */
    private val resolvedUrlCache = ConcurrentHashMap<String, ResolvedUrl>()
    private const val RESOLVED_URL_TTL_MS = 2 * 60 * 60 * 1000L

    /** 不跟随重定向的客户端:只拿 meting 的 302 Location,不下载音频正文 */
    private val noRedirectHttp: OkHttpClient by lazy {
        BiliApi.http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun invalidateResolvedUrl(songId: Long, quality: String) {
        resolvedUrlCache.remove("$songId|${brOf(quality)}")
    }

    /**
     * 解析可直接播放的地址:先查缓存,未命中才请求 meting 拿 302 Location 并缓存。
     * force=true(播放失败重试)先失效旧地址,再带 retry=1 让服务端重新探测。
     * 解析不到 Location(无音源 404 / 网络异常)时回退返回 meting 地址本身且不缓存,
     * 交给播放器按原有路径打开并走失败重试/跳曲逻辑,不改变失败语义。
     * 阻塞调用:只在播放器 DataSource 线程或 IO 线程使用。
     */
    fun resolveStreamUrl(songId: Long, quality: String, force: Boolean = false): String {
        if (songId <= 0) return streamUrl(songId, quality, retry = force)
        val key = "$songId|${brOf(quality)}"
        if (force) {
            resolvedUrlCache.remove(key)
        } else {
            resolvedUrlCache[key]?.let { hit ->
                if (System.currentTimeMillis() < hit.expiresAt) return hit.url
                resolvedUrlCache.remove(key, hit)
            }
        }
        val meting = streamUrl(songId, quality, retry = force)
        val resolved = try {
            val req = Request.Builder().url(meting)
                .header("User-Agent", BiliApi.UA)
                .header("Accept", "*/*")
                .build()
            noRedirectHttp.newCall(req).execute().use { resp ->
                if (resp.code in intArrayOf(301, 302, 303, 307, 308)) {
                    resp.header("Location")?.takeIf { it.isNotBlank() }?.let { loc ->
                        when {
                            loc.startsWith("http://") || loc.startsWith("https://") -> loc
                            loc.startsWith("/") -> BASE + loc
                            else -> "$BASE/$loc"
                        }
                    }
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
        if (resolved == null) return meting
        if (resolvedUrlCache.size > 256) {
            val now = System.currentTimeMillis()
            resolvedUrlCache.entries.removeIf { it.value.expiresAt <= now }
            if (resolvedUrlCache.size > 256) resolvedUrlCache.clear()
        }
        resolvedUrlCache[key] =
            ResolvedUrl(resolved, System.currentTimeMillis() + RESOLVED_URL_TTL_MS)
        return resolved
    }
}
