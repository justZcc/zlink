package com.zlink.android.shell

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/**
 * 任务完成/失败的本地提醒。
 *
 * 只在 App 处于后台时发通知；同一任务同一状态只提醒一次（用 updatedAt 去重）。
 * 声音 + 震动由通知渠道显式指定（渠道属性创建后不可改，所以用 v2）。
 */
object TaskNotifier {

    private const val CHANNEL_ID = "zlink_task_v3"
    private const val LEGACY_CHANNEL_ID = "zlink_task"
    private const val LEGACY_CHANNEL_V2 = "zlink_task_v2"
    private const val PREFS = "zlink_task_state"
    private const val KEY_LAST = "last_notified"
    private const val KEY_ENABLED = "alerts_enabled"

    /** 由 ShellActivity 维护，避免用户正在看页面时还弹通知。 */
    @Volatile
    var appInForeground: Boolean = false

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // 渠道属性创建后不可修改，旧渠道直接删掉，避免用户看到多个“任务提醒”
        runCatching {
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            manager.deleteNotificationChannel(LEGACY_CHANNEL_V2)
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        // 渠道本身不发声/不震动：由 App 自己播放，避开各 ROM 对渠道音的过滤
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "任务提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "任务完成或中断时提醒"
                enableVibration(false)
                setSound(null, null)
                enableLights(true)
            }
        )
    }

    /** 自己播放提示音 + 震动，保证各 ROM 行为一致。 */
    private fun playAlert(context: Context) {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(context, uri)?.play()
        }
        vibrate(context)
    }

    /** 单独震动，便于排查（也用于测试入口）。 */
    fun vibrate(context: Context) {
        runCatching {
            val effect = VibrationEffect.createOneShot(600, VibrationEffect.DEFAULT_AMPLITUDE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(VibratorManager::class.java)
                manager?.defaultVibrator?.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)?.vibrate(effect)
            }
        }
    }

    /** 调试用：直接发一条测试提醒，验证声音/震动链路。 */
    fun postTest(context: Context) {
        ensureChannel(context)
        val intent = Intent(context, ShellActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 3, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("测试提醒 · ZLink")
            .setContentText("如果你听到声音/感到震动，说明链路正常")
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setVibrate(longArrayOf(0, 250, 150, 250))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(9999, notification)
        }
        playAlert(context)
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** [payload] 来自注入脚本：{id,title,status,reason,updatedAt} */
    fun onTaskStatus(context: Context, payload: JSONObject) {
        if (!isEnabled(context)) return
        val id = payload.optString("id")
        val rawTitle = payload.optString("title").trim()
        val status = payload.optString("status")
        val updatedAt = payload.optLong("updatedAt")
        if (id.isBlank() || status.isBlank()) return

        val terminal = status == "completed" || status == "failed" ||
            status == "error" || status == "cancelled" || status == "stopped"
        if (!terminal) return

        val key = "$id:$status:$updatedAt"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_LAST, null) == key) return
        prefs.edit().putString(KEY_LAST, key).apply()

        if (appInForeground) return

        ensureChannel(context)
        val intent = Intent(context, ShellActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val label = when (status) {
            "completed" -> "任务完成"
            "failed", "error" -> "任务失败"
            else -> "任务中断"
        }
        val title = if (rawTitle.isBlank()) "ZCode 任务" else rawTitle.take(40)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("$label · $title")
            .setContentText("ZLink")
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setVibrate(longArrayOf(0, 250, 150, 250))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(id.hashCode(), notification)
        }
        playAlert(context)
    }
}
