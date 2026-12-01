package com.puretone.player.domain.usecase

import com.puretone.player.data.metadata.SongMetadataProvider
import com.puretone.player.data.repository.MusicRepository
import com.puretone.player.domain.metadata.NetworkMetadataGate
import com.puretone.player.domain.metadata.buildSearchTerm
import com.puretone.player.domain.metadata.isLikelyMatch
import kotlinx.coroutines.delay
import javax.inject.Inject

/**
 * 批量补全缺失封面（domain 用例）。
 *
 * 收口 [com.puretone.player.ui.MetadataViewModel.backfillMissingCovers] 的核心编排：
 * 对每首无封面歌曲按「歌手 歌名」搜索候选、取首个通过低置信闸门者套用其封面；
 * 串行处理、每次请求间隔限流（700ms，P2-2），仅当确实写入封面才计入成功（P2-8）；
 * 完成后重新查询实际剩余缺失数用于校验。
 *
 * P2-4：用户关闭「联网补全元数据与歌词」时，[NetworkMetadataGate] 拦下请求，
 * 一条都不发（否则会对整库缺失封面的歌曲逐首联网，是最伤隐私也最费流量的一条路径）。
 *
 * @param onProgress 每处理一首回调（已处理, 总数），供 VM 更新进度；默认无操作。
 * @return [BackfillCoversResult]
 */
class BackfillCoversUseCase @Inject constructor(
    private val repo: MusicRepository,
    private val provider: SongMetadataProvider,
    private val gate: NetworkMetadataGate
) {
    suspend operator fun invoke(
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): BackfillCoversResult {
        if (!gate.isEnabled()) return BackfillCoversResult(0, 0, 0, 0)
        val missing = runCatching { repo.getSongsMissingCover() }.getOrDefault(emptyList())
        if (missing.isEmpty()) return BackfillCoversResult(0, 0, 0, 0)
        var done = 0
        var unmatched = 0
        missing.forEachIndexed { i, song ->
            onProgress(i, missing.size)
            // D1：复用 domain 的搜索词与低置信闸门——旧实现直接拼 "未知艺术家 晴天"，
            // 首个候选常是同名翻唱，写错封面且无撤销入口（同项目 autoFill 早有此保护）。
            val term = buildSearchTerm(song.artist, song.title)
            // E9：limit 提到 5 并取首个通过低置信闸门者——旧实现 limit=1，
            // 首条不匹配（同名翻唱排前时很常见）即整首跳过，且拒绝时静默。
            val candidates = runCatching {
                provider.search(term, SEARCH_CANDIDATE_LIMIT)
            }.getOrDefault(emptyList())
            val acceptable = candidates.firstOrNull {
                isCoverCandidateAcceptable(song.title, it.title, it.artworkUrl)
            }
            val artworkUrl = acceptable?.artworkUrl
            if (artworkUrl == null) {
                // E9：匹配失败单独计数，不再静默——调用方可据此区分「搜不到可信候选」
                // 与「写库失败」（后者不计入 done 也不计入 unmatched）
                unmatched++
            } else if (runCatching { repo.updateCover(song.id, artworkUrl) }.isSuccess) {
                // P2-8：仅当确实写入了封面才计入成功，避免写库失败也被算成成功
                done++
            }
            delay(700) // P2-2：限流，避免触发数据源配额导致大量失败
        }
        onProgress(missing.size, missing.size)
        // P2-2：计数校验——重新查询实际剩余缺失封面数
        val remaining = runCatching { repo.getSongsMissingCover().size }.getOrDefault(0)
        return BackfillCoversResult(done, missing.size, remaining, unmatched)
    }

    private companion object {
        /** E9：单次搜索取回的候选数——首条不过闸门时还有回退余地 */
        const val SEARCH_CANDIDATE_LIMIT = 5
    }
}

/**
 * 批量补封面结果（E9：由三元组扩展而来）。
 *
 * @param done 成功写入封面的歌曲数
 * @param total 本轮处理的缺失封面歌曲总数
 * @param remaining 完成后重新查询到的剩余缺失数
 * @param unmatched 搜索过但没有任何候选通过低置信闸门（含搜索失败）的歌曲数
 */
data class BackfillCoversResult(
    val done: Int,
    val total: Int,
    val remaining: Int,
    val unmatched: Int
)

/**
 * 封面候选是否可信到可以写入曲库（D1，纯函数供单测锁定）。
 *
 * 只验标题相似度还不够——必须同时有实际 artworkUrl，避免「候选匹配但无封面」
 * 也被算作补全成功。
 */
internal fun isCoverCandidateAcceptable(
    queryTitle: String,
    candidateTitle: String?,
    artworkUrl: String?
): Boolean = artworkUrl != null && candidateTitle != null &&
    isLikelyMatch(queryTitle, candidateTitle)
