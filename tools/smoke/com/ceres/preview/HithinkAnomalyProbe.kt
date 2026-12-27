// gate: quick 20
package com.ceres.preview

import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.getOrNull
import com.ceres.data.hithink.HithinkClient
import com.ceres.data.hithink.HithinkFund
import java.io.File

/** 直接测生产异动解析器，不读 Key、不出网。 */
fun main() {
    val report = StringBuilder()
    var pass = 0
    var fail = 0
    fun expect(label: String, ok: Boolean) {
        if (ok) pass++ else fail++
        report.appendLine((if (ok) "[PASS] " else "[FAIL] ") + label)
    }
    val codes = listOf("000333.SZ")
    fun parse(raw: String) = HithinkFund.parseAnomalies(Json.parse(raw), codes)
    expect("深市美的代码映射", HithinkClient.thsCode("0.000333") == codes.single())
    val empty = parse("""{"item":[]}""").getOrNull()
    expect("明确空数组不是失败", empty != null && empty.known && empty.rows.isEmpty() &&
        empty.requested == 1 && empty.note.isNotBlank())
    expect("兼容裸数组", parse("[]").getOrNull()?.rows?.isEmpty() == true)
    val row = """{"thscode":"000333.sz","stock_name":"美的集团","analysis_content":"测试解读","tag_name":"大涨","keyword_list":["家电"]}"""
    val data = """{"item":[$row]}"""
    val hit = parse(data).getOrNull()?.rows?.singleOrNull()
    expect("有效解读和市场归一", hit != null && hit.secid == "0.000333" && hit.name == "美的集团" &&
        hit.tag == "大涨" && hit.content == "测试解读" && hit.keywords == listOf("家电"))
    val batch = HithinkFund.parseAnomalies(Json.parse(data), codes + "600519.SH", dropped = 2, notCn = 1).getOrNull()
    expect("部分匹配合法且保留过滤计数", batch != null && batch.rows.size == 1 && batch.requested == 2 &&
        batch.dropped == 2 && batch.notCn == 1 && batch.note.isNotBlank())
    for ((label, raw) in listOf(
        "无数据" to "null",
        "缺列表" to "{}",
        "列表改名" to """{"items":[]}""",
        "列表为 null" to """{"item":null}""",
        "列表类型错" to """{"item":{}}""",
        "无代码" to """{"item":[{"tag":"大涨"}]}""",
        "同号异市" to data.replace(".sz", ".SH"),
        "同市异号" to data.replace("000333", "000001"),
        "缺市场" to """{"item":[{"ticker":"000333","tag":"大涨"}]}""",
        "身份冲突" to """{"item":[{"thscode":"000333.SZ","ticker":"000001","tag":"大涨"}]}""",
        "仅有代码" to """{"item":[{"thscode":"000333.SZ"}]}""",
        "正常行混入坏行" to """{"item":[$row,null]}""",
    )) {
        val res = parse(raw)
        expect(label, res is Result.Err && res.message.isNotBlank())
    }
    report.appendLine("RESULT pass=$pass fail=$fail")
    print(report)
    val dir = if (File("preview").isDirectory) File("preview/build") else File("build")
    dir.mkdirs()
    File(dir, "hithink-anomaly.txt").writeText(report.toString())
    ProbeGate.exit(fail)
}
