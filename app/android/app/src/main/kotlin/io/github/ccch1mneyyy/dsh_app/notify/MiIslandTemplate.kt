package io.github.ccch1mneyyy.dsh_app.notify

import io.github.ccch1mneyyy.dsh_app.phone.Json

/**
 * One manual-expand text button: the createAction key (put into the `miui.focus.actions` Bundle
 * by [MiIslandNotifier]) and its label. Pure data — no Android, so JVM tests can build it.
 */
internal data class FocusAction(val key: String, val title: String)

/**
 * The 「小米通知岛」 `miui.focus.param` template, built as plain data so JVM unit tests can cover
 * the contract without Android (see `MiIslandTemplateTest`). [MiIslandNotifier] wraps the result
 * into the notification's extras.
 *
 * Wire facts (read from `com.xzakota.hyper.notification:focus-api:1.4` sources.jar, not a dependency):
 *  - the param is `{"param_v2": …}` (FocusNotification.FocusTemplateFactory.V3 @SerialName);
 *  - `textButton` is a list of ActionInfo; with JSONUtils `explicitNulls = false`, a text button
 *    serialises to `{"action": "<createAction key>", "actionTitle": "<label>"}` (null fields dropped);
 *  - `createAction(key, action)` returns the key unchanged (no prefix) and stores `key -> Parcelable`
 *    into the `miui.focus.actions` Bundle that FocusNotification.buildBundle attaches.
 *
 * Layout:
 *  - compact areas — `ticker` / `aodTitle`, and the big island's `progressTextInfo` /
 *    `imageTextInfoRight` — show a **short state word** ([compactWord]); blank chip → [FALLBACK_WORD],
 *    the progress state shows a fixed percentage, never the body;
 *  - `islandFirstFloat` / `enableFloat` both follow [autoExpand] (default off); `param_island.bigIslandArea`
 *    is kept for either value so the person can always expand it by hand;
 *  - `textButton` appears only when [focusActions] is non-empty ([MiIslandNotifier] adds the matching
 *    `miui.focus.actions` Bundle so they are tappable);
 *  - the expanded `baseInfo` keeps the full title and line; no outer-glow field;
 *  - every cut lands on a code-point boundary (emoji / surrogate pairs never split).
 */
internal object MiIslandTemplate {

    /** `miui.focus.pic_icon`: the picture key the JSON references (== XiaomiFocus.PIC_ICON). */
    const val PIC_KEY = "miui.focus.pic_icon"

    /** The `miui.focus.actions` Bundle key FocusNotification.buildBundle attaches. */
    const val ACTIONS_KEY = "miui.focus.actions"

    /** The template's cap in UTF-8 bytes (== XiaomiFocus.PARAM_MAX_BYTES). */
    const val PARAM_MAX_BYTES = 3072

    /** The compact areas' width, in code points: fits the longest English chip ("Thinking" = 8). */
    const val ISLAND_CODE_POINTS = 8

    /** Shown when the chip is blank: a fixed brand word, never the (private) conversation title. */
    const val FALLBACK_WORD = "DSH"

    /** The compact word: the live state's short word, cut on a code-point boundary. Blank → [FALLBACK_WORD]. */
    fun compactWord(chip: String): String {
        val word = chip.trim().ifEmpty { FALLBACK_WORD }
        return takeCodePoints(word, ISLAND_CODE_POINTS)
    }

    /**
     * The JSON string, trimmed to [PARAM_MAX_BYTES] by shortening the (expanded) title / line, half
     * their code points at a time. The compact word and buttons are unaffected; no cut splits a
     * surrogate pair.
     */
    fun json(
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
        autoExpand: Boolean = false,
        focusActions: List<FocusAction> = emptyList(),
    ): String {
        var headline = title
        var line = content
        while (true) {
            val json = Json.write(params(headline, line, chip, progressPercent, ongoing, autoExpand, focusActions))
            if (json.toByteArray(Charsets.UTF_8).size <= PARAM_MAX_BYTES || (codePointCount(headline) <= 8 && line.isEmpty())) {
                return json
            }
            if (line.isNotEmpty()) line = takeCodePoints(line, codePointCount(line) / 2) else headline = takeCodePoints(headline, codePointCount(headline) / 2)
        }
    }

    /** The `param_v2` document. Pure data; [json] encodes it. */
    fun params(
        title: String,
        content: String,
        chip: String,
        progressPercent: Int?,
        ongoing: Boolean,
        autoExpand: Boolean = false,
        focusActions: List<FocusAction> = emptyList(),
    ): Map<String, Any?> {
        val word = compactWord(chip)
        val pic = mapOf("type" to 1, "pic" to PIC_KEY)
        val bigIslandArea = linkedMapOf<String, Any?>(
            // Left: the icon (what the task is), the same in both states.
            "imageTextInfoLeft" to mapOf("type" to 1, "picInfo" to pic),
        )
        if (progressPercent != null && progressPercent >= 0) {
            // Progress ring + the short word + a fixed percentage (never the variable body).
            val percent = progressPercent.coerceIn(0, 100)
            bigIslandArea["progressTextInfo"] = mapOf(
                "progressInfo" to mapOf("isCCW" to true, "progress" to percent),
                "textInfo" to mapOf("title" to word, "content" to "$percent%"),
            )
        } else {
            // No progress: a short right-hand word in place of the ring.
            bigIslandArea["imageTextInfoRight"] = mapOf("type" to 3, "textInfo" to mapOf("title" to word))
        }
        val paramV2 = linkedMapOf<String, Any?>(
            "protocol" to 1,
            "business" to "dsh_mi_island",
            "updatable" to ongoing,
            // Both floating behaviours follow autoExpand; bigIslandArea below lets the person expand by hand.
            "enableFloat" to autoExpand,
            "islandFirstFloat" to autoExpand,
            // Compact areas: the short state word, not the conversation title.
            "ticker" to word,
            "tickerPic" to PIC_KEY,
            "aodTitle" to word,
            "param_island" to mapOf(
                "islandProperty" to 1,
                "bigIslandArea" to bigIslandArea,
                "smallIslandArea" to mapOf("picInfo" to pic),
            ),
            // Expanded card: the full title and line stay here.
            "baseInfo" to mapOf("type" to 2, "title" to title, "content" to content.ifEmpty { " " }),
            "picInfo" to mapOf("type" to 1, "pic" to PIC_KEY, "picDark" to PIC_KEY),
        )
        if (focusActions.isNotEmpty()) {
            // Text buttons, visible when the person expands by hand. Fields match ActionInfo with
            // explicitNulls=false: only action (the createAction key) + actionTitle.
            paramV2["textButton"] = focusActions.map { mapOf("action" to it.key, "actionTitle" to it.title) }
        }
        return mapOf("param_v2" to paramV2)
    }

    /** Number of Unicode code points in [s]. */
    internal fun codePointCount(s: String): Int = s.codePointCount(0, s.length)

    /** The first [max] code points of [s], never splitting a surrogate pair. */
    internal fun takeCodePoints(s: String, max: Int): String {
        if (max <= 0) return ""
        var count = 0
        var end = 0
        var i = 0
        while (i < s.length && count < max) {
            i += Character.charCount(s.codePointAt(i))
            count++
            end = i
        }
        return s.substring(0, end)
    }
}
