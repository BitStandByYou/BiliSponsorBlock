package io.github.bitstandbyyou.bilisb.sponsor

import io.github.bitstandbyyou.bilisb.model.SponsorSegment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipReturnTrackerTest {
    private val sponsor = segment("sponsor", 10_000L, 20_000L, "s1")
    private val intro = segment("intro", 30_000L, 40_000L, "i1")

    @Test
    fun manualSeekBackSuppressesOnlyThatSegment() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)

        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        assertTrue(tracker.isSuppressed(VIDEO, sponsor))
        assertFalse(tracker.isSuppressed(VIDEO, intro))
        assertTrue(tracker.wasEverSkipped(VIDEO, sponsor))
    }

    @Test
    fun leavingSegmentReleasesSuppressionSoNextEntrySkipsAgain() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        // 拉回后位置确实进了片段
        tracker.onProgress(VIDEO, 15_000L, 2_000L)
        assertTrue(tracker.isSuppressed(VIDEO, sponsor))
        // 自然播到片段之后：抑制解除
        tracker.onProgress(VIDEO, 20_000L + 1_500L, 3_000L)
        assertFalse(tracker.isSuppressed(VIDEO, sponsor))
    }

    @Test
    fun seekingBeforeSegmentStartStillSuppresses() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        // 拉到片段开始前 2 秒（在 3 秒放宽窗口内）
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)
        assertTrue(tracker.isSuppressed(VIDEO, sponsor))
    }

    @Test
    fun manualSeekIntoNeverSkippedSegmentAlsoSuppresses() {
        val tracker = SkipReturnTracker()

        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        assertTrue(tracker.isSuppressed(VIDEO, sponsor))
        assertFalse(tracker.wasEverSkipped(VIDEO, sponsor))
    }

    @Test
    fun autoSkipRestoredAfterPlayingOutAndEnteringNormallyAgain() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)
        tracker.onProgress(VIDEO, 15_000L, 2_000L)
        // 播完片段离开
        tracker.onProgress(VIDEO, 25_000L, 3_000L)

        assertFalse(tracker.isSuppressed(VIDEO, sponsor))
        assertFalse(tracker.isSkippedThisEntry(VIDEO, sponsor))
        // 再次正常进入：可以重新自动跳过
        tracker.markAutoSkipped(VIDEO, sponsor)
        assertTrue(tracker.isSkippedThisEntry(VIDEO, sponsor))
    }

    @Test
    fun seekingOutsideAnySegmentClearsSuppression() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        tracker.onManualSeekLanded(VIDEO, null, 2_000L)

        assertFalse(tracker.isSuppressed(VIDEO, sponsor))
    }

    @Test
    fun sameEntrySkipIsDeduplicated() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        assertTrue(tracker.isSkippedThisEntry(VIDEO, sponsor))

        // 被跳到片段之后、越过离开缓冲：下一次进入可以再跳
        tracker.onProgress(VIDEO, 22_000L, 1_000L)
        assertFalse(tracker.isSkippedThisEntry(VIDEO, sponsor))
    }

    @Test
    fun stateIsDroppedWhenVideoChanges() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        tracker.retainVideos(setOf("OTHER:2"))

        assertFalse(tracker.isSuppressed(VIDEO, sponsor))
        assertFalse(tracker.wasEverSkipped(VIDEO, sponsor))
    }

    @Test
    fun suppressionLogIsEmittedOncePerSuppression() {
        val tracker = SkipReturnTracker()
        tracker.markAutoSkipped(VIDEO, sponsor)
        tracker.onManualSeekLanded(VIDEO, sponsor, 1_000L)

        assertTrue(tracker.markSuppressionLogged(VIDEO, sponsor))
        assertFalse(tracker.markSuppressionLogged(VIDEO, sponsor))
    }

    @Test
    fun manualSeekLandingDecisionUsesLeadInWindow() {
        val segments = listOf(sponsor)

        // 片段开始前 2 秒：仍算落入
        assertTrue(SkipDecision.findSkipSegmentForManualSeek(8_000L, segments) == sponsor)
        // 片段之前 10 秒：不算落入
        assertNull(SkipDecision.findSkipSegmentForManualSeek(0L, segments))
        // 片段尾本身：已离开（半开区间）
        assertNull(SkipDecision.findSkipSegmentForManualSeek(20_000L, segments))
        // 片段中间：落入
        assertTrue(SkipDecision.findSkipSegmentForManualSeek(15_000L, segments) == sponsor)
    }

    private fun segment(category: String, start: Long, end: Long, uuid: String) =
        SponsorSegment(
            category = category,
            actionType = "skip",
            segment = longArrayOf(start, end),
            uuid = uuid,
            videoDuration = 60_000.0,
            locked = false,
            votes = 1L,
        )

    private companion object {
        const val VIDEO = "BV1test:100"
    }
}
