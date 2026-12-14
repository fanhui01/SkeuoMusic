package com.skeuo.music.api

data class Song(
    val id: Long,
    val name: String,
    val artist: String,
    val album: String = "",
    val pic: String = "",
    val duration: Long = 0,
    /** 所属专辑 id（0 = 未知） */
    val albumId: Long = 0,
    /** 在专辑内的曲目序号（0 = 未知） */
    val trackNo: Int = 0,
    /** 最高可用音源：0 STD / 1 HQ / 2 SQ / 3 Hi-Res（未知按 3 处理） */
    val maxLevel: Int = 3,
    /** 每日推荐给的理由（"超 76% 人播放"之类），普通歌单为空 */
    val reason: String = "",
    /** 纯本地模式的播放源：content:// 或绝对路径；空串 = 在线歌曲 */
    val localUri: String = "",
    /** 匹配到的网易云歌曲 id（评论/歌词增强用，0 = 未匹配） */
    val neteaseId: Long = 0,
    /** 发行年份（4 位），按年份排序用 */
    val year: String = "",
    /** 本地专辑聚合键（"专辑名|专辑艺人"归一化后的值） */
    val albumKey: String = "",
    /** 同名 .lrc 文件的文本内容：纯本地模式离线歌词 */
    val localLyrics: String = ""
) {
    /** 是否本地文件。所有联网点都靠它短路，避免本地模式偷偷发请求 */
    val isLocal: Boolean get() = localUri.isNotEmpty()
}

data class Playlist(
    val id: Long,
    val name: String,
    val cover: String,
    val count: Int,
    val special: Int = 0,      // 5 = 我喜欢的音乐
    val creator: String = "",
    /** true = 网易云「每日推荐」置顶位（不是真实歌单，没有 id） */
    val daily: Boolean = false,
    /** 发行年份（4 位）：纯本地模式的专辑列表按它排序 */
    val year: String = ""
)

data class Comment(
    val id: Long,
    val user: String,
    val avatar: String,
    val content: String,
    val time: Long,
    val likes: Int
)

class ApiException(msg: String) : Exception(msg)
