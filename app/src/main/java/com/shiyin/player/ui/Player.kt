@file:OptIn(ExperimentalMaterial3Api::class)

package com.shiyin.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.blur
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.border
import androidx.navigation.NavHostController
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.shiyin.player.R
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.LyricLine
import com.shiyin.player.data.Track
import com.shiyin.player.jiehui.JiehuiApi
import com.shiyin.player.player.PlayerBus
import com.shiyin.player.util.Downloader
import android.widget.Toast
import androidx.compose.material3.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/* ================= 迷你播放条 ================= */

@Composable
fun MiniBar(onOpenPlayer: () -> Unit) {
    val q = AppStore.queue.value
    val track = q.tracks.getOrNull(q.index) ?: return
    val playing = PlayerBus.isPlaying.value

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(),
                onClick = onOpenPlayer,
            )
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(track.cover, 36.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                track.title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                track.author,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = { PlayerBus.togglePlay() }) {
            Icon(
                painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                contentDescription = if (playing) "暂停" else "播放",
            )
        }
        IconButton(onClick = { PlayerBus.next() }) {
            Icon(painterResource(R.drawable.ic_next), contentDescription = "下一首")
        }
    }
}

/* ================= 全屏播放页 ================= */

@Composable
fun FullPlayer(nav: NavHostController) {
    val q = AppStore.queue.value
    val track = q.tracks.getOrNull(q.index)
    val playing = PlayerBus.isPlaying.value
    val dark = isDarkTheme()
    val speedLabel = AppStore.settings.value.speed.let { s ->
        if (s % 1f == 0f) "${s.toInt()}x" else "${s}x"
    }

    var position by remember { mutableStateOf(0L) }
    var duration by remember { mutableStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }
    var dragAccum by remember { mutableFloatStateOf(0f) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var coverViewer by remember { mutableStateOf(false) }
    // 下载:先探大小弹窗确认,再下载到 Download 目录并显示进度
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloadInfo by remember { mutableStateOf<Downloader.DownloadInfo?>(null) }
    var downloadPreparing by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<Pair<Long, Long?>?>(null) }
    // 歌词:B站走 CC 字幕,解灰走 /lyric;开关持久化在设置里
    var showLyrics by remember { mutableStateOf(AppStore.settings.value.showLyrics) }
    // 歌词状态带曲目 key:切歌瞬间旧歌词立即失效(不残留上一首),
    // 旧请求晚返回也只会写到旧 key 上,不会串台到新歌
    var lyricsState by remember { mutableStateOf<Pair<String?, List<LyricLine>>>(null to emptyList()) }
    var lyricsLoadingKey by remember { mutableStateOf<String?>(null) }
    val lyrics = if (lyricsState.first == track?.key) lyricsState.second else emptyList()
    val lyricsLoading = lyricsLoadingKey != null && lyricsLoadingKey == track?.key

    LaunchedEffect(track?.key, showLyrics) {
        val t = track
        val key = t?.key
        lyricsState = key to emptyList()
        if (showLyrics && t != null) {
            lyricsLoadingKey = key
            try {
                val lines =
                    if (t.isJiehui) t.songId?.let { JiehuiApi.getLyrics(it) } ?: emptyList()
                    else BiliApi.getSubtitles(t)
                if (isActive) lyricsState = key to lines
            } catch (e: CancellationException) {
                throw e // 取消不能被吞,否则旧请求结果会覆盖新歌歌词
            } catch (_: Exception) {
                if (isActive) lyricsState = key to emptyList()
            } finally {
                if (isActive && lyricsLoadingKey == key) lyricsLoadingKey = null
            }
        } else {
            lyricsLoadingKey = null
        }
    }

    // 当前歌词行:最后一行 fromMs <= 播放位置
    val currentLyric = if (lyrics.isEmpty()) -1 else {
        var idx = -1
        for (i in lyrics.indices) {
            if (lyrics[i].fromMs <= position) idx = i else break
        }
        idx
    }

    LaunchedEffect(Unit) {
        while (true) {
            val c = PlayerBus.controller
            if (c != null && !dragging) {
                position = c.currentPosition
                duration = c.duration.coerceAtLeast(0)
            }
            delay(300)
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onVerticalDrag = { _, dy -> dragAccum += dy },
                    onDragEnd = {
                        if (dragAccum > 80f) nav.popBackStack()
                        dragAccum = 0f
                    },
                )
            },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 顶栏:下滑关闭 + 定时倒计时提示
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { nav.popBackStack() },
                    modifier = Modifier
                        .size(48.dp)
                        .background(
                            Color.White.copy(alpha = if (dark) 0.12f else 0.6f),
                            CircleShape,
                        )
                        .border(
                            1.dp,
                            Color.White.copy(alpha = if (dark) 0.25f else 0.85f),
                            CircleShape,
                        ),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_back),
                        contentDescription = "收起",
                        tint = if (dark) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .graphicsLayer(rotationZ = -90f)
                            .size(20.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                PlayerBus.sleepUntil.value?.let { until ->
                    val remainMin = ((until - System.currentTimeMillis()).coerceAtLeast(0)) / 60000
                    Text("定时 ${remainMin + 1} 分钟", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.weight(1f))
            // 大封面
            Box(
                Modifier
                    .fillMaxWidth(0.82f)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .pointerInput(coverViewer) {
                        // 单击:打开原图查看(保存功能在原图查看界面)
                        detectTapGestures(
                            onTap = { coverViewer = true },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = track?.cover,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                track?.title ?: "未在播放",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                track?.author ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showLyrics) {
                Spacer(Modifier.height(8.dp))
                // 一行当前歌词预览,点开进全屏歌词页(Apple Music/Spotify 式)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { nav.navigate("lyrics") }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            lyricsLoading -> "歌词加载中…"
                            lyrics.isEmpty() -> "无字幕"
                            currentLyric >= 0 -> lyrics[currentLyric].text
                            else -> lyrics.first().text
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            // 进度
            val sliderValue = if (dragging) dragPos else {
                if (duration > 0) position.toFloat() / duration * 100f else 0f
            }
            Slider(
                value = sliderValue.coerceIn(0f, 100f),
                onValueChange = {
                    dragging = true
                    dragPos = it
                },
                onValueChangeFinished = {
                    dragging = false
                    PlayerBus.seekTo((dragPos / 100f * duration).toLong())
                },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth()) {
                Text(
                    BiliApi.formatDuration((position / 1000).toInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    BiliApi.formatDuration((duration / 1000).toInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 主控制
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { PlayerBus.prev() }) {
                    Icon(
                        painterResource(R.drawable.ic_prev),
                        contentDescription = "上一首",
                        modifier = Modifier.size(34.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .size(56.dp)
                        .background(Pink.copy(alpha = 0.92f), CircleShape)
                        .border(2.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                        .clickable { PlayerBus.togglePlay() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = if (playing) "暂停" else "播放",
                        tint = androidx.compose.ui.graphics.Color.White,
                        modifier = Modifier.size(28.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { PlayerBus.next() }) {
                    Icon(
                        painterResource(R.drawable.ic_next),
                        contentDescription = "下一首",
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
            // 副控制胶囊(高光渐变模拟玻璃质感)
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.verticalGradient(
                            if (dark) listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.05f))
                            else listOf(Color.White.copy(alpha = 0.85f), Color.White.copy(alpha = 0.55f))
                        )
                    )
                    .border(
                        1.dp,
                        Color.White.copy(alpha = if (dark) 0.22f else 0.75f),
                        RoundedCornerShape(24.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    TextButton(onClick = { dialog = "speed" }) {
                        Text(speedLabel, color = MaterialTheme.colorScheme.onSurface)
                    }
                    TextButton(onClick = { dialog = "sleep" }) { Text("定时", color = MaterialTheme.colorScheme.onSurface) }
                    TextButton(onClick = { dialog = "quality" }) {
                        Text(
                            when (AppStore.settings.value.quality) {
                                "low" -> "流畅"
                                "standard" -> "标准"
                                "lossless" -> "无损"
                                else -> "高音质"
                            },
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    TextButton(
                        enabled = track != null && !downloadPreparing && downloadProgress == null,
                        onClick = {
                            val t = track ?: return@TextButton
                            downloadPreparing = true
                            scope.launch {
                                try {
                                    downloadInfo = Downloader.prepare(t, AppStore.settings.value.quality)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Toast.makeText(ctx, e.message ?: "获取下载信息失败", Toast.LENGTH_LONG).show()
                                } finally {
                                    downloadPreparing = false
                                }
                            }
                        },
                    ) {
                        Text(
                            when {
                                downloadPreparing -> "获取中…"
                                downloadProgress != null -> {
                                    val (done, total) = downloadProgress!!
                                    if (total != null && total > 0) "下载中 ${(done * 100 / total)}%"
                                    else "下载中…"
                                }
                                else -> "下载"
                            },
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    TextButton(onClick = {
                        showLyrics = true
                        AppStore.settings.value = AppStore.settings.value.copy(showLyrics = true)
                        AppStore.saveSettings()
                        nav.navigate("lyrics")
                    }) {
                        Text(
                            "歌词",
                            color = if (showLyrics) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    TextButton(onClick = { PlayerBus.showQueue.value = true }) {
                        Text("列表", color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }

    // 下载确认:歌名/音质/文件大小,确认后才下载
    downloadInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { downloadInfo = null },
            title = { Text("下载这首歌?") },
            text = {
                Text(
                    "${info.title}\n" +
                        "音质:${Downloader.qualityLabel(AppStore.settings.value.quality)}\n" +
                        "文件大小:${Downloader.formatSize(info.sizeBytes)}\n" +
                        "保存到:Download/${info.fileName}"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    downloadInfo = null
                    downloadProgress = 0L to info.sizeBytes
                    scope.launch {
                        try {
                            val name = Downloader.download(ctx, info) { done, total ->
                                downloadProgress = done to total
                            }
                            Toast.makeText(ctx, "已下载到 Download/$name", Toast.LENGTH_LONG).show()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(ctx, e.message ?: "下载失败", Toast.LENGTH_LONG).show()
                        } finally {
                            downloadProgress = null
                        }
                    }
                }) { Text("下载") }
            },
            dismissButton = {
                TextButton(onClick = { downloadInfo = null }) { Text("取消") }
            },
        )
    }
    // 下载进度弹窗
    downloadProgress?.let { (done, total) ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("下载中") },
            text = {
                Column {
                    Text(
                        if (total != null && total > 0)
                            "${Downloader.formatSize(done)} / ${Downloader.formatSize(total)} (${done * 100 / total}%)"
                        else "已下载 ${Downloader.formatSize(done)}"
                    )
                    Spacer(Modifier.height(12.dp))
                    if (total != null && total > 0) {
                        LinearProgressIndicator(
                            progress = { (done.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {},
        )
    }

    if (coverViewer && track?.cover != null) {
        CoverViewerOverlay(
            url = originalImageUrl(track.cover),
            onDismiss = { coverViewer = false },
        )
    }

    when (dialog) {
        "speed" -> OptionDialog(
            title = "倍速",
            options = listOf("0.75x" to 0.75f, "1x" to 1f, "1.25x" to 1.25f, "1.5x" to 1.5f, "2x" to 2f),
            currentLabel = speedLabel,
            onSelect = { PlayerBus.setSpeed(it) },
            onDismiss = { dialog = null },
        )
        "sleep" -> SleepDialog(onDismiss = { dialog = null })
        "quality" -> OptionDialog(
            title = "音质",
            options = listOf("流畅" to 0f, "标准" to 1f, "高音质" to 2f, "无损" to 3f),
            currentLabel = when (AppStore.settings.value.quality) {
                "low" -> "流畅"
                "standard" -> "标准"
                "lossless" -> "无损"
                else -> "高音质"
            },
            onSelect = { value ->
                val q2 = when (value) {
                    0f -> "low"
                    1f -> "standard"
                    3f -> "lossless"
                    else -> "high"
                }
                PlayerBus.setQuality(q2)
            },
            onDismiss = { dialog = null },
        )
    }
}


/* ================= 全屏歌词页(Apple Music / Spotify 式) ================= */

@Composable
fun FullLyrics(nav: NavHostController) {
    val q = AppStore.queue.value
    val track = q.tracks.getOrNull(q.index)
    val playing = PlayerBus.isPlaying.value
    val dark = isDarkTheme()

    // 状态栏/导航栏与歌词背景融为一体:背景已全幅延伸到系统栏下(见 Ui.kt 路由处理),
    // 图标黑白按「封面平均亮度与主题罩层混合后」的实际背景明暗切换,每首歌不同;
    // 退出歌词页恢复跟随主题的原样式,不影响其他页面
    val activity = LocalContext.current as? androidx.activity.ComponentActivity
    val context = LocalContext.current
    val overlayColor = MaterialTheme.colorScheme.background
    var coverLuminance by remember(track?.cover) { mutableStateOf<Float?>(null) }
    LaunchedEffect(track?.cover) {
        val url = track?.cover?.replaceFirst("http://", "https://") ?: return@LaunchedEffect
        coverLuminance = runCatching {
            val result = SingletonImageLoader.get(context).execute(
                ImageRequest.Builder(context).data(url).size(48).build()
            )
            val bmp = (result as? SuccessResult)?.image?.toBitmap() ?: return@runCatching null
            val small = android.graphics.Bitmap.createScaledBitmap(bmp, 24, 24, true)
            var sum = 0.0
            for (y in 0 until small.height) for (x in 0 until small.width) {
                val p = small.getPixel(x, y)
                sum += (0.299 * android.graphics.Color.red(p) +
                    0.587 * android.graphics.Color.green(p) +
                    0.114 * android.graphics.Color.blue(p)) / 255.0
            }
            (sum / (small.width * small.height)).toFloat()
        }.getOrNull()
    }
    // 顶部罩层 alpha 与下方渐变一致;混合后偏暗用白图标,偏亮用黑图标,无封面时跟随主题
    val topAlpha = if (dark) 0.55f else 0.65f
    val bgDark = coverLuminance?.let {
        topAlpha * overlayColor.luminance() + (1 - topAlpha) * it < 0.45f
    } ?: dark
    DisposableEffect(activity, dark, bgDark) {
        fun style(lightIcons: Boolean) =
            if (lightIcons) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT
            )
        activity?.enableEdgeToEdge(
            statusBarStyle = style(bgDark),
            navigationBarStyle = style(bgDark),
        )
        onDispose {
            // 恢复原样式:图标深浅跟随应用主题(与 Ui.kt 全局设置一致)
            activity?.enableEdgeToEdge(
                statusBarStyle = style(dark),
                navigationBarStyle = style(dark),
            )
        }
    }

    var position by remember { mutableStateOf(0L) }
    var duration by remember { mutableStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }
    // 同播放页:歌词状态带曲目 key,切歌不残留、旧请求不串台
    var lyricsState by remember { mutableStateOf<Pair<String?, List<LyricLine>>>(null to emptyList()) }
    var lyricsLoadingKey by remember { mutableStateOf<String?>(null) }
    val lyrics = if (lyricsState.first == track?.key) lyricsState.second else emptyList()
    val lyricsLoading = lyricsLoadingKey != null && lyricsLoadingKey == track?.key
    val listState = rememberLazyListState()
    // 手动滑动后暂停自动滚动几秒,避免和用户抢滚动(Spotify 式)
    var autoScrollPausedUntil by remember { mutableStateOf(0L) }

    LaunchedEffect(track?.key) {
        val t = track
        val key = t?.key
        lyricsState = key to emptyList()
        autoScrollPausedUntil = 0L
        runCatching { listState.scrollToItem(0) }
        if (t != null) {
            lyricsLoadingKey = key
            try {
                val lines =
                    if (t.isJiehui) t.songId?.let { JiehuiApi.getLyrics(it) } ?: emptyList()
                    else BiliApi.getSubtitles(t)
                if (isActive) lyricsState = key to lines
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isActive) lyricsState = key to emptyList()
            } finally {
                if (isActive && lyricsLoadingKey == key) lyricsLoadingKey = null
            }
        } else {
            lyricsLoadingKey = null
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            val c = PlayerBus.controller
            if (c != null && !dragging) {
                position = c.currentPosition
                duration = c.duration.coerceAtLeast(0)
            }
            delay(300)
        }
    }

    // 用户拖动列表(isScrollInProgress 且非程序滚动)时,暂停自动滚动 4 秒
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) autoScrollPausedUntil = System.currentTimeMillis() + 4000
        }
    }

    val currentLyric = if (lyrics.isEmpty()) -1 else {
        var idx = -1
        for (i in lyrics.indices) {
            if (lyrics[i].fromMs <= position) idx = i else break
        }
        idx
    }
    LaunchedEffect(currentLyric) {
        if (currentLyric >= 0 && System.currentTimeMillis() >= autoScrollPausedUntil) {
            // 当前行滚到列表上部约 1/3 处,上下都有上下文
            runCatching {
listState.animateScrollToItem(maxOf(0, currentLyric - 3))
            }
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 背景:封面放大模糊 + 主题色渐变罩层(沉浸感,不动玻璃设置)
        AsyncImage(
            model = track?.cover,
            contentDescription = null,
            modifier = Modifier.fillMaxSize().blur(60.dp),
            contentScale = ContentScale.Crop,
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background.copy(alpha = if (dark) 0.55f else 0.65f),
                        MaterialTheme.colorScheme.background.copy(alpha = if (dark) 0.88f else 0.92f),
                    )
                )
            )
        )
        Column(
            // 背景全幅延伸到状态栏下,内容避让状态栏/导航栏
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                .padding(horizontal = 24.dp),
        ) {
            // 顶栏:收起 + 小封面/歌名/歌手
            Row(
                Modifier.fillMaxWidth().height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { nav.popBackStack() }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_back),
                        contentDescription = "收起歌词",
                        modifier = Modifier.graphicsLayer(rotationZ = -90f).size(20.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
                Cover(track?.cover, 44.dp, radius = 8)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        track?.title ?: "未在播放",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        track?.author ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // 歌词主体
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    lyricsLoading -> Text(
                        "歌词加载中…",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    lyrics.isEmpty() -> Text(
                        if (track == null) "未在播放" else "无字幕",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 120.dp),
                    ) {
                        itemsIndexed(lyrics) { i, line ->
                            val active = i == currentLyric
                            val dist = if (currentLyric < 0) 3 else kotlin.math.abs(i - currentLyric)
                            Text(
                                line.text,
                                fontSize = if (active) 28.sp else 22.sp,
                                lineHeight = if (active) 38.sp else 32.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface.copy(
                                    alpha = when {
                                        active -> 1f
                                        dist == 1 -> 0.55f
                                        dist == 2 -> 0.38f
                                        else -> 0.25f
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        PlayerBus.seekTo(line.fromMs)
                                        autoScrollPausedUntil = 0L
                                    }
                                    .padding(vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            // 底部控制:进度 + 上一首/播放暂停/下一首
            val sliderValue = if (dragging) dragPos else {
                if (duration > 0) position.toFloat() / duration * 100f else 0f
            }
            Slider(
                value = sliderValue.coerceIn(0f, 100f),
                onValueChange = { dragging = true; dragPos = it },
                onValueChangeFinished = {
                    dragging = false
                    PlayerBus.seekTo((dragPos / 100f * duration).toLong())
                },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth()) {
                Text(
                    BiliApi.formatDuration((position / 1000).toInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    BiliApi.formatDuration((duration / 1000).toInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(onClick = { PlayerBus.prev() }) {
                    Icon(painterResource(R.drawable.ic_prev), contentDescription = "上一首", modifier = Modifier.size(36.dp))
                }
                Box(
                    Modifier
                        .size(64.dp)
                        .background(Pink.copy(alpha = 0.92f), CircleShape)
                        .border(2.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                        .clickable { PlayerBus.togglePlay() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = if (playing) "暂停" else "播放",
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }
                IconButton(onClick = { PlayerBus.next() }) {
                    Icon(painterResource(R.drawable.ic_next), contentDescription = "下一首", modifier = Modifier.size(36.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun OptionDialog(
    title: String,
    options: List<Pair<String, Float>>,
    currentLabel: String,
    onSelect: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (label, value) ->
                    TextButton(
                        onClick = {
                            onSelect(value)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            label,
                            color = if (label == currentLabel) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SleepDialog(onDismiss: () -> Unit) {
    val until = PlayerBus.sleepUntil.value
    val active = until != null
    // 已有定时时滑杆停在剩余分钟数(向上取整到 5 分钟刻度),否则默认 30 分钟
    var minutes by remember {
        val remain = until?.let { ((it - System.currentTimeMillis()) / 60_000L).toInt() + 1 }
        val init = ((remain ?: 30).coerceIn(5, 180) + 4) / 5 * 5
        mutableFloatStateOf(init.toFloat())
    }
    val selected = minutes.roundToInt()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("睡眠定时") },
        text = {
            Column {
                // 当前所选分钟数
                Text(
                    "$selected 分钟",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                if (selected >= 60) {
                    Text(
                        "约 ${selected / 60} 小时" + if (selected % 60 > 0) " ${selected % 60} 分钟" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(8.dp))
                // 带刻度的滑杆:5~180 分钟,每 5 分钟一刻度
                Slider(
                    value = minutes,
                    onValueChange = { minutes = it },
                    valueRange = 5f..180f,
                    steps = (180 - 5) / 5 - 1,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 刻度标签
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    listOf(5, 30, 60, 90, 120, 180).forEach { m ->
                        Text(
                            "$m",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (m == selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                // 常用快捷档:点选同步滑杆位置
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    listOf(15, 30, 60, 90).forEach { m ->
                        TextButton(onClick = { minutes = m.toFloat() }) {
                            Text(
                                "$m 分钟",
                                color = if (m == selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (m == selected) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
                if (active) {
                    TextButton(
                        onClick = {
                            PlayerBus.setSleepTimer(null)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("关闭定时", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                PlayerBus.setSleepTimer(selected)
                onDismiss()
            }) { Text(if (active) "修改定时" else "开启定时") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/* ================= 队列抽屉 ================= */

@Composable
fun QueueSheet() {
    val q = AppStore.queue.value
    var pPick by remember { mutableStateOf<Pair<Int, Track>?>(null) }

    ModalBottomSheet(
        onDismissRequest = { PlayerBus.showQueue.value = false },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "播放列表(${q.tracks.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { PlayerBus.toggleMode() }) {
                    Text(if (q.mode == "one") "单曲循环" else "列表循环", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { PlayerBus.clearQueue() }) {
                    Icon(painterResource(R.drawable.ic_trash), contentDescription = "清空", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
            ) {
                itemsIndexed(q.tracks) { i, t ->
                    val active = i == q.index
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { PlayerBus.playAt(i) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${i + 1}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(26.dp),
                        )
                        Cover(t.cover, 40.dp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                t.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                t.author,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (t.isMultiP) {
                            TextButton(onClick = { pPick = Pair(i, t) }) {
                                Text("切P", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        IconButton(onClick = { PlayerBus.removeAt(i) }) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = "移除",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    pPick?.let { (idx, t) ->
        AlertDialog(
            onDismissRequest = { pPick = null },
            title = { Text("切换分P") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items((t.pages ?: emptyList())) { pg ->
                        TextButton(
                            onClick = {
                                PlayerBus.switchP(idx, pg)
                                pPick = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "P${pg.p} ${pg.part}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pPick = null }) { Text("取消") } },
        )
    }
}

/* ================= 加入歌单弹窗 ================= */

@Composable
fun AddToSheet(track: Track) {
    val galbums = AppStore.galbums.value
    var newName by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    ModalBottomSheet(
        onDismissRequest = { PlayerBus.closeAddTo() },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("加入歌单", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("新歌单名称", style = MaterialTheme.typography.bodyMedium) },
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        scope.launch {
                            val t = PlayerBus.ensureMeta(track)
                            val g = com.shiyin.player.data.Galbum(
                                id = "c" + System.currentTimeMillis(),
                                title = newName.trim(),
                                author = "我的歌单",
                                cover = t.cover,
                                tracks = mutableListOf(t),
                            )
                            AppStore.upsertGalbum(g)
                            android.widget.Toast.makeText(ctx, "已创建并加入", android.widget.Toast.LENGTH_SHORT).show()
                            PlayerBus.closeAddTo()
                        }
                    },
                ) { Text("创建") }
            }
            Spacer(Modifier.height(8.dp))
            Text("选择已有歌单", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                items(galbums) { g ->
                    val joined = g.tracks.any { it.key == track.key }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !joined) {
                                scope.launch {
                                    val t = PlayerBus.ensureMeta(track)
                                    val ok = AppStore.addTrackTo(g, t)
                                    android.widget.Toast.makeText(
                                        ctx,
                                        if (ok) "已加入《${g.title}》" else "已在歌单中",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                    if (ok) PlayerBus.closeAddTo()
                                }
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Cover(g.cover, 40.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(g.title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (joined) {
                            Text("已加入 ✓", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}
