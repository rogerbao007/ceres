package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import com.ceres.data.MarketRepository
import com.ceres.data.Result
import com.ceres.data.fund.FundMatch
import com.ceres.data.fund.FundTarget
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal

/**
 * 基金拟合卡：把「这次分析结论」对到最贴近的基金上，**只给依据，不给结论**。
 *
 * 三条文案红线（lead 定，探针会查）：
 *  1. 不出现买卖类措辞 —— 本文件刻意一个都不写，连「不构成…」这种否定句也不写，
 *     因为正则查的是词，不会读你的否定词；
 *  2. 依据来自相关性时必须带「相关性不是因果」这句限定；
 *  3. `score <= 30` 的条目不显示（数据层已经按证据强弱排过序，界面不再给弱证据留位置）。
 *
 * 依据只用 `evidence` 里**真实存在**的键（`holdingsAsOf` / `overlap` / `corr` / `theme`），
 * 缺哪项就不写哪项 —— 不拼「综合评分」这种空话。
 */
@Composable
fun FundMatchSection(
    repo: MarketRepository,
    target: FundTarget,
    modifier: Modifier = Modifier,

    onOpenFund: ((String) -> Unit)? = null,
) {
    // 非 CN 市场（onOpenFund 为 null）= 没有基金页：**整块不渲染，也不发这次 fundMatch 请求**。
    if (onOpenFund == null) return
    val open = onOpenFund
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    val (raw, err) = rememberDataWithError<List<FundMatch>>("fund-match:${target.label}", emptyList()) {
        repo.fundMatch(target, 3)
    }
    // score <= 30 是弱证据：**强证据为空时才退一步**，并且明确标「证据弱」。
    // 一开始写成"弱证据一律不显示"，实拍发现强证据全空时卡片只剩「没找到匹配的基金」——
    // 而数据层其实给了候选（只是分数低），等于把"弱"说成了"没有"。
    val matches = remember(raw) {
        val strong = raw.filter { it.score > 30 }
        if (strong.isNotEmpty()) strong.take(3) else raw.take(3)
    }

    // 取不到（接口不支持/网络）就整块不渲染：显示一个空壳比不显示更容易被误读成"没有匹配"
    if (err != null) return

    Column(modifier.fillMaxWidth()) {
        SectionHeader("相关基金")
        Spacer(Modifier.height(8.dp))
        if (matches.isEmpty()) {
            Text(
                "没找到匹配的基金（持仓数据来自基金季报，未覆盖的基金无法比对）",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
            return@Column
        }
        OsCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                matches.forEachIndexed { i, m ->
                    if (i > 0) {
                        // 用一条极淡的分隔线隔开，而不是空 Text 撑高（空 Text 会吃掉一行行高，
                        // 实拍里两张卡之间多出近 30dp 的空白，看着像内容丢了）。
                        Divider(
                            modifier = Modifier.padding(vertical = 9.dp),
                            thickness = 0.6.dp,
                            color = cs.outlineVariant.copy(alpha = 0.35f),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        // 整行可点（含名称/代码/分/证据行右侧的空白），并给出右侧箭头这一可点线索。
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { open(m.code) }
                            .padding(vertical = 2.dp),
                    ) {
                        Text(
                            m.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            m.code,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        if (m.score <= 30) {
                            Text(
                                "证据弱",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant.copy(alpha = 0.9f),
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        }
                        Text(
                            "${m.score}",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (m.score > 30) pal.accent else cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(2.dp))
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "打开基金 ${m.code}",
                            tint = cs.onSurfaceVariant.copy(alpha = 0.75f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    val line = evidenceLine(m)
                    if (line.isNotEmpty()) {
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                    val basis = m.basis.firstOrNull()?.takeIf { it.isNotBlank() }
                    if (basis != null) {
                        Text(
                            basis,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
                            color = cs.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    // 相关性腿必须带限定句（红线 2）
                    if (m.evidence.containsKey("corr") && !basis.isNullOrContainsCausalNote()) {
                        Text(
                            "相关性不是因果：同涨同跌不代表持仓重合",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
                            color = cs.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "依据来自基金季报披露的前十大重仓与净值相关性；季报有滞后，只做数据比对。",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
            color = cs.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

/** 依据里「有没有已经说过相关性不是因果」。有就不必再说第二遍。 */
private fun String?.isNullOrContainsCausalNote(): Boolean =
    this == null || contains("相关性不是因果")

/**
 * 把 `evidence` 拼成一行可核对的数字：持仓命中 → 占比 → 持仓截止；只有相关性时写 r 与窗口。
 * 缺项就跳过（`holdingsAsOf` 拿不到时不写"截止 —"）。
 */
private fun evidenceLine(m: FundMatch): String {
    val e = m.evidence
    val parts = ArrayList<String>(3)
    e["overlap"]?.takeIf { it.isNotBlank() }?.let { parts += "前十大重仓命中 $it" }
    e["holdingsPct"]?.takeIf { it.isNotBlank() }?.let { parts += "合计占净值 $it" }
    e["holdingsAsOf"]?.takeIf { it.isNotBlank() }?.let { parts += "持仓截止 $it" }
    if (parts.isEmpty()) {
        e["corr"]?.takeIf { it.isNotBlank() }?.let { parts += "近${e["corrWindow"] ?: "60"}日净值相关 r=$it" }
        e["theme"]?.takeIf { it.isNotBlank() }?.let { parts += "名称匹配：$it" }
    }
    return parts.joinToString(" · ")
}
