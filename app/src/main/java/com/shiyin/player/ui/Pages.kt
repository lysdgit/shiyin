@file:OptIn(ExperimentalMaterial3Api::class)

package com.shiyin.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import com.shiyin.player.R
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.Track
import com.shiyin.player.data.Galbum
import com.shiyin.player.jiehui.JiehuiApi
import com.shiyin.player.player.PlayerBus
import com.shiyin.player.util.httpsImageUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/* ================= 歌单 Tab ================= */

@Composable
fun PlaylistsTab(nav: NavHostController) {
    val galbums = AppStore.galbums.value
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Galbum?>(null) }
    var newName by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "歌单",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { creating = true }) {
                Icon(painterResource(R.drawable.ic_plus), contentDescription = "新建歌单")
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 120.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 12.dp, top = 12.dp, end = 12.dp,
                bottom = BottomBarMetrics.clearHeight.value + 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                Column(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { creating = true }
                        .padding(vertical = 20.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    Text("新建歌单", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            itemsIndexed(galbums) { _, g ->
                Box {
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable { nav.navigate("galbum/${g.id}") },
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(1.45f)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            AsyncImage(
                                model = httpsImageUrl(g.cover),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        }
                        Column(Modifier.padding(8.dp)) {
                            Text(
                                g.title,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${g.tracks.size}首",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // 卡片右上角删除
                    IconButton(
                        onClick = { deleting = g },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(48.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_trash),
                            contentDescription = "删除歌单",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }

    if (creating) {
        AlertDialog(
            onDismissRequest = { creating = false },
            title = { Text("新建歌单") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text("歌单名称") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        AppStore.upsertGalbum(
                            Galbum(
                                id = "c" + System.currentTimeMillis(),
                                title = newName.trim(),
                                author = "我的歌单",
                            )
                        )
                        newName = ""
                        creating = false
                    },
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { creating = false }) { Text("取消") } },
        )
    }

    deleting?.let { g ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除歌单") },
            text = { Text("确定删除《${g.title}》吗?(不影响其他歌单)") },
            confirmButton = {
                TextButton(onClick = {
                    AppStore.removeGalbum(g.id)
                    deleting = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }
}

/* ================= 歌单详情页 ================= */

@Composable
fun GalbumPage(nav: NavHostController, id: String) {
    val g = AppStore.galbums.value.firstOrNull { it.id == id }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var deleting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshProgress by remember { mutableStateOf<String?>(null) }

    // 能识别来源的歌单才可刷新:收藏夹 fav<id> / 音乐歌单 jiehui-playlist-<id> /
    // 专辑 jiehui-album-<id> / UP主 u<mid> / 多P视频 BV 号;本地自建(c<时间戳>)无来源不显示
    val refreshable = g != null && (
        Regex("""fav\d+""").matches(g.id) ||
            Regex("""jiehui-playlist-\d+""").matches(g.id) ||
            Regex("""jiehui-album-\d+""").matches(g.id) ||
            Regex("""u\d+""").matches(g.id) ||
            Regex("""BV[0-9A-Za-z]{10}""").matches(g.id) ||
            Regex("""av\d+""").matches(g.id)
        )

    fun refresh() {
        val cur = g ?: return
        if (refreshing) return
        refreshing = true
        refreshProgress = "刷新中…"
        scope.launch {
            try {
                var newTitle = cur.title
                var newAuthor = cur.author
                var newCover = cur.cover
                var partialNote: String? = null
                val fresh: List<Track> = when {
                    Regex("""fav\d+""").matches(cur.id) -> {
                        val fav = BiliApi.fetchFavList(cur.id.removePrefix("fav")) { loaded, total ->
                            refreshProgress = if (total > 0) "刷新中 $loaded/$total…" else "刷新中 $loaded…"
                        }
                        newTitle = fav.title.ifBlank { cur.title }
                        newAuthor = fav.author.ifBlank { cur.author }
                        newCover = fav.cover ?: cur.cover
                        partialNote = fav.partialNote
                        fav.items
                    }
                    Regex("""jiehui-playlist-\d+""").matches(cur.id) -> {
                        val pl = JiehuiApi.importPlaylist(cur.id.removePrefix("jiehui-playlist-")) { loaded, total ->
                            refreshProgress = if (total > 0) "刷新中 $loaded/$total…" else "刷新中…"
                        }
                        newTitle = pl.name.ifBlank { cur.title }
                        newCover = pl.cover ?: cur.cover
                        pl.tracks
                    }
                    Regex("""jiehui-album-\d+""").matches(cur.id) -> {
                        val (info, list) = JiehuiApi.albumTracks(
                            cur.id.removePrefix("jiehui-album-").toLong()
                        )
                        if (info != null) {
                            newTitle = info.name.ifBlank { cur.title }
                            newAuthor = info.artist.ifBlank { cur.author }
                            newCover = info.cover ?: cur.cover
                        }
                        list
                    }
                    Regex("""u\d+""").matches(cur.id) -> {
                        val mid = cur.id.removePrefix("u").toLong()
                        val all = mutableListOf<Track>()
                        val seen = mutableSetOf<String>()
                        var total = 0
                        try {
                            for (pn in 1..200) {
                                val r = BiliApi.getUserVideos(mid, pn)
                                total = r.count
                                all.addAll(r.items.filter { seen.add(it.key) })
                                refreshProgress =
                                    if (total > 0) "刷新中 ${all.size}/$total…" else "刷新中 ${all.size}…"
                                if (r.isEnd || r.items.isEmpty() || (total > 0 && all.size >= total)) break
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (all.isEmpty()) throw e
                            partialNote = "只刷新到前 ${all.size} 首(${e.message ?: "后续分页失败"})"
                        }
                        if (all.isNotEmpty()) {
                            newAuthor = all.first().author.ifBlank { cur.author }
                            newCover = all.firstOrNull { !it.cover.isNullOrBlank() }?.cover ?: cur.cover
                        }
                        all
                    }
                    else -> {
                        // 多P视频歌单(id = bvid / av<aid>):重新拉分P表
                        val info = if (cur.id.startsWith("BV")) {
                            BiliApi.videoInfo(cur.id, null)
                        } else {
                            BiliApi.videoInfo(null, cur.id.removePrefix("av").toLongOrNull())
                        }
                        newTitle = info.title.ifBlank { cur.title }
                        newAuthor = info.author.ifBlank { cur.author }
                        newCover = info.cover ?: cur.cover
                        info.pages.map { pg ->
                            Track(
                                bvid = info.bvid.ifBlank { null },
                                aid = info.aid.takeIf { it > 0 },
                                p = pg.p,
                                title = "P${pg.p} ${pg.part}",
                                author = info.author,
                                cover = info.cover,
                                duration = pg.duration,
                                pagesCount = 1,
                                cid = pg.cid,
                            )
                        }
                    }
                }
                if (fresh.isEmpty()) throw IllegalStateException("刷新后没有可播放的曲目,已保留原歌单")
                // 部分加载且比原歌单还少:不覆盖更完整的旧歌单,只提示原因
                if (partialNote != null && fresh.size < cur.tracks.size) {
                    android.widget.Toast.makeText(
                        ctx, "$partialNote,已保留原歌单", android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val oldKeys = cur.tracks.map { it.key }.toSet()
                val newKeys = fresh.map { it.key }.toSet()
                val added = (newKeys - oldKeys).size
                val removed = (oldKeys - newKeys).size
                AppStore.upsertGalbum(
                    Galbum(
                        id = cur.id,
                        title = newTitle,
                        author = newAuthor,
                        cover = newCover,
                        visibility = cur.visibility,
                        tracks = fresh.toMutableList(),
                    )
                )
                val note = when {
                    partialNote != null -> "已刷新(${fresh.size}首),$partialNote"
                    added == 0 && removed == 0 -> "已是最新(${fresh.size}首)"
                    else -> "已刷新:新增 $added 首,移除 $removed 首(共 ${fresh.size} 首)"
                }
                android.widget.Toast.makeText(ctx, note, android.widget.Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    ctx, "刷新失败,已保留原歌单:${e.message ?: "未知错误"}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } finally {
                refreshing = false
                refreshProgress = null
            }
        }
    }

    if (g == null) {
        Column(Modifier.fillMaxSize()) {
            SubTopBar("歌单", onBack = { nav.popBackStack() })
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("歌单不存在或已被删除", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        SubTopBar("歌单", onBack = { nav.popBackStack() })
        // 头部卡片
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .width(110.dp)
                    .height(72.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                AsyncImage(
                    model = httpsImageUrl(g.cover),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    g.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text("${g.author} · ${g.tracks.size}首", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // 操作行
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
        ) {
            Button(
                onClick = { if (g.tracks.isNotEmpty()) PlayerBus.playAll(g.tracks) },
                modifier = Modifier.weight(1f),
            ) {
                Icon(painterResource(R.drawable.ic_play), contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("播放全部")
            }
            Spacer(Modifier.width(8.dp))
            if (refreshable) {
                IconButton(onClick = { refresh() }, enabled = !refreshing) {
                    if (refreshing) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = "刷新歌单", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            IconButton(onClick = { deleting = true }) {
                Icon(painterResource(R.drawable.ic_trash), contentDescription = "删除歌单", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (refreshProgress != null) {
            Text(
                refreshProgress!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }
        Spacer(Modifier.height(4.dp))
        // 曲目列表
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = BottomBarMetrics.clearHeight.value + 12.dp,
            ),
        ) {
            itemsIndexed(g.tracks) { _, t ->
                val q = AppStore.queue.value
                TrackRow(
                    track = t,
                    active = q.tracks.getOrNull(q.index)?.key == t.key,
                    onPlay = { PlayerBus.playTrack(t) },
                    onAddTo = { PlayerBus.openAddTo(t) },
                    onOpen = { PlayerBus.playTrack(t) },
                    card = AppStore.settings.value.listRowCard,
                )
            }
            item { Spacer(Modifier.height(20.dp)) }
        }
    }

    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("删除歌单") },
            text = { Text("确定删除《${g.title}》吗?") },
            confirmButton = {
                TextButton(onClick = {
                    AppStore.removeGalbum(g.id)
                    deleting = false
                    nav.popBackStack()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("取消") } },
        )
    }
}

/* ================= UP主详情页 ================= */

@Composable
fun UserPage(nav: NavHostController, mid: Long) {
    val user = SearchState.users.firstOrNull { it.mid == mid }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    val works = remember { mutableStateListOf<Track>() }
    var page by remember { mutableStateOf(0) }
    var isEnd by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var total by remember { mutableStateOf(0) }

    var busyAction by remember { mutableStateOf<String?>(null) }

    /** 拉一页,成功返回 true;失败把 error 设好并返回 false(已加载部分保留) */
    suspend fun loadPage(pageNo: Int): Boolean {
        loading = true
        error = null
        return try {
            val r = BiliApi.getUserVideos(mid, pageNo)
            // 接口切换/重试时可能重叠返回,按 key 去重
            val known = works.map { it.key }.toHashSet()
            works.addAll(r.items.filter { known.add(it.key) })
            total = r.count
            isEnd = r.isEnd || (total > 0 && works.size >= total)
            page = pageNo
            true
        } catch (e: Exception) {
            error = e.message ?: "获取作品失败"
            false
        } finally {
            loading = false
        }
    }

    fun load(pageNo: Int) {
        if (loading || busyAction != null) return
        scope.launch { loadPage(pageNo) }
    }

    /**
     * 播放全部/存为歌单前自动把剩余分页全部拉完(带进度),不用手动滚动加载。
     * 中途被未登录/风控拦下时停在已加载部分并提示一次,已加载的照常播放/存入;
     * 登录后深页可正常全量。
     */
    fun loadAllThen(action: String, block: () -> Unit) {
        if (busyAction != null) return
        scope.launch {
            busyAction = action
            var stopped: String? = null
            while (!isEnd) {
                if (!loadPage(page + 1)) {
                    stopped = error
                    break
                }
                if (total > 0 && works.size >= total) break
            }
            busyAction = null
            if (works.isNotEmpty()) block()
            if (stopped != null) {
                android.widget.Toast.makeText(
                    ctx,
                    "只加载了前 ${works.size} 个:$stopped",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    LaunchedEffect(mid) { load(1) }

    Column(Modifier.fillMaxSize()) {
        SubTopBar(user?.name ?: "UP主", onBack = { nav.popBackStack() })
        if (user != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(user.avatar, 56.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        user.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "${BiliApi.formatCount(user.fans)}粉丝 · ${user.videos}个作品",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (user.sign.isNotBlank()) {
                        Text(
                            user.sign,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Button(
                    onClick = { loadAllThen("play") { PlayerBus.playAll(works.toList()) } },
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(painterResource(R.drawable.ic_play), contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (busyAction == "play") {
                            "加载中 ${works.size}${if (total > 0) "/$total" else ""}…"
                        } else {
                            "播放全部"
                        }
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        loadAllThen("save") {
                            val g = Galbum(
                                id = "u$mid",
                                title = "${user.name}的作品",
                                author = user.name,
                                cover = works.firstOrNull { !it.cover.isNullOrBlank() }?.cover,
                                tracks = works.toMutableList(),
                            )
                            AppStore.upsertGalbum(g)
                            android.widget.Toast.makeText(
                                ctx,
                                "已存为歌单(${works.size}首)",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(painterResource(R.drawable.ic_folder), contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (busyAction == "save") {
                            "加载中 ${works.size}${if (total > 0) "/$total" else ""}…"
                        } else {
                            "存为歌单"
                        }
                    )
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = BottomBarMetrics.clearHeight.value + 12.dp,
            ),
        ) {
            itemsIndexed(works) { _, t ->
                val q = AppStore.queue.value
                TrackRow(
                    track = t,
                    active = q.tracks.getOrNull(q.index)?.key == t.key,
                    onPlay = { PlayerBus.playTrack(t) },
                    onAddTo = { PlayerBus.openAddTo(t) },
                    onOpen = { PlayerBus.playTrack(t) },
                    card = AppStore.settings.value.listRowCard,
                )
            }
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                (error ?: "") + if (works.isNotEmpty()) "(已加载 ${works.size}${if (total > 0) "/$total" else ""} 个)" else "",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            // 重试下一页而不是第一页,避免重复追加
                            TextButton(onClick = { load(page + 1) }) { Text("重试加载更多") }
                        }
                        loading -> CircularProgressIndicator(Modifier.height(24.dp))
                        !isEnd -> TextButton(onClick = { load(page + 1) }) {
                            Text("加载更多(已加载 ${works.size}${if (total > 0) "/$total" else ""})")
                        }
                        else -> Text(
                            "没有更多了(共 ${works.size} 个)",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/* ================= 在线专辑/歌手 ================= */

/** 专辑发行日期:完整年月日(Asia/Shanghai);无数据不显示,只有年份数据只显示年份 */
private fun jiehuiDate(publishTime: Long): String {
    if (publishTime <= 0) return ""
    if (publishTime in 1900..2100) return publishTime.toString() // 只有年份
    // 接口为毫秒时间戳;若拿到秒级时间戳先换算,避免显示 1970 年假日期
    val millis = if (publishTime < 100_000_000_000L) publishTime * 1000 else publishTime
    return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).apply {
        timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
    }.format(java.util.Date(millis))
}

/** 在线专辑行(搜索结果/歌手专辑列表共用) */
@Composable
fun JiehuiAlbumRow(album: com.shiyin.player.jiehui.JiehuiAlbum, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .then(
                if (AppStore.settings.value.listRowCard) Modifier
                    .padding(horizontal = 12.dp, vertical = 5.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                else Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            AsyncImage(
                model = httpsImageUrl(album.cover),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                album.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOf(album.artist, jiehuiDate(album.publishTime),
                if (album.size > 0) "${album.size}首" else "")
                .filter { it.isNotBlank() }.joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            painterResource(R.drawable.ic_next),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 在线歌手行 */
@Composable
fun JiehuiArtistRow(artist: com.shiyin.player.jiehui.JiehuiArtist, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .then(
                if (AppStore.settings.value.listRowCard) Modifier
                    .padding(horizontal = 12.dp, vertical = 5.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                else Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(artist.avatar, 52.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                artist.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOf(
                if (artist.albumSize > 0) "${artist.albumSize}张专辑" else "",
                if (artist.musicSize > 0) "${artist.musicSize}首歌" else "",
                artist.alias,
            ).filter { it.isNotBlank() }.joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            painterResource(R.drawable.ic_next),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 在线专辑详情:曲目列表,可播放全部/存为歌单,单曲可加入队列/歌单 */
@Composable
fun JiehuiAlbumPage(nav: NavHostController, albumId: Long) {
    val known = SearchState.albums.firstOrNull { it.id == albumId }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var album by remember { mutableStateOf(known) }
    val tracks = remember { mutableStateListOf<Track>() }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun load() {
        if (loading) return
        scope.launch {
            loading = true
            error = null
            try {
                val (info, list) = com.shiyin.player.jiehui.JiehuiApi.albumTracks(albumId)
                if (info != null) album = info
                tracks.clear()
                tracks.addAll(list)
            } catch (e: Exception) {
                error = e.message ?: "获取专辑曲目失败"
            } finally {
                loading = false
            }
        }
    }
    LaunchedEffect(albumId) { load() }

    Column(Modifier.fillMaxSize()) {
        SubTopBar(album?.name ?: "专辑", onBack = { nav.popBackStack() })
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(88.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                AsyncImage(
                    model = httpsImageUrl(album?.cover),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    album?.name ?: "加载中…",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOf(album?.artist ?: "", jiehuiDate(album?.publishTime ?: 0L),
                    if (tracks.isNotEmpty()) "${tracks.size}首" else "")
                    .filter { it.isNotBlank() }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(meta, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Button(
                onClick = { if (tracks.isNotEmpty()) PlayerBus.playAll(tracks.toList()) },
                modifier = Modifier.weight(1f),
            ) {
                Icon(painterResource(R.drawable.ic_play), contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("播放全部")
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (tracks.isEmpty()) return@Button
                    AppStore.upsertGalbum(
                        Galbum(
                            id = "jiehui-album-$albumId",
                            title = album?.name ?: "专辑",
                            author = album?.artist?.ifBlank { "在线音乐" } ?: "在线音乐",
                            cover = album?.cover,
                            tracks = tracks.toMutableList(),
                        )
                    )
                    android.widget.Toast.makeText(ctx, "已存为歌单", android.widget.Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(painterResource(R.drawable.ic_folder), contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("存为歌单")
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = BottomBarMetrics.clearHeight.value + 12.dp,
            ),
        ) {
            itemsIndexed(tracks) { _, t ->
                val q = AppStore.queue.value
                TrackRow(
                    track = t,
                    active = q.tracks.getOrNull(q.index)?.key == t.key,
                    onPlay = { PlayerBus.playTrack(t) },
                    onAddTo = { PlayerBus.openAddTo(t) },
                    onOpen = { PlayerBus.playTrack(t) },
                    card = AppStore.settings.value.listRowCard,
                )
            }
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(error ?: "", color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { load() }) { Text("重试") }
                        }
                        loading -> CircularProgressIndicator(Modifier.height(24.dp))
                        tracks.isEmpty() -> Text("没有曲目",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/** 在线歌手页:专辑列表(和网站一致走专辑路径),点专辑进曲目 */
@Composable
fun JiehuiArtistPage(nav: NavHostController, artistId: Long) {
    val artist = SearchState.artists.firstOrNull { it.id == artistId }
    val scope = rememberCoroutineScope()
    val albums = remember { mutableStateListOf<com.shiyin.player.jiehui.JiehuiAlbum>() }
    var page by remember { mutableStateOf(0) }
    var isEnd by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var total by remember { mutableStateOf(0) }

    fun load(pageNo: Int) {
        if (loading) return
        scope.launch {
            loading = true
            error = null
            try {
                val r = com.shiyin.player.jiehui.JiehuiApi.artistAlbums(artistId, pageNo)
                val known = albums.map { it.id }.toHashSet()
                albums.addAll(r.items.filter { known.add(it.id) })
                // 专辑封面异步补齐,不阻塞列表显示
                if (r.items.any { it.cover.isNullOrBlank() }) {
                    launch {
                        val filled = runCatching {
                            com.shiyin.player.jiehui.JiehuiApi.fillAlbumCovers(r.items)
                        }.getOrNull() ?: return@launch
                        val byId = filled.associateBy { it.id }
                        for (i in albums.indices) {
                            val cur = albums[i]
                            val pic = byId[cur.id]?.cover
                            if (cur.cover.isNullOrBlank() && !pic.isNullOrBlank()) {
                                albums[i] = cur.copy(cover = pic)
                            }
                        }
                    }
                }
                total = r.numResults
                isEnd = r.isEnd || (total > 0 && albums.size >= total)
                page = pageNo
            } catch (e: Exception) {
                error = e.message ?: "获取歌手专辑失败"
            } finally {
                loading = false
            }
        }
    }
    LaunchedEffect(artistId) { load(1) }

    Column(Modifier.fillMaxSize()) {
        SubTopBar(artist?.name ?: "歌手", onBack = { nav.popBackStack() })
        if (artist != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(artist.avatar, 64.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(artist.name, style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface)
                    val meta = listOf(
                        if (artist.albumSize > 0) "${artist.albumSize}张专辑" else "",
                        if (artist.musicSize > 0) "${artist.musicSize}首歌" else "",
                        artist.alias,
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(meta, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = BottomBarMetrics.clearHeight.value + 12.dp,
            ),
        ) {
            itemsIndexed(albums) { _, a ->
                JiehuiAlbumRow(a) { nav.navigate("jiehui-album/${a.id}") }
            }
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(error ?: "", color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { load(page + 1) }) { Text("重试加载更多") }
                        }
                        loading -> CircularProgressIndicator(Modifier.height(24.dp))
                        !isEnd -> TextButton(onClick = { load(page + 1) }) {
                            Text("加载更多(已加载 ${albums.size}${if (total > 0) "/$total" else ""})")
                        }
                        else -> Text("没有更多了(共 ${albums.size} 张专辑)",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
