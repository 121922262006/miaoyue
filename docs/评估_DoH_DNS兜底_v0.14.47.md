# 评估 · DoH DNS 兜底（R83 / v0.14.47 · 三参考仓清单 P2 B-06）

> 清单 B-06「改法要点」：**先只设计评估**——OkHttp 自定义 `Dns` 接入 DoH；评估国内可用性与隐私取舍；待确有 DNS 污染反馈再做。本轮按清单只做评估与接入点设计，不落地运行时开关与网络代码，避免在无真实反馈时引入额外隐私面与解析复杂度。

## 1. 参考与喵阅现状（通读实现）
- 参考：EasyCopy `lib/services/doh_dns_resolver.dart:24-63`（纯 Dart RFC 1035 / 8484 编解码）、`network_transport.dart:1102-1109`（Host→IP 映射）。
- 喵阅现状（已 grep `UnknownHostException|OkHttpClient.Builder|\.proxy\(|dns\(|proxyMode`）：
  - `source/Fetcher.kt:277-285`：`HttpFetcher.sharedClient` 为进程级 OkHttp 单例（未设置自定义 `dns`，走 `Dns.SYSTEM`）；`buildFor` 从 `sharedClient.newBuilder()` 派生分档超时客户端并 `ProxyConfig.applyTo(b)`（`:290-298`）；`rebuildClients()` 清空派生缓存；
  - `source/ProxyConfig.kt:49-77`：代理有直连 / HTTP 两态 + 绕过列表（`BypassProxySelector`），`applyTo` 仅写 `proxySelector` 与 `proxyAuthenticator`，未触及 DNS；
  - `source/Fetcher.kt:170`：`ConnectException || UnknownHostException -> RetryPolicy.Failure.CONNECT`（按连接类失败重试）；`DownloadQueue.kt:93,108`、`MirrorFailover.kt:114,122` 同样把 `UnknownHostException` 归为可重试 / 连接失败；
  - `NetErrors.kt:79-80`：`UnknownHostException` 文案「域名解析失败：…检查地址拼写或本机 DNS」；
  - 其他独立客户端：`RemoteClient.kt:50,61`（WebDAV / 同步）、`Scraper.kt:48`（元数据）、`RhinoJs.kt:67`、`ImageProbe.kt:210`、`ServerColorizeBackend.kt:157` 各自 `OkHttpClient.Builder()`，均未接入统一 `Dns`；
  - 无 DoH / 自定义 DNS 偏好键（`Prefs`、`Backup.ALL_GLOBAL_PREFS_KEYS` 均无 `doh` / `dns`）。
- 结论：喵阅目前完全依赖系统 DNS；`UnknownHostException` 已被下载队列 / 镜像 failover 当作瞬时错误重排，但没有备用解析通道。

## 2. 方案设计（将来若做，按此接入）
### 2.1 纯逻辑层（可单测，不依赖 Android）
- `DohWire`：RFC 1035 查询报文编码（12 字节头：随机 ID、RD=1、QDCOUNT=1；QNAME 按标签长度前缀 + 末尾 0；QTYPE=A(1)/AAAA(28)，QCLASS=IN(1)）与响应解码（跳过问题区，解析 Answer 区，处理名字压缩指针、CNAME 链、TTL、A/AAAA 记录；截断 TC 位 / RCODE 非 0 / 无记录分别归类失败）；
- `DohEndpoint`：预置 `https://dns.alidns.com/dns-query`（阿里）、`https://doh.pub/dns-query`（腾讯 DNSPod），自定义 URL 可选；HTTPS + `application/dns-message`，POST（RFC 8484）优先，GET base64url 仅作兼容备选；
- `DohCache`：`host|type -> (ips, expireAt)`，容量上限（如 256 条）+ TTL 钳制（30s..10min）+ 负缓存短 TTL（≤30s），过期即删；
- `DohPolicy`：合并结果策略——系统解析成功且非空直接用系统结果（零额外延迟、零隐私外泄）；仅当系统 `UnknownHostException` / 空结果 / 超时，或用户显式开启「总是优先 DoH」时走 DoH；DoH 失败回退系统原结果。

### 2.2 OkHttp 接入点
- 新增 `source/DohDns.kt` 实现 `okhttp3.Dns`：`lookup(hostname)` 先查 `DohCache` → 命中即返回；未命中按 `DohPolicy` 走系统或 DoH → 写缓存；`InetAddress.getAllByName` 仅作最终兜底；
- 在 `HttpFetcher.buildFor` 里与 `ProxyConfig.applyTo(b)` 并列调用 `DohConfig.applyTo(b)`（与 B-01 同一处派生点，共享 `rebuildClients()` 失效）；
- 优先级 / 冲突顺序（先定义，避免和 B-01 代理、B-03 镜像打架）：
  1. **HTTP 代理开启时不做本地 DoH**：CONNECT / 绝对 URI 请求的域名交给代理解析，本地 `Dns.lookup` 只可能被 OkHttp 用于直连主机；对 `BypassProxySelector` 判定为直连的主机才应用 DoH（即在 `DohDns.lookup` 内先问 `ProxyConfig.bypasses(host)`，不绕过代理语义）；
  2. **DoH 仅用于业务域名解析**：DoH 端点自身主机（如 `dns.alidns.com`）通过 `OkHttpClient` 的默认 `Dns.SYSTEM` 解析（或预置已知 IP + SNI Host），绝不递归走 DoH；对 DoH 端点的请求专用一个不挂 `DohDns` 的精简客户端（短超时 connect 2s / read 3s / call 5s）；
  3. 与 B-03 镜像 failover 的关系：镜像 failover 是在「同一站点多域名」间切换；DoH 是解析兜底。顺序为「系统 DNS 失败 → DoH 解析 → 仍失败才进入镜像切换」，DoH 不替代镜像逻辑；
  4. 与 B-02 重试的关系：`UnknownHostException` 重试前若 DoH 成功给出 IP，则可继续原请求；DoH 也失败则仍按 `CONNECT` 失败交给现有有界退避。

