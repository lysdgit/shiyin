package com.shiyin.player.util

import com.shiyin.player.bili.BiliApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

data class LocInfo(val province: String?, val city: String?)

/**
 * IP 归属地查询(免权限、免 GPS):
 * 1. 首选 B站 zone 接口(HTTPS 国内直连最稳,省/市,格式与历史记录一致)
 * 2. 次选 myip.ipip.net(HTTPS,中文文本解析 省/市)
 * 3. 兜底 whois.pconline.com.cn(HTTPS 免 key,JSON 的 pro/city,GBK 编码)
 * 成功结果缓存 3 分钟(移动切换地址时更快更新);失败只缓存 30 秒,避免首次查询失败(切网、网络未就绪、
 * 定向免流下接口不可达等)后长时间所有记录都拿不到地址。
 * 省/市都为空视为失败,继续走下一接口。
 */
object IPLocation {

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private const val CACHE_MS = 3 * 60 * 1000L
    private const val FAIL_CACHE_MS = 30 * 1000L

    @Volatile
    private var cache: Pair<Long, LocInfo?>? = null

    suspend fun fetch(): LocInfo? = withContext(Dispatchers.IO) {
        val hit = cache
        if (hit != null && System.currentTimeMillis() < hit.first) {
            return@withContext hit.second
        }
        val loc = fetchBiliZone() ?: fetchIipNet() ?: fetchPconline()
        val ttl = if (loc != null) CACHE_MS else FAIL_CACHE_MS
        cache = Pair(System.currentTimeMillis() + ttl, loc)
        loc
    }

    private fun get(url: String): JsonElement? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", BiliApi.UA).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string()?.let { json.parseToJsonElement(it) }
        }
    }.getOrNull()

    private fun getText(url: String, charset: Charset? = null): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", BiliApi.UA).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body ?: return@runCatching null
            // pconline 返回 GBK,显式按指定编码解,避免中文乱码
            if (charset != null) String(body.bytes(), charset) else body.string()
        }
    }.getOrNull()

    /** 省/市都为空视为失败(null),让上层继续走下一接口 */
    private fun loc(province: String?, city: String?): LocInfo? {
        val p = province?.trim()?.takeIf { it.isNotBlank() }
        val c = city?.trim()?.takeIf { it.isNotBlank() }
        return if (p == null && c == null) null else LocInfo(p, c)
    }

    /** B站 zone(首选):{"code":0,"data":{"province":"广东","city":"东莞",...}} */
    private fun fetchBiliZone(): LocInfo? {
        val el = get("https://api.bilibili.com/x/web-interface/zone") ?: return null
        val d = el as? JsonObject ?: return null
        if (str(d, "code") != "0") return null
        val data = d.get("data") as? JsonObject ?: return null
        return loc(
            province = str(data, "province"),
            city = str(data, "city"),
        )
    }

    /**
     * myip.ipip.net(次选,中文文本):"当前 IP:x.x.x.x 来自于:中国 广东 深圳 电信"
     * 容错:全角/半角冒号、可缺国家或城市、运营商词不误当城市。
     */
    private fun fetchIipNet(): LocInfo? {
        val text = getText("https://myip.ipip.net") ?: return null
        val m = Regex("来自于\\s*[:：]?\\s*(\\S+)(?:\\s+(\\S+))?(?:\\s+(\\S+))?")
            .find(text) ?: return null
        val tokens = m.groupValues.drop(1)
            .map { it.trim('，', ',', '。', '.') }
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null
        val isp = setOf("电信", "联通", "移动", "铁通", "教育网", "鹏博士", "长城宽带", "广电")
        return if (tokens[0] == "中国") {
            // 中国 [省] [市/运营商]
            val province = tokens.getOrNull(1)
            val city = tokens.getOrNull(2)?.takeIf { it !in isp }
            loc(province, city)
        } else {
            // 无国家前缀:[省] [市/运营商]
            val city = tokens.getOrNull(1)?.takeIf { it !in isp }
            loc(tokens[0], city)
        }
    }

    /**
     * pconline(兜底):{"ip":"...","pro":"广东省","city":"深圳市",...}
     * 查不到省份时 pro/city 为空、err="noprovince",按失败处理。
     */
    private fun fetchPconline(): LocInfo? {
        val text = getText(
            "https://whois.pconline.com.cn/ipJson.jsp?json=true",
            Charset.forName("GBK"),
        ) ?: return null
        val d = runCatching { json.parseToJsonElement(text) as? JsonObject }
            .getOrNull() ?: return null
        // 与 B站格式对齐:去掉省/市后缀(如 广东省->广东、深圳市->深圳)
        val province = str(d, "pro")?.removeSuffix("省")
        val city = str(d, "city")?.removeSuffix("市")
        return loc(province, city)
    }

    private fun str(obj: JsonObject, key: String): String? =
        (obj.get(key) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
