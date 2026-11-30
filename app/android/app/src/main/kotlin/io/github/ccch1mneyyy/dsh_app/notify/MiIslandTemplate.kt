package io.github.ccch1mneyyy.dsh_app.notify

import io.github.ccch1mneyyy.dsh_app.phone.Json

/**
 * The 「小米通知岛」 `miui.focus.param` template, built as plain data so JVM unit tests can cover
 * the contract without Android (see `MiIslandTemplateTest`). [MiIslandNotifier] wraps the result
 * into the notification's extras.
 *
 * Layout (mirrors XiaomiFocus, which mirrors the HyperOS focus protocol):
 *  - compact areas — `ticker` / `aodTitle`, and the big island's `progressTextInfo` /
 *    `imageTextInfoRight` — show a **short state word** ([compactWord], from the live activity's
 *    chip). A blank chip shows a fixed [FALLBACK_WORD], never the conversation title; the
 *    progress state shows a fixed percentage, never the variable body;
 *  - the expanded `baseInfo` and the ordinary notification keep the full title and line;
 *  - the outer-glow effect field is omitted entirely (never written, not even as an empty string);
 *  - every cut is on code-point boundaries, so an emoji / surrogate pair is never halved (the
 *    3072-byte trim included).
 */
internal object MiIslandTemplate {

    /** `miui.focus.pic_icon`: the picture key the JSON references (== XiaomiFocus.PIC_ICON). */
    const val PIC_KEY = "miui.focus.pic_icon"

    /** The template's cap in UTF-8 bytes (== XiaomiFocus.PARAM_MAX_BYTES). */
    const val PARAM_MAX_BYTES = 3072

    /** The compact areas' width, in code points: roomy enough for the longest English chip
     *  ("Thinking" = 8) without cutting it mid-word, and short for the 2~3-character Chinese chips. */
    const val ISLAND_CODE_POINTS = 8

    /** Shown when the chip is blank: a fixed brand word, never the (private) conversation title. */
    const val FALLBACK_WORD = "DSH"

    /** The compact word: the live state's short word, cut on a code-point boundary. Blank → [FALLBACK_WORD]. */
    fun compactWord(chip: String): String {
        val word = chip.trim().ifEmpty { FALLBACK_WORD }
        return takeCodePoints(word, ISLAND_CODE_POINTS)
    }

    /**
     * The JSON string, trimmed to [PARAM_MAX_BYTES] by shortening the (expanded) title / line,
     * half their code points at a time. The compact word is never shortened by this, and no cut
     * ever splits a surrogate pair.
     */
    fun json(title: String, content: String, chip: String, progressPercent: Int?, ongoing: Boolean): String {
        var headline = title
        var line = content
        while (true) {
            val json = Json.write(params(headline, line, chip, progressPercent, ongoing))
            if (json.toByteArray(Charsets.UTF_8).size <= PARAM_MAX_BYTES || (codePointCount(headline) <= 8 && line.isEmpty())) {
                return json
            }
            if (line.isNotEmpty()) line = takeCodePoints(line, codePointCount(line) / 2) else headline = takeCodePoints(headline, codePointCount(headline) / 2)
        }
    }

    /** The `param_v2` document. Pure data; [json] encodes it. */
    fun params(title: String, content: String, chip: String, progressPercent: Int?, ongoing: Boolean): Map<String, Any?> {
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
        return mapOf(
            "param_v2" to mapOf(
                "protocol" to 1,
                "business" to "dsh_mi_island",
                "updatable" to ongoing,
                "enableFloat" to true,
                "islandFirstFloat" to true,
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
            ),
        )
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
