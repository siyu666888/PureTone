package com.puretone.player.domain.usecase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量补封面的候选可信判据（D1）。
 *
 * 旧实现对搜索首条候选无脑套用封面：曲库里「晴天」+ 未知艺术家时，
 * iTunes 首条常是同名翻唱，封面被静默写错且无撤销入口。这里锁定
 * 「必须有封面 + 标题高置信匹配」两个条件，纯 JVM 即可证伪。
 */
class BackfillCoversUseCaseTest {

    @Test
    fun `D1 标题不匹配时不接受候选封面`() {
        assertFalse(
            "完全无关的候选不得写入",
            isCoverCandidateAcceptable("晴天", "告白气球", "https://example.com/art.jpg")
        )
        assertFalse(
            "另一首无关歌曲不得写入",
            isCoverCandidateAcceptable("夜曲", "稻香", "https://example.com/art.jpg")
        )
    }

    @Test
    fun `D1 标题匹配且有封面时接受`() {
        assertTrue(
            isCoverCandidateAcceptable("晴天", "晴天 (Live)", "https://example.com/art.jpg")
        )
        assertTrue(
            isCoverCandidateAcceptable("Qing Tian", "qingtian", "https://example.com/art.jpg")
        )
    }

    @Test
    fun `E9 全角标题经 NFKC 后与半角查询匹配`() {
        // 旧实现 isLikelyMatch 无 NFKC：候选返回全角 ＡＢＣ 时判不匹配 → 封面漏补
        assertTrue(
            isCoverCandidateAcceptable("ABC", "ＡＢＣ", "https://example.com/art.jpg")
        )
        assertTrue(
            isCoverCandidateAcceptable("ＡＢＣ", "abc", "https://example.com/art.jpg")
        )
    }

    @Test
    fun `D1 候选无封面或标题缺失时不接受`() {
        assertFalse(isCoverCandidateAcceptable("晴天", "晴天", null))
        assertFalse(isCoverCandidateAcceptable("晴天", null, "https://example.com/art.jpg"))
    }
}
