package io.github.ccch1mneyyy.dsh_app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings

/**
 * 「小米通知岛」样式：HyperOS 焦点通知 / 超级岛。手写 `miui.focus.param` 参数（见
 * [MiIslandTemplate]），严格照 [XiaomiFocus] 已验证可用的 Bundle 结构 / key 名，不引任何第三方库。
 *
 * 紧凑区（ticker / AOD / 大岛有/无进度态）只用随状态变化的短词（[chip]）；展开 baseInfo 与普通
 * 通知仍用完整标题和正文。`islandFirstFloat` / `enableFloat` 由 [autoExpand]（默认 false）同时控制，
 * 两种值都保留 `param_island.bigIslandArea` 供手动展开；无 outer-glow。
 *
 * 操控按钮：调用方（LiveActivity）从**本机当前任务**构造不可变的 [controls]（pause/继续 或 stop，
 * 仅两个），本类既 `addAction` 到普通通知，又在焦点 extras 里按确切的 HyperOS wire 写入
 * `miui.focus.actions` Bundle（key→[Notification.Action]）+ `textButton`（仅手动展开可见），两者用
 * 同一批 key、同序、各一份，不重复、不露在小岛。绝不接受来自 Dart 的 PendingIntent/URI/授权动作：
 * MethodChannel（[MiIslandPlugin]）不传这些参数，只有本机原生调用能提供。
 *
 * 与 [XiaomiFocus] 用同一套 extras，但发自己的一条通知（channel [CHANNEL_ID]）。降级：非小米 /
 * 非 HyperOS / 无焦点权限（[XiaomiFocus.allowed] 为假）时不附加岛 extras；普通通知（含按钮）照常。
 *
 * 由 LiveActivity 在用户选择小米岛样式后发布；它与旧样式共用同一份手机任务快照，
 * 而不是由 Flutter 和原生各自投递同一条通知。
 */
object MiIslandNotifier {

    /** 独立通道，与 [LiveActivity.CHANNEL] / ChatNotifier 分开，用户可单独静音。 */
    const val CHANNEL_ID = "dsh-mi-island"

    /** `miui.focus.actions` Bundle key (FocusNotification.buildBundle attaches it; see MiIslandTemplate). */
    private val EXTRA_ACTIONS = MiIslandTemplate.ACTIONS_KEY

    fun show(
        context: Context,
        id: String,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
        autoExpand: Boolean = false,
        controls: List<Pair<String, Notification.Action>> = emptyList(),
        contentIntent: PendingIntent? = null,
        publicVersion: Notification? = null,
        timeoutMs: Long = 0L,
    ) = post(context, id, title, content, chip, progressPercent, ongoing, autoExpand, controls, contentIntent, publicVersion, timeoutMs)

    fun update(
        context: Context,
        id: String,
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
        autoExpand: Boolean = false,
        controls: List<Pair<String, Notification.Action>> = emptyList(),
        contentIntent: PendingIntent? = null,
        publicVersion: Notification? = null,
        timeoutMs: Long = 0L,
    ) = post(context, id, title, content, chip, progressPercent, ongoing, autoExpand, controls, contentIntent, publicVersion, timeoutMs)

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
        autoExpand: Boolean,
        controls: List<Pair<String, Notification.Action>>,
        contentIntent: PendingIntent?,
        publicVersion: Notification?,
        timeoutMs: Long,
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
        contentIntent?.let(builder::setContentIntent)
        publicVersion?.let(builder::setPublicVersion)
        // The ordinary notification gets the same buttons (once each).
        controls.forEach { (_, action) -> builder.addAction(action) }
        when {
            progressPercent != null && progressPercent >= 0 && ongoing ->
                builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
            ongoing -> builder.setProgress(0, 0, true)
        }
        // The caller's timeout wins; otherwise a finished state (not ongoing) fades like the live activity.
        if (timeoutMs > 0L) builder.setTimeoutAfter(timeoutMs) else if (!ongoing) builder.setTimeoutAfter(15_000L)
        if (XiaomiFocus.allowed(context)) {
            builder.addExtras(islandExtras(context, title, content, chip, progressPercent, ongoing, autoExpand, controls))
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
        autoExpand: Boolean,
        controls: List<Pair<String, Notification.Action>>,
    ): Bundle {
        val icon = Icon.createWithResource(context, R.drawable.ic_stat_dsh)
        val focusActions = controls.map { FocusAction(it.first, it.second.title?.toString().orEmpty()) }
        return Bundle().apply {
            putString(XiaomiFocus.EXTRA_PARAM, MiIslandTemplate.json(title, content, chip, progressPercent, ongoing, autoExpand, focusActions))
            putBundle(XiaomiFocus.EXTRA_PICS, Bundle().apply { putParcelable(MiIslandTemplate.PIC_KEY, icon) })
            if (controls.isNotEmpty()) {
                // The exact HyperOS wire: miui.focus.actions = { actionKey -> Notification.Action }.
                putBundle(EXTRA_ACTIONS, Bundle().apply { controls.forEach { (key, action) -> putParcelable(key, action) } })
            }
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
