package com.shiyin.player.player

import androidx.compose.runtime.mutableStateOf
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.bili.BiliAuth
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.Track
import com.shiyin.player.jiehui.JiehuiApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 歌词/字幕统一状态:播放页封面下预览行与全屏歌词页共用同一份,
 * 不再各加载各的(此前两处独立 LaunchedEffect 独立请求,预览行会串台、
 * 全屏页正常,两边对不上)。
 *
 * 音源严格分开:解灰走解灰站歌词(JiehuiApi.getLyrics,网易云备选),
 * Bilibili 走 CC 字幕(BiliApi.getSubtitles,AI 字幕优先),没有就是空,
 * UI 显示「无字幕」。状态带曲目 key,切歌瞬间旧歌词立即失效;
 * 新请求取消旧请求,旧结果晚返回也不会写到新歌上。
 */
object LyricsStore {

    data class State(
        val key: String? = null,
        val lines: List<LyricLine> = emptyList(),
        val loading: Boolean = false,
    )

    val state = mutableStateOf(State())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** 请求代次:快速切歌又切回来时,旧请求晚返回不能覆盖新请求的状态 */
    private var generation = 0

    /** 已成功加载的歌词缓存(只存非空),同曲再次播放/进出歌词页不重复请求 */
    private val cache = ConcurrentHashMap<String, List<LyricLine>>()

    /**
     * 歌词专用曲目 key:带音源与精确 id,避免 Track.key 在 id 缺失时
     * 碰撞成 jiehui:0 / av0:p1 把不同歌的歌词串到一起。
     */
    fun keyOf(track: Track?): String? {
        val t = track ?: return null
        return if (t.isJiehui) {
            t.songId?.let { "jiehui:$it" }
        } else {
            val id = t.bvid?.takeIf { it.isNotBlank() } ?: t.aid?.let { "av$it" }
            id?.let { "bili:$it:p${t.p}" }
        }
    }

    /** 确保当前曲目的歌词已加载;同 key 已加载/加载中不重复请求 */
    fun ensure(track: Track?) {
        val key = keyOf(track)
        val cur = state.value
        if (key == null || track == null) {
            generation++
            job?.cancel()
            job = null
            if (cur.key != null || cur.lines.isNotEmpty() || cur.loading) {
                state.value = State()
            }
            return
        }
        if (cur.key == key && (cur.loading || cur.lines.isNotEmpty())) return
        // 缓存键带登录态:B站未登录拿到的人工字幕/空结果不能挡住登录后的 AI 字幕
        val cacheKey = if (track.isJiehui) key
            else "$key|${if (BiliAuth.isLoggedIn) "login" else "guest"}"
        if (cur.key == key && !cur.loading && job?.isActive != true && cache.containsKey(cacheKey)) return
        cache[cacheKey]?.let { lines ->
            generation++
            job?.cancel()
            job = null
            state.value = State(key, lines, loading = false)
            return
        }
        // 切歌:先清空旧歌词再加载,预览行/全屏页同时失效,绝不残留上一首
        // 空结果不进缓存:ensure 再次被调用(重进歌词页)会重新请求,可重试
        val gen = ++generation
        job?.cancel()
        state.value = State(key, emptyList(), loading = true)
        job = scope.launch {
            try {
                val lines =
                    if (track.isJiehui) track.songId?.let { JiehuiApi.getLyrics(it) } ?: emptyList()
                    else BiliApi.getSubtitles(track)
                if (lines.isNotEmpty()) cache[cacheKey] = lines
                // 只写回自己 key+代次的状态:期间切了歌/发了新请求,不串台不覆盖
                if (state.value.key == key && gen == generation) {
                    state.value = State(key, lines, loading = false)
                }
            } catch (e: CancellationException) {
                throw e // 切歌取消旧请求,不能吞掉后拿旧结果覆盖新歌
            } catch (_: Exception) {
                if (state.value.key == key && gen == generation) {
                    state.value = State(key, emptyList(), loading = false)
                }
            }
        }
    }
}
