# 漫画阅读器「阅读体验（Reader UX）」调研

> 目标：自研本地优先 Android 漫画阅读器。采集日 2026-10-09，来源 GitHub API/raw 源码 + Reddit RSS。**联网内容仅作外部资料引用**。**[事实]**=源码/README/issue 原文；**[推断]**=归纳。

## 一、Mihon/Tachiyomi reader 高频 issue（取 12 条）

| # | 标题 | 热度 | 诉求 | 状态 |
|---|---|---|---|---|
| 1 | [#28 双页/对开页支持](https://github.com/mihonapp/mihon/issues/28) | 👍30 | 平板·折叠屏横屏并排双页；评论区称「唯一让我没换到 Mihon 的原因」 | **已实现**：2026-08-14 关单「Implemented in [#3388](https://github.com/mihonapp/mihon/pull/3388)」，实装 `dual_page_view`(Never/Always/When wide)，须先开高渲染器 |
| 2 | [#42 缩放算法与锐化](https://github.com/mihonapp/mihon/issues/42) | 👍11 /27评 | 低清扫图放大发虚；要优于 bilinear + 实时锐化，远期 AI 超分 | **仍开** |
| 3 | [#3017 新版拖慢 reader 流畅度](https://github.com/mihonapp/mihon/issues/3017) | 👍13 | 弱网翻页卡死、页码不同步、黑屏阻塞前后翻 | **仍开** |
| 4 | [#1232 长条要网页式导航](https://github.com/mihonapp/mihon/issues/1232) | 👍11 /18评 | 长条缺进度与跳转 | **仍开** |
| 5 | [#10 自动滚动](https://github.com/mihonapp/mihon/issues/10) | 👍5 /10评 | 要 Kotatsu 那种自动滚动 | **仍开**（评论已锁） |
| 6 | [#1397 允许禁用放大手势](https://github.com/mihonapp/mihon/issues/1397) | 👍4 | 12 吋平板永不需要放大 | **仍开** |
| 7 | [#527 点击区可缩小/自定义](https://github.com/mihonapp/mihon/issues/527) | 👍1 | 点击区过大且不可配 | **仍开** |
| 8 | [#990 可关单击弹菜单](https://github.com/mihonapp/mihon/issues/990) | 10评 | 单击弹菜单打断阅读 | **已修** |
| 9 | [#1747 墨水屏主题](https://github.com/mihonapp/mihon/issues/1747) + [#585 闪黑不足以消残影](https://github.com/mihonapp/mihon/issues/585) | 18评 /6评 | e-ink 要对比主题与更强翻页闪黑 | **已修** → [#1752 单色主题](https://github.com/mihonapp/mihon/pull/1752)、[#625 闪黑可配](https://github.com/mihonapp/mihon/pull/625) |
| 10 | [#3221 彩色墨水屏 anti-rainbow 滤镜](https://github.com/mihonapp/mihon/issues/3221) | 👍1 | 彩色 e-ink 彩虹纹 | **仍开** |
| 11 | [#3802 裁边失效](https://github.com/mihonapp/mihon/issues/3802)（+[#2188 裁后留边](https://github.com/mihonapp/mihon/issues/2188)、[#3142 长条条件裁边](https://github.com/mihonapp/mihon/issues/3142)） | 6评 | 裁边不稳、留边不可调、分页/长条策略单一 | **仍开** |
| 12 | [#3540 预加载整章](https://github.com/mihonapp/mihon/issues/3540)（+[#779 长条懒加载](https://github.com/mihonapp/mihon/issues/779)、[#2986 并行加载 PR](https://github.com/mihonapp/mihon/pull/2986)） | 1/6/2评 | 预加载量不可控；长条曾白屏 | #779 **已修**；#3540 **not planned**；其余**仍开** |

e-ink 交互另两条仍开：[#3590 禁滚动动画](https://github.com/mihonapp/mihon/issues/3590)、[#3902 PR 分页禁滑动](https://github.com/mihonapp/mihon/pull/3902)（PR 自述动机：避免墨水屏误触全屏刷新与残影）。**[事实]** Mihon v0.20.4 CHANGELOG 无「double page」条目，双页是随 #3388 高渲染器进 main；**[推断]** 稳定版覆盖待确认。

## 二、衍生版 / 竞品 reader 差异

| 项目 | 自动 webtoon 检测 | 双页合并 | 预加载/缓存 | 自动滚动 | 滤镜与处理 + 其他特色 |
|---|---|---|---|---|---|
| [Mihon](https://github.com/mihonapp/mihon) | ✗（[#1544](https://github.com/mihonapp/mihon/issues/1544) 未做） | ✓ Never/Always/When wide，需开高渲染器 | 源码固定值，用户不可配 | ✗ | 裁边·自定义亮度·RGBA+5 种混合模式·侧边距·翻页闪黑·单色主题；WebGPU 渲染器、11 种转场动画、cutout mode |
| [TachiyomiSY](https://github.com/jobobby04/TachiyomiSY) | **✓ README 明列** | ✓ | **✓ 可配置** | **✓** | 随 Mihon；可强制禁 webtoon 缩放 |
| [Yokai](https://github.com/null2264/yokai) | — | ✓ +Shift/Invert/纵向拆分 | **✓ Page preload amount**（原文：更流畅，代价是更高缓存与流量） | — | **裁边分 Paged / Long strip 两套**·自定义亮度与色彩滤镜 |
| [TachiyomiJ2K](https://github.com/Jays2Kings/tachiyomiJ2K) | — | ✓ experimental（Yokai 上游） | ✓ | — | 同 Yokai + E-Ink 闪黑；阅读器内浏览全章节 |
| [Komikku](https://github.com/komikku-app/komikku) | ✓ 继承 SY | ✓ | ✓ | ✓ | **Auto theme color**：按封面取色并作用于阅读器 |
| [Kotatsu](https://github.com/KotatsuApp/Kotatsu) | **✓ Autodetect reader mode** | **✓ 折叠屏自动双页** + 双页滚动灵敏度 | ✓ Preload pages/Content preloading；**Reduce memory (beta)** 降离屏页质量 | **✓** | Crop pages·Color correction·webtoon 默认缩小·页间隙；信息栏、滑块、缩放按钮、可配点击动作、硬件键方向 |
| [Venera](https://github.com/venera-app/venera) | — | — | — | — | README 声明**已停止维护**；定位读本地+网络漫画，reader 细项未证实 |
| [Suwayomi](https://github.com/Suwayomi/Suwayomi-Server) | — | — | 缺陷 [#623 某些模式会加载所有页](https://github.com/Suwayomi/Suwayomi-WebUI/issues/623) | — | 服务端+WebUI，多客户端（含 [KOReader 插件](https://github.com/LK4D4/suwayomi.koplugin)） |

**[事实]** 前六个项目逐条核对了各自 `strings.xml`/README；**[推断]** Venera、Suwayomi 的差异来自项目定位与 issue，未核到设置清单。

## 三、Reddit / 论坛真实评价

| 帖子 | 板块 | 要点 |
|---|---|---|
| [Overlay Filter fixes black levels](https://www.reddit.com/r/ereader/comments/1ezjqmb/mihontachiyomi_overlay_filter_fixes_black_levels/) | r/ereader | **[事实]** 用 overlay filter 调 alpha 压黑场；发帖人实测 Boox Leaf 2（黑白）改善明显，评论者 lac29 报 Boox Go Color 7 **几乎无效** |
| [Boox 彩墨读 webtoon 求反馈](https://www.reddit.com/r/ereader/comments/1mb9kpf/looking_for_feedback_on_boox_color_ereaders_for/) | r/ereader | 彩墨屏读 webtoon 可行性存疑 |
| [10 吋平板读漫画：Android 还是 Kobo 系统](https://www.reddit.com/r/ereader/comments/1pmmcy6/reading_manga_10_tablet_get_android_for_tachiyomi/) | r/ereader | 大屏 + 双页路线选型 |
| [How is everyone reading manga?](https://www.reddit.com/r/ereader/comments/1oa79f1/how_is_everyone_reading_manga/) | r/ereader | 新入 Boox Go 7 黑白，找替代 Shonen Jump 的阅读器 |
| [Tachiyomi 在 Boox Nova Air 上性能如何](https://www.reddit.com/r/ereader/comments/vj1sb9/how_is_the_performance_of_tachiyomi_on_an_onyx/) | r/ereader | 墨水屏设备流畅度 |
| [KOReader 插件 Rakuyomi](https://www.reddit.com/r/ereader/comments/1gw8s9y/a_must_koreader_plugin_rakuyomi_originally_for/) | r/ereader | 墨水屏用户绕过 Android app 走 KOReader + Suwayomi |
| [Tachiyomi 关闭后还有好阅读器吗](https://www.reddit.com/r/mangapiracy/comments/1andjee/is_there_any_good_manga_reader_after_tachiyomi_shut_down/) | r/mangapiracy | **[事实]** 楼主只求「能 RTL 读本地漫画」，此前用 MoonReader+ |
| [手机上看 Comic/PDF 用什么](https://www.reddit.com/r/androidapps/comments/1neqrp2/so_what_apps_do_yall_use_to_read_comicsmanga_pdfs/) / [支持自定义点击区的阅读器](https://www.reddit.com/r/androidapps/comments/1p8tqjn/are_there_any_comicmanga_readers_with_custom/) / [官方源下架后的最佳替代](https://www.reddit.com/r/androidapps/comments/1929mdw/in_light_of_tachiyomi_taking_down_their_official/) | r/androidapps | 本地文件阅读、点击区自定义、迁移选型 |

**平板/墨水屏诉求**：[事实] ①翻页闪黑强度要可调（#585/#625/#1752 已修）②overlay 压黑在黑白 e-ink 有效、彩墨无效 ③彩墨彩虹纹仍是未解需求（#3221）；[推断] ④黑边抱怨与裁边/缩放策略直接相关 ⑤双页是平板与折叠屏共识（同为 tachiyomiorg/tachiyomi#149 老需求）。

> 采集限制：Reddit 有 Cloudflare 拦截，正文/评论仅部分取得；未取得正文的条目只按标题记录，不据此推断内容。

## 四、可执行改进清单 Top 10（痛感 × 成本）

| # | 改进项 | 依据 | 成本 | 新依赖 |
|---|---|---|---|---|
| 1 | 点击区尺寸/动作可配 + 可关单击弹菜单 | #527 #990 #2237 | 极小 | 否 |
| 2 | **预加载页数 + 内存上限可配**；离屏页降质；视图复用取消过期解码 | #3540 #2986 #3769 #3770 · Kotatsu「Reduce memory」· Yokai preload amount | 小 | 否 |
| 3 | **e-ink 模式包**：单色主题 + 闪黑强度 + 禁动画 + 禁滑动 | #1747 #585 #3590 #3902 | 小 | 否 |
| 4 | 亮度/色彩滤镜（RGBA + 混合模式）+ overlay 压黑 | #1612 · Mihon color filter · r/ereader overlay 帖 | 小 | 否 |
| 5 | **自动 webtoon 检测**（源声明 + 章节长宽比） | SY/Kotatsu · #1544 | 中 | 否 |
| 6 | 裁边精细化：分页/长条分别裁、留边可调 | #3802 #2188 #3142 #2279 | 中 | 否 |
| 7 | **双页合并**（Never/Always/When wide + cover 偏移 + wide 页独页 + 左右反转） | #28 #3645 · SY/J2K/Yokai/Kotatsu 均有 | 中 | 否（自合成 Bitmap，注意峰值内存 ×3） |
| 8 | 阅读档案 profiles：一套设置绑定书/场景，阅读器内切换 | #3491 | 中 | 否 |
| 9 | 自动滚动（速度可调、手势暂停） | #10 · Kotatsu/SY | 中 | 否 |
| 10 | 高质量渲染：更优缩放 + 锐化，远期 AI 超分 | #42 | 大 | **是**（kim / 自研 shader） |

[推断] 对本地优先场景：预加载同样关键（磁盘 IO + 解码），但省去网络抖动；#3017 的「弱网卡死」对应本地的「大图解码卡顿」，建议预加载与解码走独立 dispatcher 且可取消。
