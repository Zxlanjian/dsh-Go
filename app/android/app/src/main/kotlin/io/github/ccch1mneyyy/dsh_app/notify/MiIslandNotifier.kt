package io.github.ccch1mneyyy.dsh_app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.phone.Json

/**
 * 「小米通知岛」样式：HyperOS 焦点通知 / 超级岛。移植自 InstallerX-Revived 的
 * `MiIslandNotificationBuilder` 的岛布局，但**手写** `miui.focus.param` 参数——严格照
 * [XiaomiFocus] 已验证可用的 Bundle 结构 / key 名（`param_v2` / `param_island` /
 * `bigIslandArea` / `baseInfo` …），不引任何第三方库。
 *
 * 与 [XiaomiFocus] 用同一套 extras（[XiaomiFocus.EXTRA_PARAM] + [XiaomiFocus.EXTRA_PICS]），
 * 但发自己的一条通知（channel [CHANNEL_ID]）。降级：非小米 / 非 HyperOS / 无焦点权限
 * （[XiaomiFocus.allowed] 为假）时不附加岛 extras，普通进度通知照常由
 * setSmallIcon / setContentTitle / setContentText / setProgress 显示。
 *
 * 默认由 Dart `MiIsland.enabled = false` 关闭，不与 [LiveActivity] 双弹；用户在「设置›通知」
 * 打开「小米岛样式（HyperOS）」后，才由 `notifyChannel.live()` 触发。
 *
 * 注意：小岛文字区容得下约 4~6 个字，长文案由 [XiaomiFocus.PARAM_MAX_BYTES] 上限裁剪。
 */
object MiIslandNotifier {

    /** 独立通道，与 [LiveActivity.CHANNEL] / ChatNotifier 分开，用户可单独静音。 */
    const val CHANNEL_ID = "dsh-mi-island"

    /** 小岛 / 息屏标题的字数（与 [XiaomiFocus] 一致）。 */
    private const val ISLAND_CHARS = 6

    fun show(context: Context, id: String, title: String, content: String, progressPercent: Int?, ongoing: Boolean) =
        post(context, id, title, content, progressPercent, ongoing)

    fun update(context: Context, id: String, title: String, content: String, progressPercent: Int?, ongoing: Boolean) =
        post(context, id, title, content, progressPercent, ongoing)

    fun hide(context: Context, id: String) {
        nm(context).cancel(id, idOf(id))
    }

    private fun post(
        context: Context,
        id: String,
        title: String,
        content: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ) {
        ensureChannel(context)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setLargeIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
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
            builder.addExtras(islandExtras(context, title, content, progressPercent, ongoing))
        }
        nm(context).notify(id, idOf(id), builder.build())
    }

    /** The focus-island extras, hand-written the same way [XiaomiFocus.apply] does it. */
    private fun islandExtras(
        context: Context,
        title: String,
        content: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ): Bundle {
        val icon = Icon.createWithResource(context, R.drawable.ic_stat_dsh)
        var headline = title
        var line = content
        while (true) {
            val json = Json.write(paramJson(headline, line, progressPercent, ongoing))
            if (json.toByteArray(Charsets.UTF_8).size <= XiaomiFocus.PARAM_MAX_BYTES ||
                (headline.length <= 8 && line.isEmpty())
            ) {
                return Bundle().apply {
                    putString(XiaomiFocus.EXTRA_PARAM, json)
                    putBundle(XiaomiFocus.EXTRA_PICS, Bundle().apply { putParcelable(XiaomiFocus.PIC_ICON, icon) })
                }
            }
            if (line.isNotEmpty()) line = line.take(line.length / 2) else headline = headline.take(headline.length / 2)
        }
    }

    /**
     * The `miui.focus.param` JSON. Field names mirror XiaomiFocus (which mirrors the HyperOS
     * focus protocol): `param_island` / `bigIslandArea` / `imageTextInfoLeft` / `progressTextInfo` /
     * `imageTextInfoRight` / `smallIslandArea` / `baseInfo` / `picInfo`.
     */
    private fun paramJson(
        title: String,
        content: String,
        progressPercent: Int?,
        ongoing: Boolean,
    ): Map<String, Any?> {
        val pic = mapOf("type" to 1, "pic" to XiaomiFocus.PIC_ICON)
        val bigIslandArea = linkedMapOf<String, Any?>(
            // Left: the icon (what the running task is), like InstallerX's imageTextInfoLeft.
            "imageTextInfoLeft" to mapOf("type" to 1, "picInfo" to pic),
        )
        if (progressPercent != null && progressPercent >= 0) {
            // A progress ring + the title/line beside it.
            bigIslandArea["progressTextInfo"] = mapOf(
                "progressInfo" to mapOf("isCCW" to true, "progress" to progressPercent.coerceIn(0, 100)),
                "textInfo" to mapOf("title" to title, "content" to content.ifEmpty { " " }),
            )
        } else {
            // No progress: a short right-hand text in place of the ring.
            bigIslandArea["imageTextInfoRight"] = mapOf("type" to 3, "textInfo" to mapOf("title" to title))
        }
        return mapOf(
            "param_v2" to mapOf(
                "protocol" to 1,
                "business" to "dsh_mi_island",
                "updatable" to ongoing,
                "enableFloat" to true,
                "islandFirstFloat" to true,
                "ticker" to title,
                "tickerPic" to XiaomiFocus.PIC_ICON,
                "aodTitle" to title.take(ISLAND_CHARS),
                "outEffectSrc" to "outer_glow",
                "param_island" to mapOf(
                    "islandProperty" to 1,
                    "bigIslandArea" to bigIslandArea,
                    "smallIslandArea" to mapOf("picInfo" to pic),
                ),
                "baseInfo" to mapOf("type" to 2, "title" to title, "content" to content.ifEmpty { " " }),
                "picInfo" to mapOf("type" to 1, "pic" to XiaomiFocus.PIC_ICON, "picDark" to XiaomiFocus.PIC_ICON),
            ),
        )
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
