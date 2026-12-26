package io.github.bitstandbyyou.bilisb.sponsor

import io.github.bitstandbyyou.bilisb.model.SponsorSegment

/**
 * 「手动拉回后不重复跳过」的片段级状态机。
 *
 * 所有状态按视频（`bvid:cid`）分桶，换视频 / 退出播放页时整体清掉。
 *
 * 每个片段两件事：
 *  - `everSkipped`：本次播放里这个片段被自动跳过过（日志里的 previouslySkipped）；
 *  - `suppressed`：用户手动 seek 落进这个片段，这次进入不再自动跳过；
 *  - `skippedThisEntry`：这次进入片段已经自动跳过，防止同一段路每帧重复 seek。
 *
 * 抑制不是永久的：进度自然离开片段窗口（`position >= endMs` 或回退到起点窗口之前）后清掉，
 * 之后正常播放再次进入（循环、或拉到更前面重播过来）会恢复自动跳过。
 *
 * 手动 seek 的落点由 [onManualSeekLanded] 登记：只抑制落点所在的那个片段，其它片段的
 * 抑制立即失效；落在片段之外则清空全部抑制。
 */
class SkipReturnTracker {
    private class SegmentState(
        val startMs: Long,
        val endMs: Long,
    ) {
        var everSkipped: Boolean = false
        var suppressed: Boolean = false
        var insideSeen: Boolean = false
        var suppressLogged: Boolean = false
        var suppressedAtMs: Long = 0L
        var skippedThisEntry: Boolean = false

        /** 旧行为（开关关闭）用的「本次播放已跳过」记账：整段视频内都不再重复跳过。 */
        var sessionSkipped: Boolean = false
    }

    private val statesByVideo = HashMap<String, MutableMap<String, SegmentState>>()

    @Synchronized
    fun clearVideo(videoKey: String) {
        statesByVideo.remove(videoKey)
    }

    @Synchronized
    fun clearAll() {
        statesByVideo.clear()
    }

    /** 只保留仍被某个播放上下文引用的视频桶。 */
    @Synchronized
    fun retainVideos(videoKeys: Set<String>) {
        statesByVideo.keys.retainAll(videoKeys)
    }

    /** 自动跳过成功后登记。 */
    @Synchronized
    fun markAutoSkipped(videoKey: String, segment: SponsorSegment) {
        val state = state(videoKey, segment)
        state.everSkipped = true
        state.skippedThisEntry = true
        state.sessionSkipped = true
        // 自动跳过是模块自己发起的 seek，不是用户手动拉回
        state.suppressed = false
        state.insideSeen = false
        state.suppressLogged = false
    }

