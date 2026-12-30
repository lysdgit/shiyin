package com.shiyin.player.util

/**
 * 封面/头像图片 URL 统一升级 https:Android 默认禁 cleartext,
 * http 明文图(如音乐平台 detail 返回的 album.picUrl)会被 Coil/OkHttp 拦下不显示,
 * 而 B站/音乐平台图床都支持 https,直接换协议即可。
 *
 * 所有封面/头像的加载与下载入口(AsyncImage model、ImageRequest、
 * 原图查看/保存、媒体 artworkUri、头像入库)都应先过这里,不要再各写一份。
 *
 * 处理:
 * - 首尾空格先 trim(粘贴/旧存档里混入空格的地址)
 * - 协议相对地址 //host/path -> https://host/path
 * - http:// -> https://,协议头大小写不敏感(HTTP://、Http:// 都认)
 * - https:// 的大写协议头(HTTPS://)规范为小写,其余部分原样保留
 * - null/空白返回 null(AsyncImage model 为 null 时显示占位图)
 * - 其他形式(相对路径、data: 等)不乱改,只返回 trim 后的原值
 */
fun httpsImageUrl(url: String?): String? {
    val u = url?.trim().orEmpty()
    if (u.isEmpty()) return null
    return when {
        u.startsWith("//") -> "https:$u"
        u.startsWith("http://", ignoreCase = true) ->
            "https://" + u.substring("http://".length)
        u.startsWith("https://", ignoreCase = true) ->
            "https://" + u.substring("https://".length)
        else -> u
    }
}
