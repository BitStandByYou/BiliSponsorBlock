package io.github.bitstandbyyou.bilisb.sponsor

import io.github.bitstandbyyou.bilisb.model.SponsorSegment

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

    @Synchronized
    fun retainVideos(videoKeys: Set<String>) {
        statesByVideo.keys.retainAll(videoKeys)
    }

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

    @Synchronized
    fun isSkippedThisEntry(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.skippedThisEntry == true

    @Synchronized
    fun isSessionSkipped(videoKey: String, segment: SponsorSegment): Boolean =
        stateOrNull(videoKey, segment)?.sessionSkipped == true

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

    @Synchronized
    fun markSuppressionLogged(videoKey: String, segment: SponsorSegment): Boolean {
        val state = stateOrNull(videoKey, segment) ?: return false
        if (state.suppressLogged) return false
        state.suppressLogged = true
        return true
    }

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
        state.skippedThisEntry = false
    }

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
            // endMs 后留缓冲，避免平滑 seek 停在终点前被误判为已离开
            if (positionMs >= state.endMs + EXIT_MARGIN_MS || positionMs < state.startMs - LEAD_IN_MS) {
                state.skippedThisEntry = false
            }
            if (state.suppressed) {
                // seek 被宿主吞掉、始终没进过窗口时靠超时收敛
                val settled = state.insideSeen || nowMs - state.suppressedAtMs >= SUPPRESS_SETTLE_MS
                if (settled) {
                    state.suppressed = false
                    state.insideSeen = false
                    state.suppressLogged = false
                }
            }
            if (!state.everSkipped && !state.suppressed && !state.skippedThisEntry && !state.sessionSkipped) {
                iterator.remove()
            }
        }
    }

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
        const val LEAD_IN_MS = SkipDecision.MANUAL_SEEK_LEAD_IN_MS
        const val SUPPRESS_SETTLE_MS = 3_000L
        const val EXIT_MARGIN_MS = 1_000L
    }
}
