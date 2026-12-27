package com.ceres.data.boards

import com.ceres.data.BoardKind


object BoardGroups {

    /** 大类数量上限（文档 §一：超出就是分类表写太细）。 */
    const val MAX_GROUPS = 12

    /**
     * 一个大类。
     *
     * [strong] 命中即定类；[weak] 只在前面的组（含本组）强特征都没命中时才看 ——
     * 分开是为了让 `半导体设备` 归科技（强：半导体）而不是归中游制造（弱：设备）。
     */
    data class Group(
        val name: String,
        val strong: List<String>,
        val weak: List<String> = emptyList(),
    )

    // ------------------------------------------------------------------ 行业

    val INDUSTRY: List<Group> = listOf(
        Group(
            name = "上游资源",
            strong = listOf("石油", "煤炭", "有色", "钢铁", "采掘", "贵金属", "小金属", "能源金属", "稀土"),
            weak = listOf("资源", "矿"),
        ),
        Group(
            name = "中游制造",
            strong = listOf(
                "化工", "化学", "化纤", "塑料", "橡胶", "农药", "化肥", "聚氨酯",
                "建材", "水泥", "玻璃", "陶瓷", "工程机械", "机械", "设备", "仪器仪表",
                "电池", "光伏", "风电", "电网", "电机", "电源",
                "国防军工", "航天航空", "飞机", "船舶",
            ),
            weak = listOf("制造", "材料"),
        ),
        Group(
            name = "科技",
            strong = listOf(
                "半导体", "电子", "元件", "器件", "光学", "消费电子", "计算机", "软件", "互联网",
                "通信", "传媒", "文化", "游戏", "广告", "IT服务", "IT设备",
            ),
            weak = listOf("科技", "信息", "数字", "网络", "数据"),
        ),
        Group(
            name = "医药",
            strong = listOf("医药", "医疗", "制药", "生物制品", "中药", "化学制药", "医药商业", "医疗器械", "医疗服务"),
            weak = listOf("药业", "健康"),
        ),
        Group(
            name = "农业",
            strong = listOf("农牧", "农业", "种植", "养殖", "渔业", "林业", "饲料"),
            weak = listOf("农"),
        ),
        Group(
            name = "下游消费",
            strong = listOf(
                "食品", "饮料", "白酒", "酿酒", "家电", "电器", "纺织", "服装", "服饰", "鞋类",
                "造纸", "印刷", "包装", "家具", "家居", "木业", "轻工", "商贸", "商业百货", "贸易",
                "旅游", "酒店", "餐饮", "教育", "美容", "护理", "社会服务", "专业服务",
                "汽车", "摩托车",
            ),
            weak = listOf("消费", "零售", "服务"),
        ),
        Group(
            name = "金融地产",
            strong = listOf("银行", "保险", "证券", "多元金融", "房地产", "建筑装饰", "工程建设", "装修"),
            weak = listOf("金融", "地产", "建筑"),
        ),
        Group(
            name = "公用与交运",
            strong = listOf(
                "电力行业", "公用事业", "燃气", "供水", "供气", "水务", "环保",
                "航空机场", "港口", "铁路", "公路", "物流", "交通运输",
            ),
            weak = listOf("公用", "交运", "运输"),
        ),
        Group(name = "其他", strong = emptyList()),
    )

    /**
     * 行业判定顺序（与 [INDUSTRY] 的展示顺序不同，见类 KDoc 第 2 条）。
     *
     * `农药化肥` → 中游制造（而"农业"的弱特征 `农` 会把它抢走）；
     * `建筑建材` → 中游制造（建材），不是金融地产（建筑）；
     * `纺织机械` → 中游制造（机械），不是下游消费（纺织）。
     */
    private val INDUSTRY_MATCH = listOf(
        "上游资源", "中游制造", "科技", "医药", "农业", "下游消费", "金融地产", "公用与交运",
    )

    // ------------------------------------------------------------------ 概念

