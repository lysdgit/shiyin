package com.shiyin.player.jiehui

import android.content.Context
import android.content.SharedPreferences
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

    // 同一 songId 并发去重:64 把条带锁,bodian 并发探测时
    // 只发一次 detail,其余等锁后命中缓存(失败则各自重试)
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

    /** 歌名匹配:忽略括号后缀与大小写,防翻唱/伴奏串歌 */
    private fun nameMatches(candidate: String?, name: String): Boolean {
        if (candidate.isNullOrBlank()) return false
        val strip = { s: String ->
            s.substringBefore('(').substringBefore('（').trim().lowercase()
        }
        return strip(candidate) == strip(name)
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

    /**
     * 启动时后台预解锁:解锁请求要 3-4 秒,等点歌时才解锁 bodian
     * 第一首基本抢不到。后台线程提前解锁,30 分钟缓存内直接跳过;
     * 与取链解锁共用同一把锁,不会重复解锁;失败静默,取链时
     * 原有解锁路径兜底。不阻塞 UI。
     */
    fun preUnlockBodian() {
        Thread {
            runCatching { bodianUnlock(Round(), 1.0) }
        }.apply { isDaemon = true; name = "bodian-preunlock" }.start()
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

    /* ---------------- 音源统计与自适应排序 ---------------- */

    /**
     * 每源滚动统计:指数加权平均耗时(alpha=0.25,约最近 10-20 次
     * 样本权重最高)+ 成功/失败计数。被早停取消的请求不计失败;
     * bodian 冷启动解锁耗时单独标记,不进耗时统计(只记成功),
     * 免得一次解锁把它排到最后。数据存 SharedPreferences,重启不丢。
     */
    private class Stat(var ewmaMs: Double = 0.0, var ok: Int = 0, var fail: Int = 0) {
        val samples: Int get() = ok + fail
        val rate: Double get() = if (samples == 0) 1.0 else ok.toDouble() / samples
        // 综合分越小越优先:耗时 + 失败率惩罚(全失败约 +3 秒)
        fun score(defaultMs: Double): Double =
            (if (samples == 0) defaultMs else ewmaMs) + (1.0 - rate) * 3000.0
    }

    private val stats = ConcurrentHashMap<String, Stat>()
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var resolveCount = 0

    fun init(context: Context) {
        val p = context.applicationContext
            .getSharedPreferences("source_stats", Context.MODE_PRIVATE)
        prefs = p
        resolveCount = p.getInt("resolve_count", 0)
        for (name in SOURCE_NAMES) {
            val raw = p.getString(name, null) ?: continue
            val parts = raw.split(",")
            if (parts.size == 3) {
                stats[name] = Stat(
                    parts[0].toDoubleOrNull() ?: 0.0,
                    parts[1].toIntOrNull() ?: 0,
                    parts[2].toIntOrNull() ?: 0,
                )
            }
        }
    }

    private fun record(name: String, elapsedMs: Long, success: Boolean, cold: Boolean) {
        val st = stats.getOrPut(name) { Stat() }
        synchronized(st) {
            if (success) st.ok++ else st.fail++
            if (!cold) {
                st.ewmaMs = if (st.samples <= 1 || st.ewmaMs == 0.0) elapsedMs.toDouble()
                else st.ewmaMs * 0.75 + elapsedMs * 0.25
            }
            // 计数封顶防老数据权重过大:超 40 次整体减半,保持滚动性
            if (st.samples > 40) { st.ok /= 2; st.fail /= 2 }
        }
        prefs?.edit()
            ?.putString(name, "${st.ewmaMs},${st.ok},${st.fail}")
            ?.putInt("resolve_count", resolveCount)
            ?.apply()
    }

    /** 设置页展示:各音源平均耗时与成功率(内部信息,用户自己看) */
    fun statsSummary(): String {
        if (stats.values.all { it.samples == 0 }) return "音源统计:暂无样本"
        return SOURCE_NAMES.joinToString("\n") { name ->
            val st = stats[name]
            if (st == null || st.samples == 0) "$name:暂无样本"
            else "$name:平均 ${st.ewmaMs.toInt()}ms,成功率 ${(st.rate * 100).toInt()}%(${st.samples} 次)"
        }
    }

    /* ---------------- 并发探测 ---------------- */

    private val SOURCE_NAMES = listOf("oi", "msls", "qijieya", "byfuns", "bodian", "ddyr")

    // 无样本时的默认预期耗时(实测),决定初始排序
    private val DEFAULT_MS = mapOf(
        "byfuns" to 1100.0, "msls" to 1400.0, "qijieya" to 1700.0,
        "oi" to 2000.0, "bodian" to 1500.0, "ddyr" to 2800.0,
    )

    private data class SourceTask(val name: String, val run: (Round) -> String?)

    private fun sourceTasks(
        songId: Long, lossless: Boolean, scale: Double, expectedMs: Long,
    ): List<SourceTask> =
        listOf(
            SourceTask("oi") { playable(it, srcOi(it, songId, scale), expectedMs, lossless) },
            SourceTask("msls") { playable(it, srcMsls(it, songId, scale), expectedMs, lossless) },
            SourceTask("qijieya") { playable(it, srcQijieya(it, songId, scale), expectedMs, lossless) },
            SourceTask("byfuns") { playable(it, srcByfuns(it, songId, lossless, scale), expectedMs, lossless) },
            SourceTask("bodian") { playable(it, srcBodian(it, songId, lossless, scale), expectedMs, lossless) },
            SourceTask("ddyr") { playable(it, srcDdyr(it, songId, lossless, scale), expectedMs, lossless) },
        )

    /**
     * 取链:样本不足(<5 次总样本)或每第 10 首探索时,用固定分层
     * (第一层 5 个快源立即并发,ddyr 延后兜底),保证每个音源
     * 偶尔都被探测到、排名不僵死;样本足够后按统计综合分排序,
     * 先启动最快的 3 个,800ms 无命中再启动其余(ddyr 统计极好
     * 时也能进前三提前)。音源变慢/挂掉后,失败与耗时立刻进
     * 统计,几首歌内自动降级。两轮都失败返回 null。
     * quality: low / standard / high / lossless。
     */
    fun resolve(songId: Long, quality: String, expectedDurationMs: Long = 0L): String? {
        if (songId <= 0) return null
        val lossless = quality == "lossless"
        // 期望时长优先用调用方传入的曲目时长,没有则用已缓存的歌曲信息
        val expectedMs = if (expectedDurationMs > 0) expectedDurationMs
            else infoCache[songId]?.durationMs ?: 0L
        resolveCount++
        val totalSamples = stats.values.sumOf { it.samples }
        val explore = resolveCount % 10 == 0
        val adaptive = totalSamples >= 5 && !explore
        return probe(songId, lossless, scale = 1.0, budgetMs = 5000, adaptive = adaptive, expectedMs)
            ?: probe(songId, lossless, scale = 1.6, budgetMs = 4500, adaptive = false, expectedMs)
    }

    /** 最近一次取链诊断(供播放失败提示,不含平台名) */
    @Volatile var lastReport: String = ""

    /**
     * 试听片段判定:歌曲本身超过 90 秒,而音频总大小按最低合理
     * 码率估算也远不够整首时长,判定为约 30 秒试听片段。
     * 阈值按音质分档且取得保守:非无损按 64kbps 下限
     * (8000 字节/秒,试听 30 秒即使 320kbps 也只有约 1.2MB,
     * 整首 4 分钟下限约 1.9MB);无损按 160kbps 下限
     * (20000 字节/秒,兼容无损请求实际返回 320k mp3 的情况)。
     * 歌曲本身短(<=90 秒)或时长/大小未知时不淘汰,避免误杀。
     */
    private fun isTrialClip(totalBytes: Long?, expectedMs: Long, lossless: Boolean): Boolean {
        if (totalBytes == null || totalBytes <= 0) return false
        val expectedSec = expectedMs / 1000
        if (expectedSec <= 90) return false
        val minBytesPerSec = if (lossless) 20_000L else 8_000L
        return totalBytes < expectedSec * minBytesPerSec
    }

    /**
     * 直链验活:带播放同款请求头拉 1 字节,206/200 才算可播。
     * 首个返回的地址若已过期/403,不验活就会被采用并缓存,
     * 表现为接口明明有地址却播放失败、重试还中同一坏地址。
     */
    private fun playable(
        round: Round, url: String?, expectedMs: Long = 0L, lossless: Boolean = false,
    ): String? {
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
                if (resp.code != 206 && resp.code != 200) return@use null
                // 试听片段判定:总大小远小于整首应有大小则淘汰,
                // 其他音源继续赛跑,不能让 30 秒试听顶替整首
                // 206 时总大小在 Content-Range 里(Content-Length 只是 1 字节);
                // 200 时 Content-Length 才是总大小。拿不到就不判定,防误杀
                val total = resp.header("Content-Range")
                    ?.substringAfterLast('/')?.toLongOrNull()
                    ?: if (resp.code == 200) resp.header("Content-Length")?.toLongOrNull() else null
                if (isTrialClip(total, expectedMs, lossless)) null else u
            }
        } catch (_: Exception) {
            null
        } finally {
            round.calls.remove(call)
        }
    }

    private data class Outcome(
        val name: String, val url: String?, val elapsedMs: Long, val cold: Boolean,
    )

    private fun probe(
        songId: Long, lossless: Boolean, scale: Double, budgetMs: Long, adaptive: Boolean,
        expectedMs: Long,
    ): String? {
        val round = Round()
        val all = sourceTasks(songId, lossless, scale, expectedMs)
        // 分波次启动:自适应先跑最快 3 个,800ms 后其余;
        // 固定分层先跑第一层 5 个,1.5 秒后 ddyr 兜底
        val (wave1, wave2, wave2DelayMs) = if (adaptive) {
            val sorted = all.sortedBy {
                stats[it.name]?.score(DEFAULT_MS[it.name] ?: 2000.0)
                    ?: (DEFAULT_MS[it.name] ?: 2000.0)
            }
            Triple(sorted.take(3), sorted.drop(3), 800L)
        } else if (scale == 1.0) {
            Triple(all.dropLast(1), all.takeLast(1), 1500L)
        } else {
            Triple(all, emptyList(), 0L)
        }
        val pool = Executors.newFixedThreadPool(all.size)
        fun submit(completion: ExecutorCompletionService<Outcome>, task: SourceTask) {
            completion.submit(Callable {
                val start = System.currentTimeMillis()
                val unlockBefore = bodianUnlockedAt
                val url = runCatching { task.run(round) }.getOrNull()
                // bodian 本次发生了冷启动解锁:耗时不进统计
                val cold = task.name == "bodian" && bodianUnlockedAt != unlockBefore
                Outcome(task.name, url, System.currentTimeMillis() - start, cold)
            })
        }
        try {
            val completion = ExecutorCompletionService<Outcome>(pool)
            wave1.forEach { submit(completion, it) }
            var submitted = wave1.size
            var completed = 0
            var wave2Started = wave2.isEmpty()
            val start = System.currentTimeMillis()
            val deadline = start + budgetMs
            val wave2At = start + wave2DelayMs
            while (completed < submitted || !wave2Started) {
                val now = System.currentTimeMillis()
                if (now >= deadline) return null
                val wait = if (wave2Started) deadline - now
                else minOf(deadline, wave2At) - now
                if (wait <= 0) {
                    if (!wave2Started) {
                        wave2.forEach { submit(completion, it) }
                        submitted += wave2.size
                        wave2Started = true
                        continue
                    }
                    return null
                }
                val done = completion.poll(wait, TimeUnit.MILLISECONDS)
                if (done == null) {
                    if (!wave2Started && System.currentTimeMillis() < deadline) {
                        wave2.forEach { submit(completion, it) }
                        submitted += wave2.size
                        wave2Started = true
                        continue
                    }
                    return null
                }
                completed++
                val outcome = runCatching { done.get() }.getOrNull() ?: continue
                val url = validUrl(outcome.url)
                // 记录统计:成功必记;失败只记未被早停取消的
                // (取消导致的失败不是音源的问题)
                if (url != null) {
                    record(outcome.name, outcome.elapsedMs, true, outcome.cold)
                    return url
                } else if (!round.cancelled) {
                    record(outcome.name, outcome.elapsedMs, false, outcome.cold)
                }
                if (!wave2Started && completed >= wave1.size) {
                    wave2.forEach { submit(completion, it) }
                    submitted += wave2.size
                    wave2Started = true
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
