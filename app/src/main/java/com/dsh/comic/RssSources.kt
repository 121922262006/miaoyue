package com.dsh.comic

/**
 * 订阅源。
 *
 * ⚠️ 与皮皮猫「来源」的根本区别：
 *   皮皮猫的「来源」是**指向具体网站（含盗版站）的抓取规则**；
 *   这里是**标准 RSS / Atom 订阅地址**——站点自己公开发布的订阅流。
 * 因此不含任何抓取规则，也不指向盗版站点。
 */
data class RssSource(
    val name: String,
    val url: String,
    val category: String,
    val desc: String,
    /** 是否启用（禁用后不出现在可用列表里，但保留配置） */
    val enabled: Boolean = true,
    /** 是否内置源（内置源删除后可用「恢复内置源」找回） */
    val builtin: Boolean = false,
    /** 锁定：批量/单个删除时都会跳过它，防止手滑删掉常用的源 */
    val locked: Boolean = false
)

/** 内置源仓库（首次运行时写入本地，之后以本地为准，可增删改） */
object RssSources {

    val CATEGORIES = listOf("全部", "科技", "编程", "资讯", "设计", "播客", "生活", "自定义")

    val BUILTIN: List<RssSource> = listOf(
        // ---- 科技 ----
        RssSource("少数派", "https://sspai.com/feed", "科技", "效率工具与数字生活", builtin = true),
        RssSource("酷 壳 CoolShell", "https://coolshell.cn/feed", "科技", "技术随笔与观点", builtin = true),
        RssSource("小众软件", "https://www.appinn.com/feed/", "科技", "实用软件推荐", builtin = true),
        RssSource("机器之心", "https://www.jiqizhixin.com/rss", "科技", "人工智能资讯", builtin = true),
        RssSource("Hacker News", "https://hnrss.org/frontpage", "科技", "英文技术社区头条", builtin = true),

        // ---- 编程 ----
        RssSource("阮一峰的网络日志", "https://www.ruanyifeng.com/blog/atom.xml", "编程", "每周分享与技术文章", builtin = true),
        RssSource("美团技术团队", "https://tech.meituan.com/feed/", "编程", "工程实践深度文章", builtin = true),
        RssSource("InfoQ 中文", "https://www.infoq.cn/feed", "编程", "架构与开发资讯", builtin = true),
        RssSource("V2EX", "https://www.v2ex.com/index.xml", "编程", "开发者社区最新主题", builtin = true),

        // ---- 资讯 ----
        RssSource("36氪", "https://36kr.com/feed", "资讯", "创投与商业科技", builtin = true),
        RssSource("澎湃新闻", "https://www.thepaper.cn/rss_newsDetail_25950.xml", "资讯", "国内时事", builtin = true),
        RssSource("BBC 中文", "https://feeds.bbci.co.uk/zhongwen/simp/rss.xml", "资讯", "国际新闻（中文）", builtin = true),

        // ---- 设计 ----
        RssSource("优设 UISDC", "https://www.uisdc.com/feed", "设计", "UI/UX 设计教程与灵感", builtin = true),
        RssSource("站酷 ZCOOL", "https://www.zcool.com.cn/rss", "设计", "设计师作品与文章", builtin = true),

        // ---- 播客 ----
        RssSource("内核恐慌", "https://pan.icu/feed", "播客", "程序员闲聊播客", builtin = true),
        RssSource("故事 FM", "https://storyfm.cn/feed", "播客", "亲历者自述故事", builtin = true),

        // ---- 生活 ----
        RssSource("月光博客", "https://www.williamlong.info/rss.xml", "生活", "互联网观察与随笔", builtin = true),
        RssSource("一席", "https://yixi.tv/feed", "生活", "演讲与人物故事", builtin = true)
    )
}
