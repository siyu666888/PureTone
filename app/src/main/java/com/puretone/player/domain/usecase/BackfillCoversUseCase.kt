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
 * 对每首无封面歌曲按「歌手 歌名」搜索首个候选并套用其封面；
 * 串行处理、每次请求间隔限流（700ms，P2-2），仅当确实写入封面才计入成功（P2-8）；
 * 完成后重新查询实际剩余缺失数用于校验。
 *
 * P2-4：用户关闭「联网补全元数据与歌词」时，[NetworkMetadataGate] 拦下请求，
 * 一条都不发（否则会对整库缺失封面的歌曲逐首联网，是最伤隐私也最费流量的一条路径）。
 *
 * @param onProgress 每处理一首回调（已处理, 总数），供 VM 更新进度；默认无操作。
 * @return 三元组 (成功补全数, 总数, 剩余未补全数)
 */
class BackfillCoversUseCase @Inject constructor(
    private val repo: MusicRepository,
    private val provider: SongMetadataProvider,
    private val gate: NetworkMetadataGate
) {
    suspend operator fun invoke(
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): Triple<Int, Int, Int> {
        if (!gate.isEnabled()) return Triple(0, 0, 0)
        val missing = runCatching { repo.getSongsMissingCover() }.getOrDefault(emptyList())
        if (missing.isEmpty()) return Triple(0, 0, 0)
        var done = 0
        missing.forEachIndexed { i, song ->
            onProgress(i, missing.size)
            // D1：复用 domain 的搜索词与低置信闸门——旧实现直接拼 "未知艺术家 晴天"，
            // 首个候选常是同名翻唱，写错封面且无撤销入口（同项目 autoFill 早有此保护）。
            val term = buildSearchTerm(song.artist, song.title)
            val candidate = runCatching { provider.search(term, 1).firstOrNull() }.getOrNull()
            val artworkUrl = candidate?.artworkUrl
            if (isCoverCandidateAcceptable(song.title, candidate?.title, artworkUrl)) {
                // P2-8：仅当确实写入了封面才计入成功，避免写库失败也被算成成功
                if (runCatching { repo.updateCover(song.id, artworkUrl) }.isSuccess) {
                    done++
                }
            }
            delay(700) // P2-2：限流，避免触发数据源配额导致大量失败
        }
        onProgress(missing.size, missing.size)
        // P2-2：计数校验——重新查询实际剩余缺失封面数
        val remaining = runCatching { repo.getSongsMissingCover().size }.getOrDefault(0)
        return Triple(done, missing.size, remaining)
    }
}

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
