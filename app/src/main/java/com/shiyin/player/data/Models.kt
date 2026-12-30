package com.shiyin.player.data

import kotlinx.serialization.Serializable

/** 分P引用(歌单内曲目的精确 cid) */
@Serializable
data class PageRef(val p: Int, val part: String, val duration: Int = 0, val cid: Long)

/**
 * 统一条目模型 —— 搜索结果、歌单曲目、队列条目共用。
 * 对应网页版 slimTrack 语义(bilimusic_pl_v2 / bilimusic_galbums_v2)。
 */
@Serializable
data class Track(
    val source: String = "bilibili", // bilibili / jiehui(旧 JSON 无此字段,默认 B站)
    val songId: Long? = null, // 在线(音乐平台)歌曲 id,仅 source=jiehui 时有值
    val bvid: String? = null,
    val aid: Long? = null,
    val p: Int = 1,
    val title: String = "",
    val author: String = "",
    val cover: String? = null,
    val duration: Int = 0,
    val pagesCount: Int = 1,
    val cid: Long? = null,
    val pages: List<PageRef>? = null,
    val play: Long = 0,
    val pubdate: Long = 0,
    val albumId: Long? = null, // 在线专辑 id(旧 JSON 无此字段),封面兜底查专辑图用
) {
    val isJiehui: Boolean
        get() = source == "jiehui"

    /** 队列/歌单去重键:B站同网页版 bvid+":p"+p;在线用歌曲 id */
    val key: String
        get() = if (isJiehui) "jiehui:${songId ?: 0}" else (bvid ?: "av${aid ?: 0}") + ":p" + p

    /** 带完整分P表的多P条目(整视频) */
    val isMultiP: Boolean
        get() = !isJiehui && pagesCount > 1 && pages != null

    fun hasRef(): Boolean = if (isJiehui) songId != null else bvid != null || aid != null
}

/** 一行歌词/字幕(毫秒时间轴,B站CC字幕与在线歌词共用) */
data class LyricLine(val fromMs: Long, val toMs: Long, val text: String)

/** 歌词/字幕质量:FULL=首选来源完整结果;DEGRADED=降级来源(短 TTL,到期重试升级);EMPTY=无结果(负缓存) */
enum class LyricQuality { FULL, DEGRADED, EMPTY }

/**
 * 一条可选歌词/字幕轨道:B站 id=lan(ai-zh/zh-CN/en…),label=lan_doc;
 * 在线 id=original/translation/roma,label=原文/翻译/罗马音。
 */
data class LyricTrack(val id: String, val label: String, val lines: List<LyricLine>)

/** 带来源/质量的歌词结果,供 LyricsStore 决定缓存 TTL,降级结果不能永久缓存 */
data class LyricResult(
    val lines: List<LyricLine>,
    val quality: LyricQuality,
    val source: String,
    /** 全部可用轨道(供全屏页右上角切换);lines 为默认轨道正文 */
    val tracks: List<LyricTrack> = emptyList(),
    val defaultTrackId: String? = null,
) {
    companion object {
        val EMPTY = LyricResult(emptyList(), LyricQuality.EMPTY, "none")
    }
}

/** 歌单 */
@Serializable
data class Galbum(
    val id: String,
    var title: String,
    var author: String = "我的歌单",
    var cover: String? = null,
    var visibility: String = "private",
    val tracks: MutableList<Track> = mutableListOf(),
)

/** 设置(对应网页版 settings_v1,buvid 一并持久化减少请求) */
@Serializable
data class Settings(
    var source: String = "bilibili", // 搜索音源:bilibili / jiehui(在线音乐)
    var quality: String = "high", // low / standard / high / lossless(在线对应 128K / 192K / 320K / 无损;B站无损取最高码率)
    var speed: Float = 1f,
    var theme: String = "dark", // dark / light
    var glassAlpha: Float = 0.65f,  // 玻璃面不透明度(默认 0.65;设置页可调 0~100)
    var glassBlur: Float = 0f,      // 模糊半径(dp;用户实测 0 最舒服)
    var damp: Float = 0.75f,        // 滑块动画过冲(1.0 = 无过冲,越小越弹)
    var stiff: Float = 200f,        // 滑块动画速度(越大越快)
    var stretchK: Float = 0.22f,    // 拖拽拉伸系数(0 = 不形变)
    var iconZoom: Float = 0.16f,    // tab 图标随滑块靠近的放大倍率
    var listRowCard: Boolean = true,
    var showLyrics: Boolean = false, // 播放页显示歌词(B站CC字幕/在线歌词) // 列表行淡色卡片底(给底栏玻璃提供大块材料,增强效果可见度)
    var hideBiliProfile: Boolean = false, // 设置页隐藏B站登录头像/昵称/UID
    var buvid3: String? = null,
    var buvid4: String? = null,
)

/** 播放队列状态 */
@Serializable
data class QueueState(
    val tracks: List<Track> = emptyList(),
    val index: Int = -1,
    val mode: String = "loop", // loop / one
)
