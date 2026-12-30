package com.shiyin.player.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.shiyin.player.MainActivity
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.jiehui.JiehuiApi
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap

/**
 * 播放前台服务 —— Media3 MediaSession 托管:
 * 通知栏/锁屏控制、音频焦点、耳机拔出暂停均为框架内置。
 *
 * 音源不走本地代理:MediaItem 用占位 URI shiyin://track?bvid=&cid=&q=,
 * ResolvingDataSource 在打开时才调 playurl 解析直链,并给 CDN 附加 Referer。
 * 403 时标记缓存失效重试;连续失败自动跳曲,≥3 次暂停(网页版同款语义)。
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer

    /** 403 后需要强制重新解析的 key(source|id|cid|q) */
    private val staleKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var resolveRetries = 0
    private var failStreak = 0
    private var lastErrorMediaId: String? = null
    private var lastErrorPositionMs = 0L
    /** 本服务自己发起的重试/跳歌 seek 时间窗,避免被误判为手动切歌清计数 */
    private var internalSeekUntil = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var readyCheckMediaId: String? = null

    private fun staleKeyOf(uri: Uri): String? {
        val source = uri.getQueryParameter("source") ?: "bilibili"
        val bvid = uri.getQueryParameter("bvid") ?: return null
        val cid = uri.getQueryParameter("cid") ?: return null
        val q = uri.getQueryParameter("q") ?: return null
        val songId = uri.getQueryParameter("songId") ?: "0"
        val aid = uri.getQueryParameter("aid") ?: "0"
        val p = uri.getQueryParameter("p") ?: "1"
        return "$source|$bvid|$songId|$aid|$p|$cid|$q"
    }

    private val resolver = object : ResolvingDataSource.Resolver {
        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
            val uri = dataSpec.uri
            if (uri.scheme != "shiyin") return dataSpec
            val q = uri.getQueryParameter("q") ?: "high"
            val stale = staleKeyOf(uri)?.let { staleKeys.remove(it) } ?: false
            if (uri.getQueryParameter("source") == "jiehui") {
                // 在线音乐:本地取链,已解析地址缓存(songId+音质,2 小时),
                // 循环播放不重复请求;stale(播放失败重试)时失效缓存重新解析
                val songId = uri.getQueryParameter("songId")?.toLongOrNull() ?: 0L
                val dur = uri.getQueryParameter("dur")?.toIntOrNull() ?: 0
                val resolved = JiehuiApi.resolveStreamUrl(songId, q, force = stale, durationSec = dur)
                if (resolved.isBlank()) throw java.io.IOException("这首歌暂时无法播放")
                return dataSpec.buildUpon()
                    .setUri(Uri.parse(resolved))
                    .setHttpRequestHeaders(JiehuiApi.playbackHeaders(resolved))
                    .build()
            }
            val rawBvid = uri.getQueryParameter("bvid")?.trim() ?: ""
            val rawCid = uri.getQueryParameter("cid")?.toLongOrNull() ?: 0L
            val aid = uri.getQueryParameter("aid")?.toLongOrNull()?.takeIf { it > 0 }
            val p = uri.getQueryParameter("p")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            // 音频与字幕同走 validatedPart 校验/纠正 cid:存量队列 cid
            // 缺失或错位时,此前音频按占位 URI 的旧 cid 解析、字幕按
            // ensureMeta 纠正后的 cid 请求,两边不是同一分P就会串台。
            // 校验失败(网络)时音频回退旧 cid 保播放连续,字幕侧严格无字幕
            val (bvid, _, src) = runBlocking {
                val v = BiliApi.validatedPart(rawBvid, aid, p, rawCid)
                val eb = v?.bvid ?: rawBvid
                val ec = v?.cid ?: rawCid
                Triple(eb, ec, BiliApi.resolveAudio(eb, ec, q, force = stale))
            }
            return dataSpec.buildUpon()
                .setUri(Uri.parse(src.url))
                .setHttpRequestHeaders(
                    mapOf(
                        "Referer" to "https://www.bilibili.com/video/$bvid",
                        "User-Agent" to BiliApi.UA,
                        "Accept" to "*/*",
                    )
                )
                .build()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val httpFactory = OkHttpDataSource.Factory(BiliApi.http)
        val dataSourceFactory = DataSource.Factory {
            ResolvingDataSource(httpFactory.createDataSource(), resolver)
        }
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(errorListener)
        // 通知栏/锁屏点击回到播放页:不设 sessionActivity 时系统通知只有
        // 播放控制按钮可点,点通知本体无反应
        val openPlayerIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(PlayerBus.EXTRA_OPEN_PLAYER, true)
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 0, openPlayerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build()
    }

    private val errorListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                // 正常播完整单:之前的失败不算连续失败
                failStreak = 0
                return
            }
            if (playbackState != Player.STATE_READY) return
            // 试听片段兜底:歌曲本身超过 90 秒,实际音频却只有
            // 45 秒以内,说明拿到的是约 30 秒试听,不能当正常播完。
            // 失效缓存换源重试一次,仍是试听就跳下一首并提示
            val curUri = player.currentMediaItem?.localConfiguration?.uri
            val expectSec = curUri?.getQueryParameter("dur")?.toIntOrNull() ?: 0
            if (curUri?.getQueryParameter("source") == "jiehui" && expectSec > 90 &&
                player.duration in 1..45_000L
            ) {
                if (resolveRetries < 1) {
                    resolveRetries++
                    staleKeyOf(curUri)?.let { staleKeys.add(it) }
                    internalSeekUntil = System.currentTimeMillis() + 2000
                    player.seekTo(player.currentMediaItemIndex, 0)
                    player.prepare()
                    player.play()
                } else {
                    resolveRetries = 0
                    failStreak++
                    if (failStreak >= 3 || !player.hasNextMediaItem()) {
                        failStreak = 0
                        player.pause()
                        Toast.makeText(
                            this@PlaybackService, "连续播放失败,已暂停", Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        Toast.makeText(
                            this@PlaybackService, "播放失败(试听片段),跳到下一首", Toast.LENGTH_LONG,
                        ).show()
                        internalSeekUntil = System.currentTimeMillis() + 2000
                        player.seekToNextMediaItem()
                        player.prepare()
                        player.play()
                    }
                }
                return
            }
            val mediaId = player.currentMediaItem?.mediaId ?: return
            if (readyCheckMediaId == mediaId) return
            readyCheckMediaId = mediaId
            val startPos = player.currentPosition
            // READY 只说明能播,播过约 3 秒才算成功播放并清连败计数;
            // 刚 READY 就出错的坏歌不会把计数误清
            mainHandler.postDelayed({
                if (player.currentMediaItem?.mediaId == mediaId && player.isPlaying &&
                    player.currentPosition - startPos >= 3000
                ) {
                    failStreak = 0
                }
                if (readyCheckMediaId == mediaId) readyCheckMediaId = null
            }, 3500)
        }

        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            // 手动切歌视为新一轮:清失败计数。自动跳歌(AUTO)绝不能清,
            // 否则 failStreak 永远累不到 3,坏歌会静默连跳不停
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                System.currentTimeMillis() > internalSeekUntil) {
                failStreak = 0
                resolveRetries = 0
                lastErrorMediaId = null
            } else if (mediaItem?.mediaId != lastErrorMediaId) {
                resolveRetries = 0
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val uri = player.currentMediaItem?.localConfiguration?.uri
            val mediaId = player.currentMediaItem?.mediaId
            val pos = player.currentPosition
            // 已正常播了较长一段才出错(中途断网/直链过期):按新故障算,
            // 恢复重试次数与连败计数,不因之前的失败直接跳歌
            if (mediaId != lastErrorMediaId || pos - lastErrorPositionMs > 20_000) {
                resolveRetries = 0
                if (pos > 20_000) failStreak = 0
            }
            lastErrorMediaId = mediaId
            lastErrorPositionMs = pos
            // 取链全失败时 resolver 抛 IOException,ExoPlayer 归为
            // IO_UNSPECIFIED;中途读失败/位置越界(截断/不支持 Range)/
            // 解析到错误内容也先 force 重新取链重试,重试完才跳歌
            val canRetry = uri?.scheme == "shiyin" && error.errorCode in intArrayOf(
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                PlaybackException.ERROR_CODE_TIMEOUT,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            )
            // 在线音乐取链本身已含两轮探测,播放器只再重试 1 次,
            // 避免坏歌等待叠乘(目标 15 秒内跳过);B站保持 2 次
            val maxRetries = if (uri?.getQueryParameter("source") == "jiehui") 1 else 2
            if (canRetry && resolveRetries < maxRetries) {
                // 直链过期/403/瞬时网络错误:失效缓存、保留进度重新取链
                resolveRetries++
                staleKeyOf(uri)?.let { staleKeys.add(it) }
                val idx = player.currentMediaItemIndex
                internalSeekUntil = System.currentTimeMillis() + 2000
                player.seekTo(idx, pos)
                player.prepare()
                player.play()
                return
            }
            failStreak++
            resolveRetries = 0
            val title = player.currentMediaItem?.mediaMetadata?.title
            if (failStreak >= 3) {
                failStreak = 0
                player.pause()
                Toast.makeText(this@PlaybackService, "连续播放失败,已暂停", Toast.LENGTH_SHORT).show()
            } else if (player.hasNextMediaItem()) {
                val stage = if (uri?.getQueryParameter("source") == "jiehui" &&
                    JiehuiApi.lastFailure.isNotBlank()
                ) JiehuiApi.lastFailure else "直链播放失败"
                Toast.makeText(
                    this@PlaybackService,
                    "播放失败($stage,错误码${error.errorCode}),跳到下一首",
                    Toast.LENGTH_LONG,
                ).show()
                internalSeekUntil = System.currentTimeMillis() + 2000
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            } else {
                player.pause()
                Toast.makeText(
                    this@PlaybackService,
                    "播放失败(错误码${error.errorCode})",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }
}
