package com.shiyin.player.bili

import com.shiyin.player.data.Galbum
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.LyricQuality
import com.shiyin.player.data.LyricResult
import com.shiyin.player.data.LyricTrack
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.PageRef
import com.shiyin.player.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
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
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/* ---------------- 返回结构 ---------------- */

data class SearchResult(val items: List<Track>, val numResults: Int, val isEnd: Boolean)
data class UserSearchResult(val items: List<BiliUser>, val numResults: Int, val isEnd: Boolean)
data class BiliUser(
    val mid: Long,
    val name: String,
    val sign: String,
    val avatar: String?,
    val fans: Long,
    val videos: Int,
)
data class VideoInfo(
    val bvid: String,
    val aid: Long,
    val title: String,
    val author: String,
    val cover: String?,
    val duration: Int,
    val cid: Long,
    val pages: List<PageRef>,
    val pubdate: Long = 0, // 视频发布时间(Unix 秒)
)
data class AudioSrc(val url: String, val kind: String, val bandwidth: Long)
data class UserVideosResult(val items: List<Track>, val count: Int, val isEnd: Boolean)
data class FavList(
    val title: String,
    val author: String,
    val cover: String?,
    val items: List<Track>,
    val total: Int = 0,
    /** 未全量拉完时的说明(未登录/过期/中途失败),已拉到的部分仍可存为歌单 */
    val partialNote: String? = null,
)
/** 自己创建的收藏夹(登录后「我的收藏夹」列表用) */
data class FavFolder(val id: Long, val title: String, val cover: String?, val mediaCount: Int)
data class ParseResult(val items: List<Track>, val collections: List<Galbum>, val errors: List<String>, val notes: List<String> = emptyList())

private data class VideoRef(val bvid: String? = null, val aid: Long? = null, val explicitP: Int? = null)

/**
 * B站接口层 —— bilimusic server.js 的 Kotlin 移植:
 * 搜索(buvid cookie + 412 重试)/ 视频信息 / 音源解析(playurl DASH)/
 * UP主作品(老接口优先 + wbi 签名兜底)/ 收藏夹 / b23.tv 短链 / 粘贴文本解析。
 */
object BiliApi {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/89.0.4389.90 Safari/537.36 Edg/89.0.774.63"
    const val BILI_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 13_2_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.0.3 Mobile/15E148 Safari/604.1 Edg/114.0.0.0"

    const val PAGE_SIZE = 20

    /** 共享 HTTP 客户端(音频 DataSource 也用它,需跟随重定向) */
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    /* ---------------- 内存缓存 ---------------- */

    private val cache = ConcurrentHashMap<String, Pair<Long, Any?>>()

    private fun cacheGet(key: String): Any? {
        val hit = cache[key] ?: return null
        if (System.currentTimeMillis() > hit.first) {
            cache.remove(key)
            return null
        }
        return hit.second
    }

