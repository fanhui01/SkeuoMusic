package com.skeuo.music.api

import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Tasks

/** 红心状态（登录用户的"我喜欢的音乐"曲目集合），乐观更新 + 失败回滚 */
object Likes {

    val ids = HashSet<Long>()
    var loaded = false
        private set
    private var loading = false

    fun ensure() {
        if (loading) return
        if (loaded) return
        val uid = Prefs.uid
        if (uid <= 0 || !Prefs.logged) {
            loaded = true
            return
        }
        loading = true
        Tasks.then(
            work = { Api.likedIds(uid) },
            ok = { set ->
                // null = 拉取失败：不要清空已有红心，也不要标记 loaded，下次还会重试
                if (set != null) {
                    ids.clear()
                    ids.addAll(set)
                    loaded = true
                }
                loading = false
            },
            fail = {
                // 不能再把 loaded 置 true：否则整个会话的红心都被当成“未红心”
                loading = false
            }
        )
    }

    fun isLiked(songId: Long): Boolean = ids.contains(songId)

    fun reset() {
        ids.clear()
        loaded = false
        loading = false
    }

    /** 切换红心：先本地生效，接口失败再回滚 */
    fun toggle(songId: Long, done: (Boolean) -> Unit) {
        val target = !ids.contains(songId)
        if (target) ids.add(songId) else ids.remove(songId)
        Tasks.then(
            work = { Api.like(songId, target) },
            ok = { ok ->
                if (!ok) rollback(songId, target)
                done(ok)
            },
            fail = {
                rollback(songId, target)
                done(false)
            }
        )
    }

    private fun rollback(songId: Long, target: Boolean) {
        if (target) ids.remove(songId) else ids.add(songId)
    }
}
