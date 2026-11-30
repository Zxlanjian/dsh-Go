package io.github.ccch1mneyyy.dsh_app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings

/**
 * 「小米通知岛」样式：HyperOS 焦点通知 / 超级岛。移植自 InstallerX-Revived 的
 * `MiIslandNotificationBuilder` 的岛布局，但**手写** `miui.focus.param` 参数（见
 * [MiIslandTemplate]）——严格照 [XiaomiFocus] 已验证可用的 Bundle 结构 / key 名，不引任何
 * 第三方库。
 *
 * 紧凑区（ticker / AOD / 大岛有/无进度态）只用随状态变化的短词（[chip]，来自实时活动的
 * 本地化短词），不用完整会话标题；展开的 baseInfo 与普通通知仍用完整标题和正文。
 *
 * 与 [XiaomiFocus] 用同一套 extras（[XiaomiFocus.EXTRA_PARAM] + [XiaomiFocus.EXTRA_PICS]），
 * 但发自己的一条通知（channel [CHANNEL_ID]）。降级：非小米 / 非 HyperOS / 无焦点权限
 * （[XiaomiFocus.allowed] 为假）时不附加岛 extras，普通进度通知照常显示。
 *
 * 默认由 Dart `MiIsland.enabled = false` 关闭；用户在「设置›通知」打开「小米岛样式（HyperOS）」
 * 后，才由 `notifyChannel.live()` 触发。
 */
object MiIslandNotifier {

    /** 独立通道，与 [LiveActivity.CHANNEL] / ChatNotifier 分开，用户可单独静音。 */
    const val CHANNEL_ID = "dsh-mi-island"

    fun show(
        context: Context,
        id: String,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ) = post(context, id, title, content, chip, progressPercent, ongoing)

    fun update(
        context: Context,
        id: String,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ) = post(context, id, title, content, chip, progressPercent, ongoing)

    fun hide(context: Context, id: String) {
        nm(context).cancel(id, idOf(id))
    }

    private fun post(
        context: Context,
        id: String,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ) {
        ensureChannel(context)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setLargeIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
            // The ordinary notification keeps the full title and line.
            .setContentTitle(title)
            .setContentText(content.ifEmpty { null })
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setCategory(if (ongoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false)
        when {
            progressPercent != null && progressPercent >= 0 && ongoing ->
                builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
            ongoing -> builder.setProgress(0, 0, true)
        }
        // A finished state (done / failed) is not ongoing: let it fade like the live activity does.
        if (!ongoing) builder.setTimeoutAfter(15_000L)
        if (XiaomiFocus.allowed(context)) {
            builder.addExtras(islandExtras(context, title, content, chip, progressPercent, ongoing))
        }
        nm(context).notify(id, idOf(id), builder.build())
    }

    /** The focus-island extras, hand-written the same way [XiaomiFocus.apply] does it. */
    private fun islandExtras(
        context: Context,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ): Bundle {
        val icon = Icon.createWithResource(context, R.drawable.ic_stat_dsh)
        return Bundle().apply {
            putString(XiaomiFocus.EXTRA_PARAM, MiIslandTemplate.json(title, content, chip, progressPercent, ongoing))
            putBundle(XiaomiFocus.EXTRA_PICS, Bundle().apply { putParcelable(MiIslandTemplate.PIC_KEY, icon) })
        }
    }

    private fun ensureChannel(context: Context) {
        val nm = nm(context)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                AppStrings.get(context, R.string.mi_island_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = AppStrings.get(context, R.string.mi_island_channel_description)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun nm(context: Context) =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun idOf(id: String): Int = id.hashCode().takeIf { it != 0 } ?: 1
}
