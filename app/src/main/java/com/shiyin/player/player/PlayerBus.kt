package com.shiyin.player.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.HistoryEntry
import com.shiyin.player.data.PageRef
import com.shiyin.player.data.PlayHistory
import com.shiyin.player.data.Track
import com.shiyin.player.jiehui.JiehuiApi
import com.shiyin.player.util.IPLocation
import com.shiyin.player.util.httpsImageUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * UI ↔ 播放服务桥。队列以 AppStore.queue 为唯一真源,
 * 每次变更同步镜像到 MediaController 时间线,UI 直接读 AppStore 渲染。
 */
object PlayerBus {

    var controller: MediaController? = null
        private set
    val connected = mutableStateOf(false)
    val isPlaying = mutableStateOf(false)
    private var connecting = false

    /** 通知栏点击请求打开播放页:计数变化即一次请求,UI 监听后导航 */
    val openPlayerRequest = mutableStateOf(0)
    const val EXTRA_OPEN_PLAYER = "open_player"

    /** UI 弹层总线(队列抽屉 / 粘贴弹窗 / 加入歌单弹窗) */
    val showQueue = mutableStateOf(false)
    val showPaste = mutableStateOf(false)
    val addToTrack = mutableStateOf<Track?>(null)

    /** 睡眠定时(到期时间戳,null = 未开启) */
    val sleepUntil = mutableStateOf<Long?>(null)
    private var sleepJob: Job? = null
    private var coverVerifyJob: Job? = null
    /** 单曲播放/播放全部的在途任务:连点时取消旧的,慢的不能后完成抢播串台 */
    private var playJob: Job? = null

    /**
     * 待记历史的曲目:切歌/恢复队列只登记候选,真正进入播放状态才落历史。
     * 冷启动恢复队列的 seekTo 会触发 SEEK 转场,旧逻辑无条件记历史,
     * 导致没点播放就多一条记录;现在恢复后不播放不记,点播放才记。
     * 每次转场换代(generation),旧候选的延迟任务作废,中间转场
     * (如播放全部先落到第 1 首再 seek 到目标首)不会误记。
     */
    private var pendingHistoryItem: MediaItem? = null
    private var pendingHistoryGeneration = 0
    private var pendingHistoryJob: Job? = null
    /** 上一次转场的 mediaId:PLAYLIST_CHANGED 同曲目(封面替换/音质重建)不算新播放 */
    private var lastTransitionMediaId: String? = null
    /**
     * 音质切换重建时间线的内部 seek 抑制:同曲目继续播放不重复记历史。
     * 带有效期,避免 seek 未产生转场时残留标记误伤之后真正的切歌。
     */
    private var suppressHistorySeekId: String? = null
    private var suppressHistorySeekUntil = 0L

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun connect(context: Context) {
        if (connecting || connected.value) return
        connecting = true
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            try {
                controller = future.get()
                connected.value = true
                attachListener()
                restoreIfNeeded()
                controller?.setPlaybackSpeed(AppStore.settings.value.speed)
                applyRepeatMode()
            } catch (_: Exception) {
                connecting = false
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun disconnect() {
        controller?.release()
        controller = null
        connected.value = false
        connecting = false
    }

    private fun attachListener() {
        controller?.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val idx = controller?.currentMediaItemIndex ?: -1
                AppStore.queue.value = AppStore.queue.value.copy(index = idx)
                AppStore.saveQueue()
                // 字幕身份与实际播放曲目对齐:队列条目与时间线 mediaId
                // 对不上(切分P中间转场、队列/时间线短暂不一致)或已切到
                // 下一首时立即清空旧字幕并取消旧请求,不等 UI 打开才发现
                val qNow = AppStore.queue.value
                val trackNow = qNow.tracks.getOrNull(idx)
                LyricsStore.invalidateUnless(
                    if (trackNow != null && mediaItem != null &&
                        trackNow.key == mediaItem.mediaId
                    ) trackNow else null
                )
                // 听歌记录:转场只登记待记候选,真正播放起来才落历史(见
                // armPendingHistory)。恢复队列的 seek、暂停时选中曲目、
                // 播放失败跳曲都不会误记;暂停后继续播放无新候选,不重复记。
                val previousId = lastTransitionMediaId
                lastTransitionMediaId = mediaItem?.mediaId
                when {
                    mediaItem == null -> clearPendingHistory()
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                        mediaItem.mediaId == suppressHistorySeekId &&
                        System.currentTimeMillis() <= suppressHistorySeekUntil -> {
                        // 音质切换内部 seek:同曲目继续,不登记新候选;
                        // 恢复后未播放的候选保留,之后点播放照常记
                        suppressHistorySeekId = null
                        if (pendingHistoryItem?.mediaId != mediaItem.mediaId) clearPendingHistory()
                    }
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ->
                        armPendingHistory(mediaItem)
                    // 播放全部落到第 1 首、删当前曲目后继任、冷启动恢复:
                    // 换了曲目才登记候选;同曲目(封面替换/音质重建)保留原候选
                    mediaItem.mediaId != previousId -> armPendingHistory(mediaItem)
                    pendingHistoryItem?.mediaId != mediaItem.mediaId -> clearPendingHistory()
                }
                if (mediaItem != null) {
                    verifyCurrentCover(mediaItem)
                    prefetchNext(idx)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                this@PlayerBus.isPlaying.value = isPlaying
                // 真正播放起来才记历史:恢复后点播放、切歌缓冲完成、
                // 自动下一首实际出声都走这里
                if (isPlaying && pendingHistoryItem != null) {
                    schedulePendingHistory(pendingHistoryGeneration, playedConfirmed = true)
                }
            }
        })
    }

