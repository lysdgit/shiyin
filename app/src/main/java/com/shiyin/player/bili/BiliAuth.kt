package com.shiyin.player.bili

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import com.shiyin.player.util.httpsImageUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 已登录的 B站账号(仅展示用;登录 Cookie 单独存,不进歌单/历史 JSON) */
data class BiliAccount(val mid: Long, val name: String, val face: String?)

/** 扫码轮询状态 */
sealed interface QrPollResult {
    data object Waiting : QrPollResult          // 未扫码
    data object Scanned : QrPollResult          // 已扫码,待手机确认
    data object Expired : QrPollResult          // 二维码过期
    data object Success : QrPollResult          // 登录成功,Cookie 已保存
    data class Failed(val message: String) : QrPollResult
}

/**
 * Bilibili 扫码登录(可选功能,默认不要求登录):
 * - 官方 passport 接口生成二维码,App 内展示,用户用 B站 App 扫码确认;
 * - 成功后从 Set-Cookie 取 SESSDATA 等存 App 私有 SharedPreferences,不打日志;
 * - 登录态失效时清掉 Cookie 并标记 expired,设置页提示重新扫码,不弹窗催登录。
 */
object BiliAuth {

    private const val PREFS = "bili_auth"
    private const val KEY_COOKIE = "cookie"
    private const val KEY_MID = "mid"
    private const val KEY_NAME = "name"
    private const val KEY_FACE = "face"

    /** 只保存这些登录 Cookie,其余 Set-Cookie 丢弃 */
    private val KEEP_COOKIES = setOf(
        "SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid",
    )

    private var prefs: SharedPreferences? = null
    private var cookie: String = ""

    /** 当前账号(未登录为 null);UI 直接读 */
    val account = mutableStateOf<BiliAccount?>(null)

    /** 登录态已失效(曾登录但 Cookie 被 B站拒);设置页据此提示重新扫码 */
    val expired = mutableStateOf(false)

    val isLoggedIn: Boolean get() = cookie.isNotBlank() && account.value != null

    /**
     * 登录态代次:登录/退出/过期/换号每次变化 +1。LyricsStore 据此清字幕
     * 缓存并重载当前曲目;请求开始时捕获的代次与完成时不一致,说明中途
     * 登录态变了,该结果(可能是降级的)不能写进新登录态的缓存/状态。
     */
    private val authEpochCounter = AtomicInteger(0)
    val authEpoch: Int get() = authEpochCounter.get()

    /**
     * 登录态变化监听(回调在调用线程执行,监听方自行切主线程)。
     * 用监听而不是直接调用 LyricsStore,避免 BiliAuth 反向依赖播放层形成循环依赖。
     */
    private val authListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addAuthListener(listener: () -> Unit) {
        authListeners.add(listener)
    }

    private fun notifyAuthChanged() {
        authEpochCounter.incrementAndGet()
        for (listener in authListeners) {
            try {
                listener()
            } catch (_: Exception) {
                // 监听方异常不能影响登录/退出本身
            }
        }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        cookie = p.getString(KEY_COOKIE, "") ?: ""
        val mid = p.getLong(KEY_MID, 0)
        val name = p.getString(KEY_NAME, "") ?: ""
        if (cookie.isNotBlank() && mid > 0) {
            // 旧存档头像可能是 http 明文,读出时统一升级 https
            account.value = BiliAccount(mid, name, httpsImageUrl(p.getString(KEY_FACE, null)))
        }
    }

    /** 登录 Cookie 头(未登录返回空串);与 buvid 合并由 BiliApi 负责 */
    fun cookieHeader(): String = cookie

    fun logout() {
        val wasLoggedIn = cookie.isNotBlank() || account.value != null
        cookie = ""
        account.value = null
        expired.value = false
        prefs?.edit()?.clear()?.apply()
        BiliApi.cacheDelPrefix("sub:")
        if (wasLoggedIn) notifyAuthChanged()
    }

    /** 接口明确返回未登录(-101)时调用:清 Cookie 避免反复带死登录态,保留账号信息供设置页提示 */
    fun markExpired() {
        if (cookie.isBlank()) return
        cookie = ""
        expired.value = true
        prefs?.edit()?.remove(KEY_COOKIE)?.apply()
        BiliApi.cacheDelPrefix("sub:")
        notifyAuthChanged()
    }

    private fun saveLogin(cookies: Map<String, String>) {
        cookie = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        expired.value = false
        prefs?.edit()?.putString(KEY_COOKIE, cookie)?.apply()
        BiliApi.cacheDelPrefix("sub:")
        notifyAuthChanged()
    }

