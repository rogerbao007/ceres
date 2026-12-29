package com.ceres.ui.screen

import com.ceres.data.BoardCodeKind
import com.ceres.data.BoardKind
import com.ceres.data.ConstituentSort
import com.ceres.data.MarketRepository
import com.ceres.data.PeerRetry
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.SwitchableRepository
import com.ceres.data.boardsOfForUi
import com.ceres.ui.component.marketTag
import kotlinx.coroutines.withContext

sealed interface PeersNote {
    data class LookupFailed(val message: String) : PeersNote
    data object NoIndustry : PeersNote
    data class MembersFailed(val message: String) : PeersNote
    data object ScanMissed : PeersNote
    data object MarketNoBoards : PeersNote
}

data class MetricsPeers(
    val peers: List<Quote> = emptyList(),
    val boardName: String? = null,
    val peersNote: PeersNote? = null,
)

/** 错误原文属于诊断日志；卡片不能泄露缓存键，也不能冻结一个很快过时的倒计时。 */
private fun peerFailure(raw: String): String = when {
    "冷却" in raw || "限流" in raw || "429" in raw -> "请求暂缓，请稍后重试"
    "超时" in raw || raw.contains("timeout", ignoreCase = true) -> "请求超时，请稍后重试"
    else -> "暂未取得有效数据，请稍后重试"
}

/** 按标的路由，避免从非 A 股市场搜索跳入时成分股跟着当前市场走。 */
suspend fun loadMetricsPeers(repo: MarketRepository, secid: String, retry: Boolean = false): MetricsPeers {
    when (marketTag(secid)) {
        "港", "美", "期" -> return MetricsPeers(peersNote = PeersNote.MarketNoBoards)
    }
    val source = (repo as? SwitchableRepository)?.repoForSecid(secid) ?: repo
    return if (retry) withContext(PeerRetry) { queryPeers(source, secid) } else queryPeers(source, secid)
}

private val bkCode = Regex("BK[0-9]{4,}")
private val cnMember = Regex("[01]\\.[0-9]{6}")

private suspend fun queryPeers(repo: MarketRepository, secid: String): MetricsPeers {
    val boards = when (val r = boardsOfForUi(repo, secid)) {
        is Result.Ok -> r.value
        is Result.Err -> return MetricsPeers(peersNote = PeersNote.LookupFailed(peerFailure(r.message)))
    }
    // 只使用反查中首个确证的行业。f13=90 本身不足以排除概念、地域；也不靠名称猜分类。
    val b = boards.firstOrNull {
        it.boardKind == BoardKind.INDUSTRY && it.codeKind == BoardCodeKind.BK && bkCode.matches(it.code)
    } ?: return MetricsPeers(peersNote = if (boards.isEmpty()) PeersNote.NoIndustry
        else PeersNote.LookupFailed("本次未能确认行业分类"))
    val name = b.name.trim().takeUnless { it.isEmpty() || it == "-" || it == "—" } ?: b.code
    fun failed(message: String) = MetricsPeers(boardName = name, peersNote = PeersNote.MembersFailed(message))
    val members = when (val r = repo.constituentsFull(b.code, ConstituentSort.CAP)) {
        is Result.Ok -> r.value
        is Result.Err -> return failed(peerFailure(r.message))
    }
    val rows = members.rows
    if (!members.exactMembership || rows.any { !cnMember.matches(it.secid) }) {
        return failed(if (members.totalKnown && rows.size < members.total)
            "仅取得 ${rows.size}/${members.total} 只，暂不计算中位数" else "成分股完整性未确认，暂不计算中位数")
    }
    if (rows.none { it.secid == secid }) return failed("成分股与本股归属不符，暂不计算中位数")
    if (rows.size < 2) return failed("没有可比较的其他成分股")
    val label = if (b.stale || rows.any { it.stale }) "$name · 上次" else name
    return MetricsPeers(rows.filterNot { it.secid == secid }, label)
}
