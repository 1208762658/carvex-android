package io.github.iamr0s.carvex.session

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager

/**
 * v156：只读观测。CarWith 的 AIDL notifyMusicProgress 在 866F 上从头到尾没被调用，
 * carlife_vehicle_music_info 的 progress 字段也恒为空（20180 日志：458 条 elapsed=false）。
 * 但车机按键能控制 CarWith 的音乐，说明它在系统里有一条活跃 MediaSession——
 * 那里带着真实的 position/duration/state，是唯一还能拿到的"实机进度"。
 * 此探针只读，不参与任何决策；任何异常一律吞掉，绝不允许影响主链路。
 */
internal object MediaSessionProbe {
    fun snapshot(ctx: Context): String = try {
        val manager = ctx.applicationContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        if (manager == null) "manager-null"
        else {
            val sessions = manager.getActiveSessions(null)
            if (sessions.isEmpty()) "none"
            else sessions.take(4).joinToString(" | ") { s ->
                val st = s.playbackState
                val dur = s.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: -1L
                "pkg=" + s.packageName +
                    " state=" + (st?.state ?: -1) +
                    " pos=" + (st?.position ?: -1L) +
                    " dur=" + dur +
                    " speed=" + (st?.playbackSpeed ?: 0f)
            }
        }
    } catch (t: Throwable) { "error:" + t.javaClass.simpleName + " " + (t.message ?: "") }
}