    private var prefetchJob: Job? = null
    /** 预取单飞:阻塞式取链取消不掉,快速切歌只保留最新一个待预取下标 */
    private var prefetchPendingIndex: Int? = null
    private val prefetchLock = Any()

    /**
     * 预取下一首在线曲目的播放地址(只缓存地址,不缓存音频):
     * 当前曲播放期间后台解析,自动切歌时命中缓存不用再等取链。
     */
    private fun prefetchNext(currentIndex: Int) {
        synchronized(prefetchLock) {
            if (prefetchJob?.isActive == true) {
                // 旧预取还在阻塞取链(取消不掉),不堆积新任务,
                // 只记最新下标,旧的跑完再预取最新的
                prefetchPendingIndex = currentIndex
                return
            }
        }
        val q = AppStore.queue.value
        if (q.tracks.size < 2) return
        val next: Track = q.tracks.getOrNull(currentIndex + 1)
            ?: (if (q.mode == "loop") q.tracks.firstOrNull() else null)
            ?: return
        if (!next.isJiehui) return
        val songId: Long = next.songId ?: return
        val quality = AppStore.settings.value.quality
        val job = scope.launch(Dispatchers.IO) {
            runCatching { JiehuiApi.resolveStreamUrl(songId, quality, durationSec = next.duration) }
            val pending = synchronized(prefetchLock) {
                val p = prefetchPendingIndex
                prefetchPendingIndex = null
                p
            }
            if (pending != null && pending != currentIndex) prefetchNext(pending)
        }
        synchronized(prefetchLock) { prefetchJob = job }
    }