    val CONCEPT: List<Group> = listOf(
        Group(
            name = "科技自主",
            strong = listOf(
                "芯片", "半导体", "集成电路", "国产软件", "国产替代", "信创", "操作系统", "鸿蒙",
                "人工智能", "大模型", "算力", "数据中心", "CPO", "光模块", "液冷", "云计算", "大数据",
                "5G", "6G", "量子", "区块链", "数字货币", "网络安全", "信息安全", "元宇宙",
                "机器人", "智能机器", "脑机", "存储", "先进封装", "3D打印", "超导",
                "物联网", "触摸屏", "宽带提速", "电子支付", "智能穿戴", "互联金融", "科创50",
                "华为", "苹果", "小米", "百度",
            ),
            weak = listOf("科技", "软件", "电子", "通信", "互联网"),
        ),
        Group(
            name = "新能源与车",
            strong = listOf(
                "锂电", "锂电池", "钠电", "固态电池", "电池", "电解液", "氢能源", "氢燃料", "燃料电池",
                "新能源", "光伏", "TOPCon", "钙钛矿", "HIT", "储能", "风电", "风能", "氢能",
                "充电桩", "高压快充", "换电", "智能电网", "核电", "地热", "可燃冰", "页岩气", "石墨烯",
                "无人驾驶", "智能驾驶", "一体化压铸", "特斯拉", "华为汽车", "汽车电子", "整车",
            ),
            weak = listOf("能源", "车"),
        ),
        Group(
            name = "医药健康",
            strong = listOf(
                "医药", "医疗", "疫苗", "创新药", "仿制药", "CRO", "CXO", "中药", "减肥药", "医美",
                "养老", "基因", "免疫治疗", "抗癌", "维生素", "超级细菌", "甲型流感", "民营医院", "生物制品",
            ),
            weak = listOf("健康", "药"),
        ),
        Group(
            name = "消费文旅",
            strong = listOf(
                "白酒", "消费", "食品", "饮料", "预制菜", "跨境电商", "电商", "免税", "旅游", "酒店",
                "餐饮", "影视", "游戏", "宠物", "教育", "体育", "零售", "直播", "家居",
                "鸡肉", "猪肉", "水产品", "奢侈品", "博彩", "赛马", "婴童", "文化振兴", "迪士尼",
                "无线耳机", "生态农业", "生物育种", "土地流转",
            ),
            weak = listOf("文旅", "品牌", "概念股"),
        ),
        Group(
            name = "军工安全",
            strong = listOf("军工", "大飞机", "航母", "无人机", "军民融合", "航天", "导弹", "北斗", "卫星导航", "安防"),
            weak = listOf("国防", "安全"),
        ),
        Group(
            name = "国企与政策",
            strong = listOf(
                "国企改革", "央企", "中特估", "一带一路", "专精特新", "并购重组", "重组概念", "资产注入",
                "整体上市", "分拆上市", "股权激励", "退市", "注册制", "摘帽", "ST", "业绩预",
                "送转", "解禁", "融资融券", "重仓", "参股", "金融参股", "QFII", "含GDR", "含H股",
                "含B股", "三板精选", "出口退税", "高校背景", "外资背景", "乡村振兴", "共同富裕",
                "碳中和", "碳交易", "金融改革", "国企改革", "改革", "举牌", "银行",
            ),
            weak = listOf("政策"),
        ),
        Group(
            name = "区域与自贸",
            strong = listOf(
                "自贸", "海南", "雄安", "黄河三角", "海峡西岸", "成渝", "武汉规划", "长株潭", "皖江",
                "图们江", "三沙", "京津冀", "海上丝路", "丝路", "沿海发展", "陕甘宁", "沈阳",
                "上海本地", "深圳本地", "东亚", "朝鲜", "日韩", "前海", "横琴", "西藏", "新疆", "东北", "香港",
            ),
            weak = listOf("区域", "经济区", "板块"),
        ),
        Group(name = "其他", strong = emptyList()),
    )

    /** 概念判定顺序：`华为汽车` 必须先被"新能源与车"拿走，再谈"科技自主"。 */
    private val CONCEPT_MATCH = listOf(
        "新能源与车", "医药健康", "军工安全", "科技自主", "消费文旅", "国企与政策", "区域与自贸",
    )

    /** 地区不分大类，只有一个「全部」（文档 §一：直辖市/省/自治区，不再分大类）。 */
    val REGION: List<Group> = listOf(Group(name = "全部", strong = emptyList()))

    fun groupsOf(kind: BoardKind): List<Group> = when (kind) {
        BoardKind.INDUSTRY -> INDUSTRY
        BoardKind.CONCEPT -> CONCEPT
        BoardKind.REGION -> REGION
    }

    /** 所有大类的名字（含「其他」/「全部」），用来校验调用方传进来的 group 是否合法。 */
    fun names(kind: BoardKind): List<String> = groupsOf(kind).map { it.name }

    private fun matchOrder(kind: BoardKind): List<String> = when (kind) {
        BoardKind.INDUSTRY -> INDUSTRY_MATCH
        BoardKind.CONCEPT -> CONCEPT_MATCH
        BoardKind.REGION -> REGION.map { it.name }
    }

    /**
     * 板块名 → 大类名。**必定返回一个合法的大类名**（兜底是最后一个「其他」/「全部」）：
     * 调用方不需要处理 null —— "没归类"本身就是一个类。
     */
    fun groupOf(kind: BoardKind, boardName: String): String {
        val groups = groupsOf(kind).associateBy { it.name }
        // 地区只有一类，直接返回（否则"上海"会被自己的关键词逻辑判成别的）
        if (kind == BoardKind.REGION) return groups.values.first().name
        val n = boardName.trim()
        val order = matchOrder(kind)
        for (name in order) {
            val g = groups[name] ?: continue
            if (g.strong.any { n.contains(it, ignoreCase = true) }) return name
        }
        for (name in order) {
            val g = groups[name] ?: continue
            if (g.weak.any { n.contains(it, ignoreCase = true) }) return name
        }
        return groupsOf(kind).last().name
    }
}