    private fun cacheSet(key: String, value: Any?, ttlMs: Long) {
        if (cache.size > 512) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.first <= now }
        }
        cache[key] = Pair(System.currentTimeMillis() + ttlMs, value)
    }

    fun cacheDelPrefix(prefix: String) {
        for (k in cache.keys) if (k.startsWith(prefix)) cache.remove(k)
    }

    /* ---------------- JSON 取值工具 ---------------- */

    private fun JsonElement.o(key: String): JsonElement? = (this as? JsonObject)?.get(key)
    private fun JsonElement.a(key: String): JsonArray? = (this as? JsonObject)?.get(key) as? JsonArray
    private fun JsonElement.s(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content
    private fun JsonElement.i(key: String): Int? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
    private fun JsonElement.l(key: String): Long? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()
    private fun JsonElement.d(key: String): Double? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()
    private fun JsonElement.items(): List<JsonElement> = (this as? JsonArray)?.toList() ?: emptyList()

    /** duration 字段:可能是数字也可能是 "3:25"(在本对象上取 duration 键) */
    private fun JsonElement.dur(): Int {
        val c = s("duration") ?: return 0
        return durationToSec(c)
    }

    /* ---------------- 通用工具 ---------------- */

    fun decodeEntities(s: String?): String {
        if (s.isNullOrEmpty()) return ""
        return s
            .replace(Regex("(<em[^>]*>)|(</em>)"), "")
            .replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
                runCatching { String(Character.toChars(m.groupValues[1].toInt(16))) }.getOrDefault(m.value)
            }
            .replace(Regex("&#(\\d+);")) { m ->
                runCatching { String(Character.toChars(m.groupValues[1].toInt())) }.getOrDefault(m.value)
            }
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
    }

    fun durationToSec(d: String?): Int {
        if (d.isNullOrBlank()) return 0
        return if (d.contains(':')) {
            d.split(":").fold(0) { acc, cur -> acc * 60 + (cur.trim().toIntOrNull() ?: 0) }
        } else {
            d.toDoubleOrNull()?.toInt() ?: 0
        }
    }

    fun httpsUrl(u: String?): String? {
        if (u.isNullOrEmpty()) return null
        return if (u.startsWith("//")) "https:$u" else u.replace(Regex("^http://"), "https://")
    }

    fun formatDuration(sec: Int): String {
        if (sec <= 0) return "--:--"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    fun formatCount(n: Long): String = when {
        n >= 100_000_000 -> String.format("%.1f亿", n / 1e8)
        n >= 10_000 -> String.format("%.1f万", n / 1e4)
        else -> n.toString()
    }

    private suspend fun getJson(url: String, headers: Map<String, String>): JsonElement =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: throw IOException("空响应")
                json.parseToJsonElement(body)
            }
        }

    private suspend fun getBili(url: String, headers: Map<String, String>): JsonElement {
        val res = getJson(url, headers)
        val code = res.i("code") ?: -1
        if (code != 0) throw BiliException(code, res.s("message") ?: "")
        return res
    }

    class BiliException(val code: Int, message: String) : IOException(message.ifBlank { "code=$code" })

    private fun encodeParam(v: String): String =
        URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    /* ---------------- B站 Cookie(搜索需要 buvid) ---------------- */

    private val cookieMutex = Mutex()

    suspend fun getCookie(forceRefresh: Boolean = false) = cookieMutex.withLock {
        val s = AppStore.settings.value
        if (!forceRefresh && !s.buvid3.isNullOrBlank()) return@withLock
        val res = getJson("https://api.bilibili.com/x/frontend/finger/spi", mapOf("User-Agent" to BILI_UA))
        val b3 = res.o("data")?.s("b_3")
            ?: throw IOException("获取 buvid cookie 失败")
        val b4 = res.o("data")?.s("b_4") ?: ""
        AppStore.settings.value = s.copy(buvid3 = b3, buvid4 = b4)
        AppStore.saveSettings()
    }

    /** buvid + 登录 Cookie 合并(登录可选,未登录只有 buvid,行为与旧版一致) */
    private fun cookieHeader(): String {
        val s = AppStore.settings.value
        // buvid 还没取到时不要发 "buvid3=;buvid4=" 空值 cookie,可能触发风控/超时
        val buvid = listOfNotNull(
            s.buvid3?.takeIf { it.isNotBlank() }?.let { "buvid3=$it" },
            s.buvid4?.takeIf { it.isNotBlank() }?.let { "buvid4=$it" },
        ).joinToString(";")
        val login = BiliAuth.cookieHeader()
        return listOf(buvid, login).filter { it.isNotBlank() }.joinToString("; ")
    }

    /** 只带登录 Cookie(不带 buvid):playurl 等带 buvid 会 412 的接口用 */
    private fun withLogin(headers: Map<String, String>): Map<String, String> {
        val login = BiliAuth.cookieHeader()
        return if (login.isBlank()) headers else headers + ("cookie" to login)
    }

    /* ---------------- 搜索 ---------------- */

    private val SEARCH_HEADERS = mapOf(
        "user-agent" to UA,
        "accept" to "application/json, text/plain, */*",
        "origin" to "https://search.bilibili.com",
        "sec-fetch-site" to "same-site",
        "sec-fetch-mode" to "cors",
        "sec-fetch-dest" to "empty",
        "referer" to "https://search.bilibili.com/",
        "accept-language" to "zh-CN,zh;q=0.9,en;q=0.8,en-GB;q=0.7,en-US;q=0.6",
    )

    private suspend fun searchOnce(keyword: String, page: Int, searchType: String): JsonElement {
        getCookie()
        val params = mapOf(
            "context" to "",
            "page" to page.toString(),
            "order" to "",
            "page_size" to PAGE_SIZE.toString(),
            "keyword" to keyword,
            "duration" to "",
            "tids_1" to "",
            "tids_2" to "",
            "__refresh__" to "true",
            "_extra" to "",
            "highlight" to "1",
            "single_column" to "0",
            "platform" to "pc",
            "from_source" to "",
            "search_type" to searchType,
            "dynamic_offset" to "0",
        )
        val qs = params.entries.joinToString("&") { "${it.key}=${encodeParam(it.value)}" }
        return getJson(
            "https://api.bilibili.com/x/web-interface/search/type?$qs",
            SEARCH_HEADERS + ("cookie" to cookieHeader()),
        )
    }

    private suspend fun searchWithRetry(keyword: String, page: Int, type: String): JsonElement {
        var res = searchOnce(keyword, page, type)
        val code = res.i("code") ?: -1
        if (code == 412 || code == -412) {
            getCookie(true)
            res = searchOnce(keyword, page, type)
        }
        val retryCode = res.i("code") ?: -1
        if (retryCode != 0) throw BiliException(retryCode, res.s("message") ?: "")
        return res
    }

    private fun formatSearchItem(v: JsonElement): Track = Track(
        bvid = v.s("bvid"),
        aid = v.l("aid"),
        cid = v.l("cid"),
        title = decodeEntities(v.s("title")),
        author = decodeEntities(v.s("author") ?: ""),
        cover = httpsUrl(v.s("pic")),
        duration = v.dur(),
        play = v.l("play") ?: 0,
        pubdate = v.l("pubdate") ?: 0,
    )

    suspend fun searchVideos(keyword: String, page: Int): SearchResult {
        val res = searchWithRetry(keyword, page, "video")
        val data = res.o("data")
        val raw = data?.a("result")?.items().orEmpty().filter { it.s("type") == "video" }
        val items = raw.map { formatSearchItem(it) }
        val numResults = data?.i("numResults") ?: 0
        return SearchResult(items, numResults, numResults <= page * PAGE_SIZE)
    }

    suspend fun searchUsers(keyword: String, page: Int): UserSearchResult {
        val res = searchWithRetry(keyword, page, "bili_user")
        val data = res.o("data")
        val items = data?.a("result")?.items().orEmpty()
            .filter { it.s("type") == "bili_user" }
            .map { u ->
                BiliUser(
                    mid = u.l("mid") ?: 0,
                    name = decodeEntities(u.s("uname") ?: ""),
                    sign = decodeEntities(u.s("usign") ?: ""),
                    avatar = httpsUrl(u.s("upic")),
                    fans = u.l("fans") ?: 0,
                    videos = u.i("videos") ?: 0,
                )
            }
        val numResults = data?.i("numResults") ?: 0
        return UserSearchResult(items, numResults, numResults <= page * PAGE_SIZE)
    }

    /* ---------------- wbi 签名(UP主作品列表兜底) ---------------- */

    @Volatile
    private var wbiKeys: Pair<String, String>? = null

    @Volatile
    private var wbiKeyDate = ""
    private val wbiMutex = Mutex()

    /** wbi 密钥为 32 位字符串;空/短密钥是毒化缓存,绝不能存下来用一整天 */
    private fun validWbiKeys(keys: Pair<String, String>): Boolean =
        keys.first.length >= 32 && keys.second.length >= 32

    private suspend fun getWbiKeys(forceRefresh: Boolean = false): Pair<String, String> =
        wbiMutex.withLock {
            val today = LocalDate.now().toString()
            val cached = wbiKeys
            if (!forceRefresh && cached != null && validWbiKeys(cached) && wbiKeyDate == today) {
                return@withLock cached
            }
            if (cached != null && !validWbiKeys(cached)) {
                // 已毒化的空/短密钥先清掉,刷新失败也不能继续拿它签名
                wbiKeys = null
                wbiKeyDate = ""
            }
            val res = getBili(
                "https://api.bilibili.com/x/web-interface/nav",
                withLogin(mapOf("user-agent" to UA)),
            )
            val w = res.o("data")?.o("wbi_img") ?: throw IOException("获取 wbi 密钥失败")
            val img = w.s("img_url")?.split("/")?.lastOrNull()?.split(".")?.firstOrNull() ?: ""
            val sub = w.s("sub_url")?.split("/")?.lastOrNull()?.split(".")?.firstOrNull() ?: ""
            val fresh = Pair(img, sub)
            if (!validWbiKeys(fresh)) {
                throw IOException("获取 wbi 密钥失败:密钥长度异常")
            }
            wbiKeys = fresh
            wbiKeyDate = today
            fresh
        }

    // bilibili wbi mixin 表(2023-11 标准版)
    private val MIXIN_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 49, 19, 1, 3, 24, 52, 13, 42,
        27, 41, 25, 28, 12, 55, 34, 21, 44, 7, 9, 40, 6, 26, 29, 33, 30, 45, 51, 22,
        38, 39, 35, 54, 11, 36, 48, 4, 14, 5, 37, 43, 16, 20,
    )

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun wbiSign(params: Map<String, String>, keys: Pair<String, String>): String {
        val combined = keys.first + keys.second
        if (combined.length < 64) throw IOException("wbi 密钥无效")
        val mixinKey = MIXIN_TAB.map { combined[it] }.joinToString("").take(32)
        val all = params + ("wts" to (System.currentTimeMillis() / 1000).toString())
        val qs = all.entries.sortedBy { it.key }
            .joinToString("&") {
                "${it.key}=" + encodeParam(it.value.replace(Regex("[!'()*]"), ""))
            }
        return qs + "&w_rid=" + md5(qs + mixinKey)
    }

    private fun formatArcSearch(d: JsonElement, page: Int, ps: Int): UserVideosResult {
        val vlist = d.o("list")?.a("vlist")?.items().orEmpty()
        val items = vlist.map { v ->
            Track(
                bvid = v.s("bvid"),
                aid = v.l("aid"),
                title = decodeEntities(v.s("title")),
                author = decodeEntities(v.s("author") ?: ""),
                cover = httpsUrl(v.s("pic")),
                duration = v.dur(),
                play = v.l("play") ?: 0,
                pubdate = v.l("pubdate") ?: 0,
            )
        }
        val count = d.o("page")?.i("count") ?: items.size
        // 空页也视为到底,避免 UI 无限点「加载更多」空转
        return UserVideosResult(items, count, items.isEmpty() || page * ps >= count)
    }

    /** 老接口(移动端头)一页;失败抛 BiliException/IO 异常由调用方决定是否兜底 */
    private suspend fun arcSearchOld(mid: Long, page: Int, ps: Int): UserVideosResult {
        val res = getJson(
            "https://api.bilibili.com/x/space/arc/search?mid=$mid&ps=$ps&pn=$page&order=pubdate",
            mapOf(
                "user-agent" to BILI_UA,
                "accept" to "application/json, text/plain, */*",
                "referer" to "https://m.bilibili.com/space/$mid",
                "x-requested-with" to "XMLHttpRequest",
                "cookie" to cookieHeader(),
            ),
        )
        val code = res.i("code") ?: -1
        if (code != 0 || res.o("data") == null) {
            throw BiliException(code, res.s("message") ?: "老接口无数据")
        }
        return formatArcSearch(res.o("data")!!, page, ps)
    }

    /** wbi 签名接口一页;withCookie=false 时不带 buvid(访客 cookie 有时反而触发未登录限制),登录 Cookie 始终带 */
    private suspend fun arcSearchWbi(mid: Long, page: Int, ps: Int, withCookie: Boolean): UserVideosResult {
        val keys = getWbiKeys()
        val params = mapOf(
            "mid" to mid.toString(),
            "ps" to ps.toString(),
            "tid" to "0",
            "pn" to page.toString(),
            "web_location" to "1550101",
            "order_avoided" to "true",
            "order" to "pubdate",
            "keyword" to "",
            "platform" to "web",
            "dm_img_list" to "[]",
            "dm_img_str" to "V2ViR0wgMS4wIChPcGVuR0wgRVMgMi4wIENocm9tZXVtKQ",
            "dm_cover_img_str" to "QU5HTEUgKE5WSURJQSwgTlZJRElBIEdlRm9yY2UgR1RYIDE2NTAgKDB4MDAwMDFGOTEpIERpcmVjdDNEMTEgdnNfNV8wIHBzXzVfMCwgRDNEMTEpR29vZ2xlIEluYy4gKE5WSURJQQ",
            "dm_img_inter" to "{\"ds\":[],\"wh\":[0,0,0],\"of\":[0,0,0]}",
        )
        val qs = wbiSign(params, keys)
        val headers = mutableMapOf(
            "user-agent" to UA,
            "accept" to "*/*",
            "origin" to "https://space.bilibili.com",
            "sec-fetch-site" to "same-site",
            "sec-fetch-mode" to "cors",
            "sec-fetch-dest" to "empty",
            "referer" to "https://space.bilibili.com/$mid/video",
        )
        if (withCookie) headers["cookie"] = cookieHeader()
        else BiliAuth.cookieHeader().takeIf { it.isNotBlank() }?.let { headers["cookie"] = it }
        val res = getBili("https://api.bilibili.com/x/space/wbi/arc/search?$qs", headers)
        return formatArcSearch(res.o("data") ?: JsonObject(emptyMap()), page, ps)
    }

    /**
     * UP主视频列表。Issue #1:旧版 ps=30,翻到第 12~14 页(360~420 个)时
     * B站未登录/风控开始拦截(老接口失败、wbi 兜底报「账号未登录」)。
     * 改善:每页 ps 提到上限 50(同样页数能多拿约 2/3);
     * 老接口 → wbi 带 cookie → 刷新 buvid 后 wbi 重试 → wbi 不带 cookie,
     * 任一成功即返回;全部被拦时把错误说准确(未登录限制),不误导用户找登录入口。
     */
    suspend fun getUserVideos(mid: Long, page: Int): UserVideosResult {
        getCookie()
        val ps = 50
        var lastErr: Exception? = null

        fun acceptable(r: UserVideosResult): Boolean =
            r.items.isNotEmpty() || page == 1 || r.count <= (page - 1) * ps

        try {
            val r = arcSearchOld(mid, page, ps)
            if (acceptable(r)) return r
            lastErr = IOException("老接口返回空页")
        } catch (e: Exception) {
            lastErr = e
        }
        try {
            val r = arcSearchWbi(mid, page, ps, withCookie = true)
            if (acceptable(r)) return r
            lastErr = IOException("wbi 接口返回空页")
        } catch (e: Exception) {
            lastErr = e
        }
        // 风控/未登录类错误:刷新 buvid 再试,并试一次不带 cookie
        val code = (lastErr as? BiliException)?.code
        if (code == -352 || code == -412 || code == 412 || code == -101) {
            runCatching { getCookie(true) }
            try {
                val r = arcSearchWbi(mid, page, ps, withCookie = true)
                if (acceptable(r)) return r
            } catch (e: Exception) {
                lastErr = e
            }
            try {
                val r = arcSearchWbi(mid, page, ps, withCookie = false)
                if (acceptable(r)) return r
            } catch (e: Exception) {
                lastErr = e
            }
        }
        val err = lastErr ?: IOException("获取作品失败")
        if (err is BiliException && (err.code == -101 || (err.message ?: "").contains("未登录"))) {
            if (BiliAuth.isLoggedIn) BiliAuth.markExpired()
            throw BiliException(
                err.code,
                if (BiliAuth.expired.value) {
                    "B站登录已过期:投稿列表翻到深页需要登录态,可到设置页重新扫码登录,已加载的作品可正常播放"
                } else {
                    "B站未登录限制:投稿列表翻到深页需要登录态,可到设置页扫码登录(可选),已加载的作品可正常播放"
                },
            )
        }
        throw err
    }

    /* ---------------- 视频信息 ---------------- */

    suspend fun videoInfo(bvid: String?, aid: Long?): VideoInfo {
        val cacheKey = if (!bvid.isNullOrBlank()) "view:$bvid" else "view:av${aid ?: 0}"
        (cacheGet(cacheKey) as? VideoInfo)?.let { return it }

        val qs = if (!bvid.isNullOrBlank()) "bvid=${encodeParam(bvid)}" else "aid=${aid ?: 0}"
        val res = getBili(
            "https://api.bilibili.com/x/web-interface/view?$qs",
            withLogin(mapOf("user-agent" to UA, "referer" to "https://www.bilibili.com/")),
        )
        val d = res.o("data") ?: throw IOException("获取视频信息失败")
        // 归属校验:返回的 bvid/aid 与请求不一致说明存量条目 id 对不上,
        // 绝不能拿它的 cid/pages 去配当前视频(字幕/playurl 会串到别的视频)
        val respBvid = d.s("bvid")?.trim()
        val respAid = d.l("aid")
        if (!bvid.isNullOrBlank() && !respBvid.isNullOrBlank() && respBvid != bvid.trim()) {
            throw IOException("视频信息归属不一致")
        }
        if (bvid.isNullOrBlank() && aid != null && aid > 0 && respAid != null && respAid > 0 && respAid != aid) {
            throw IOException("视频信息归属不一致")
        }
        val pages = d.a("pages")?.items().orEmpty().mapIndexed { idx, pg ->
            PageRef(
                p = pg.i("p") ?: (idx + 1),
                part = decodeEntities(pg.s("part") ?: ""),
                duration = pg.dur(),
                cid = pg.l("cid") ?: 0,
            )
        }.filter { it.cid > 0 }.distinctBy { it.p }
        val info = VideoInfo(
            bvid = d.s("bvid") ?: bvid ?: "",
            aid = d.l("aid") ?: aid ?: 0,
            title = decodeEntities(d.s("title")),
            author = decodeEntities(d.o("owner")?.s("name") ?: ""),
            cover = httpsUrl(d.s("pic")),
            duration = d.dur(),
            cid = d.l("cid") ?: pages.firstOrNull()?.cid ?: 0,
            pages = pages,
            pubdate = d.l("pubdate") ?: 0,
        )
        cacheSet(cacheKey, info, 10 * 60 * 1000)
        return info
    }

    /* ---------------- 音源解析 ---------------- */

    /**
     * playurl 解析 DASH 音频流。注意:不能带 buvid cookie,否则 412 风控;登录 Cookie 可带(解锁更高码率)。
     * 只缓存已解析直链地址(不缓存音频):按 bvid+cid+音质+登录态缓存 2 小时,
     * 歌单循环播放不重复请求 playurl;force = true 先失效旧地址再重新解析(403 重试用)。
     */
    private val audioMutex = Mutex()

    suspend fun resolveAudio(bvid: String, cid: Long, quality: String, force: Boolean = false): AudioSrc =
        audioMutex.withLock {
            val key = "audio:$bvid|$cid|$quality|${BiliAuth.authEpoch}"
            if (force) cache.remove(key)
            else (cacheGet(key) as? AudioSrc)?.let { return@withLock it }
            val res = getBili(
                "https://api.bilibili.com/x/player/playurl?bvid=${encodeParam(bvid)}&cid=$cid&fnval=16",
                withLogin(mapOf("user-agent" to UA, "referer" to "https://www.bilibili.com/")),
            )
            val d = res.o("data") ?: throw IOException("解析音源失败")
            var url: String? = null
            var kind = "durl"
            var bandwidth = 0L
            val dashAudio = d.o("dash")?.a("audio")?.items().orEmpty()
            if (dashAudio.isNotEmpty()) {
                kind = "dash"
                val sorted = dashAudio.sortedBy { it.l("bandwidth") ?: 0 }
                val pick = when (quality) {
                    "low" -> sorted.first()
                    "standard" -> sorted[minOf(1, sorted.size - 1)]
                    else -> sorted.last()
                }
                url = pick.s("baseUrl") ?: pick.a("backupUrl")?.items()?.firstOrNull()?.s("url")
                    ?: pick.a("backup_url")?.items()?.firstOrNull()?.s("url")
                bandwidth = pick.l("bandwidth") ?: 0
            } else {
                url = d.a("durl")?.items()?.firstOrNull()?.s("url")
            }
            if (url.isNullOrEmpty()) throw IOException("该视频没有可用的音频流")
            val out = AudioSrc(httpsUrl(url)!!, kind, bandwidth)
            cacheSet(key, out, 2 * 60 * 60 * 1000)
            out
        }

    /* ---------------- b23.tv 短链 ---------------- */

    suspend fun resolveRedirect(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        http.newCall(req).execute().use { resp -> resp.request.url.toString() }
    }

    /* ---------------- 收藏夹 ---------------- */

    /**
     * 收藏夹全量拉取。Issue #1:旧版 ps=20 且只循环 25 页,写死上限 500,
     * 收藏夹上限 1000 时后一半加载不了。改为按 has_more 一直翻到尾
     * (安全上限 100 页=2000 条),单页失败重试一次,页间稍作间隔防风控;
     * onProgress(已加载数, 总数) 供 UI 显示进度。
     */
    /**
     * 自己创建的收藏夹列表(需登录;未登录返回空,不催登录)。
     * x/v3/fav/folder/created/list-all?up_mid=<自己的 UID>,带登录 Cookie,
     * 含私密收藏夹;点开后用 fetchFavList 全量加载。
     */
    suspend fun fetchMyFavFolders(): List<FavFolder> {
        val mid = BiliAuth.account.value?.mid ?: return emptyList()
        if (!BiliAuth.isLoggedIn) return emptyList()
        val res = try {
            getBili(
                "https://api.bilibili.com/x/v3/fav/folder/created/list-all?up_mid=$mid",
                withLogin(mapOf("user-agent" to UA, "referer" to "https://www.bilibili.com/")),
            )
        } catch (e: BiliException) {
            if (e.code == -101) BiliAuth.markExpired()
            throw e
        }
        return res.o("data")?.a("list")?.items().orEmpty().mapNotNull { f ->
            val id = f.l("id") ?: return@mapNotNull null
            FavFolder(
                id = id,
                title = decodeEntities(f.s("title")).ifBlank { "收藏夹 $id" },
                cover = httpsUrl(f.s("cover")),
                mediaCount = f.i("media_count") ?: 0,
            )
        }
    }

    suspend fun fetchFavList(
        mediaId: String,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): FavList {
        val items = mutableListOf<Track>()
        val seen = mutableSetOf<String>()
        var title = "收藏夹 $mediaId"
        var author = ""
        var cover: String? = null
        var total = 0
        var partialNote: String? = null
        val ps = 20

        fun isAuthErr(e: Exception?): Boolean {
            val be = e as? BiliException ?: return false
            return be.code == -101 || (be.message ?: "").contains("未登录") ||
                (be.message ?: "").contains("请先登录")
        }

        fun authNote(loaded: Int): String {
            if (BiliAuth.isLoggedIn) BiliAuth.markExpired()
            return if (BiliAuth.expired.value) {
                "B站登录已过期,只加载了前 $loaded 首,到设置页重新扫码登录后可加载全部"
            } else {
                "未登录只能加载前 $loaded 首,到设置页扫码登录后可加载全部(含私密收藏夹)"
            }
        }

        for (pn in 1..100) {
            var res: JsonElement? = null
            var lastErr: Exception? = null
            for (attempt in 0..1) {
                try {
                    val r = getJson(
                        "https://api.bilibili.com/x/v3/fav/resource/list?media_id=$mediaId&platform=web&ps=$ps&pn=$pn",
                        withLogin(mapOf("user-agent" to UA, "referer" to "https://www.bilibili.com/")),
                    )
                    val code = r.i("code") ?: -1
                    if (code != 0) throw BiliException(code, r.s("message") ?: "")
                    res = r
                    break
                } catch (e: Exception) {
                    lastErr = e
                    // 未登录/过期重试也没用,立即停,避免反复请求报错
                    if (isAuthErr(e)) break
                    if (attempt == 0) delay(600)
                }
            }
            if (res == null) {
                if (pn == 1) {
                    if (isAuthErr(lastErr)) {
                        if (BiliAuth.isLoggedIn) BiliAuth.markExpired()
                        throw BiliException(
                            -101,
                            if (BiliAuth.expired.value) {
                                "B站登录已过期,这个收藏夹需要登录才能查看,到设置页重新扫码登录后再试"
                            } else {
                                "这个收藏夹需要登录才能查看(私密收藏夹或未登录限制),到设置页扫码登录后再试"
                            },
                        )
                    }
                    throw lastErr ?: IOException("收藏夹加载失败")
                }
                // 后续页拉不到:保留已加载部分可存为歌单,只提示一次,不整单失败
                partialNote = if (isAuthErr(lastErr)) {
                    authNote(items.size)
                } else {
                    "收藏夹只加载了前 ${items.size} 首(后续分页失败:${lastErr?.message ?: "未知错误"}),已加载部分可正常使用"
                }
                break
            }
            val d = res.o("data")
            if (pn == 1) {
                title = decodeEntities(d?.o("info")?.s("title")).ifBlank { title }
                author = decodeEntities(d?.o("info")?.o("upper")?.s("name") ?: "")
                total = d?.o("info")?.i("media_count") ?: 0
            }
            val medias = d?.a("medias")?.items().orEmpty()
            for (m in medias) {
                if ((m.i("type") ?: 0) == 2 && (m.s("bvid") != null || m.l("id") != null)) {
                    val t = Track(
                        bvid = m.s("bvid"),
                        aid = m.l("id"),
                        p = 1,
                        title = decodeEntities(m.s("title")),
                        author = decodeEntities(m.o("upper")?.s("name") ?: ""),
                        cover = httpsUrl(m.s("cover")),
                        duration = m.dur(),
                        pubdate = m.l("pubtime") ?: 0,
                        pagesCount = 1,
                    )
                    if (seen.add(t.key)) items.add(t)
                }
            }
            if (cover == null && items.isNotEmpty()) cover = items[0].cover
            onProgress?.invoke(items.size, total)
            val hasMore = ((d as? JsonObject)?.get("has_more") as? JsonPrimitive)?.content
            if (hasMore == "false" || hasMore == "0") break
            if (medias.isEmpty()) break
            if (total > 0 && pn * ps >= total) break
            delay(120) // 页间间隔,避免连翻 50 页触发风控
        }
        return FavList(title, author, cover, items, total, partialNote)
    }

    /* ---------------- CC 字幕(歌词) ---------------- */

    /**
     * B站视频字幕 → 歌词行(Issue #1 第 3 项)。
     * (老接口 x/player/v2 / wbi 版 x/player/wbi/v2) × (带 buvid / 只带登录
     * Cookie)组合逐个试,优先 AI 中文字幕(ai-zh),其次人工中文,再次任意 AI;
     * subtitle_url 指向 JSON(body:[{from,to,content}],秒)。
     * 带登录 Cookie 时可拿到 AI 字幕(ai-zh,未登录时 B站通常不下发);
     * 无字幕/接口被拦时返回空列表,UI 给一句轻提示即可,不催登录。
     */
    suspend fun getSubtitles(track: Track): List<LyricLine> = getSubtitlesResult(track).lines

    /** 经 videoInfo 权威分P表校验后的分P身份(bvid/aid/cid/分P时长) */
    data class ValidatedPart(val bvid: String, val aid: Long, val cid: Long, val durationSec: Int)

    /**
     * 校验/纠正 cid 归属:存量歌单/队列的 cid 可能缺失(c0)、是别的分P的、
     * 甚至是别的视频的(ensureMeta 带分P表时只按表取 cid,不验表归属;
     * ensureMeta 失败时原样返回旧 cid)。此前字幕按 ensureMeta 给的 cid
     * 直接请求,只靠 player/v2 响应里的 bvid/cid/aid 字段做归属校验,
     * 响应不带这些字段时校验落空,错 cid 的字幕就会串台显示。
     * 这里以 videoInfo 的权威分P表为准:优先按 p 取 cid(与标题/分P一致),
     * p 匹配不到但 cid 在表内则按 cid 所在分P,p 与 cid 都对不上返回 null。
     * 校验本身失败(网络/风控)也返回 null:身份不确定宁可无字幕。
     * 播放器解析音频时同样走这里,保证音频与字幕永远是同一分P。
     */
    suspend fun validatedPart(bvid: String?, aid: Long?, p: Int, cid: Long?): ValidatedPart? {
        if (bvid.isNullOrBlank() && (aid == null || aid <= 0)) return null
        val info = try {
            videoInfo(bvid?.trim()?.takeIf { it.isNotBlank() }, aid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val canonBvid = info.bvid.trim().takeIf { it.isNotBlank() } ?: return null
        val pgByP = info.pages.firstOrNull { it.p == p }
        val pgByCid = cid?.takeIf { it > 0 }?.let { c -> info.pages.firstOrNull { it.cid == c } }
        val chosen = pgByP ?: pgByCid
        val resolvedCid: Long = chosen?.cid?.takeIf { it > 0 }
            ?: (if (p <= 1) info.cid.takeIf { it > 0 } else null)
            ?: return null
        return ValidatedPart(
            bvid = canonBvid,
            aid = info.aid,
            cid = resolvedCid,
            durationSec = chosen?.duration?.takeIf { it > 0 } ?: info.duration,
        )
    }

    /**
     * 带质量版:已登录以拿到 ai-zh 正文为终止条件,人工/其他字幕只作降级
     * 兜底继续换组合重试;降级结果短 TTL 缓存,不能永久挡住 AI 字幕。
     * 质量判定:ai-zh=FULL;人工中文已登录或 need_login_subtitle 时=DEGRADED,
     * 未登录且无需登录=FULL;其他语言=DEGRADED。
     */
    suspend fun getSubtitlesResult(track: Track): LyricResult {
        if (track.isJiehui) return LyricResult.EMPTY
        val meta = ensureMeta(track)
        // 身份校验前置到查缓存之前:错 cid 时先纠正到本分P的 cid,
        // 校验不过直接无字幕,绝不拿错 cid 请求/命中旧缓存串台
        val validated = validatedPart(meta.bvid, meta.aid, meta.p, meta.cid)
            ?: return LyricResult.EMPTY
        val bvid = validated.bvid
        val cid = validated.cid
        val partDurationSec = validated.durationSec
        val epochAtStart = BiliAuth.authEpoch
        val loggedInAtStart = BiliAuth.isLoggedIn
        // 缓存键带登录态代次:登录/退出/过期后旧结果自然失效
        // (BiliAuth 变化时还会 cacheDelPrefix("sub:") 主动清掉)
        val cacheKey = "sub2:$bvid|$cid|e$epochAtStart"
        (cacheGet(cacheKey) as? LyricResult)?.let { return it }
        // 先确保 buvid 已取到(从歌单直接播放时可能还没走过搜索)
        try {
            getCookie()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // buvid 取不到也继续:登录 Cookie/无 cookie 仍可能拿到字幕列表
        }

        fun cacheResult(result: LyricResult) {
            // 请求中途登录态变化:结果不写新登录态的缓存
            if (BiliAuth.authEpoch != epochAtStart) return
            // 只缓存完整结果:降级/未确认结果若进内层缓存,切走再切回
            // 也会被旧降级结果挡住、不会重新拉取确认(LyricsStore 的
            // 降级缓存会在切歌时清掉,内层不能再留一份)
            if (result.quality == LyricQuality.FULL) {
                cacheSet(cacheKey, result, 30 * 60 * 1000L)
            }
        }

        // 返回字幕列表 + need_login_subtitle(AI 字幕需登录才下发) + 错误码
        suspend fun subtitleList(
            wbi: Boolean,
            loginOnly: Boolean,
        ): Triple<List<JsonElement>, Boolean, Int?> {
            val url = if (!wbi) {
                // 老接口按 aid+cid 查字幕(与本地测试脚本一致);只带 bvid 时
                // B站后端偶发把别的视频的字幕轨道映射回来,响应归属字段
                // 却仍是本视频,单靠响应校验挡不住
                if (validated.aid > 0) {
                    "https://api.bilibili.com/x/player/v2?aid=${validated.aid}&cid=$cid&subtitle=1"
                } else {
                    "https://api.bilibili.com/x/player/v2?bvid=${encodeParam(bvid)}&cid=$cid&subtitle=1"
                }
            } else {
                val params = mutableMapOf("bvid" to bvid, "cid" to cid.toString())
                validated.aid.takeIf { it > 0 }?.let { params["aid"] = it.toString() }
                "https://api.bilibili.com/x/player/wbi/v2?${wbiSign(params, getWbiKeys())}"
            }
            val cookie = if (loginOnly) BiliAuth.cookieHeader() else cookieHeader()
            val headers = mutableMapOf(
                "user-agent" to UA,
                "referer" to "https://www.bilibili.com/video/$bvid",
            )
            if (cookie.isNotBlank()) headers["cookie"] = cookie
            val data = getBili(url, headers).o("data")
            // 归属校验:player/v2 以 cid 为准,bvid 与 cid 不配对时 B站可能
            // 返回 cid 所属视频的字幕。响应里 bvid/cid/aid 任一与请求不一致
            // 就整表丢弃(宁可无字幕,绝不显示别的视频的字幕)
            val respBvid = data?.s("bvid")?.trim()
            val respCid = data?.l("cid")
            val respAid = data?.l("aid")
            val mismatch = (!respBvid.isNullOrBlank() && respBvid != bvid) ||
                (respCid != null && respCid > 0 && respCid != cid) ||
                (validated.aid > 0 && respAid != null && respAid > 0 && respAid != validated.aid)
            if (mismatch) return Triple(emptyList(), false, -999)
            val subs = data?.o("subtitle")?.a("subtitles")?.items().orEmpty()
            val needLoginRaw = (data?.o("need_login_subtitle") as? JsonPrimitive)?.content
            val needLogin = needLoginRaw == "true" || needLoginRaw == "1"
            return Triple(subs, needLogin, null)
        }

        // buvid 风控刷新全程只做一次,避免每个组合都刷一遍 buvid
        var buvidRefreshed = false
        suspend fun tryList(
            wbi: Boolean,
            loginOnly: Boolean,
        ): Triple<List<JsonElement>, Boolean, Int?> {
            var wbiRefreshed = false
            while (true) {
                try {
                    return subtitleList(wbi, loginOnly)
                } catch (e: CancellationException) {
                    throw e // 切歌取消旧请求,不能吞掉后拿旧结果覆盖新歌
                } catch (e: BiliException) {
                    if (e.code == -101 && BiliAuth.isLoggedIn) BiliAuth.markExpired()
                    val risk = e.code == 412 || e.code == -412 || e.code == -352
                    if (risk && !loginOnly && !buvidRefreshed) {
                        // buvid 风控:刷新 buvid 后同组合重试一次
                        buvidRefreshed = true
                        try {
                            getCookie(true)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            // 刷新失败也继续重试原组合,拿不到再走下一组合
                        }
                        continue
                    }
                    if (wbi && risk && !wbiRefreshed) {
                        // wbi 签名被风控:强制刷新密钥后同组合重试一次
                        wbiRefreshed = true
                        try {
                            getWbiKeys(forceRefresh = true)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            return Triple(emptyList(), false, e.code)
                        }
                        continue
                    }
                    return Triple(emptyList(), false, e.code)
                } catch (e: Exception) {
                    if (wbi && !wbiRefreshed) {
                        // wbi 密钥空值/过期等本地签名失败:强制刷新后重试一次
                        wbiRefreshed = true
                        try {
                            getWbiKeys(forceRefresh = true)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            return Triple(emptyList(), false, null)
                        }
                        continue
                    }
                    return Triple(emptyList(), false, null)
                }
            }
        }

        // 候选优先级:AI 中文 > 人工中文 > 任意 AI > 其他;无 URL 的条目
        // (未登录占位)直接跳过,不能挡住后面有 URL 的人工字幕
        fun priority(lan: String): Int = when {
            lan.startsWith("ai-zh") -> 0
            lan.startsWith("zh") -> 1
            lan.startsWith("ai-") -> 2
            else -> 3
        }

        fun qualityOf(lan: String, needLogin: Boolean): Pair<LyricQuality, String> = when {
            lan.startsWith("ai-zh") -> LyricQuality.FULL to "bili-ai-zh"
            lan.startsWith("zh") ->
                (if (loggedInAtStart || needLogin) LyricQuality.DEGRADED else LyricQuality.FULL) to "bili-zh"
            lan.startsWith("ai-") -> LyricQuality.DEGRADED to "bili-ai-other"
            else -> LyricQuality.DEGRADED to "bili-other"
        }

        suspend fun fetchBody(pick: JsonElement): List<LyricLine> {
            val subUrl = httpsUrl(pick.s("subtitle_url")) ?: return emptyList()
            val body = try {
                getJson(subUrl, mapOf("user-agent" to UA, "referer" to "https://www.bilibili.com/"))
                    .a("body")?.items().orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val lines = body.mapNotNull { b ->
                val text = decodeEntities(b.s("content")).trim()
                if (text.isEmpty()) null
                else LyricLine(
                    fromMs = ((b.d("from") ?: 0.0) * 1000).toLong(),
                    toMs = ((b.d("to") ?: 0.0) * 1000).toLong(),
                    text = text,
                )
            }.sortedBy { it.fromMs }
            // 时长合理性校验:字幕末行远超本分P时长(或首行就在视频结束
            // 之后)说明正文不是这个分P的(B站返回错正文/候选串了),
            // 整份丢弃换下一个候选,全丢弃则无字幕,绝不显示错字幕。
            // 容差取 15 秒与时长的 10% 较大者,兼容片尾字幕略超与
            // 分P时长字段本身的小误差
            if (lines.isNotEmpty() && partDurationSec > 0) {
                val durMs = partDurationSec * 1000L
                val toleranceMs = maxOf(15_000L, durMs / 10)
                val lastMs = lines.maxOf { maxOf(it.fromMs, it.toMs) }
                if (lastMs > durMs + toleranceMs || lines.first().fromMs > durMs + 15_000L) {
                    return emptyList()
                }
            }
            return lines
        }

        // 重试矩阵:(老接口/wbi) × (带 buvid/只带登录 Cookie);
        // 已登录四组合全试,wbi+loginOnly 为新增组合;
        // 未登录三组合,loginOnly 即无 cookie,用来绕开 buvid 风控
        // WBI 签名接口优先:未签名老接口是已知会间歇性返回别的视频
        // 字幕的入口(yt-dlp 等公开报告),只能作交叉验证的后备组合,
        // 不能排第一先入为主。注意四个组合最终都打到同一套后端,
        // 并非真正独立信源,双组合一致只能挡瞬时随机错映射,挡不住
        // 后端对某 cid 的确定性错映射——那靠下面的文件名归属校验。
        val combos = if (loggedInAtStart) {
            listOf(true to false, false to false, true to true, false to true)
        } else {
            listOf(true to false, false to false, false to true)
        }
        // 保留全部可用轨道(供全屏页右上角切换语言)。归属确认分三层:
        // 1) AI 字幕文件名归属校验(最硬):aisubtitle 的 AI 字幕文件
        //    名以 <aid><cid> 开头(公开样本与 Folia 等项目均如此校验),
        //    错映射回来的别的视频字幕文件名带的是别人的 aid+cid,
        //    前缀对不上直接丢弃、连正文都不拉;前缀对上即归属确凿,
        //    单组合即可采信,不必等双确认(也避免第二组合被风控时
        //    明明拿对了却显示无字幕)。
        // 2) 文件名无归属信息(人工字幕 hash 名、AI 轨道异常命名):
        //    正文指纹经 >=2 个组合一致才确认;出现冲突指纹时要求
        //    严格多数(>半数且>=2),1:1/2:2 平局整轨丢弃,不赌。
        // 3) 人工轨道单组合只认 WBI 签名接口的结果;未签名老接口
        //    单独给的人工字幕同样可能是错映射,不采信。
        // 三态契约(调用方据此分流):
        //   null  = 硬拒绝,连正文都不拉:host 不是 B站 CDN,或 ai-zh
        //          文件名是 <aid><cid> 命名但编号不是本视频——这是确凿的
        //          错映射(2026-12 真接口实测:错映射 URL 全部带别人的
        //          aid+cid 前缀,见 哔哩哔哩CC字幕问题说明.md 实测记录)
        //   true  = 文件名归属已验证,单组合即可采信(仅 ai-zh:
        //          实测 <aid><cid> 命名规律只对中文 AI 字幕成立)
        //   false = 无从验证(人工字幕 hash 名;其他语言 AI 字幕也是
        //          纯 hash 命名——BV1NtJB6TEkE 实测 7 条外语 AI 轨道
        //          内容正确但文件名无编号):走双组合/严格多数确认通道
        fun ownershipOf(lan: String, rawUrl: String?): Boolean? {
            val url = httpsUrl(rawUrl) ?: return null
            val host = url.substringAfter("://", "").substringBefore("/")
                .substringBefore(":").lowercase()
            if (!(host == "hdslb.com" || host.endsWith(".hdslb.com") ||
                    host.endsWith(".bilibili.com"))
            ) return null
            val base = url.substringBefore("?").substringAfterLast("/")
                .removeSuffix(".json")
            val isAi = lan.startsWith("ai-") || url.contains("/ai_subtitle/")
            if (!isAi) return false
            // 文件名 <aid><cid> 规律只对 ai-zh 成立(实测):其他语言
            // AI 字幕是纯 hash 命名,无编号可校验——返回 false 走
            // 双组合确认通道(误判只会拒绝不放行,安全)
            if (!lan.startsWith("ai-zh")) return false
            if (validated.aid <= 0) return false
            val expected = "${validated.aid}$cid"
            return when {
                base.startsWith(expected) -> true
                // 数字开头说明是 <aid><cid> 命名但不是本视频:错映射
                base.firstOrNull()?.isDigit() == true -> null
                else -> false
            }
        }
        data class Observation(
            val combo: Int,
            val wbi: Boolean,
            val validated: Boolean,
            val track: LyricTrack,
            val fingerprint: String,
        )
        val observations = LinkedHashMap<String, MutableList<Observation>>()
        var collectedNeedLogin = false
        fun fingerprintOf(lines: List<LyricLine>): String {
            val raw = buildString {
                append(lines.size).append('|')
                for (l in lines) {
                    append(l.fromMs).append('-').append(l.toMs)
                        .append(':').append(l.text).append('\n')
                }
            }
            return md5(raw)
        }
        fun confirmedTracks(): List<LyricTrack> = observations.values.mapNotNull { obs ->
            // 文件名归属已验证的观察:归属确凿,直接采信;多份已验证
            // 正文不一致时多半是截断差异,取组合数多、行数多的一份。
            val validatedObs = obs.filter { it.validated }
            if (validatedObs.isNotEmpty()) {
                return@mapNotNull validatedObs.groupBy { it.fingerprint }.values
                    .maxWithOrNull(
                        compareBy<List<Observation>>(
                            { g -> g.map { it.combo }.distinct().size },
                            { g -> g.first().track.lines.size },
                        )
                    )?.first()?.track
            }
            val groups = obs.groupBy { it.fingerprint }.values
                .map { g -> g to g.map { it.combo }.distinct().size }
            val totalCombos = obs.map { it.combo }.distinct().size
            if (groups.size > 1) {
                // 冲突指纹:严格多数才采信,平局(1:1/2:2)整轨丢弃。
                // 此前取第一个达到双组合的指纹,2:2 时等于抛硬币。
                val (best, bestCount) = groups.maxByOrNull { it.second } ?: return@mapNotNull null
                return@mapNotNull best.first().track
                    .takeIf { bestCount >= 2 && bestCount * 2 > totalCombos }
            }
            // 无冲突单指纹:AI 轨道要求双组合一致;人工轨道单组合
            // 只认 WBI 签名接口,未签名老接口单独给的不采信。
            val only = obs.firstOrNull() ?: return@mapNotNull null
            val comboCount = obs.map { it.combo }.distinct().size
            when {
                comboCount >= 2 -> only.track
                !only.track.id.startsWith("ai-") && only.wbi -> only.track
                else -> null
            }
        }.sortedBy { priority(it.id) }
        fun buildResult(): LyricResult? {
            val tracks = confirmedTracks()
            if (tracks.isEmpty()) return null
            val def = tracks.first()
            val (quality, source) = qualityOf(def.id, collectedNeedLogin)
            return LyricResult(def.lines, quality, source, tracks, def.id)
        }
        for ((comboIndex, combo) in combos.withIndex()) {
            val (wbi, loginOnly) = combo
            // 中途登录态变化(含 -101 markExpired):本轮结果作废,
            // LyricsStore 收到通知后会按新登录态重载
            if (BiliAuth.authEpoch != epochAtStart) return LyricResult.EMPTY
            val (subs, needLogin, _) = tryList(wbi, loginOnly)
            if (needLogin) collectedNeedLogin = true
            val candidates = subs
                .filter { !it.s("subtitle_url").isNullOrBlank() }
                .sortedBy { priority(it.s("lan") ?: "") }
            var aiZhBodyFailed = false
            for (pick in candidates) {
                val lan = (pick.s("lan") ?: "").trim()
                if (lan.isEmpty()) continue
                // 本组合已观察过该 lan 就不重复拉正文
                if (observations[lan]?.any { it.combo == comboIndex } == true) continue
                val ownership = ownershipOf(lan, pick.s("subtitle_url"))
                if (ownership == null) {
                    // 文件名带别人的 aid+cid:错映射,连正文都不拉,
                    // 换组合重新拉列表可能拿到对的
                    if (lan.startsWith("ai-zh")) aiZhBodyFailed = true
                    continue
                }
                val lines = fetchBody(pick)
                if (lines.isEmpty()) {
                    if (lan.startsWith("ai-zh")) aiZhBodyFailed = true
                    continue // 某个 URL 过期/正文不合理就换下一条轨道
                }
                val label = pick.s("lan_doc")?.trim()?.takeIf { it.isNotBlank() } ?: lan
                observations.getOrPut(lan) { mutableListOf() }
                    .add(
                        Observation(
                            comboIndex, wbi, ownership,
                            LyricTrack(lan, label, lines), fingerprintOf(lines),
                        )
                    )
            }
            if (aiZhBodyFailed && observations.keys.none { it.startsWith("ai-zh") }) {
                // ai-zh 正文 URL 过期/失败:同组合重新拉列表拿新 URL 再试一次
                val (subs2, _, _) = tryList(wbi, loginOnly)
                val aiPicks = subs2.filter {
                    (it.s("lan") ?: "").startsWith("ai-zh") &&
                        !it.s("subtitle_url").isNullOrBlank()
                }
                for (pick in aiPicks) {
                    val lan = (pick.s("lan") ?: "").trim()
                    if (lan.isEmpty()) continue
                    if (observations[lan]?.any { it.combo == comboIndex } == true) continue
                    val ownership = ownershipOf(lan, pick.s("subtitle_url")) ?: continue
                    val lines = fetchBody(pick)
                    if (lines.isNotEmpty()) {
                        val label = pick.s("lan_doc")?.trim()?.takeIf { it.isNotBlank() } ?: lan
                        observations.getOrPut(lan) { mutableListOf() }
                            .add(
                                Observation(
                                    comboIndex, wbi, ownership,
                                    LyricTrack(lan, label, lines), fingerprintOf(lines),
                                )
                            )
                    }
                }
            }
            // 默认轨道已确认即可停:已登录认 ai-zh(文件名归属验证
            // 通过的单组合也算确认),未登录认人工中文;只拿到未经
            // 确认的 ai-zh 必须继续换组合交叉验证。
            // 但还有已观察未确认的轨道(如无文件名归属的外语 AI
            // 轨道,需双组合确认)时不提前停——它们要进切换列表,
            // 继续到下一组合补第二个观察(BV1NtJB6TEkE:8 条 AI
            // 轨道,前三个组合内确认完即停,第四个组合不再请求)
            val confirmed = confirmedTracks()
            val confirmedIds = confirmed.map { it.id }.toSet()
            val aiZhConfirmed = confirmedIds.any { it.startsWith("ai-zh") }
            val zhConfirmed = confirmedIds.any { it.startsWith("zh") }
            val defaultConfirmed = aiZhConfirmed || (!loggedInAtStart && zhConfirmed)
            val pending = observations.keys.any { it !in confirmedIds }
            if (defaultConfirmed && !pending) break
            // need_login_subtitle=true 且未登录:AI 字幕不会下发,别无谓重试;
            // 已登录则继续换组合(可能是 buvid 干扰导致登录态没被识别)
            if (!loggedInAtStart && needLogin && observations.isEmpty()) break
        }
        // 空/降级结果不进内层缓存,切走再切回会重新拉取确认
        val result = buildResult() ?: return LyricResult.EMPTY
        cacheResult(result)
        return result
    }
    /* ---------------- 粘贴文本解析 ---------------- */

    private fun extractVideoRef(text: String): VideoRef? {
        val pMatch = Regex("[?&]p=(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
        val m = Regex("(?:/video/)?\\b(BV[0-9A-Za-z]{8,12})\\b", RegexOption.IGNORE_CASE).find(text)
        if (m != null) {
            val raw = m.groupValues[1]
            return VideoRef(
                bvid = if (raw.startsWith("BV")) raw else "BV" + raw.drop(2),
                explicitP = pMatch,
            )
        }
        val m2 = Regex("\\bav(\\d{1,15})\\b", RegexOption.IGNORE_CASE).find(text)
        if (m2 != null) return VideoRef(aid = m2.groupValues[1].toLong(), explicitP = pMatch)
        return null
    }

    private fun extractFavId(text: String): String? {
        Regex("[?&]fid=(\\d+)").find(text)?.let { return it.groupValues[1] }
        Regex("/playlist/pl(\\d+)", RegexOption.IGNORE_CASE).find(text)?.let { return it.groupValues[1] }
        Regex("/list/ml(\\d+)", RegexOption.IGNORE_CASE).find(text)?.let { return it.groupValues[1] }
        val t = text.trim()
        if (Regex("^\\d{6,}$").matches(t)) return t
        return null
    }

    suspend fun parseText(
        text: String,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): ParseResult {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val errors = mutableListOf<String>()
        val favIds = mutableListOf<String>()
        val videoRefs = mutableListOf<VideoRef>()
        val seen = mutableSetOf<String>()

        fun pushRef(ref: VideoRef) {
            val key = (ref.bvid ?: "av${ref.aid ?: 0}") + ":p" + (ref.explicitP ?: 1)
            if (!seen.contains(key)) {
                seen.add(key)
                videoRefs.add(ref)
            }
        }

        for (token in tokens) {
            try {
                var working = token
                if (Regex("^https?://(www\\.)?b23\\.tv/", RegexOption.IGNORE_CASE).containsMatchIn(token)) {
                    working = resolveRedirect(token)
                }
                val favId = extractFavId(working)
                if (favId != null) {
                    if (!favIds.contains(favId)) favIds.add(favId)
                    continue
                }
                val ref = extractVideoRef(working)
                if (ref != null) {
                    pushRef(ref)
                    continue
                }
                errors.add("无法识别: ${token.take(60)}")
            } catch (e: Exception) {
                errors.add("${token.take(60)}: ${e.message}")
            }
        }

        // 收藏夹 → 组装为歌单(collections),不混入单曲队列
        val collections = mutableListOf<Galbum>()
        val notes = mutableListOf<String>()
        for (favId in favIds) {
            try {
                val fav = fetchFavList(favId, onProgress)
                if (fav.items.isEmpty()) {
                    errors.add("收藏夹 $favId: 没有可播放的视频")
                    continue
                }
                collections.add(
                    Galbum(
                        id = "fav$favId",
                        title = fav.title,
                        author = fav.author.ifBlank { "收藏夹" },
                        cover = fav.cover,
                        tracks = fav.items.toMutableList(),
                    )
                )
                fav.partialNote?.let { notes.add(it) }
            } catch (e: Exception) {
                errors.add("收藏夹 $favId: ${e.message}")
            }
        }

        // 视频条目补全元信息(并发 3),富化后按 bvid+p 去重
        val enriched = coroutineScope {
            val sem = Semaphore(3)
            videoRefs.map { ref ->
                async {
                    try {
                        sem.withPermit { Triple(ref, videoInfo(ref.bvid, ref.aid), null as Exception?) }
                    } catch (e: Exception) {
                        Triple(ref, null, e)
                    }
                }
            }.awaitAll()
        }

        val items = mutableListOf<Track>()
        val seenEnriched = mutableSetOf<String>()

        fun pushItem(item: Track) {
            if (!seenEnriched.contains(item.key)) {
                seenEnriched.add(item.key)
                items.add(item)
            }
        }

        for ((ref, infoOrNull, err) in enriched) {
            if (infoOrNull == null) {
                errors.add(err?.message ?: "获取视频信息失败")
                continue
            }
            val info = infoOrNull
            val pages = info.pages
            if (ref.explicitP == null && pages.size > 1) {
                // 多P视频: 不拍平,作为一个歌单返回,由前端展示供用户选择
                val tracks = pages.take(2000).map { pg ->
                    Track(
                        bvid = info.bvid,
                        aid = info.aid,
                        p = pg.p,
                        title = "P${pg.p} ${pg.part}",
                        author = info.author,
                        cover = info.cover,
                        duration = pg.duration,
                        pubdate = info.pubdate,
                        pagesCount = 1,
                        cid = pg.cid,
                    )
                }
                collections.add(
                    Galbum(
                        id = info.bvid,
                        title = info.title,
                        author = info.author,
                        cover = info.cover,
                        tracks = tracks.toMutableList(),
                    )
                )
            } else {
                val p = (ref.explicitP ?: 1).coerceIn(1, if (pages.isEmpty()) 1 else pages.size)
                val pg = pages.getOrNull(p - 1)
                pushItem(
                    Track(
                        bvid = info.bvid,
                        aid = info.aid,
                        p = p,
                        title = if (pages.size > 1 && pg != null) "${info.title} P$p ${pg.part}" else info.title,
                        author = info.author,
                        cover = info.cover,
                        duration = pg?.duration ?: info.duration,
                        pubdate = info.pubdate,
                        pagesCount = if (pages.size > 1) pages.size else 1,
                        cid = pg?.cid ?: info.cid,
                        pages = if (pages.size > 1) pages else null,
                    )
                )
            }
        }

        return ParseResult(items, collections, errors, notes)
    }

    /**
     * 补全曲目元信息(网页版 ensureMeta):收藏夹曲目无 cid,播放前补全;
     * 多P条目顺便带上分P表。失败时原样返回。
     */
    suspend fun ensureMeta(track: Track): Track {
        if (track.isJiehui) return track // 解灰曲目不走 B站补全
        // 已有分P表时 cid 以分P表为准:旧 cid 可能是别的分P的,拿去请求
        // 字幕/playurl 会拿到错分P或空结果
        track.pages?.takeIf { it.isNotEmpty() }?.let { pages ->
            // 按 p 精确匹配,不能按下标取:分P表可能不完整/乱序,下标法会
            // 拿错分P的 cid;也绝不能把越界 p 钳到最后一P。匹配不到就
            // 落到下面查 videoInfo 权威分P表
            val pg = pages.firstOrNull { it.p == track.p }
            if (pg != null && pg.cid > 0) {
                return if (track.cid == pg.cid) track else track.copy(cid = pg.cid)
            }
        }
        if (!track.hasRef()) return track
        return try {
            val info = videoInfo(track.bvid, track.aid)
            val pages = info.pages
            // 按 p 精确匹配权威分P表;p 越界/匹配不到时 cid 置空(无字幕),
            // 绝不钳到最后一P、也不拿 P1 的 info.cid 或存量旧 cid 兜底,
            // 否则字幕会串成别的分P。仅单P(p=1 且无分P表)用 info.cid
            val pg = pages.firstOrNull { it.p == track.p }
            val resolvedCid = pg?.cid?.takeIf { it > 0 }
                ?: if (track.p <= 1) info.cid.takeIf { it > 0 } else null
            track.copy(
                bvid = info.bvid.takeIf { it.isNotBlank() } ?: track.bvid,
                aid = info.aid.takeIf { it > 0 } ?: track.aid,
                author = track.author.ifBlank { info.author },
                cover = track.cover ?: info.cover,
                duration = track.duration.takeIf { it > 0 } ?: (pg?.duration ?: info.duration),
                pagesCount = if (pages.size > 1) pages.size else 1,
                cid = resolvedCid,
                pages = pages.takeIf { it.size > 1 },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            track
        }
    }
}