    /** 这次「进入片段」里是否已经自动跳过（自动跳过的去重）。 */
    @Synchronized
    fun isSkippedThisEntry(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.skippedThisEntry == true

    /** 开关关闭时恢复旧行为：本次播放里该片段已经跳过过，就不再跳。 */
    @Synchronized
    fun isSessionSkipped(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.sessionSkipped == true

    /** 旧行为的「回退超过阈值清空已跳过集合」：只清本次播放的记账，保留 everSkipped。 */
    @Synchronized
    fun clearSessionSkipped(videoKey: String) {
        val states = statesByVideo[videoKey] ?: return
        for (state in states.values) {
            state.sessionSkipped = false
            state.skippedThisEntry = false
        }
    }

    @Synchronized
    fun isSuppressed(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.suppressed == true

    @Synchronized
    fun wasEverSkipped(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.everSkipped == true

    /** 该片段本次被登记抑制时返回 true：调用方据此只打一条 segmentSkipSuppressed。 */
    @Synchronized
    fun markSuppressionLogged(videoKey: String, segment: SponsorSegment): Boolean {
        val state = stateOrNull(videoKey, segment) ?: return false
        if (state.suppressLogged) return false
        state.suppressLogged = true
        return true
    }

    /**
     * 手动 seek 落点登记（任意手动 seek / 手动拖动松手都会进来）。
     *
     * @param landed 落点对应的可跳过片段（窗口 `[startMs - 3s, endMs)`，见
     *   [SkipDecision.findSkipSegmentForManualSeek]）；null 表示落在片段之外。
     *   落在片段之外时清空该视频的全部抑制 —— 拖到更前面重新播过来应当恢复自动跳过。
     */
    @Synchronized
    fun onManualSeekLanded(videoKey: String, landed: SponsorSegment?, nowMs: Long) {
        val states = statesByVideo[videoKey]
        if (states != null) {
            for (other in states.values) {
                other.suppressed = false
                other.insideSeen = false
                other.suppressLogged = false
            }
        }
        if (landed == null) return
        val state = state(videoKey, landed)
        state.suppressed = true
        state.insideSeen = false
        state.suppressLogged = false
        state.suppressedAtMs = nowMs
        // 手动落入的片段，本次进入不再自动跳过；「已自动跳过」记账也一并重置
        state.skippedThisEntry = false
    }

    /**
     * 进度回调驱动的状态收敛。
     *
     * 离开片段窗口（`position >= endMs` 或回退到起点之前）时：
     *  - 立刻清 `skippedThisEntry`，下一次正常进入才能再自动跳过；
     *  - 若抑制后确实在窗口内看到过播放位置（seek 生效），清掉抑制。
     * 抑制后一直没进过窗口（seek 被宿主吞掉）则等 [SUPPRESS_SETTLE_MS] 后清掉。
     */
    @Synchronized
    fun onProgress(videoKey: String, positionMs: Long, nowMs: Long) {
        val states = statesByVideo[videoKey] ?: return
        val iterator = states.entries.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next().value
            val inside = positionMs >= state.startMs - LEAD_IN_MS && positionMs < state.endMs
            if (inside) {
                if (state.suppressed) state.insideSeen = true
                continue
            }
            // 离开窗口才清「本次进入已跳过」。endMs 之后留一个缓冲，避免平滑 seek 落在
            // 终点前一点、被误判为「已离开」后反复触发跳过。
            if (positionMs >= state.endMs + EXIT_MARGIN_MS || positionMs < state.startMs - LEAD_IN_MS) {
                state.skippedThisEntry = false
            }
            if (state.suppressed) {
                val settled = state.insideSeen || nowMs - state.suppressedAtMs >= SUPPRESS_SETTLE_MS
                if (settled) {
                    state.suppressed = false
                    state.insideSeen = false
                    state.suppressLogged = false
                }
            }
            // everSkipped / sessionSkipped 留到换视频 / 退出播放页
            if (!state.everSkipped && !state.suppressed && !state.skippedThisEntry && !state.sessionSkipped) {
                iterator.remove()
            }
        }
    }

    /** controller 因设置变更重建时接管旧状态。 */
    @Synchronized
    fun adoptFrom(previous: SkipReturnTracker) {
        if (previous === this) return
        for ((videoKey, states) in previous.statesByVideo) {
            val target = statesByVideo.getOrPut(videoKey) { HashMap() }
            for ((key, source) in states) {
                target[key] = SegmentState(source.startMs, source.endMs).apply {
                    everSkipped = source.everSkipped
                    suppressed = source.suppressed
                    insideSeen = source.insideSeen
                    suppressLogged = source.suppressLogged
                    suppressedAtMs = source.suppressedAtMs
                    skippedThisEntry = source.skippedThisEntry
                    sessionSkipped = source.sessionSkipped
                }
            }
        }
    }

    private fun state(videoKey: String, segment: SponsorSegment): SegmentState {
        val states = statesByVideo.getOrPut(videoKey) { HashMap() }
        return states.getOrPut(key(segment)) { SegmentState(segment.startMs, segment.endMs) }
    }

    private fun stateOrNull(videoKey: String, segment: SponsorSegment): SegmentState? =
        statesByVideo[videoKey]?.get(key(segment))

    private fun key(segment: SponsorSegment): String =
        "${segment.uuid}|${segment.startMs}-${segment.endMs}"

    private companion object {
        /** 手动 seek 落点窗口在片段起点前的放宽量，与 [SkipDecision] 一致。 */
        const val LEAD_IN_MS = SkipDecision.MANUAL_SEEK_LEAD_IN_MS

        /** seek 被宿主忽略/失败时，抑制状态的收敛窗口。 */
        const val SUPPRESS_SETTLE_MS = 3_000L

        /** 自动跳过后的落地缓冲：位置越过 endMs 超过它才算「离开片段」。 */
        const val EXIT_MARGIN_MS = 1_000L
    }
}