    private fun saveProfile(a: BiliAccount) {
        val prev = account.value
        account.value = a
        prefs?.edit()
            ?.putLong(KEY_MID, a.mid)
            ?.putString(KEY_NAME, a.name)
            ?.putString(KEY_FACE, a.face)
            ?.apply()
        // 首次拿到账号(isLoggedIn 此时才变 true)或换号时再通知一次;
        // 同账号刷新头像/昵称不算登录态变化,不触发字幕重载
        if (prev == null || prev.mid != a.mid) notifyAuthChanged()
    }

    /* ---------------- 扫码登录 ---------------- */

    data class QrCode(val url: String, val key: String)

    /** 生成登录二维码内容;失败抛 IOException 由 UI 提示重试 */
    suspend fun generateQr(): QrCode = withContext(Dispatchers.IO) {
        val res = getJson(
            "https://passport.bilibili.com/x/passport-login/web/qrcode/generate",
            mapOf("user-agent" to BiliApi.UA, "referer" to "https://www.bilibili.com/"),
        )
        val data = res.obj("data")
        val url = data?.str("url")
        val key = data?.str("qrcode_key")
        if (res.int("code") != 0 || url.isNullOrBlank() || key.isNullOrBlank()) {
            throw IOException(res.str("message")?.ifBlank { null } ?: "获取登录二维码失败")
        }
        QrCode(url, key)
    }

    /**
     * 轮询扫码状态。B站 data.code:0 成功 / 86101 未扫 / 86090 已扫待确认 / 86038 过期。
     * 成功时响应 Set-Cookie 带登录 Cookie,这里直接保存并拉一次账号信息。
     */
    suspend fun pollQr(key: String): QrPollResult = withContext(Dispatchers.IO) {
        val url = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll" +
            "?qrcode_key=" + URLEncoder.encode(key, "UTF-8")
        val req = Request.Builder().url(url)
            .header("user-agent", BiliApi.UA)
            .header("referer", "https://www.bilibili.com/")
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return@use QrPollResult.Failed("空响应")
                val res = json.parseToJsonElement(body)
                if (res.int("code") != 0) {
                    return@use QrPollResult.Failed(res.str("message")?.ifBlank { null } ?: "扫码状态查询失败")
                }
                when (res.obj("data")?.int("code")) {
                    0 -> {
                        val cookies = resp.headers("Set-Cookie").mapNotNull { h ->
                            val pair = h.substringBefore(';').trim()
                            val i = pair.indexOf('=')
                            if (i <= 0) null
                            else pair.substring(0, i).trim() to pair.substring(i + 1).trim()
                        }.filter { it.first in KEEP_COOKIES && it.second.isNotBlank() }
                            .toMap()
                        if (cookies["SESSDATA"].isNullOrBlank()) {
                            QrPollResult.Failed("登录成功但未拿到登录态,请重试")
                        } else {
                            saveLogin(cookies)
                            refreshProfile()
                            QrPollResult.Success
                        }
                    }
                    86101 -> QrPollResult.Waiting
                    86090 -> QrPollResult.Scanned
                    86038 -> QrPollResult.Expired
                    else -> QrPollResult.Failed(
                        res.obj("data")?.str("message")?.ifBlank { null } ?: "扫码状态异常",
                    )
                }
            }
        } catch (e: Exception) {
            QrPollResult.Failed(e.message ?: "网络异常")
        }
    }

    /**
     * 用 nav 接口校验/刷新账号信息。返回是否仍登录;
     * 网络异常时不误判失效,返回当前登录态。
     */
    suspend fun refreshProfile(): Boolean = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext false
        try {
            val res = getJson(
                "https://api.bilibili.com/x/web-interface/nav",
                mapOf(
                    "user-agent" to BiliApi.UA,
                    "referer" to "https://www.bilibili.com/",
                    "cookie" to cookie,
                ),
            )
            val data = res.obj("data")
            val isLogin = (data?.get("isLogin") as? JsonPrimitive)?.content == "true"
            if (!isLogin) {
                markExpired()
                return@withContext false
            }
            saveProfile(
                BiliAccount(
                    mid = data?.str("mid")?.toLongOrNull() ?: account.value?.mid ?: 0,
                    name = data?.str("uname") ?: account.value?.name ?: "",
                    face = httpsImageUrl(data?.str("face")),
                ),
            )
            true
        } catch (_: Exception) {
            isLoggedIn
        }
    }

    /* ---------------- 工具 ---------------- */

    private fun getJson(url: String, headers: Map<String, String>): JsonElement {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        return http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: throw IOException("空响应")
            json.parseToJsonElement(body)
        }
    }

    private fun JsonElement.obj(key: String): JsonObject? =
        (this as? JsonObject)?.get(key) as? JsonObject

    private fun JsonElement.str(key: String): String? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content

    private fun JsonElement.int(key: String): Int? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
}
