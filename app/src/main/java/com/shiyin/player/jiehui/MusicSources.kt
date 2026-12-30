package com.shiyin.player.jiehui

import com.shiyin.player.bili.BiliApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 在线音乐本地取链:按歌曲 id 并发询问多个公开音乐接口,第一个返回
 * 可播放地址的即采用,其余请求立即取消。逻辑移植自桌面端实现,
 * 全部在本机完成,不经过自有服务器。
 *
 * 阻塞调用:只在播放器 DataSource 线程或 IO 线程使用。
 */
object MusicSources {

    private val json = Json { ignoreUnknownKeys = true }

    private data class Resp(val location: String?, val body: String)

    /** 一轮探测内在途的请求,命中后统一取消 */
    private class Round {
        val calls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())
        @Volatile var cancelled = false
        fun cancelAll() {
            cancelled = true
            calls.forEach { runCatching { it.cancel() } }
        }
    }

    // 派生 client 按(超时,重定向)缓存复用:newBuilder 本就共享连接池与
    // Dispatcher,但每次新建仍有开销;缓存后同音源连续请求直接复用连接
    private val clients = ConcurrentHashMap<Pair<Long, Boolean>, OkHttpClient>()

    private fun client(timeoutMs: Long, follow: Boolean): OkHttpClient =
        clients.getOrPut(timeoutMs to follow) {
            BiliApi.http.newBuilder()
                .followRedirects(follow)
                .followSslRedirects(follow)
                .connectTimeout(minOf(3000L, timeoutMs), TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        }

    private fun get(
        round: Round,
        url: String,
        timeoutMs: Long,
        follow: Boolean,
        headers: Map<String, String> = emptyMap(),
    ): Resp? {
        if (round.cancelled) return null
        val req = Request.Builder().url(url)
            .header("User-Agent", BiliApi.UA)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val call = client(timeoutMs, follow).newCall(req)
        round.calls.add(call)
        return try {
            call.execute().use { resp ->
                // 非 2xx/3xx 不采信:错误页里即使带 URL 文本也不能当直链
                if (resp.code !in 200..399) null
                else Resp(resp.header("Location"), resp.body?.string().orEmpty())
            }
        } catch (_: Exception) {
            null
        } finally {
            round.calls.remove(call)
        }
    }

    private fun post(
        round: Round,
        url: String,
        body: String,
        timeoutMs: Long,
        headers: Map<String, String>,
    ): Boolean {
        if (round.cancelled) return false
        val req = Request.Builder().url(url)
            .header("User-Agent", BiliApi.UA)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val call = client(timeoutMs, true).newCall(req)
        round.calls.add(call)
        return try {
            call.execute().use { resp ->
                resp.body?.string()
                resp.isSuccessful
            }
        } catch (_: Exception) {
            // 解锁失败不阻断取链,播放接口会再判断
            false
        } finally {
            round.calls.remove(call)
        }
    }

    /* ---------------- JSON 取值 ---------------- */

    private fun parse(text: String): JsonElement? =
        runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonElement?.o(key: String): JsonElement? = (this as? JsonObject)?.get(key)
    private fun JsonElement?.a(key: String): List<JsonElement> =
        ((this as? JsonObject)?.get(key) as? JsonArray)?.toList().orEmpty()
    private fun JsonElement?.s(key: String): String? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content
    private fun JsonElement?.l(key: String): Long? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()


    /**
     * 音频直链升级 https:多个接口返回 http://m70x.music.126.net 明文直链,
     * Android 9+ 默认禁 cleartext,ExoPlayer 会直接拦截表现为播放失败
     * (Manifest 已放行 cleartext 兜底,这里再把支持 https 的已知 CDN
     * 域名升级,减少明文依赖;未知域名保留原样靠 cleartext 放行)。
     */
    private fun upgradeHttps(url: String?): String? {
        if (url.isNullOrBlank() || !url.startsWith("http://", ignoreCase = true)) return url
        val host = url.substring(7).substringBefore('/').substringBefore(':').lowercase()
        // 只升级已实测支持 https 的 music.126.net;其他 CDN 子域名
        // 是否支持 https 未验证,升级反而可能连不上,保留原样靠 cleartext
        val known = host.endsWith(".music.126.net") || host == "music.126.net"
        return if (known) "https://" + url.substring(7) else url
    }

    /** 直链形态校验:http(s) + 带点主机名 + 无空白,防错误页文本被当直链缓存 */
    private fun validUrl(url: String?): String? {
        val u = url?.trim()?.takeIf { it.length in 12..2048 } ?: return null
        if (u.any { it.isWhitespace() }) return null
        val rest = when {
            u.startsWith("https://", ignoreCase = true) -> u.substring(8)
            u.startsWith("http://", ignoreCase = true) -> u.substring(7)
            else -> return null
        }
        val host = rest.substringBefore('/').substringBefore(':')
        if (!host.contains('.') || host.startsWith('.') || host.endsWith('.')) return null
        return upgradeHttps(u)
    }

    /** 从响应里取音频地址:优先重定向 Location,其次 JSON 的 url / data[0].url,最后裸文本 */
    private fun pickUrl(resp: Resp?): String? {
        resp ?: return null
        validUrl(resp.location)?.let { return it }
        val root = parse(resp.body)
        validUrl(root.s("url"))?.let { return it }
        validUrl(root.a("data").firstOrNull().s("url"))?.let { return it }
        // oi:{"data":{"items":[{"url":...}]}},data 是对象不是数组
        validUrl(root.o("data").a("items").firstOrNull().s("url"))?.let { return it }
        validUrl(root.o("data").s("url"))?.let { return it }
        // 裸文本只认整段就是一条 URL,不从错误页里抠链接
        return validUrl(resp.body.trim())
    }

    /* ---------------- 各接口适配 ---------------- */

    private fun srcByfuns(round: Round, id: Long, lossless: Boolean, scale: Double): String? {
        val level = if (lossless) "lossless" else "exhigh"
        return pickUrl(get(round, "https://api.byfuns.top/1/?id=$id&level=$level", (3000 * scale).toLong(), false))
    }

    private fun srcDdyr(round: Round, id: Long, lossless: Boolean, scale: Double): String? {
        val quality = if (lossless) "hires" else "standard"
        return pickUrl(
            get(round, "https://yy.zddyr.top/lx/api/?source=netease&songmid=$id&quality=$quality", (2000 * scale).toLong(), true)
        )
    }

    /** 先不跟随重定向取 Location;请求成功但没拿到地址时跟随重定向再试一次 */
    private fun twoStage(round: Round, url: String, timeoutMs: Long): String? {
        val first = get(round, url, timeoutMs, false) ?: return null
        pickUrl(first)?.let { return it }
        return pickUrl(get(round, url, timeoutMs, true))
    }

    private fun srcMsls(round: Round, id: Long, scale: Double): String? =
        twoStage(round, "https://api.msls1441.com/?type=url&id=$id", (2500 * scale).toLong())

    private fun srcOi(round: Round, id: Long, scale: Double): String? =
        pickUrl(get(round, "https://oiapi.net/api/Music_163?id=$id", (3000 * scale).toLong(), true))

    private fun srcQijieya(round: Round, id: Long, scale: Double): String? =
        twoStage(round, "https://api.qijieya.cn/meting/?type=url&id=$id", (3000 * scale).toLong())

    /* ---------------- 酷我兜底(下架歌曲也能拿到) ---------------- */

    private val deviceId: String = Random.nextLong(0, 100_000_000_001L).toString()

    private fun bodianHeaders(): Map<String, String> = mapOf(
        "user-agent" to "Dart/2.19 (dart:io)",
        "plat" to "ar",
        "channel" to "aliopen",
        "devid" to deviceId,
        "ver" to "3.9.0",
        "host" to "bd-api.kuwo.cn",
        "accept" to "application/json, text/plain, */*",
    )

    private data class SongInfo(val name: String, val artists: String, val durationMs: Long)

    private val infoCache = ConcurrentHashMap<Long, SongInfo>()

    // 同一 songId 并发去重:64 把条带锁,酷我/bodian/酷狗/咪咕同时
    // 要元信息时只发一次 detail,其余等锁后命中缓存(失败则各自重试)
    private val infoLocks = Array(64) { Any() }

    private fun songInfo(round: Round, id: Long, scale: Double): SongInfo? {
        infoCache[id]?.let { return it }
        synchronized(infoLocks[(id and 63).toInt()]) {
            infoCache[id]?.let { return it }
            val resp = get(round, "https://music.163.com/api/song/detail/?ids=[$id]", (3000 * scale).toLong(), true,
                mapOf("Referer" to "https://music.163.com/")) ?: return null
            val song = parse(resp.body).a("songs").firstOrNull() ?: return null
            val name = song.s("name")?.takeIf { it.isNotBlank() } ?: return null
            val artistList = song.a("artists").ifEmpty { song.a("ar") }
            val artists = artistList.mapNotNull { it.s("name") }.joinToString(" ")
            val duration = song.l("duration") ?: song.l("dt") ?: 0L
            val info = SongInfo(name, artists, duration)
            if (infoCache.size > 512) infoCache.clear()
            infoCache[id] = info
            return info
        }
    }

    /**
     * 酷我搜索挑一条:前 10 条里歌名一致、且时长可比时相差 5 秒内
     * 才采信;不符直接返回 null,不回退第一条乱播(防翻唱/伴奏串歌)。
     */
    private fun kuwoPick(round: Round, info: SongInfo, scale: Double): JsonElement? {
        val keyword = "${info.name} ${info.artists}".trim()
        val url = "http://search.kuwo.cn/r.s?&correct=1&vipver=1&stype=comprehensive" +
            "&encoding=utf8&rformat=json&mobi=1&show_copyright_off=1&searchapi=6&all=" +
            URLEncoder.encode(keyword, "UTF-8")
        val resp = get(round, url, (3000 * scale).toLong(), false) ?: return null
        val content = (parse(resp.body).o("content") as? JsonArray)?.toList().orEmpty()
        val items = content.getOrNull(1).o("musicpage").a("abslist")
        return items.take(10).firstOrNull { item ->
            if (!nameMatches(item.s("SONGNAME"), info.name)) return@firstOrNull false
            val seconds = item.l("DURATION") ?: 0L
            seconds == 0L || info.durationMs == 0L ||
                kotlin.math.abs(seconds * 1000 - info.durationMs) < 5000
        }
    }

    /** 接口签名:query 去掉非字母数字后排序,拼固定盐与路径后取 md5 */
    private fun bodianSign(url: String): String {
        val path = url.substringBefore('?').let {
            val schemeEnd = it.indexOf("://")
            if (schemeEnd < 0) it else it.substring(it.indexOf('/', schemeEnd + 3).takeIf { i -> i >= 0 } ?: it.length)
        }
        val withTs = "$url&timestamp=${System.currentTimeMillis()}"
        val query = withTs.substringAfter('?', "")
        val filtered = query.filter { it.isLetterOrDigit() }.toCharArray().sorted().joinToString("")
        val digest = MessageDigest.getInstance("MD5")
            .digest(("kuwotest" + filtered + path).toByteArray(Charsets.UTF_8))
        val sign = digest.joinToString("") { "%02x".format(it) }
        return "$withTs&sign=$sign"
    }

    // 解锁状态服务端按设备记、有效期未公开:进程内缓存上次解锁成功时间,
    // 30 分钟内跳过解锁直接取链少一跳;取链失败时强制重新解锁再试,
    // 过期也兜得住。锁内完成检查+解锁,多个 bodian 并发只解锁一次,
    // 其余等锁后命中缓存直接走(解锁请求最长约 3 秒,等待可接受)
    @Volatile private var bodianUnlockedAt = 0L
    private val bodianUnlockLock = Any()
    private const val BODIAN_UNLOCK_TTL_MS = 30 * 60 * 1000L

    private fun bodianUnlock(round: Round, scale: Double, force: Boolean = false) {
        synchronized(bodianUnlockLock) {
            if (!force &&
                System.currentTimeMillis() - bodianUnlockedAt < BODIAN_UNLOCK_TTL_MS
            ) return
            val headers = bodianHeaders() + mapOf(
                "qimei36" to "1e9970cbcdc20a031dee9f37100017e1840e",
                "content-type" to "application/json; charset=utf-8",
            )
            val ok = post(
                round,
                "http://bd-api.kuwo.cn/api/service/advert/watch?uid=-1&token=" +
                    "&timestamp=1724306124436&sign=15a676d66285117ad714e8c8371691da",
                """{"type":5,"subType":5,"musicId":0,"adToken":""}""",
                (3000 * scale).toLong(), headers,
            )
            // 只有请求成功才记时间;失败不缓存,下次取链还会再试解锁
            if (ok) bodianUnlockedAt = System.currentTimeMillis()
        }
    }

    private fun srcBodian(round: Round, id: Long, lossless: Boolean, scale: Double): String? {
        val info = songInfo(round, id, scale) ?: return null
        val hit = kuwoPick(round, info, scale) ?: return null
        val rid = hit.s("MUSICRID")?.substringAfterLast('_')?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: return null
        val br = if (lossless) "2000kflac" else "320kmp3"
        val headers = bodianHeaders() + ("X-Forwarded-For" to "1.0.1.114")
        // 首试走解锁缓存(30 分钟内不发解锁请求);拿不到多半是解锁过期,
        // 强制重新解锁再试一次
        repeat(2) { attempt ->
            bodianUnlock(round, scale, force = attempt > 0)
            val playUrl = bodianSign("http://bd-api.kuwo.cn/api/play/music/v2/audioUrl?&br=$br&musicId=$rid")
            val resp = get(round, playUrl, (4000 * scale).toLong(), true, headers)
            validUrl(parse(resp?.body.orEmpty()).o("data").s("audioUrl"))?.let { return it }
        }
        return null
    }

    /**
     * 第 8 个来源在桌面端依赖本机 Node 运行时,安卓上无法运行;
     * 其实际干活的酷我路径已由上面的兜底覆盖,这里保留占位直接返回空。
     */
    private fun srcUnm(): String? = null

    /* -------- 按歌名匹配的补充音源(酷狗/酷我/咪咕) --------
     * 与 ID 直换链的音源并发赛跑、早停,不串行等待,不拖慢取链;
     * 元信息复用 songInfo 缓存(与 bodian 共用一次 detail 请求)。
     * 匹配校验:前 5 条里时长相差 5 秒内才采信,避免翻唱/同名串歌;
     * 无时长可比时只采信第一条且歌名需与原歌名一致(去括号后缀)。
     */

    private fun nameMatches(candidate: String?, name: String): Boolean {
        if (candidate.isNullOrBlank()) return false
        val strip = { s: String ->
            s.substringBefore('(').substringBefore('（').trim().lowercase()
        }
        return strip(candidate) == strip(name)
    }

    /** 酷我独立音源:搜索匹配后 antiserver 换链(mp3),与 bodian 签名路径互补 */
    private fun srcKuwo(round: Round, id: Long, scale: Double): String? {
        val info = songInfo(round, id, scale) ?: return null
        val hit = kuwoPick(round, info, scale) ?: return null
        val rid = hit.s("MUSICRID")?.substringAfterLast('_')
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val resp = get(
            round,
            "http://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_$rid",
            (2500 * scale).toLong(), true, mapOf("User-Agent" to "okhttp/3.10.0"),
        ) ?: return null
        return validUrl(Regex("""https?://[^\s$"]+""").find(resp.body)?.value)
    }

    /** 酷狗:搜索匹配后按音质依次试 sq/320/128 hash 的移动端 playInfo(付费歌返回空) */
    private fun srcKugou(round: Round, id: Long, lossless: Boolean, scale: Double): String? {
        val info = songInfo(round, id, scale) ?: return null
        val keyword = URLEncoder.encode("${info.name} ${info.artists}".trim(), "UTF-8")
        val resp = get(
            round,
            "http://mobilecdn.kugou.com/api/v3/search/song?keyword=$keyword&page=1&pagesize=10",
            (2500 * scale).toLong(), true,
        ) ?: return null
        val items = parse(resp.body).o("data").a("info")
        if (items.isEmpty()) return null
        // 歌名一致、时长可比时相差 5 秒内才采信,不回退第一条
        val hit = items.take(10).firstOrNull { item ->
            if (!nameMatches(item.s("songname"), info.name)) return@firstOrNull false
            val seconds = item.l("duration") ?: 0L
            seconds == 0L || info.durationMs == 0L ||
                kotlin.math.abs(seconds * 1000 - info.durationMs) < 5000
        } ?: return null
        val hashes = listOfNotNull(
            if (lossless) hit.s("sqhash") else null,
            hit.s("320hash"), hit.s("hash"),
        ).filter { it.isNotBlank() }.distinct()
        for (hash in hashes) {
            if (round.cancelled) return null
            val play = get(
                round,
                "http://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=$hash",
                (2500 * scale).toLong(), true,
            ) ?: continue
            validUrl(parse(play.body).s("url"))?.let { return it }
        }
        return null
    }

    /**
     * 咪咕:搜索匹配后 listen-url 按音质档取链。
     * 注:该接口在部分网络环境下无 aversionid 时搜索返回空,
     * 此时本音源直接失败,不影响其他音源赛跑。
     */
    private fun srcMigu(round: Round, id: Long, lossless: Boolean, scale: Double): String? {
        val info = songInfo(round, id, scale) ?: return null
        val headers = mapOf(
            "origin" to "https://h5.nf.migu.cn",
            "referer" to "https://h5.nf.migu.cn/",
            "ua" to "Android_migu",
            "version" to "6.8.8",
            "channel" to "014021I",
            "subchannel" to "014021I",
        )
        val switch = URLEncoder.encode(
            """{"song":1,"album":0,"singer":0,"tagSong":1,"mvSong":0,"bestShow":1}""", "UTF-8")
        val text = URLEncoder.encode("${info.name} ${info.artists}".trim(), "UTF-8")
        val resp = get(
            round,
            "https://c.musicapp.migu.cn/v1.0/content/search_all.do?text=$text" +
                "&pageNo=1&pageSize=20&isCopyright=1&sort=1&searchSwitch=$switch",
            (3000 * scale).toLong(), true, headers,
        ) ?: return null
        val items = parse(resp.body).o("songResultData").a("result")
            .filter { !it.s("id").isNullOrBlank() }
        val hit = items.take(10).firstOrNull { item ->
            if (!nameMatches(item.s("name"), info.name)) return@firstOrNull false
            val durMs = item.l("durationMs")
                ?: item.l("duration")?.let { if (it > 10000) it else it * 1000 }
                ?: 0L
            durMs == 0L || info.durationMs == 0L ||
                kotlin.math.abs(durMs - info.durationMs) < 5000
        } ?: return null
        val songId = hit.s("id") ?: return null
        val formats = if (lossless) listOf("SQ", "HQ", "PQ") else listOf("HQ", "PQ")
        for (format in formats) {
            if (round.cancelled) return null
            val play = get(
                round,
                "https://app.c.nf.migu.cn/MIGUM2.0/strategy/listen-url/v2.4" +
                    "?netType=01&resourceType=E&songId=${URLEncoder.encode(songId, "UTF-8")}" +
                    "&toneFlag=$format",
                (2500 * scale).toLong(), true,
                mapOf("channel" to "014000D"),
            ) ?: continue
            val data = parse(play.body).o("data")
            if (data.s("audioFormatType") == format) {
                validUrl(data.s("url"))?.let { return it }
            }
        }
        return null
    }

    /* ---------------- 并发探测 ---------------- */

    /**
     * 分层并发探测,第一个返回地址的立即采用并取消其余请求。
     * 第一层是实测快且稳的接口(oi/msls/qijieya/byfuns ID 直换链
     * 1-2 秒,酷我搜索+换链约 1.8 秒),立即并发;第二层是慢的或
     * 命中率低的(ddyr 慢但稳、bodian 多跳最慢、酷狗付费歌必失败、
     * 咪咕未验证),等第一层全部失败、或跑满 1.8 秒仍无命中才启动,
     * 与第一层剩余请求继续赛跑——多数歌曲只发第一层 5 组请求,
     * 不被慢接口拖累流量与耗电,取链时间仍等于最快命中者。
     * 两层都失败时自动第二轮放宽超时全量再探(弱网下收紧的超时
     * 很容易全军覆没,直接失败就会跳歌),仍全灭才返回 null。
     * quality: low / standard / high / lossless。
     */
    fun resolve(songId: Long, quality: String): String? {
        if (songId <= 0) return null
        val lossless = quality == "lossless"
        // 坏歌等待预算:单次取链两轮共约 7 秒,播放器再重试 1 次,
        // 全灭约 14 秒跳过,不再叠乘到几十秒。代价是弱网下第二轮
        // 放宽幅度变小,极慢的接口可能来不及返回——靠播放器重试兜底
        return probe(songId, lossless, scale = 1.0, budgetMs = 5000, tiered = true)
            ?: probe(songId, lossless, scale = 1.6, budgetMs = 4500, tiered = false)
    }

    /** 最近一次取链诊断(供播放失败提示,不含平台名) */
    @Volatile var lastReport: String = ""

    /**
     * 直链验活:带播放同款请求头拉 1 字节,206/200 才算可播。
     * 首个返回的地址若已过期/403,不验活就会被采用并缓存,
     * 表现为接口明明有地址却播放失败、重试还中同一坏地址。
     */
    private fun playable(round: Round, url: String?): String? {
        val u = validUrl(url) ?: return null
        val headers = mutableMapOf("Range" to "bytes=0-0")
        if (u.contains("music.126.net") || u.contains("music.163.com")) {
            headers["Referer"] = "https://music.163.com/"
        }
        val req = Request.Builder().url(u)
            .header("User-Agent", BiliApi.UA)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val call = client(3000, true).newCall(req)
        round.calls.add(call)
        return try {
            call.execute().use { resp ->
                if (resp.code == 206 || resp.code == 200) u else null
            }
        } catch (_: Exception) {
            null
        } finally {
            round.calls.remove(call)
        }
    }

    private fun probe(
        songId: Long, lossless: Boolean, scale: Double, budgetMs: Long, tiered: Boolean,
    ): String? {
        val round = Round()
        val tier1: List<Callable<String?>> = listOf(
            Callable { playable(round, srcOi(round, songId, scale)) },
            Callable { playable(round, srcMsls(round, songId, scale)) },
            Callable { playable(round, srcQijieya(round, songId, scale)) },
            Callable { playable(round, srcByfuns(round, songId, lossless, scale)) },
            Callable { playable(round, srcKuwo(round, songId, scale)) },
        )
        val tier2: List<Callable<String?>> = listOf(
            Callable { playable(round, srcDdyr(round, songId, lossless, scale)) },
            Callable { playable(round, srcBodian(round, songId, lossless, scale)) },
            Callable { playable(round, srcKugou(round, songId, lossless, scale)) },
            Callable { playable(round, srcMigu(round, songId, lossless, scale)) },
            Callable { srcUnm() },
        )
        val pool = Executors.newFixedThreadPool(tier1.size + tier2.size)
        try {
            val completion = ExecutorCompletionService<String?>(pool)
            tier1.forEach { completion.submit(it) }
            var submitted = tier1.size
            var completed = 0
            var tier2Started = !tiered
            if (!tiered) {
                tier2.forEach { completion.submit(it) }
                submitted += tier2.size
            }
            val start = System.currentTimeMillis()
            val deadline = start + budgetMs
            val tier2At = start + 1500
            while (completed < submitted || !tier2Started) {
                val now = System.currentTimeMillis()
                if (now >= deadline) return null
                // 未启动第二层时最多等到 tier2At,到点没命中就启动第二层
                val wait = if (tier2Started) deadline - now
                else minOf(deadline, tier2At) - now
                if (wait <= 0) {
                    if (!tier2Started) {
                        tier2.forEach { completion.submit(it) }
                        submitted += tier2.size
                        tier2Started = true
                        continue
                    }
                    return null
                }
                val done = completion.poll(wait, TimeUnit.MILLISECONDS)
                if (done == null) {
                    // 等待超时:要么到 tier2At 该启动第二层,要么到总预算
                    if (!tier2Started && System.currentTimeMillis() < deadline) {
                        tier2.forEach { completion.submit(it) }
                        submitted += tier2.size
                        tier2Started = true
                        continue
                    }
                    return null
                }
                completed++
                val url = runCatching { done.get() }.getOrNull()
                validUrl(url)?.let { return it }
                // 第一层全部失败,不等 1.8 秒,立即启动第二层
                if (!tier2Started && completed >= tier1.size) {
                    tier2.forEach { completion.submit(it) }
                    submitted += tier2.size
                    tier2Started = true
                }
            }
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            round.cancelAll()
            pool.shutdownNow()
        }
    }
}
