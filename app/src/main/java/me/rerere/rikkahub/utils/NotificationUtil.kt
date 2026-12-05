package me.rerere.rikkahub.utils

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.R

/**
 * 通知构建器的配置 DSL
 */
class NotificationConfig {
    var title: String = ""
    var content: String = ""
    var subText: String? = null
    var smallIcon: Int = R.drawable.ic_stat_rikkahub
    var autoCancel: Boolean = false
    var ongoing: Boolean = false
    var onlyAlertOnce: Boolean = false
    var category: String? = null
    var visibility: Int = NotificationCompat.VISIBILITY_PRIVATE
    var contentIntent: PendingIntent? = null
    var useBigTextStyle: Boolean = false

    /** U2 - a picture under the text (an approval's spot on the screen). */
    var bigPicture: android.graphics.Bitmap? = null

    /**
     * Lock-screen discipline: when set, the system renders THIS title /
     * content instead of the real ones on a locked device (setPublicVersion).
     */
    var publicTitle: String? = null
    var publicContent: String? = null

    /**
     * Optional notification actions (reply inputs etc.). Empty for every pre-existing
     * caller - the field is append-only, so adding it changed no shipped notification.
     */
    var actions: List<NotificationCompat.Action> = emptyList()

    /** No sound or vibration (setSilent); false for every pre-existing caller. */
    var silent: Boolean = false

    // Live Update 相关
    var requestPromotedOngoing: Boolean = false
    var shortCriticalText: String? = null

    // Live Updates round (Android 16): progress-centric style. When set on SDK 36+,
    // replaces the big-text style with a progress bar / Now Bar ring.
    var progress: NotificationProgressSpec? = null

    // 默认通知效果
    var useDefaults: Boolean = false
}

/**
 * Live-Updates (Android 16) progress spec for [NotificationConfig.progress]:
 * a determinate [percent] (0..100, clamped) or an indeterminate bar, plus optional
 * segment ticks (one color per segment; used to show generation stages).
 */
class NotificationProgressSpec(
    val percent: Int? = null,
    val segmentColors: List<Int> = emptyList(),
)

object NotificationUtil {

    /**
     * 检查是否有通知权限
     */
    fun hasNotificationPermission(context: Context): Boolean {
        return ActivityCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 使用 DSL 风格创建并发送通知
     *
     * @param context 上下文
     * @param channelId 通知渠道 ID
     * @param notificationId 通知 ID
     * @param config 通知配置 lambda
     * @return 是否成功发送
     */
    @SuppressLint("MissingPermission")
    fun notify(
        context: Context,
        channelId: String,
        notificationId: Int,
        tag: String? = null,
        config: NotificationConfig.() -> Unit
    ): Boolean {
        if (!hasNotificationPermission(context)) {
            return false
        }

        val notificationConfig = NotificationConfig().apply(config)
        val notification = buildNotification(context, channelId, notificationConfig)

        // A null tag keeps the historical untagged behavior for every
        // pre-existing caller.
        NotificationManagerCompat.from(context).notify(tag, notificationId, notification.build())
        return true
    }

    /**
     * 构建通知
     */
    fun buildNotification(
        context: Context,
        channelId: String,
        config: NotificationConfig
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, channelId).apply {
            setContentTitle(config.title)
            setContentText(config.content)
            setSmallIcon(config.smallIcon)
            setAutoCancel(config.autoCancel)
            setOngoing(config.ongoing)
            setOnlyAlertOnce(config.onlyAlertOnce)
            if (config.silent) setSilent(true)
            setVisibility(config.visibility)

            config.subText?.let { setSubText(it) }
            config.category?.let { setCategory(it) }
            config.contentIntent?.let { setContentIntent(it) }
            config.actions.forEach { addAction(it) }

            if (config.useBigTextStyle) {
                setStyle(NotificationCompat.BigTextStyle().bigText(config.content))
            }
            config.bigPicture?.let { picture ->
                setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).setSummaryText(config.content))
            }

            // The locked-device variant replaces sender + snippet.
            if (config.publicContent != null) {
                setPublicVersion(
                    NotificationCompat.Builder(context, channelId)
                        .setContentTitle(config.publicTitle ?: config.title)
                        .setContentText(config.publicContent)
                        .setSmallIcon(config.smallIcon)
                        .build(),
                )
            }

            // Live Updates (Android 16) - progress-centric style. Replaces the big-text
            // style on API 36+; below 36 the promoted-ongoing chip path applies unchanged.
            config.progress?.let { spec ->
                if (Build.VERSION.SDK_INT >= 36) {
                    val style = NotificationCompat.ProgressStyle()
                    if (spec.percent != null) {
                        style.setProgress(spec.percent.coerceIn(0, 100))
                    } else {
                        style.setProgressIndeterminate(true)
                    }
                    if (spec.segmentColors.size > 1) {
                        style.setProgressSegments(
                            spec.segmentColors.mapIndexed { index, color ->
                                NotificationCompat.ProgressStyle.Segment(
                                    (100 / spec.segmentColors.size).coerceAtLeast(1)
                                ).setColor(color).setId(index)
                            }
                        )
                    }
                    setStyle(style)
                }
            }

            if (config.useDefaults) {
                setDefaults(NotificationCompat.DEFAULT_ALL)
            }

            // Android 15+ Live Update 支持
            if (config.requestPromotedOngoing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                setRequestPromotedOngoing(true)
            }

            // Android 16+ 状态栏 chip 文本
            if (config.shortCriticalText != null && Build.VERSION.SDK_INT >= 36) {
                setShortCriticalText(config.shortCriticalText!!)
            }
        }
    }

    /**
     * 取消通知
     */
    fun cancel(context: Context, notificationId: Int, tag: String? = null) {
        NotificationManagerCompat.from(context).cancel(tag, notificationId)
    }

    /**
     * 取消所有通知
     */
    fun cancelAll(context: Context) {
        NotificationManagerCompat.from(context).cancelAll()
    }
}

/**
 * Context 扩展函数，简化通知发送
 */
fun Context.sendNotification(
    channelId: String,
    notificationId: Int,
    tag: String? = null,
    config: NotificationConfig.() -> Unit
): Boolean = NotificationUtil.notify(this, channelId, notificationId, tag, config)

/**
 * Context 扩展函数，取消通知
 */
fun Context.cancelNotification(notificationId: Int, tag: String? = null) {
    NotificationUtil.cancel(this, notificationId, tag)
}
