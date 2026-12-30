package com.shiyin.player.player

import androidx.compose.runtime.mutableStateOf
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.bili.BiliAuth
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.LyricQuality
import com.shiyin.player.data.LyricResult
import com.shiyin.player.data.LyricTrack
import com.shiyin.player.data.Track
import com.shiyin.player.jiehui.JiehuiApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 歌词/字幕统一状态:播放页封面下预览行与全屏歌词页共用同一份,
 * 不再各加载各的(此前两处独立 LaunchedEffect 独立请求,预览行会串台、
 * 全屏页正常,两边对不上)。
 *
 * 音源严格分开:在线走在线音乐歌词(JiehuiApi.getLyricsResult,音乐平台备选为
 * 降级),Bilibili 走 CC 字幕(BiliApi.getSubtitlesResult,AI 字幕优先),
 * 没有就是空,UI 显示「无字幕」。状态带曲目 key,切歌瞬间旧歌词立即失效;
 * 新请求取消旧请求,旧结果晚返回也不会写到新歌上。
 *
 * 降级结果不永久缓存:缓存带质量与 TTL(完整 6 小时/降级 5 分钟/空结果
 * 45 秒负缓存),到期后 ensure 会重新请求升级;B站登录态变化时清字幕缓存、
 * 取消在途请求并重载当前 B站曲目,未登录的人工字幕/空结果不能挡住
 * 登录后的 AI 字幕(反之亦然),在线曲目不受影响、保留显示。
 */
object LyricsStore {

    /**
     * 请求时曲目身份快照:结果写入前与当前曲目严格比对。
     * key 只含 bvid+分P+cid,同 key 但 aid 不同、或 cid 未知(c0)时
     * 补全前后身份已变,旧请求晚返回不能凭 key 相同就写回来。
     */
    data class Snapshot(
        val source: String,
        val songId: Long?,
        val bvid: String?,
        val aid: Long?,
        val p: Int,
        val cid: Long?,
    )

    fun snapshotOf(track: Track?): Snapshot? = track?.let {
        Snapshot(
            source = it.source,
            songId = it.songId,
            bvid = it.bvid?.trim()?.takeIf { b -> b.isNotBlank() },
            aid = it.aid?.takeIf { a -> a > 0 },
            p = it.p.coerceAtLeast(1),
            cid = it.cid?.takeIf { c -> c > 0 },
        )
    }

    data class State(
        val key: String? = null,
        val lines: List<LyricLine> = emptyList(),
        val loading: Boolean = false,
        val quality: LyricQuality = LyricQuality.EMPTY,
        val source: String = "none",
        val snapshot: Snapshot? = null,
        /** 当前曲目全部可选轨道;lines 始终为选中轨道正文,预览与全屏共用 */
        val tracks: List<LyricTrack> = emptyList(),
        val selectedTrackId: String? = null,
    )

    val state = mutableStateOf(State())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** 请求代次:快速切歌又切回来时,旧请求晚返回不能覆盖新请求的状态 */
    private var generation = 0

    /** 当前曲目(ensure 记录),登录态变化时据此重载 */
    private var currentTrack: Track? = null

    /** 上次 ensure 的曲目 key:切到别的曲目时清掉空/降级缓存 */
    private var lastEnsureKey: String? = null

    /** 已同步的登录态代次;与 BiliAuth.authEpoch 不一致说明登录态变了 */
    private var lastSeenAuthEpoch: Int = BiliAuth.authEpoch

    /**
     * 用户选过的轨道偏好(内存,不落盘):切歌后新曲有同类型轨道时沿用,
     * 没有则回该曲默认(B站 ai-zh 优先、在线原文)。在线记
     * original/translation/roma,B站记 lan(人工中文按 zh 家族匹配)。
     */
    private var preferredJiehuiKind: String? = null
    private var preferredBiliLan: String? = null

