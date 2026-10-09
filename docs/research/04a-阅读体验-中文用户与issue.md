# 喵阅 · 阅读体验（Reader UX）专项调研

**口径**：下表「用户怎么说」栏为**原话摘录**（照抄，含错别字）或**官方文档/更新日志事实**，均可在来源列点开核对；「可改进点」栏是**我的归纳**，非用户原话。酷安、贴吧、NGA 本次抓取被 403/登录墙拦截（例：[NGA 帖](https://ngabbs.com/read.php?tid=39492212) 返回「访客不能直接访问」，[贴吧帖](https://tieba.baidu.com/p/8713601868) 返回百度安全验证），故中文社区声音主要取自 GitHub 中文 issue 与少数派，未能取证的维度标「未取得」。正文约 1400 字，不含链接。

## 一、六维度用户声音

| 体验维度 | 用户怎么说（原话摘录 / 官方事实） | 来源 | 可改进点（归纳） |
|---|---|---|---|
| 翻页动画 | 「我正在尝试为它开发墨水屏的支持……关闭页面动画后单击翻页的动画确实被禁用了，但是滑动手势仍然存在翻页动画」 | [venera#745](https://github.com/venera-app/venera/issues/745) | 动画开关须同时覆盖点击与滑动两条路径 |
| 点击区域 | 「左手握持的时候手指勾不到右半区翻下一页，就得进设置反转点击。两手交换就得来回倒腾」 | [venera#743](https://github.com/venera-app/venera/issues/743) | 除左右三分区外，给「上下半区」「两侧」方案 |
| 点击区域 | 「单击屏幕正中间就可以呼出菜单，现在我单点屏幕正中间，就只能上下翻页……无法进入设置页面」 | [PicaComic#529](https://github.com/wgh136/PicaComic/issues/529) | 触发范围设上限并留可复位入口，避免把菜单区吃掉 |
| 翻页方向 | 「Default reading mode: Paged (right to left)……Right-to-left, the default way of reading manga」 | [Mihon 阅读设置文档](https://mihon.app/docs/guides/reader-settings) | 方向按作品记忆，不按全局 |
| 条漫滚动抖动 | 「退出后再次进入这一章节会定位到先前看的那一页，然后往前滑，随着图片加载，会有抖动感，尤其是韩漫这种一页图片尺寸非常大的漫画下感觉非常明显」 | [MangaReader#93](https://github.com/youniaogu/MangaReader/issues/93) | 持久化已加载图片宽高做占位，防回滚抖动 |
| 条漫卡顿 | 「The longer the individual images, the more it lags」；提议按 1:4 长宽比自动切图 | [Neko#365](https://github.com/nekomangaorg/Neko/issues/365) | 超长图分块解码，只渲染当前及邻近区段 |
| 连续模式跨章 | 「下一话的拖动判定距离有点过长了（至少在我设备上要从底部滑动到屏幕中部，比较刻意了）」 | [venera#816](https://github.com/venera-app/venera/issues/816) | 跨章判定距离可调 |
| 亮度手势 | 「KOReader的侧边滑动快捷键调整灯光，抬起手后才执行，太不现代了！我模仿Kobo原系统的灯光交互逻辑，实现亮度随手指的滑动动态变化」 | [koreader-lightflow](https://github.com/wtfffffffff511/koreader-lightflow.koplugin) | 左缘上下滑跟手实时改亮度，抬手不延迟 |
| 误触 | 「阅读中手指滑动结束会很容易触发操作栏弹出，很影响全面阅读」 | [venera#680](https://github.com/venera-app/venera/issues/680) | 滚动停止后加冷却窗口再接受点击 |
| 误触 | 「旧版的翻页很舒服，更新之后过于灵敏，容易一下翻过好几页」 | [PicaComic#669](https://github.com/wgh136/PicaComic/issues/669) | 翻页节流，同一次手势只出一页 |
| 手势冲突 | 「条漫模式阅读时，右滑返回容易误返回到漫画详情页……轻点屏幕唤起底部进度条界面，如果不是很精准地拖动，也会触发右滑返回的逻辑」 | [venera#658](https://github.com/venera-app/venera/issues/658) | 条漫下把返回手势收窄到左缘，进度条热区加宽 |
| 音量键 | 「点按和按键（音量键之类的）没法在看完上一话时自动跳转下一话……我认为按键是很难误触的」 | [venera#250](https://github.com/venera-app/venera/issues/250) | 音量键可翻页、可跳章、可反向 |
| 清晰度 | 「在阅读器中浏览时，JPG 图片出现可见模糊/伪影，质量低于原图」；「导入本地漫画到app中观看时，发现画质变低」 | [venera#800](https://github.com/venera-app/venera/issues/800)、[#646](https://github.com/venera-app/venera/issues/646) | 默认按原图解码，渲染质量开放 high/medium |
| 老图源 | 「早年的扫图、压缩过的合集、从硬盘里翻出来的 ZIP 和 RAR……线条发糊，网点发脏，小字边缘像被水泡过」 | [少数派 MMReader](https://sspai.com/post/110927)（作者自述，利益相关） | 可选锐化/提升对比度，默认关闭 |
| 双页跨页 | 「双页阅读时，存在拼页不正确的情况，希望能……推出切换双页拼接的功能」；「两页拼凑起来的跨页图会被拆开，阅读起来就很难受」 | [PicaComic#304](https://github.com/wgh136/PicaComic/issues/304)、[venera#647](https://github.com/venera-app/venera/issues/647) | 首页单页开关注 + 一键错位纠正；官方亦承认双页难做（[FAQ](https://mihon.app/docs/faq/reader)） |
| 平板/横屏 | 「横屏时UI跟前摄所在的屏幕区域存在冲突，部分内容会被摄像头遮挡」 | [venera#604](https://github.com/venera-app/venera/issues/604) | 挖孔/刘海区按 cutout 安全区避让，可开关 |
| 夜间 | 「这个条太刺眼了，在白天都很刺眼……在晚上亮度没那么高的时候更刺眼了」 | [PicaComic#664](https://github.com/wgh136/PicaComic/issues/664) | 纯黑底 + 低亮度下 UI 元素不做高对比亮色 |
| 墨水屏 | 「在墨水屏设备上阅读漫画时，随着翻页次数增加，残影会逐渐累积」；「我有一台汉王clear 6 turbo……感觉使用起来非常痛苦」 | [venera#834](https://github.com/venera-app/venera/issues/834)、[#745](https://github.com/venera-app/venera/issues/745) | 翻页全屏闪刷开关 + 关动画 + 关惯性滚动（Mihon 已有 E-ink「Flash on page change」，见文档） |
| 续读标识 | 「希望能更直观的显示上次看的是哪一话，例如……加一行『最后阅读：第xx话』」 | [PicaComic#709](https://github.com/wgh136/PicaComic/issues/709) | 书架/详情页显式标出「续读位置」 |
| 章节进度 | 「仅仅显示当前阅读页数进度而不知道章节进度，不太合理」 | [venera#832](https://github.com/venera-app/venera/issues/832) | 同时给「本章第 n/N 页」与「本作进度 %」 |
| 跨设备同步 | 「必须在前一个设备手动同步[上传数据]，另一个设备再手动[下载数据]，历史记录才会同步」 | [PicaComic#687](https://github.com/wgh136/PicaComic/issues/687) | 启动即静默同步并做冲突合并；Mihon 亦在修（[0.19.4](https://mihon.app/changelogs/v0.19.4)「fix progress sync issues for Suwayomi」） |
| 读过的章变未读 | 「Previously read chapters appear as unread」 | [Mihon#4006](https://github.com/mihonapp/mihon/issues/4006) | 进度以本地作品 ID 为主键，勿随源变动重置 |
| 大图 OOM | 「An ENOMEM (Out of Memory) error gets displayed and the comic is impossible to open」（936MB CBZ / 2GB RAM） | [Mihon#1973](https://github.com/mihonapp/mihon/issues/1973) | 压缩包流式读取，不整包解压；低内存档位 |
| 越读越卡 | 「While reading, changing pages starts becoming sluggish. Becomes worse until inevitably crashing」 | [Mihon#222](https://github.com/mihonapp/mihon/issues/222) | 位图池上限 + 回收验证；Mihon 亦在降内存（[0.19.4](https://mihon.app/changelogs/v0.19.4)） |
| 高清图掉帧 | 「漫画源过于高清导致页面滑动时卡顿」；「能感觉到掉帧，尤其是快速滑动的时候」 | [venera#591](https://github.com/venera-app/venera/issues/591)、[#520](https://github.com/venera-app/venera/issues/520) | 预解码到目标尺寸，避免全尺寸位图入帧 |
| 阅读时长 | 「Fix reader not saving read duration when changing chapter」 | [Mihon 0.19.4](https://mihon.app/changelogs/v0.19.4) | 切章/退后台即落盘时长 |
| 页码显示 | 「在颜色淡的画面时看不清页数显示」；「翻页时会自动消失」 | [PicaComic#509](https://github.com/wgh136/PicaComic/issues/509)、[#518](https://github.com/wgh136/PicaComic/issues/518) | 页码加描边/底色，状态持久化 |
| 常亮/状态栏 | 「Keep screen on」默认关；「Fullscreen」「Show content in cutout area」独立开关 | [Mihon 阅读设置](https://mihon.app/docs/guides/reader-settings) | 三项独立且记住上次状态 |
| 单手可达 | 「更加有利于单手操作，换手后也可以轻松点击翻页」 | [venera#626](https://github.com/venera-app/venera/issues/626) | 主要动作放屏幕下半区 |

**未取得原话的维度**：截屏/长截图、启动耗时（仅见「打开即无响应」，[venera#498](https://github.com/venera-app/venera/issues/498)，非纯启动慢）；酷安/B站评论受平台限制未抓取。

## 二、按「用户痛感 × 实现成本」排序的 Top 10

| # | 改进项 | 成本 |
|---|---|---|
| 1 | 图片默认按原分辨率解码，渲染质量开放 high/medium（治「比原图模糊」） | 极小 |
| 2 | 双页模式加「首页单页」错位纠正开关 + 横图跨页识别 | 小 |
| 3 | 点击区域预设（三分区/L 形/上下半区/两侧）+ 反转 + 触发范围设上限 | 小 |
| 4 | 续读位置显式化：书架标「读到第 xx 话/第 n 页」，并给章节进度 % | 极小 |
| 5 | 左缘上下滑跟手实时调亮度（抬手不延迟） | 小 |
| 6 | 墨水屏开关组：翻页全屏闪刷 + 关动画 + 关惯性滚动 | 小 |
| 7 | 条漫持久化图片宽高做占位，消除回卷抖动 | 中 |
| 8 | 预加载窗口可调 + 请求去重，防重复拉图与内存峰值 | 中 |
| 9 | 超长图/跨页宽图自动切块或旋转适配 | 中 |
| 10 | 低内存档位：位图池上限 + 压缩包流式读取（治 OOM 闪退） | 大 |
