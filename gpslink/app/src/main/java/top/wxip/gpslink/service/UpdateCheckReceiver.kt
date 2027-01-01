package top.wxip.gpslink.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import top.wxip.gpslink.MainActivity
import top.wxip.gpslink.R
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.UpdateChecker
import kotlin.concurrent.thread

/**
 * 后台定时检查更新 + 系统通知提醒。
 *
 * 通过 AlarmManager 每小时做一次不精确唤醒（无需 App 在前台/后台运行；App 每次启动与开机时重新登记），
 * 发现比当前更新且未被用户跳过的版本时发一条通知，点击通知打开 App 并自动弹出更新对话框（立即更新 / 跳过此版本 / 稍后）。
 * 同一版本只通知一次（notified_tag 去重），用户点「跳过此版本」后该版本不再提醒，新版本发布后会再次提醒。
 */
class UpdateCheckReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_CHECK = "top.wxip.gpslink.action.UPDATE_CHECK"
        const val CHANNEL_ID = "gpslink_update"
        const val NOTIF_ID = 1003
        const val EXTRA_OPEN_UPDATE = "open_update"
        private const val ALARM_REQUEST = 1003
        private const val OPEN_REQUEST = 1004
        /** 后台检查间隔：1 小时（不精确闹钟，Doze 下系统会合并延后，正常车机/手机可及时收到） */
        const val INTERVAL_MS = 60 * 60 * 1000L

        /** 安排周期检查（幂等；每次 App 启动、开机、安装更新后调用） */
        fun schedule(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = PendingIntent.getBroadcast(
                    ctx, ALARM_REQUEST,
                    Intent(ctx, UpdateCheckReceiver::class.java).setAction(ACTION_CHECK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                // 首次检查放在 10 分钟后，之后每小时一次；用不精确重复闹钟，免精确闹钟权限
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + 10 * 60 * 1000L,
                    INTERVAL_MS,
                    pi
                )
            } catch (_: Throwable) {
            }
        }

        /** 取消周期检查（卸载/关闭时无需，保留给测试或将来开关用） */
        fun cancel(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = PendingIntent.getBroadcast(
                    ctx, ALARM_REQUEST,
                    Intent(ctx, UpdateCheckReceiver::class.java).setAction(ACTION_CHECK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.cancel(pi)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        val app = context.applicationContext
        thread {
            try {
                val r = UpdateChecker.fetch(app)
                if (!r.ok) return@thread
                if (!r.needUpdate) {
                    // 用户已跳过该版本或已是最新：撤掉可能还在通知栏的旧提醒
                    if (UpdateChecker.lastNotifiedTag(app) == r.tag) {
                        try {
                            NotificationManagerCompat.from(app).cancel(NOTIF_ID)
                        } catch (_: Throwable) {
                        }
                    }
                    return@thread
                }
                // 同一版本只提醒一次，避免每小时重复打扰
                if (UpdateChecker.lastNotifiedTag(app) == r.tag) return@thread
                UpdateChecker.markNotified(app, r.tag)
                notifyNewVersion(app, r.tag, r.latest, r.current)
                LinkBus.log("后台检测到新版本 ${r.tag}（当前 v${r.current}），已发通知提醒")
            } catch (_: Throwable) {
            } finally {
                try {
                    pending.finish()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun notifyNewVersion(ctx: Context, tag: String, latest: String, cur: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val ch = NotificationChannel(
                    CHANNEL_ID, "版本更新提醒", NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "发现 GNSS Link 新版本时提醒"
                    setShowBadge(true)
                }
                nm.createNotificationChannel(ch)
            }
            val open = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_OPEN_UPDATE, true)
            }
            val pi = PendingIntent.getActivity(
                ctx, OPEN_REQUEST, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_link)
                .setContentTitle("发现新版本 $tag")
                .setContentText("当前 v$cur，点击查看更新内容并选择立即更新或跳过")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .build()
            NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n)
        } catch (_: Throwable) {
        }
    }
}