    /** 按偏好/默认从结果里挑选中轨道;无轨道返回 null */
    private fun chooseTrack(result: LyricResult, isJiehui: Boolean): LyricTrack? {
        val tracks = result.tracks
        if (tracks.isEmpty()) return null
        if (isJiehui) {
            preferredJiehuiKind?.let { pref -> tracks.firstOrNull { it.id == pref }?.let { return it } }
        } else {
            // 只沿用完全相同的 lan:此前 zh 家族模糊匹配会让选过人工
            // 中文的偏好在新视频上压过默认 ai-zh,显示的不是首选字幕
            preferredBiliLan?.let { pref ->
                tracks.firstOrNull { it.id == pref }?.let { return it }
            }
        }
        return tracks.firstOrNull { it.id == result.defaultTrackId } ?: tracks.first()
    }

    /** 结果 -> 状态:lines 取选中轨道,两处 UI 只读这一份,天然同步 */
    private fun stateOf(
        key: String, result: LyricResult, isJiehui: Boolean, snapshot: Snapshot?,
    ): State {
        val chosen = chooseTrack(result, isJiehui)
        return State(
            key = key,
            lines = chosen?.lines ?: result.lines,
            loading = false,
            quality = result.quality,
            source = result.source,
            snapshot = snapshot,
            tracks = result.tracks,
            selectedTrackId = chosen?.id,
        )
    }

    /** 全屏页右上角切换轨道:只改共享状态,播放页预览行立即同步 */
    fun selectTrack(trackId: String) {
        val cur = state.value
        val chosen = cur.tracks.firstOrNull { it.id == trackId } ?: return
        if (chosen.id == cur.selectedTrackId) return
        val isJiehui = currentTrack?.isJiehui ?: (cur.snapshot?.source == "jiehui")
        if (isJiehui) preferredJiehuiKind = chosen.id else preferredBiliLan = chosen.id
        state.value = cur.copy(lines = chosen.lines, selectedTrackId = chosen.id)
    }

    /** 歌词缓存条目(带质量/TTL,含空结果负缓存) */
    private data class CacheEntry(val result: LyricResult, val expiresAt: Long)

