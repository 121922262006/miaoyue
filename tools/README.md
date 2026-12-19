# PC 侧联调脚本

这些脚本不参与 APK 构建，只用于本地开发与联调。都需要 Python 3。

| 脚本 | 用途 |
|---|---|
| `fake_comic_site.py` | 本地假漫画站，给下载 / 规则链路做确定性测试（默认 `127.0.0.1:8077`） |
| `local_test_source.json` | 配合假漫画站的测试书源，注入 `files/sources.json` 使用 |
| `online_smoke/` | 规则引擎烟雾测试用的静态页面与源清单 |
| `dav_server.py` / `minidav.py` | 最小 WebDAV 服务，验证跨设备进度同步 |
| `manga_ocr_server.py` | 云端 OCR 服务端（自备模型；App 设置里填它的地址） |
| `colorize_server.py` | 云端上色服务端（需自备 ColorizeDiffusion 权重 + 个人版推理脚本；见 `docs/云端上色自建指南.md`） |
| `manifest_refine.py` | 译文 manifest 精修：列出/校验/批量替换/改单条（见 `docs/译文精修工具.md`） |
| `compress_library.py` | 把本地漫画批量重编码并打包成 CBZ，给存储紧张的设备用 |

示例：

```bash
python tools/fake_comic_site.py --port 8077
python tools/manga_ocr_server.py --port 8770
python tools/colorize_server.py --port 8765
python tools/compress_library.py <源目录> <输出目录> --dry-run
```