    /**
     * 播放到在线曲目时核对封面是否正确(detail 为准),错图/兜底图回写队列与歌单。
     * 切歌取消上一首的校验;晚返回时按曲目 key 重新定位,绝不写到下一首。
     */
    private fun verifyCurrentCover(item: MediaItem) {
        coverVerifyJob?.cancel()
        val track = AppStore.queue.value.tracks.firstOrNull { it.key == item.mediaId } ?: return
        if (!track.isJiehui || track.songId == null) return
        coverVerifyJob = scope.launch {
            // 取消(切歌)必须往外抛,不能吞掉后拿旧曲结果继续回写
            val checked = try {
                JiehuiApi.ensureCover(track)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            val newCover = httpsImageUrl(checked.cover) ?: return@launch
            if (newCover != track.cover) {
                // 回写队列:按 key 定位(位置可能已变),只改这一首
                val q = AppStore.queue.value
                if (q.tracks.any { it.key == track.key && it.cover != newCover }) {
                    syncStore(
                        q.tracks.map { if (it.key == track.key) it.copy(cover = newCover) else it },
                        q.index,
                    )
                }
                // 回写歌单里同曲目的封面,下次打开就是对的
                var galbumsChanged = false
                for (g in AppStore.galbums.value) {
                    for (i in g.tracks.indices) {
                        val t = g.tracks[i]
                        if (t.key == track.key && t.cover != newCover) {
                            g.tracks[i] = t.copy(cover = newCover)
                            galbumsChanged = true
                        }
                    }
                }
                if (galbumsChanged) {
                    AppStore.galbums.value = AppStore.galbums.value.toList()
                    AppStore.saveGalbums()
                }
            }
            // 通知栏/锁屏封面来自 MediaSession 的当前 MediaItem,只回写队列
            // 不会刷新它。即便队列封面本就正确、只是时间线里是旧图,也要补上。
            // 放在回写之后:replace 触发的 transition 回调再校验时已是新封面,不会循环。
            refreshCurrentArtwork(track.key, newCover)
        }
    }

    /** 登记待记历史候选;已在播放(无缝切歌/单曲循环)则安排落历史 */
    private fun armPendingHistory(item: MediaItem) {
        pendingHistoryItem = item
        pendingHistoryGeneration++
        pendingHistoryJob?.cancel()
        pendingHistoryJob = null
        if (controller?.isPlaying == true) {
            schedulePendingHistory(pendingHistoryGeneration, playedConfirmed = false)
        }
    }

    private fun clearPendingHistory() {
        pendingHistoryItem = null
        pendingHistoryGeneration++
        pendingHistoryJob?.cancel()
        pendingHistoryJob = null
    }

    /**
     * 延迟一小段时间再落历史:播放全部/切分P等操作会连续产生中间转场,
     * 候选被下一转场换代后旧任务自动作废,只记最终真正播放的那首。
     * 到期时仍在缓冲/已失败跳走则不记,候选保留等下一次真正播放。
     */
    private fun schedulePendingHistory(generation: Int, playedConfirmed: Boolean) {
        pendingHistoryJob?.cancel()
        pendingHistoryJob = scope.launch {
            delay(500)
            if (generation != pendingHistoryGeneration) return@launch
            val item = pendingHistoryItem ?: return@launch
            val c = controller ?: return@launch
            if (c.currentMediaItem?.mediaId != item.mediaId) return@launch
            val actuallyPlayed = c.isPlaying ||
                (playedConfirmed && c.playbackState == Player.STATE_READY)
            if (!actuallyPlayed) return@launch
            // 先消费候选再落盘:暂停后继续播放、封面替换等不会重复记
            pendingHistoryItem = null
            pendingHistoryGeneration++
            logPlayHistory(item)
        }
    }

    /** 写一条听歌记录:先落盘(用户立即可见),IP 归属地异步查询后回填地点 */
    private fun logPlayHistory(item: MediaItem) {
        scope.launch {
            val track = AppStore.queue.value.tracks.firstOrNull { it.key == item.mediaId }
            val ts = System.currentTimeMillis()
            PlayHistory.log(
                HistoryEntry(
                    playedAt = ts,
                    title = track?.title ?: item.mediaMetadata.title?.toString() ?: "",
                    author = track?.author ?: item.mediaMetadata.artist?.toString() ?: "",
                    source = track?.source ?: "bilibili",
                    songId = track?.songId,
                    bvid = track?.bvid,
                    aid = track?.aid,
                    p = track?.p ?: 1,
                    cid = track?.cid,
                    cover = track?.cover,
                )
            )
            val loc = IPLocation.fetch()
            if (loc != null) {
                PlayHistory.updateLocation(
                    ts,
                    loc.province,
                    loc.city,
                )
            }
        }
    }

    /* ---------- MediaItem 构造 ---------- */

    /**
     * 把核对后的封面同步到当前 MediaItem,通知栏/锁屏随之刷新。
     * 只在仍是当前曲目时替换;新 item 由旧 item buildUpon 而来,URI/mediaId
     * 原样保留、仅 artworkUri 变化,replaceMediaItem 对同 URI 只改元数据
     * 的替换是无缝的。不调用 seekTo/prepare/play/pause,播放位置与
     * 播放/暂停状态都不受影响。
     */
    private fun refreshCurrentArtwork(mediaId: String, cover: String) {
        val c = controller ?: return
        val current = c.currentMediaItem ?: return
        if (current.mediaId != mediaId) return
        val index = c.currentMediaItemIndex
        if (index < 0 || index >= c.mediaItemCount) return
        val artworkUri = httpsImageUrl(cover)?.let { Uri.parse(it) } ?: return
        if (current.mediaMetadata.artworkUri == artworkUri) return
        val updated = current.buildUpon()
            .setMediaMetadata(
                current.mediaMetadata.buildUpon()
                    .setArtworkUri(artworkUri)
                    .build()
            )
            .build()
        c.replaceMediaItem(index, updated)
    }

    fun mediaItemFor(track: Track): MediaItem {
        val q = AppStore.settings.value.quality
        // 占位 URI 带来源:PlaybackService 按 source 分流解析(B站 playurl / 在线音乐本地取链)
        val uri = Uri.parse("shiyin://track").buildUpon()
            .appendQueryParameter("source", track.source)
            .appendQueryParameter("songId", (track.songId ?: 0L).toString())
            .appendQueryParameter("bvid", track.bvid?.trim() ?: "")
            .appendQueryParameter("aid", (track.aid ?: 0L).toString())
            .appendQueryParameter("p", track.p.coerceAtLeast(1).toString())
            .appendQueryParameter("cid", (track.cid ?: 0L).toString())
            .appendQueryParameter("q", q)
            .appendQueryParameter("dur", track.duration.toString())
            .build()
        val meta = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.author)
            .setArtworkUri(httpsImageUrl(track.cover)?.let { Uri.parse(it) })
            .build()
        return MediaItem.Builder()
            .setMediaId(track.key)
            .setUri(uri)
            .setMediaMetadata(meta)
            .build()
    }

