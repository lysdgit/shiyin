package com.shiyin.player

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.shiyin.player.bili.BiliAuth
import com.shiyin.player.data.AppStore
import com.shiyin.player.data.PlayHistory
import com.shiyin.player.jiehui.MusicSources
import com.shiyin.player.player.PlayerBus
import com.shiyin.player.ui.ShiyinApp
import com.shiyin.player.util.CrashLog

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        // 状态栏/导航栏样式跟随应用主题(设置页可切换)
        val dark = AppStore.settings.value.theme != "light"
        enableEdgeToEdge(
            statusBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                             else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                             else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        AppStore.load(this)
        BiliAuth.init(this)
        PlayHistory.load(this)
        MusicSources.init(this)
        MusicSources.preUnlockBodian()
        PlayerBus.connect(this)
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleOpenPlayer(intent)
        setContent { ShiyinApp() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenPlayer(intent)
    }

    /** 通知栏点击进来:通知 UI 切到播放页(singleTask,冷启动与后台唤回都走这里) */
    private fun handleOpenPlayer(intent: Intent?) {
        if (intent?.getBooleanExtra(PlayerBus.EXTRA_OPEN_PLAYER, false) == true) {
            PlayerBus.openPlayerRequest.value++
            intent.removeExtra(PlayerBus.EXTRA_OPEN_PLAYER)
        }
    }

    override fun onDestroy() {
        PlayerBus.disconnect()
        super.onDestroy()
    }
}
