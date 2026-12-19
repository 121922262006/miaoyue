## 装哪个

- **手机**：`app-arm64-v8a-release.apk`（arm64，Android 7.0+）
- **PC 模拟器**（MuMu 等）：`app-x86_64-release.apk`
- 不想挑：README 里有「最新版直链」按钮，永远指向当前版本。

## 国内下载慢？用镜像直链

把 `github.com` 换成 `ghfast.top`，同样永远指向最新版：

- 手机 arm64：https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-arm64-v8a-release.apk
- 模拟器 x86_64：https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-x86_64-release.apk

镜像也不快就换个网络（手机流量常常比 WiFi 快），或用支持 GitHub 加速的下载工具。

## 装完怎么上手

5 分钟最短路径见 [使用指南](https://github.com/121922262006/miaoyue/blob/public/docs/使用指南.md)。

一句话：装好 → 书架右上角「+」导入你自己的漫画文件夹 / ZIP → 点封面开读。
喵阅不内置书源、不联网抓图，内容是用户自己导入的。

## 从旧版升级

直接覆盖安装即可，书架和进度不会丢。所有发布包用同一份正式证书签名。

## 体积

两个 APK 各约 27–28 MB。端侧上色用不到的运行时库已从发布包移除
（该功能实验性、默认关闭，模型也不随包分发）；需要端侧上色走 debug/probe 变体或 PC 服务端。

## 已知限制

- 翻译是半自动：手机出初稿 → 导出 manifest → PC 精修 → 回传
- PDF 逐页渲染，支持有限
- 手机端 AI 上色不可用

详见 [README「已知限制」](https://github.com/121922262006/miaoyue#已知限制)。

有问题或建议请提 [Issue](https://github.com/121922262006/miaoyue/issues)。
