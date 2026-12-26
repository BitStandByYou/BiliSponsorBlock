package io.github.bitstandbyyou.bilisb.sponsor

import io.github.bitstandbyyou.bilisb.model.SponsorCategories
import io.github.bitstandbyyou.bilisb.model.SponsorSegment

object SkipDecision {
    // 对应 APK 命中检测的提前量:进度回调到片段起点前一小段就触发,避免漏跳。
    private const val LOOKAHEAD_MS = 250L

    /**
     * 手动 seek 落点判定的起点前放宽量。
     *
     * 用户把进度条拖到片段开始前「一点」也是想看完这段（需求原话），
     * 这段窗口内的落点按「落入该片段」处理，同样抑制本次自动跳过。
     * 只用于手动 seek 的落点判定，不参与正常播放的命中判定。
     */
    const val MANUAL_SEEK_LEAD_IN_MS = 3_000L

    // 对应 APK `an.d()` = highlight/poi 分类,只标记不自动跳过。
    private val highlightCategory = SponsorCategories.POI_HIGHLIGHT

    /**
     * 找当前位置命中的可跳过片段(自动跳过与手动跳过共用)。
     *
     * 区间语义保持**半开区间**:`[startMs - LOOKAHEAD_MS, endMs)`。
     * 即 position 恰好等于 endMs 时**不再**命中(片段已走完,不该再回跳)。
     *
     * 防御(网络层已经过滤过一遍,这里是最后一道):
     *   - `durationMs <= 0`(时长未知)时不做任何判定,返回 null;
     *   - 片段 `endMs <= startMs`(零长/逆序)直接跳过;
     *   - `positionMs` 先夹到 `[0, durationMs]` 再判定,避免宿主给出越界位置时误命中。
     *
     * @param minDurationMs 最小片段时长。短于此值的片段被过滤掉(避免对 1-2 秒的微小片段
     *                      跳转造成画面抖动);0 表示不过滤。
     */
    fun findActiveSkipSegment(
        positionMs: Long,
        segments: List<SponsorSegment>,
        minDurationMs: Long = 0L,
        durationMs: Long = Long.MAX_VALUE,
    ): SponsorSegment? {
        if (durationMs <= 0L) return null
        val position = positionMs.coerceIn(0L, durationMs)
        return segments.firstOrNull { segment ->
            segment.actionType == "skip" &&
                segment.category != highlightCategory &&
                hasValidRange(segment) &&
                (segment.endMs - segment.startMs) >= minDurationMs &&
                position >= segment.startMs - LOOKAHEAD_MS &&
                position < segment.endMs
        }
    }

    /**
     * 找当前位置命中的、需要静音(actionType=mute)的片段。
     *
     * 与 skip 不同,mute 片段不跳转,只在区间内静音(区间语义同上,半开)。
     * 同样应用 [minDurationMs] 过滤与 [findActiveSkipSegment] 的边界防御。
     */
    fun findActiveMuteSegment(
        positionMs: Long,
        segments: List<SponsorSegment>,
        minDurationMs: Long = 0L,
        durationMs: Long = Long.MAX_VALUE,
    ): SponsorSegment? {
        if (durationMs <= 0L) return null
        val position = positionMs.coerceIn(0L, durationMs)
        return segments.firstOrNull { segment ->
            segment.actionType == "mute" &&
                hasValidRange(segment) &&
                (segment.endMs - segment.startMs) >= minDurationMs &&
                position >= segment.startMs - LOOKAHEAD_MS &&
                position < segment.endMs
        }
    }

    /**
     * 找手动 seek 落点对应的可跳过片段（用于「手动拉回后不重复跳过」）。
     *
     * 区间为 `[startMs - leadInMs, endMs)`：落点在片段内、或片段开始前一小段，
     * 都算落入该片段。与 [findActiveSkipSegment] 的区别是起点前放宽量更大，
     * 且不受 [LOOKAHEAD_MS] 限制。
     */
    fun findSkipSegmentForManualSeek(
        positionMs: Long,
        segments: List<SponsorSegment>,
        durationMs: Long = Long.MAX_VALUE,
        leadInMs: Long = MANUAL_SEEK_LEAD_IN_MS,
    ): SponsorSegment? {
        val position = if (durationMs <= 0L) {
            positionMs.coerceAtLeast(0L)
        } else {
            positionMs.coerceIn(0L, durationMs)
        }
        return segments.firstOrNull { segment ->
            segment.actionType == "skip" &&
                segment.category != highlightCategory &&
                hasValidRange(segment) &&
                position >= segment.startMs - leadInMs &&
                position < segment.endMs
        }
    }

    /** 片段区间本身是否可用:起点非负、终点严格大于起点。 */
    private fun hasValidRange(segment: SponsorSegment): Boolean {
        val start = segment.startMs
        val end = segment.endMs
        return start >= 0L && end > start
    }
}