    private fun syncStore(tracks: List<Track>, index: Int = AppStore.queue.value.index) {
        AppStore.queue.value = AppStore.queue.value.copy(tracks = tracks, index = index)
        AppStore.saveQueue()
    }

    private fun applyRepeatMode() {
        val c = controller ?: return
        c.repeatMode = if (AppStore.queue.value.mode == "one") Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_ALL
    }

    /** 冷启动恢复队列(不自动播放)。MediaController 用 setMediaItems + seekTo 定位 */
    private fun restoreIfNeeded() {
        val c = controller ?: return
        val q = AppStore.queue.value
        if (c.currentTimeline.windowCount > 0 || q.tracks.isEmpty()) return
        val idx = q.index.coerceIn(0, q.tracks.size - 1)
        c.setMediaItems(q.tracks.map { mediaItemFor(it) })
        c.seekTo(idx, 0)
        c.prepare()
        applyRepeatMode()
    }

    /** 播放前补元信息,按曲目来源分流(混合队列/歌单共用) */
    suspend fun ensureMeta(track: Track, verify: Boolean = true): Track =
        if (track.isJiehui) JiehuiApi.ensureCover(track, verify) else BiliApi.ensureMeta(track)

    /** 批量入队只补缺失封面不逐首校验,播放到该曲时由 verifyCurrentCover 核对 */
    private suspend fun ensureAll(tracks: List<Track>): List<Track> = coroutineScope {
        val sem = Semaphore(3)
        tracks.map { t -> async { sem.withPermit { ensureMeta(t, verify = false) } } }.awaitAll()
    }

    private fun insertList(list: List<Track>, at: Int, items: List<Track>): List<Track> {
        val l = list.toMutableList()
        l.addAll(at.coerceIn(0, l.size), items)
        return l
    }

    /* ---------- 队列操作 ---------- */