    /** LRU 上限 60 条(access-order LinkedHashMap,超限淘汰最久未用) */
    private const val MAX_CACHE_ENTRIES = 60
    private val cache = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)

    init {
        // BiliAuth 只发通知不反向依赖本对象,避免循环依赖;回调切回主线程处理
        BiliAuth.addAuthListener { scope.launch { onAuthChanged() } }
    }

    private fun ttlFor(quality: LyricQuality): Long = when (quality) {
        LyricQuality.FULL -> 6 * 60 * 60 * 1000L
        LyricQuality.DEGRADED -> 5 * 60 * 1000L
        LyricQuality.EMPTY -> 45 * 1000L
    }

    private fun cacheGet(key: String): LyricResult? = synchronized(cache) {
        val entry = cache[key] ?: return@synchronized null
        if (System.currentTimeMillis() >= entry.expiresAt) {
            cache.remove(key)
            null
        } else {
            entry.result
        }
    }

    private fun cachePut(key: String, result: LyricResult) {
        synchronized(cache) {
            val now = System.currentTimeMillis()
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                if (now >= it.next().value.expiresAt) it.remove()
            }
            cache[key] = CacheEntry(result, now + ttlFor(result.quality))
            while (cache.size > MAX_CACHE_ENTRIES) {
                val eldest = cache.entries.firstOrNull()?.key ?: break
                cache.remove(eldest)
            }
        }
    }

    /**
     * 清掉空/降级缓存(保留完整结果):切走再切回时重新拉取确认,
     * 不被 45 秒负缓存/5 分钟降级缓存挡住——此前切回 45 秒内
     * 根本不会重新请求,与「切回来重新拉取」的预期不符。
     */
    private fun clearNonFullCache() {
        synchronized(cache) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.result.quality != LyricQuality.FULL) it.remove()
            }
        }
    }

    /** 只清 B站字幕缓存;在线歌词与 B站登录态无关,保留 */
    private fun clearBiliCache() {
        synchronized(cache) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                if (!it.next().key.startsWith("jiehui:")) it.remove()
            }
        }
    }

    /** 缓存键:B站带登录态代次,登录/退出/过期后旧结果自然失效;在线只带歌曲 id */
    private fun cacheKeyFor(track: Track, key: String): String =
        // v2:字幕双组合确认上线前的缓存结果一律失效,不沿用旧错字幕
        if (track.isJiehui) key else "v2:$key|e${BiliAuth.authEpoch}"

    /**
     * 登录/退出/过期/换号:清 B站字幕缓存、取消在途请求、清当前 B站状态
     * 并重载当前曲目;当前是在线曲目时保留显示与在途请求,不打断。
     * 幂等:lastSeenAuthEpoch 已同步时不重复处理(监听与 ensure 兜底共用)。
     */
    private fun onAuthChanged() {
        val epoch = BiliAuth.authEpoch
        if (epoch == lastSeenAuthEpoch) return
        lastSeenAuthEpoch = epoch
        clearBiliCache()
        val track = currentTrack
        if (track != null && track.isJiehui) return // 在线歌词与登录态无关
        generation++
        job?.cancel()
        job = null
        if (track == null) return
        state.value = State(keyOf(track), emptyList(), loading = false, snapshot = snapshotOf(track))
        ensure(track)
    }

    /**
     * 歌词专用曲目 key:带音源与精确 id,避免 Track.key 在 id 缺失时
     * 碰撞成 jiehui:0 / av0:p1 把不同歌的歌词串到一起。
     */
    fun keyOf(track: Track?): String? {
        val t = track ?: return null
        return if (t.isJiehui) {
            t.songId?.takeIf { it > 0 }?.let { "jiehui:$it" }
        } else {
            // key 必须含 cid:同 bvid 同分P但 cid 不同(旧队列/歌单存量错 cid、
            // ensureMeta 补全/纠正 cid 前后)是两个不同的字幕对象,旧 key 不含
            // cid 会命中上一份状态/缓存,把别的分P甚至别的视频字幕显示出来。
            // cid 未知记 c0,补全后 key 变化自然触发重载,绝不沿用旧结果。
            val id = t.bvid?.trim()?.takeIf { it.isNotBlank() }
                ?: t.aid?.takeIf { it > 0 }?.let { "av$it" }
            id?.let { "bili:$it:p${t.p.coerceAtLeast(1)}:c${t.cid?.takeIf { c -> c > 0 } ?: 0}" }
        }
    }

    /**
     * 播放转场时同步身份:当前状态/在途请求与实际播放曲目不一致就
     * 立即清空并取消旧请求(不主动加载,UI 打开时 ensure 再拉)。
     * 自动下一首、恢复队列、切分P中间转场、队列与时间线短暂不一致
     * 时,旧字幕一刻都不残留;登录态变化重载的 currentTrack 也不会
     * 停留在上一首。身份一致(封面替换/音质重建同曲目)则不动。
     */
    fun invalidateUnless(track: Track?) {
        val snap = snapshotOf(track)
        if (snap != null && snap == snapshotOf(currentTrack) &&
            state.value.snapshot == snap
        ) return
        currentTrack = track
        generation++
        job?.cancel()
        job = null
        state.value = State(keyOf(track), emptyList(), loading = false, snapshot = snap)
    }

    /** 确保当前曲目的歌词已加载;同 key 已加载/加载中不重复请求 */
    fun ensure(track: Track?) {
        val key = keyOf(track)
        if (key == null || track == null) {
            currentTrack = null
            generation++
            job?.cancel()
            job = null
            val cur = state.value
            if (cur.key != null || cur.lines.isNotEmpty() || cur.loading) {
                state.value = State()
            }
            return
        }
        currentTrack = track
        if (lastEnsureKey != null && lastEnsureKey != key) clearNonFullCache()
        lastEnsureKey = key
        // 兜底同步登录态:监听还没跑到时 ensure 也能发现代次变化。
        // 清 B站缓存与当前 B站降级/空状态后落到下面的正常加载流程
        // (不直接 return,否则切到在线曲目时会被误挡住不加载)
        if (BiliAuth.authEpoch != lastSeenAuthEpoch) {
            lastSeenAuthEpoch = BiliAuth.authEpoch
            clearBiliCache()
            if (!track.isJiehui) {
                generation++
                job?.cancel()
                job = null
                if (state.value.key == key) {
                    state.value =
                        State(key, emptyList(), loading = false, snapshot = snapshotOf(track))
                }
            }
        }
        val snapshot = snapshotOf(track)
        val cur = state.value
        if (cur.key == key && cur.snapshot == snapshot && cur.loading && job?.isActive == true) return
        // 先查缓存再判提前返回:旧逻辑同 key 空/降级状态会挡住缓存命中,
        // 缓存里已有更好结果也显示不出来
        val cacheKey = cacheKeyFor(track, key)
        cacheGet(cacheKey)?.let { cached ->
            val cachedState = stateOf(key, cached, track.isJiehui, snapshot)
            if (cur.key != key || cur.snapshot != snapshot || cur.lines != cachedState.lines ||
                cur.quality != cached.quality || cur.loading ||
                cur.selectedTrackId != cachedState.selectedTrackId ||
                cur.tracks != cached.tracks
            ) {
                generation++
                job?.cancel()
                job = null
                state.value = cachedState
            }
            return
        }
        // 正在显示完整结果且缓存已过期/被淘汰:不重复请求
        if (cur.key == key && cur.snapshot == snapshot &&
            cur.lines.isNotEmpty() && cur.quality == LyricQuality.FULL
        ) return
        // 降级/空结果缓存已过期(负缓存冷却结束)才走到这里重新请求升级;
        // 同曲重载时保留现有降级歌词显示,切歌则先清空绝不残留上一首
        val epochAtStart = BiliAuth.authEpoch
        val gen = ++generation
        job?.cancel()
        // 同 key 且同快照才保留现有降级歌词;身份变了(cid 补全/aid 纠正)
        // 一律先清空,绝不拿旧身份的结果顶替显示
        val sameIdentity = cur.key == key && cur.snapshot == snapshot
        state.value = State(
            key = key,
            lines = if (sameIdentity) cur.lines else emptyList(),
            loading = true,
            quality = if (sameIdentity) cur.quality else LyricQuality.EMPTY,
            source = if (sameIdentity) cur.source else "none",
            snapshot = snapshot,
            tracks = if (sameIdentity) cur.tracks else emptyList(),
            selectedTrackId = if (sameIdentity) cur.selectedTrackId else null,
        )
        job = scope.launch {
            try {
                val result = if (track.isJiehui) {
                    track.songId?.let { JiehuiApi.getLyricsResult(it) } ?: LyricResult.EMPTY
                } else {
                    BiliApi.getSubtitlesResult(track)
                }
                // 请求中途登录态变化:B站降级结果不写新登录态缓存/状态,
                // 由登录态变化重载接管;在线结果与登录态无关,照常写入
                if (track.isJiehui || BiliAuth.authEpoch == epochAtStart) {
                    cachePut(cacheKey, result)
                    if (gen == generation && state.value.key == key &&
                        snapshotOf(currentTrack) == snapshot
                    ) {
                        state.value = stateOf(key, result, track.isJiehui, snapshot)
                    }
                }
            } catch (e: CancellationException) {
                throw e // 切歌取消旧请求,不能吞掉后拿旧结果覆盖新歌
            } catch (_: Exception) {
                if (track.isJiehui || BiliAuth.authEpoch == epochAtStart) {
                    cachePut(cacheKey, LyricResult.EMPTY) // 45s 负缓存,重进歌词页不重复全量请求
                    if (gen == generation && state.value.key == key &&
                        snapshotOf(currentTrack) == snapshot
                    ) {
                        state.value = State(key, emptyList(), loading = false, snapshot = snapshot)
                    }
                }
            }
        }
    }
}
