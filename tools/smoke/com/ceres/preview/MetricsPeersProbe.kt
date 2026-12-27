// gate: quick 40
package com.ceres.preview

import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.CacheCodecs
import com.ceres.data.CacheKind
import com.ceres.data.ConstituentSort
import com.ceres.data.Constituents
import com.ceres.data.MarketRepository
import com.ceres.data.PeerRetry
import com.ceres.data.Quote
import com.ceres.data.RepoCache
import com.ceres.data.Result
import com.ceres.ui.data.MockRepository
import com.ceres.ui.screen.PeersNote
import com.ceres.ui.screen.loadMetricsPeers
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private class PeerFixture : MarketRepository by MockRepository() {
    val industry = Board("BK0456", "家用电器", 0.0, boardKind = BoardKind.INDUSTRY)
    val region = Board("BK0153", "广东板块", 0.0, boardKind = BoardKind.REGION)
    val concept = Board("BK0891", "芯片概念", 0.0, boardKind = BoardKind.CONCEPT)
    var own: Result<List<Board>> = Result.Ok(listOf(region, concept, industry, industry.copy(code = "BK1239")))
    var members: Result<Constituents> = Result.Err("constituentsFull:BK0456:CAP 3 秒后重试（冷却中：失败）")
    val requests = mutableListOf<String>()
    var retryContext = false
    override suspend fun boardsOf(secid: String) = own
    override suspend fun constituentsFull(boardCode: String, sortBy: ConstituentSort): Result<Constituents> {
        retryContext = coroutineContext[PeerRetry.Key] != null
        requests += "$boardCode:$sortBy"
        return members
    }
    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> = error("不许扫描行业榜")
    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> = error("不许取样")
}

fun main() {
    var pass = 0
    var fail = 0
    val report = StringBuilder()
    fun checkCase(name: String, ok: Boolean) {
        if (ok) pass++ else fail++
        report.appendLine((if (ok) "PASS " else "FAIL ") + name)
    }
    runBlocking {
        val repo = PeerFixture()
        val me = Quote("0.000333", "000333", "美的集团", 95.70, 94.32, pe = 15.0)
        val other = Quote("0.000651", "000651", "格力电器", 40.0, 40.0, pe = 10.0)
        val full = Constituents(listOf(me, other), 2)
        val cold = loadMetricsPeers(repo, me.secid)
        val msg = (cold.peersNote as? PeersNote.MembersFailed)?.message.orEmpty()
        checkCase("一次且只查行业", repo.requests == listOf("BK0456:CAP") && !repo.retryContext)
        checkCase("失败保留名称且不透传键和倒计时", cold.boardName == "家用电器" && "暂缓" in msg && "CAP" !in msg && "秒" !in msg)
        for (bad in listOf(full.copy(total = 3), full.copy(total = -1), full.copy(note = "截断"),
            full.copy(rows = listOf(me, me)), full.copy(rows = listOf(me, other.copy(secid = "1.600519"))),
            full.copy(rows = listOf(me, other.copy(secid = "116.000651"))))) {
            repo.members = Result.Ok(bad)
            val result = loadMetricsPeers(repo, me.secid)
            checkCase("拒绝不完整或串号 ${bad.total} ${bad.note} ${bad.rows.last().secid}", result.peers.isEmpty() && result.peersNote is PeersNote.MembersFailed)
        }
        repo.members = Result.Ok(full)
        checkCase("本股缺席", loadMetricsPeers(repo, "1.600519").peers.isEmpty())
        checkCase("全量排除本股且重试传到仓库", loadMetricsPeers(repo, me.secid, true).peers == listOf(other) && repo.retryContext)
        repo.members = Result.Ok(full.copy(rows = listOf(me, other.copy(stale = true))))
        checkCase("旧值醒目标记", loadMetricsPeers(repo, me.secid).boardName == "家用电器 · 上次")
        repo.requests.clear()
        repo.own = Result.Ok(listOf(repo.region, repo.concept, repo.industry.copy(boardKind = null)))
        checkCase("未知分类不猜", loadMetricsPeers(repo, me.secid).peersNote is PeersNote.LookupFailed && repo.requests.isEmpty())
        repo.own = Result.Ok(emptyList())
        checkCase("确实无归属", loadMetricsPeers(repo, me.secid).peersNote == PeersNote.NoIndustry)
        repo.own = Result.Err("boardsOf:0.000333:v2")
        checkCase("反查失败不露键", (loadMetricsPeers(repo, me.secid).peersNote as? PeersNote.LookupFailed)?.message?.contains("boardsOf") == false)
        checkCase("非 A 股不查询", loadMetricsPeers(repo, "116.00700").peersNote == PeersNote.MarketNoBoards)
        val encoded = CacheCodecs.boards.encode(listOf(repo.industry))
        checkCase("分类落盘", CacheCodecs.boards.decode(encoded)?.single()?.boardKind == BoardKind.INDUSTRY)
        checkCase("旧盘无分类", CacheCodecs.boards.decode(encoded.substringBeforeLast('\t'))?.single()?.boardKind == null)
        val codec = CacheCodecs.constituents
        checkCase("完整盘存可复用", codec.diskSafe?.invoke(full) == true && codec.decode(codec.encode(full))?.exactMembership == true)
        val partial = full.copy(total = 105)
        checkCase("残缺盘存读写双拒", codec.diskSafe?.invoke(partial) == false && codec.decode(codec.encode(partial)) == null)
        val cache = RepoCache(null, this)
        var calls = 0
        suspend fun get(key: String) = cache.get(key, CacheKind.CONSTITUENTS, codec) { calls++; Result.Ok(full) }
        val key = "constituentsFull:BK0456:CAP"
        get(key); get(key); get("constituents:BK0456")
        withContext(PeerRetry) { get(key); get("constituents:BK0456") }
        checkCase("只强刷目标全量键", calls == 3)
        val failed = "constituentsFull:BK1239:CAP"
        cache.get(failed, CacheKind.CONSTITUENTS, codec) { Result.Err("offline") }
        checkCase("定向重试仍守冷却", withContext(PeerRetry) { get(failed) } is Result.Err && calls == 3)
        cache.clearCooldownForTest(failed)
        checkCase("冷却结束后恢复", withContext(PeerRetry) { get(failed) } is Result.Ok && calls == 4)
    }
    report.appendLine("RESULT pass=$pass fail=$fail")
    print(report)
    val dir = if (File("preview").isDirectory) File("preview/build") else File("build")
    dir.mkdirs()
    File(dir, "metrics-peers.txt").writeText(report.toString())
    ProbeGate.exit(fail)
}
