@file:OptIn(ExperimentalMaterial3Api::class)

package com.shiyin.player.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.shiyin.player.R
import com.shiyin.player.jiehui.MusicSources
import coil3.compose.AsyncImage
import com.shiyin.player.bili.BiliApi
import com.shiyin.player.bili.BiliAuth
import com.shiyin.player.bili.FavFolder
import com.shiyin.player.bili.QrPollResult
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.Galbum
import com.shiyin.player.player.PlayerBus
import kotlinx.serialization.json.Json
import com.shiyin.player.util.CrashLog
import com.shiyin.player.util.httpsImageUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 设置 Tab:主题切换(深色/浅色)+ 玻璃参数调节,均即时生效 */
@Composable
fun SettingsTab() {
    val s = AppStore.settings.value
    val theme = s.theme
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val exportAllGalbums = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(Json.encodeToString(AppStore.galbums.value).toByteArray(Charsets.UTF_8))
                    }
                }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(ctx, "已导出全部歌单", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val importGalbumsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val text = runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                }.getOrNull()
                val r = text?.let { AppStore.importGalbums(it) }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        ctx,
                        when {
                            r == null -> "文件格式无法识别"
                            r.first + r.second == 0 -> "文件里没有歌单"
                            else -> "导入 ${r.first} 个歌单,覆盖 ${r.second} 个"
                        },
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    var showBiliLogin by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (BiliAuth.isLoggedIn) BiliAuth.refreshProfile()
    }
    if (showBiliLogin) {
        BiliLoginDialog(onDismiss = { showBiliLogin = false })
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = BottomBarMetrics.clearHeight.value + 16.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "设置",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }

        // 音源(Bilibili / 在线音乐,搜索按所选音源走;歌单/队列/历史共用)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("音源", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                ChoiceOption("Bilibili", s.source == "bilibili", Modifier.weight(1f)) {
                    AppStore.settings.value = AppStore.settings.value.copy(source = "bilibili")
                    AppStore.saveSettings()
                }
                Spacer(Modifier.width(12.dp))
                ChoiceOption("在线音乐", s.source == "jiehui", Modifier.weight(1f)) {
                    AppStore.settings.value = AppStore.settings.value.copy(source = "jiehui")
                    AppStore.saveSettings()
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "切换后到「搜索」页重新搜索即可;已加入歌单/队列的歌曲不受影响,两种来源可混排",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))

        // Bilibili 登录(可选:登录后 AI 字幕可用、UP主深页/收藏夹更稳;不登录功能照常)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("Bilibili 登录", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            val account = BiliAuth.account.value
            when {
                BiliAuth.isLoggedIn && account != null -> {
                    val hideProfile = AppStore.settings.value.hideBiliProfile
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (hideProfile) {
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_person),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        } else AsyncImage(
                            model = httpsImageUrl(account.face),
                            contentDescription = null,
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (hideProfile) "已登录" else account.name.ifBlank { "已登录" }, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (hideProfile) "UID ***" else "UID ${account.mid}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(onClick = { BiliAuth.logout() }) { Text("退出登录") }
                    }
                    MyFavFoldersSection()
                }
                BiliAuth.expired.value -> {
                    Text(
                        "登录已过期,重新扫码后 AI 字幕等功能恢复;不登录也能正常使用",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { showBiliLogin = true }) { Text("重新扫码登录") }
                }
                else -> {
                    Text(
                        "未登录也能正常使用。扫码登录后可获取 AI 字幕,UP主投稿翻深页、收藏夹更稳",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { showBiliLogin = true }) { Text("扫码登录") }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // 音质(与播放页音质共用同一设置;在线按 128K/192K/320K/无损取链,B站无损取最高码率)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("音质", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                listOf(
                    "128K" to "low",
                    "192K" to "standard",
                    "320K" to "high",
                    "无损" to "lossless",
                ).forEachIndexed { i, (label, value) ->
                    if (i > 0) Spacer(Modifier.width(8.dp))
                    ChoiceOption(label, s.quality == value, Modifier.weight(1f)) {
                        AppStore.settings.value = AppStore.settings.value.copy(quality = value)
                        AppStore.saveSettings()
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "默认 320K;切换后下一首或重新播放时生效",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))

        // 主题
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("主题", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                ThemeOption("深色", "dark", theme, Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                ThemeOption("浅色", "light", theme, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "切换后立即生效",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))

        // 玻璃效果(拖动时底部栏实时变化)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("玻璃效果", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "调小不透明度玻璃感更强,调大文字更清晰;切到「搜索」页滚动列表即可对比观察",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "不透明度 ${String.format("%.0f%%", s.glassAlpha * 100)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.glassAlpha,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(glassAlpha = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 0f..1f,
            )
            Text(
                "模糊强度 ${s.glassBlur.toInt()}dp",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.glassBlur,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(glassBlur = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 0f..24f,
            )
            TextButton(onClick = {
                AppStore.settings.value = AppStore.settings.value.copy(
                    glassAlpha = 0.10f,
                    glassBlur = 3f,
                    damp = 0.5f,
                    stiff = 220f,
                    stretchK = 0.15f,
                    iconZoom = 0.10f,
                )
                AppStore.saveSettings()
            }) {
                Text("恢复推荐参数(10% / 3dp)")
            }
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "列表行底色",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "搜索/记录列表行加淡色卡片底,底栏玻璃效果更明显;关闭可对比",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = s.listRowCard,
                    onCheckedChange = {
                        AppStore.settings.value = AppStore.settings.value.copy(listRowCard = it)
                        AppStore.saveSettings()
                    },
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // 滑块动画参数(点 tab / 拖拽吸附的弹簧手感)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("滑块动画", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "切到「搜索」页点 tab 试手感;过冲越小越弹,1.0 无过冲",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "过冲 ${String.format("%.2f", s.damp)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.damp,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(damp = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 0.4f..1f,
            )
            Text(
                "速度 ${s.stiff.toInt()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.stiff,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(stiff = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 100f..500f,
            )
            Text(
                "拉伸 ${(s.stretchK * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.stretchK,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(stretchK = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 0f..0.5f,
            )
            Text(
                "图标放大 ${(s.iconZoom * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = s.iconZoom,
                onValueChange = { v -> AppStore.settings.value = AppStore.settings.value.copy(iconZoom = v) },
                onValueChangeFinished = { AppStore.saveSettings() },
                valueRange = 0f..0.3f,
            )
        }

        Spacer(Modifier.height(16.dp))

        // 歌单备份(全部导出 / 导入,JSON)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("歌单备份", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "导出全部歌单为 JSON;导入时同 ID 歌单将被覆盖,其余追加",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        exportAllGalbums.launch(
                            "shiyin-galbums-" +
                                java.time.LocalDateTime.now()
                                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) +
                                ".json"
                        )
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painterResource(com.shiyin.player.R.drawable.ic_download),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("导出全部")
                }
                OutlinedButton(
                    onClick = { importGalbumsLauncher.launch(arrayOf("application/json")) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painterResource(com.shiyin.player.R.drawable.ic_folder),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("导入")
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text("关于", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text(
                "拾音 Shiyin · 音乐播放器",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "仅供个人学习使用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            // 版本信息:运行时从 PackageManager 读,不写死;构建号即 versionCode
            // (CI 用 GITHUB_RUN_NUMBER),更新日期取包的 lastUpdateTime
            val versionCtx = LocalContext.current
            val versionInfo = remember {
                runCatching {
                    val pm = versionCtx.packageManager
                    val pi = if (android.os.Build.VERSION.SDK_INT >= 33) {
                        pm.getPackageInfo(
                            versionCtx.packageName,
                            android.content.pm.PackageManager.PackageInfoFlags.of(0),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(versionCtx.packageName, 0)
                    }
                    val code = if (android.os.Build.VERSION.SDK_INT >= 28) {
                        pi.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pi.versionCode.toLong()
                    }
                    val updated = java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.CHINA,
                    ).format(java.util.Date(pi.lastUpdateTime))
                    Triple(pi.versionName ?: "未知", code, updated)
                }.getOrNull()
            }
            // 音源统计默认隐藏:连续点击版本信息 6 次才显示(开发者彩蛋),
            // 再点 6 次隐藏;状态只在本次打开设置页期间有效,不持久化
            var showSourceStats by remember { mutableStateOf(false) }
            var versionClicks by remember { mutableStateOf(0) }
            var lastVersionClickAt by remember { mutableStateOf(0L) }
            if (versionInfo != null) {
                Column(
                    // 点击区域铺满整行并加上下内边距,避免只点中文字宽度才计数;
                    // padding 放在 clickable 之后,内边距区域也算点击范围
                    Modifier.fillMaxWidth().clickable {
                        // 2 秒内连续点击才计数,间隔超时重新开始,避免日常误触攒次数
                        val now = System.currentTimeMillis()
                        if (now - lastVersionClickAt > 2000) versionClicks = 0
                        lastVersionClickAt = now
                        versionClicks++
                        if (versionClicks >= 6) {
                            versionClicks = 0
                            lastVersionClickAt = 0L
                            showSourceStats = !showSourceStats
                        }
                    }.padding(vertical = 12.dp)
                ) {
                    Text(
                        "版本 v${versionInfo.first}(构建 ${versionInfo.second})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "更新日期 ${versionInfo.third}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (showSourceStats) {
                // 音源统计:各取链接口平均耗时与成功率,自适应排序依据
                Text(
                    MusicSources.statsSummary(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
            }
            val uriHandler = LocalUriHandler.current
            Text(
                "GitHub:github.com/lysdgit/shiyin",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { uriHandler.openUri("https://github.com/lysdgit/shiyin") },
            )
            // 有闪退记录时提供导出(给开发者排查)
            val ctx = LocalContext.current
            val crashFile = remember { CrashLog.file(ctx) }
            if (crashFile.exists()) {
                Spacer(Modifier.height(8.dp))
                val exportScope = rememberCoroutineScope()
                val exportLog = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("text/plain")
                ) { uri ->
                    if (uri != null && crashFile.exists()) {
                        exportScope.launch(Dispatchers.IO) {
                            runCatching {
                                ctx.contentResolver.openOutputStream(uri)?.use { os ->
                                    os.write(crashFile.readText().toByteArray(Charsets.UTF_8))
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = { exportLog.launch("shiyin-crash.log") }) {
                    Text("导出诊断日志(应用闪退记录)", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** 设置页单选小卡(音源 / 音质共用) */
@Composable
private fun ChoiceOption(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun ThemeOption(label: String, value: String, current: String, modifier: Modifier = Modifier) {
    val selected = current == value
    val dotColor = if (value == "dark") Color(0xFF161616) else Color(0xFFFAFAFA)
    Row(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable {
                AppStore.settings.value = AppStore.settings.value.copy(theme = value)
                AppStore.saveSettings()
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(dotColor)
                .border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), CircleShape)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 我的收藏夹(仅登录后显示,未登录不出现、不催登录):
 * 点开拉自己创建的收藏夹列表,每夹可播放全部/存为歌单
 * (全量加载复用 BiliApi.fetchFavList,与粘贴收藏夹链接同一逻辑)。
 */
@Composable
private fun MyFavFoldersSection() {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var folders by remember { mutableStateOf<List<FavFolder>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf<Long?>(null) }
    var progress by remember { mutableStateOf("") }

    fun loadFolders() {
        if (loading) return
        loading = true
        error = null
        scope.launch {
            runCatching { BiliApi.fetchMyFavFolders() }
                .onSuccess { folders = it }
                .onFailure { error = it.message ?: "收藏夹加载失败" }
            loading = false
        }
    }

    fun openFolder(folder: FavFolder, play: Boolean) {
        if (busyId != null) return
        busyId = folder.id
        progress = "加载中…"
        scope.launch {
            runCatching {
                BiliApi.fetchFavList(folder.id.toString()) { loaded, total ->
                    progress = if (total > 0) "加载中 $loaded/$total…" else "加载中 $loaded…"
                }
            }.onSuccess { fav ->
                if (fav.items.isEmpty()) {
                    android.widget.Toast.makeText(ctx, "这个收藏夹没有可播放的视频", android.widget.Toast.LENGTH_SHORT).show()
                } else if (play) {
                    PlayerBus.playAll(fav.items)
                    fav.partialNote?.let {
                        android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_LONG).show()
                    }
                } else {
                    AppStore.upsertGalbum(
                        Galbum(
                            id = "fav${folder.id}",
                            title = fav.title,
                            author = fav.author.ifBlank { "我的收藏夹" },
                            cover = fav.cover ?: folder.cover,
                            tracks = fav.items.toMutableList(),
                        )
                    )
                    android.widget.Toast.makeText(
                        ctx,
                        fav.partialNote ?: "已存为歌单(${fav.items.size}首)",
                        if (fav.partialNote != null) {
                            android.widget.Toast.LENGTH_LONG
                        } else {
                            android.widget.Toast.LENGTH_SHORT
                        },
                    ).show()
                }
            }.onFailure {
                android.widget.Toast.makeText(ctx, it.message ?: "收藏夹加载失败", android.widget.Toast.LENGTH_SHORT).show()
            }
            busyId = null
            progress = ""
        }
    }

    Spacer(Modifier.height(12.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = {
            expanded = !expanded
            if (expanded && folders == null) loadFolders()
        }) { Text(if (expanded) "收起我的收藏夹" else "我的收藏夹") }
        Spacer(Modifier.width(8.dp))
        val hideProfile = AppStore.settings.value.hideBiliProfile
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable {
                    AppStore.settings.value = AppStore.settings.value.copy(hideBiliProfile = !hideProfile)
                    AppStore.saveSettings()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (hideProfile) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                contentDescription = if (hideProfile) "显示个人信息" else "隐藏个人信息",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }

    if (expanded) {
        Spacer(Modifier.height(8.dp))
        when {
            loading -> Text("收藏夹加载中…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            error != null -> {
                Text(error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { loadFolders() }) { Text("重试") }
            }
            folders.isNullOrEmpty() -> Text(
                "还没有自己创建的收藏夹",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> folders!!.forEach { folder ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(folder.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        Text(
                            if (busyId == folder.id) progress else "${folder.mediaCount}个视频",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { openFolder(folder, play = true) }, enabled = busyId == null) { Text("播放全部") }
                    TextButton(onClick = { openFolder(folder, play = false) }, enabled = busyId == null) { Text("存为歌单") }
                }
            }
        }
    }
}

/** Bilibili 扫码登录弹窗:展示二维码并轮询,过期可刷新,成功自动关闭 */
@Composable
private fun BiliLoginDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var qrKey by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("正在获取二维码…") }
    var expired by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(refreshTick) {
        expired = false
        status = "正在获取二维码…"
        qrUrl = null
        qrKey = null
        val qr = runCatching { BiliAuth.generateQr() }.getOrElse {
            status = it.message ?: "获取二维码失败,请重试"
            expired = true
            return@LaunchedEffect
        }
        qrUrl = qr.url
        qrKey = qr.key
        status = "用哔哩哔哩 App 扫码登录"
        while (true) {
            delay(2000)
            when (val r = BiliAuth.pollQr(qr.key)) {
                QrPollResult.Waiting -> Unit
                QrPollResult.Scanned -> status = "已扫码,请在手机上确认登录"
                QrPollResult.Expired -> {
                    status = "二维码已过期"
                    expired = true
                    break
                }
                QrPollResult.Success -> {
                    android.widget.Toast.makeText(
                        ctx,
                        "登录成功:${BiliAuth.account.value?.name ?: ""}",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                    onDismiss()
                    break
                }
                is QrPollResult.Failed -> {
                    status = r.message
                    expired = true
                    break
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("扫码登录 Bilibili") },
        text = {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val bitmap = remember(qrUrl) { qrUrl?.let { makeQrBitmap(it, 640) } }
                if (bitmap != null) {
                    androidx.compose.foundation.Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "登录二维码",
                        modifier = Modifier
                            .size(220.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .padding(10.dp),
                    )
                } else {
                    Box(
                        Modifier
                            .size(220.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) { Text("…") }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "登录态只保存在本机,不登录也能正常使用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            if (expired) {
                Button(onClick = { refreshTick++ }) { Text("刷新二维码") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 用 zxing 把登录链接生成二维码 Bitmap(黑白,留边距) */
private fun makeQrBitmap(content: String, size: Int): android.graphics.Bitmap? = runCatching {
    val hints = mapOf(
        com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8",
        com.google.zxing.EncodeHintType.MARGIN to 1,
    )
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
        content, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints,
    )
    val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
    for (x in 0 until size) {
        for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    bmp
}.getOrNull()