    /** 单曲播放:已在队列 → 跳转;否则插到当前曲目后播放 */
    fun playTrack(track: Track) {
        val c = controller ?: run {
            addToQueueOnly(listOf(track))
            return
        }
        playJob?.cancel()
        playJob = scope.launch {
            val t = ensureMeta(track)
            val q = AppStore.queue.value
            val existing = q.tracks.indexOfFirst { it.key == t.key }
            if (existing >= 0) {
                // 队列旧条目与刚补全的元信息合并回写:cid/pages/bvid/aid 必须
                // 同步(旧逻辑只在封面变化时整条替换,封面没变时旧错 cid 一直
                // 留在队列里,字幕按错 cid 请求就会串台),标题等展示字段保留旧的
                val old = q.tracks[existing]
                val merged = old.copy(
                    bvid = t.bvid ?: old.bvid,
                    aid = t.aid ?: old.aid,
                    cid = t.cid ?: old.cid,
                    pages = t.pages ?: old.pages,
                    pagesCount = t.pagesCount,
                    cover = t.cover?.takeIf { it.isNotBlank() } ?: old.cover,
                )
                if (merged != old) {
                    syncStore(q.tracks.mapIndexed { i, o -> if (i == existing) merged else o }, q.index)
                    // 时间线里旧 MediaItem 的占位 URI 还带旧 cid,同步替换,
                    // 否则播放的音频与字幕请求的 cid 不是同一个分P
                    if (existing < c.mediaItemCount &&
                        (merged.cid != old.cid || merged.bvid != old.bvid)
                    ) {
                        c.replaceMediaItem(existing, mediaItemFor(merged))
                    }
                }
                c.seekTo(existing, 0)
                c.prepare()
                c.play()
                return@launch
            }
            val insertAt = if (q.index >= 0 && q.index < q.tracks.size) q.index + 1 else q.tracks.size
            c.addMediaItems(insertAt, listOf(mediaItemFor(t)))
            syncStore(insertList(q.tracks, insertAt, listOf(t)), insertAt)
            c.seekTo(insertAt, 0)
            c.prepare()
            c.play()
        }
    }

    private fun addToQueueOnly(tracks: List<Track>) {
        val q = AppStore.queue.value
        syncStore(q.tracks + tracks, q.index)
    }

    /** 批量追加到队列尾部(粘贴解析的单曲);队列空闲则自动开播 */
    fun addTracks(tracks: List<Track>) {
        val c = controller ?: run {
            addToQueueOnly(tracks)
            return
        }
        scope.launch {
            val ready = ensureAll(tracks)
            if (ready.isEmpty()) return@launch
            val startAt = AppStore.queue.value.tracks.size
            val wasIdle = startAt == 0 || AppStore.queue.value.index < 0
            c.addMediaItems(ready.map { mediaItemFor(it) })
            syncStore(AppStore.queue.value.tracks + ready, AppStore.queue.value.index)
            if (wasIdle) {
                c.seekTo(startAt, 0)
                c.prepare()
                c.play()
            }
        }
    }

    /** 播放全部:整体替换队列 */
    fun playAll(tracks: List<Track>, startIndex: Int = 0) {
        val c = controller ?: run {
            syncStore(tracks, startIndex)
            return
        }
        playJob?.cancel()
        playJob = scope.launch {
            val ready = ensureAll(tracks)
            if (ready.isEmpty()) return@launch
            val idx = startIndex.coerceIn(0, ready.size - 1)
            c.setMediaItems(ready.map { mediaItemFor(it) })
            c.seekTo(idx, 0)
            syncStore(ready, idx)
            c.prepare()
            c.play()
            applyRepeatMode()
        }
    }

    /** 队列点击跳转 */
    fun playAt(index: Int) {
        val c = controller ?: return
        c.seekTo(index, 0)
        c.prepare()
        c.play()
    }