### 2.3 偏好与设置（将来实现时）
- 全局键（登记 `Backup.ALL_GLOBAL_PREFS_KEYS`）：`doh_mode`（`off` 默认 / `fallback` 仅系统失败兜底 / `always` 优先 DoH）、`doh_url`（空 = 按 `doh_provider` 预置）、`doh_provider`（`alidns` 默认 / `dnspod` / `custom`）；
- 设置页：网络 → 代理下方新增「DNS 兜底（DoH）」说明行与三态选择，修改后 `DohConfig.refresh(ctx) → HttpFetcher.rebuildClients()`（同 `ProxyConfig.refresh` 模式）；
- 命中率 / 最近错误只存内存或 `doh_diag` 摘要键，便于用户反馈「到底有没有用」；
- 仅当 `doh_mode != off` 才安装自定义 `Dns`；默认 `off` 时 `OkHttpClient` 不设 `dns`，与现网行为逐字节一致。

### 2.4 其他客户端边界
- 首批只接 `HttpFetcher`（书源、发现、图片下载等主链路）；`RemoteClient`（WebDAV，常有内网域名，系统 DNS 更合适）、`Scraper`（元数据，CloudFailover 已有退避）、`ServerColorizeBackend`（多为局域网 IP）暂不接 DoH，避免内网域名被公网 DoH 解析失败；后续如有反馈再评估。

## 3. 国内可用性与隐私取舍
- **可用性**：阿里 DoH（`dns.alidns.com`）、腾讯 DoH（`doh.pub`）在国内一般可达，但同系统 DNS 一样可能被网络侧阻断 / 限速 / 劫持到错误 IP；DoH 只防「路径上的 DNS 篡改」，不防 IP 封锁 / SNI 阻断。部分校园网 / 企业网封 443 上的 `application/dns-message` 或未知 SNI；因此必须「失败回退系统 DNS」，且默认关闭。
- **HTTPS 证书**：DoH 证书校验走 OkHttp 默认 TrustManager；喵阅 `network_security_config` 仅放行少量局域网明文，DoH 为公网 HTTPS 不受影响。不使用 IP 直连 + 跳过证书校验（会破坏保密性）。
- **隐私**：DoH 会把域名查询暴露给所选 DoH 服务商（阿里 / 腾讯 / 自定义），相比运营商 DNS 只是换了信任对象；对私密书架 / 自建服务域名（如 WebDAV 内网主机）不应走 DoH（见 2.4 不接 `RemoteClient`）。不记录明文查询日志到磁盘。
- **性能**：系统解析成功时不查 DoH（`fallback` 模式零额外请求）；仅失败时多一次约 2–5s 的 HTTPS RTT，然后原请求重试；`always` 模式首次请求有缓存未命中成本，后续按 TTL 命中。
- **包体 / 依赖**：纯 Kotlin 手写 RFC 1035 编解码（参考 EasyCopy 思路独立实现，不抄代码），不引 OkHttp 之外的第三方 DoH 库，包体增量可忽略。
- **合规 / 参考许可**：EasyCopy 为 GPL-3.0，仅借鉴「纯编解码 + Host→IP 映射」思路，独立实现 Kotlin 类与测试，不复制源码 / 类名。

## 4. 验收标准（将来实现时）
- 纯 JUnit：查询报文编码字节级快照（A / AAAA / 多标签 / 尾点 / 大小写域名）；响应解码覆盖压缩指针、CNAME 链、多 A 记录、TC 截断、RCODE 失败、空 Answer、畸形包不崩；TTL 钳制与缓存容量边界；
- Robolectric：默认 `off` 时 `HttpFetcher` 客户端 `dns` 仍为 `Dns.SYSTEM`；`fallback` 时自定义 `DohDns` 生效；系统解析成功不触发 DoH；DoH 失败回退系统结果；代理开启 + 直连绕过主机走 DoH、代理主机不走；`rebuildClients` 后新配置生效；
- 偏好：`doh_mode` 三态默认 `off`、`doh_url` 清洗、三个键登记备份白名单、恢复默认清回 `off`；
- 端到端（真机 / 模拟器）：在模拟 `UnknownHostException` 场景下（hosts / 测试域名）`fallback` 模式可经 DoH 解析并完成请求；关闭开关时行为与基线一致。

## 5. 本轮决定（低风险保守取舍）
- **暂不实现运行时 DoH**：清单明确「待确有 DNS 污染反馈再做」；目前无用户反馈 / 真实污染样本，且默认开启会引入第三方 DNS 隐私面、与 B-01 代理 / B-03 镜像的交互尚未经真机验证；本评估给出接入点、优先级顺序、隐私取舍与验收清单，待出现反馈即可按 2.x 落地（预计 S/M 工作量，一轮可完成纯逻辑 + `DohDns` + 设置页 + 测试）；
- 本轮只新增两份仓的评估文档与版本记录，不改业务代码、不新增偏好键、不改备份清单；门禁沿用既有全部单测。