    fun removeAt(index: Int) {
        val c = controller ?: return
        val q = AppStore.queue.value
        if (index < 0 || index >= q.tracks.size) return
        c.removeMediaItem(index)
        val newTracks = q.tracks.toMutableList().also { it.removeAt(index) }
        val newIdx = when {
            index < q.index -> q.index - 1
            index == q.index -> if (newTracks.isEmpty()) -1 else index.coerceAtMost(newTracks.size - 1)
            else -> q.index
        }
        syncStore(newTracks, newIdx)
    }

    fun clearQueue() {
        controller?.let {
            it.stop()
            it.clearMediaItems()
        }
        syncStore(emptyList(), -1)
    }

    /** 队列条目切换分P(整视频条目) */
    fun switchP(index: Int, pg: PageRef) {
        val c = controller ?: return
        val q = AppStore.queue.value
        val old = q.tracks.getOrNull(index) ?: return
        val newTrack = old.copy(
            p = pg.p,
            cid = pg.cid,
            title = "P${pg.p} ${pg.part}",
            duration = pg.duration,
            pagesCount = 1,
            pages = null,
        )
        // 先同步队列再动时间线:transition 回调读队列定位曲目,顺序反了
        // 会按旧分P记历史/核对封面,字幕 key 也晚一拍才变
        val newTracks = q.tracks.toMutableList().also { it[index] = newTrack }
        syncStore(newTracks, q.index)
        c.removeMediaItem(index)
        c.addMediaItems(index, listOf(mediaItemFor(newTrack)))
        if (index == q.index) {
            c.seekTo(index, 0)
            c.prepare()
            c.play()
        }
    }

    fun toggleMode() {
        val mode = if (AppStore.queue.value.mode == "one") "loop" else "one"
        AppStore.queue.value = AppStore.queue.value.copy(mode = mode)
        AppStore.saveQueue()
        applyRepeatMode()
    }

    /* ---------- 播放控制 ---------- */

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else {
            c.prepare()
            c.play()
        }
    }

    fun next() {
        val c = controller ?: return
        if (c.hasNextMediaItem()) {
            c.seekToNextMediaItem()
            c.prepare()
            c.play()
        }
    }

    fun prev() {
        val c = controller ?: return
        if (c.hasPreviousMediaItem()) {
            c.seekToPreviousMediaItem()
        } else {
            c.seekTo(0, 0)
        }
        c.prepare()
        c.play()
    }

    fun seekTo(pos: Long) {
        controller?.seekTo(pos)
    }

    /* ---------- 播放设置 ---------- */

    fun setSpeed(x: Float) {
        AppStore.settings.value = AppStore.settings.value.copy(speed = x)
        AppStore.saveSettings()
        controller?.setPlaybackSpeed(x)
    }

    /** 音质切换:重建当前曲目占位 URI(新 q),保留进度 */
    fun setQuality(q: String) {
        val c = controller ?: run {
            AppStore.settings.value = AppStore.settings.value.copy(quality = q)
            AppStore.saveSettings()
            return
        }
        val wasPlaying = c.isPlaying
        val pos = c.currentPosition
        val idx = c.currentMediaItemIndex
        AppStore.settings.value = AppStore.settings.value.copy(quality = q)
        AppStore.saveSettings()
        val tracks = AppStore.queue.value.tracks
        if (tracks.isEmpty()) return
        // 重建时间线 + seek 回原进度是内部动作,同曲目继续播放不重复记历史
        suppressHistorySeekId = tracks.getOrNull(idx.coerceAtLeast(0))?.key
        suppressHistorySeekUntil = System.currentTimeMillis() + 2_000
        c.setMediaItems(tracks.map { mediaItemFor(it) })
        c.seekTo(idx.coerceAtLeast(0), pos)
        c.prepare()
        if (wasPlaying) c.play()
    }

    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        sleepJob = null
        if (minutes == null) {
            sleepUntil.value = null
            return
        }
        sleepUntil.value = System.currentTimeMillis() + minutes * 60_000L
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            controller?.pause()
            sleepUntil.value = null
        }
    }

    /* ---------- 弹层辅助 ---------- */

    fun openAddTo(track: Track) {
        addToTrack.value = track
    }

    fun closeAddTo() {
        addToTrack.value = null
    }

    fun dispose() {
        scope.cancel()
    }
}
