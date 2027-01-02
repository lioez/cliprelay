# 临时会话实施与验收清单

**当前 M3 主体完成（待独立复核与真机联调）。** [总览](../temporary-room.md) · [网页交互](quick-connect.md) · [正式协议](../protocol.md) · [路线图](roadmap.md)。正式版基线为 1128d12。

## M2-A 任务一 · 可操作的网页界面

- [x] `web/temp/` 使用原生 TypeScript + Vite（21 个 npm 包，产物 gzip 仅 `11.31 kB`），运行无外部 CDN、字体、追踪与 Node 服务。`npm run build`（`tsc --noEmit && vite build`）`74 ms` 通过。
- [x] 已实现 11 种本地演示状态、复制与选区、输入、图片操作和隐私遮挡。真实网页尚未接入。
- [x] 浏览器实测 1366×768 浅色、深色、390×844 窄屏、零控制台错误、零外部请求；修复并复测倒计时原地更新（输入 6 位码不失焦）与窄屏底部预览条标签防折行（高度 `88→62 px`）。`已锁定` DOM 完全移除 `0042`。

## M2-A 任务二 · 协议收尾

- [x] **P1 核对时序**。[protocol.md](../protocol.md) §13.3 已统一：短码流程由房主在 `approve` 时确定最终 `preset` 与 `session_expires_at` 并计算 `th`/`SAS`/`host_confirm`，访客在 `POST /v3/temp/claim` 取得最终参数后才计算核对并发送 `guest_confirm`，独立测试端正常路径已通过，正式网页待接入。
- [x] **P2 字段规范**。新增 `valid_b64url_32`（43 字符无填充 Base64URL 且校验末尾 2 个填充位为 0）统一约束 `valid_pk`、`host_confirm` 与 `key_confirm.tag`；`valid_hex` 仅接受小写 hex；`msg.id` 缺失或非法时明确拒绝（`bad_id`），不再静默生成替代 ID。已由 `p2_rejects_non_canonical_confirm_and_missing_msg_id` 与 `m1a_...` 验证。
- [x] **P3 连接绑定**。实际写入完成后按当前接收连接 ID 记录结果，旧写入不能推进新连接。确认超时边界单列 B0-1。

## M2-A 任务三 · TypeScript 独立互操作

- [x] 新增可复用生产协议模块 [v3.ts](../../web/temp/src/protocol/v3.ts)（`@noble/curves` + `@noble/ciphers` + `@noble/hashes`，纯 JS/TS 零 Node 专属 API）与独立 Rust 房主客户端 [temp_interop_host.rs](../../crates/server/examples/temp_interop_host.rs)，通过 [interop.ts](../../web/temp/tests/interop.ts) 在本机隔离 `cliprelay-server` 上无共享内存完成跨进程验证。
- [x] **2×3 共 6 组配对全过**（扫码/六位短码 × 默认/相对/绝对时间）：SAS 双端一致、最终截止时间一致、`GET status` 只读无令牌、`POST claim` 幂等、零 `rooms.json` 创建。
- [x] 正式 v3 AAD（`session_id:role:msg_id`）完成 **Rust → TS 与 TS → Rust 双向文字（`0042`/中文/缩进/换行/Emoji）及有效 1×1 PNG 图片**往返，并验证篡改 AAD 角色被拒绝。注：TS 运行于 Node.js v26.13.0，真实浏览器在线联调留待 M2-B。

## M2-A.1 独立复核结果

Rust 71 通过、1 忽略，含 21 项临时测试。typecheck 覆盖 src 与 tests，test:v3、build、git diff --check 通过。interop 独立复跑 3×8 全过。Node.js 使用二维码公开字段，尚未实测摄像头或真实双网页。未重跑全端及真机。

### 已复核的行为

- [x] **A1 连接绑定**　队列接收与写入完成分离。替换连接与迟到回调通过函数级测试，真实队列延迟和断开留 B0-1。
- [x] **A2 手动复制**　macOS Chromium 选区立即及 3 秒后均为 0042，⌘C、⌘V 实际粘贴一致。Windows 待测。
- [x] **A3 · U2 结束清理**。新增统一 `resetSessionState()` 清理 `messages`、`draftText`、`shortCode`、`inputError`、`isComposing`、`lightboxUrl`、`shielded`、选区及 `objectURL`；浏览器实测 `已连接·空` 输入 `TEST-DRAFT` → `已结束` → `已连接·空` 后输入框为空 `""`。
- [x] **A4 遮挡**　空会话发送首条后模拟 pageshow persisted，遮挡层和 inert 均生效。真实缓存恢复待测。

### 已验证部分与剩余范围

- [x] **A5 基础校验**　密文 8 MiB、明文 2 MiB、消息 ID、结构、图片声明宽高及像素限制已实现。实际格式和字段入口见 B0-2、B0-3。
- [x] **A6 · U4 提示与焦点**。Toast 独立 DOM 更新，出现与 2.8 秒后消失均不触发 `render()`；浏览器实测触发 `清空记录` 提示后连续输入 `KEEP-`（提示可见）与 `FOCUS`（提示消失后，未重聚）保持焦点与完整内容。
- [x] **A7 历史预算**　第 21 条淘汰最早记录。9 份 2 MiB 模拟文件剩 8 份并观察到一次 URL 释放。仅验证计量，未验证真实图片解码内存，连续超长文字压力测试未完成。
- [x] **A8 · P1 扩展测试**。[interop.ts](../../web/temp/tests/interop.ts) 保留原 6 组并新增 **`QR override 30m -> 90m`** 与 **`QR override quick -> class`**（共 8 组），访客严格使用 `claim` 最终参数独立计算 SAS 与双向图文。新增 `tsconfig.tests.json` 并纳入 `npm run typecheck`（`src` + `tests` 零报错）。两轮合计 **16/16 全过**（TS 运行于 Node.js v26.13.0）。
- [x] **A9 规划同步**　本次已统一总览、路线图、机房交互、安全评审和交接。下次按 B0-8 更新实际结果。

## M2-B 开发与验收

### 接入真实通信前必须通过

- [x] **B0-1 确认截止**　已修复 [temp.rs](../../crates/server/src/temp.rs)：`mark_confirm_delivered` 顶部强制调用 `evaluate_clock(now, buffer_bytes)`，即时补发与队列写入两处路径在写入前及完成后均持锁重取时间、核对绝对截止、60 秒确认期限、终态及精确接收连接 `conn_id`，终态时清理 `handoffs`。新增 `b01_confirm_delivery_enforces_deadlines_and_terminal_state` 覆盖截止前、恰好截止、跨截止写回、提前到期、已结束不复活及断开替换。
- [x] **B0-2 图片内容**　已在 [v3.ts](../../web/temp/src/protocol/v3.ts) 新增 `inspectImageBytes`（PNG 块遍历至 `IEND`、JPEG `SOF`、WebP `VP8X`/`VP8`/`VP8L`），解码像素前核对真实格式、MIME、声明尺寸与像素预算；发送端同步预检。`v3-validation.test.ts` 与 Playwright 双浏览器均已验证伪 PNG 拒收且后续正常图片不受影响。

### 同阶段完成

- [x] **B0-3**　`v3.ts` 新增 `parseCanonicalBase64Url32`，统一用于 `session.ts`（`join`/`claim`/`key_confirm`）与 `interop.ts`。
- [x] **B0-4**　`interop.ts` 补齐 `duration_ms` 与独立 `expires_at` 断言（不再仅比对双方一致），并新增六位短码改批与预设变更用例，扩展至 **10 组**。
- [x] **B0-5**　`appendMessage` 返回 `evicted` 计数，合并进发送/接收成功提示（双浏览器实测：`已发送，已移除最早的 1 条记录`）。
- [x] **B0-6**　`Ctrl+Enter` 发送后保持 `#composer-input` 焦点；接收/状态更新仅局部更新列表与状态角标，不重建输入区。
- [x] **B0-7**　新增可复跑 [test_temp_web.py](../../web/temp/tests/browser/test_temp_web.py)（`npm run test:browser`），覆盖 `mode=off` 503、严格 CSP、真实二维码、双浏览器配对、回执、选区保持、伪 PNG 拒收、20 条淘汰、模拟 `pageshow` 遮挡、`inert`、锁定/解锁/远程结束、零外部请求与零持久化。
- [x] **B0-8**　已同步更新 `engineering.md`、`temporary-room.md`、`HANDOFF.md`、`COLLAB.md`。

### 正式网页联调及停止条件

- [x] 已通过 `crates/server/build.rs` + `crates/server/src/temp_web.rs` 将正式 `web/temp/dist` 静态内嵌至 `cliprelay-server`（`/t`、`/t/`、`/t/assets/{*file}`），并更新 `deploy/Dockerfile`；`mode=off` 返回 503；严格 CSP（`style-src 'self'` 无 `unsafe-inline`）、`no-referrer`、`DENY`、`no-store`。正式产物 **零演示数据/钩子**：`index.html` 0.48 kB（gzip 0.33 kB）、CSS 10.63 kB（gzip 2.77 kB）、JS 102.51 kB（gzip 35.03 kB）。
- [x] 本机隔离实例已完成两个独立 Chromium 上下文的真实 E2E 图文互传、回执、锁定、结束与零落盘验证；真实 HTTPS/WSS 证书、跨浏览器（Safari/Firefox/Edge）与手机真机网页待 M2-C。
- [x] 已完成 `make verify-rust`、`git diff --check`、TS `typecheck`/`test:v3`/`build`、`interop`（2×10=20/20）、`test:browser`。停在 M2-B，不部署、不发布、不进入 M2-C。

## M1.1 复核基线（2027-01-01）

上次 make verify 通过。Rust 69 通过、1 忽略，macOS 41 通过，Android 使用缓存。7 项专项各重复 5 次通过。下表按实际覆盖标记。

| 编号 | 已完成并验证的部分 | 仍需处理 |
| --- | --- | --- |
| A / P1 | Rust 六组配对运行通过，房主统一提交绝对时间 | 使用共享变量，短码核对时序与独立端验证见任务二、三 |
| B / P3 | 缓存确认标签、拒收入队返回错误、访客先发后断线重连 | 入队后的中断与端侧验证见任务二 |
| C | ✅ 双端恢复冻结，单端不延长 | 保留回归 |
| D / P4 | ✅ auth_epoch 与共用生产判断阻止快速解锁、恢复后旧帧投递 | M2-C 补真实慢网 |
| E | ✅ 幂等领取、并发批准唯一成功 | 保留回归 |
| F | ✅ 无流量容量归还，独立 30 秒清理 | 保留回归 |
| G | ✅ 状态查询不消费有效交接 | 保留回归 |
| H | ✅ 短期凭据说明与鉴权、结束清理 | 保留回归 |
| I | ✅ 16 帧队列及小预算字节上限、计数回收 | 真实浏览器拥塞留 M2-C |
| 新增 P2 | ✅ 正式 seal_with_aad / open_with_aad、上下文错误拒绝和房主到访客文字 | 正式反向和图片、严格编码见任务二、三 |

## M1 原设计与基础验收记录

先核对 v2 注册、鉴权和实际路由。更新 docs/protocol.md，写明请求与事件示例、版本、权限、错误码、状态转换与幂等语义，再按日期追加 docs/decisions.md。实现 crates/server/src/temp.rs 或等价独立模块。临时索引、申请、会话、连接与队列仅限内存，不写 rooms.json、快照或日志。

按[权限表](network.md)区分匿名等待和建房。扫码由受信任端批准。短码由授权端发起，网页申请，双方核对后批准。申请者只能查询和取消自己的请求。审批与消费须原子完成。open 也不能跳过双方确认。密钥确认前禁止正文。

配对中 → 待确认 → 已连接 → 锁定或断线冻结 → 已结束。锁定只允许必要控制，重连不解锁。仅原页面原授权可在最多 30 秒内续接。按[预设](quick-connect.md)区分有效互动与心跳。只有受信任房主可解锁或在到期前明确延长，受实例上限约束。每次操作和实际投递前校验授权及截止，不能只依靠清理定时器。终态优先于并发审批、续期和重连。结束幂等，撤销凭据、清队列、尽力发送 ended、expired 或 locked 对应事件，终止时关闭连接，不依赖网页回执。

### M1 本机隔离验收

- [x] 四模式（`off`/`managed_only`/`allowlist`/`open`）、默认关闭、空名单、非法配置 fail-closed、仅 v1、自注册成员拒绝及成员撤销符合策略（`managed_only_and_allowlist_enforce_authorization`、`temp_mode_fails_closed_on_missing_or_invalid`、`default_off_and_get_mutations_rejected`）。
- [x] 两个测试客户端覆盖错误 Origin、查询参数令牌拒绝、未审批/未 `key_confirm` 收发、第三端/超额短码加入、刷新旧码失效、重复批准、一次交接防重放、越权解锁/延期及正常双向密文转发与 `ack`（`qr_pair_full_two_client_ws_relay_lock_freeze_and_isolation`、`short_code_join_limit_and_disconnect_freeze_timeout`）。
- [x] 可控时钟（`FakeClock`）测 `quick`（3 min 锁 / 5 min 过期）、`class`（10 min 闲置仅锁定、下课硬截止）、`custom`、持续心跳不续期、断线冻结 30 s 恢复保锁/超时销毁、终态优先、旧凭据失效及重启不恢复（`class_preset_locks_on_idle_and_hard_expires_at_deadline`、`quick_preset_idle_expiry_and_oversized_blob_rejected` + 独立二进制重启验证）。
- [x] 测超限 `msg` 密文拒绝、待配对容量上限与 `prune()` 资源回收；独立二进制实测零 `rooms.json` 落盘、日志零凭据/确认标签泄露、`/status` 与常驻房间 `seq`/`latest` 无串扰（`pending_pair_capacity_is_enforced` + 本机隔离脚本）。
- [x] 运行 `cargo fmt --all --check`、`make verify-rust`（40+1+6+11 = **58 通过 / 1 忽略**，Clippy `-D warnings` 零警告）与 `git diff --check`。回写交接、协作与进度，停在 M1。
- [x] M1.1 已补首帧超时、并发审批及指定截止时间的扫码互通。剩余覆盖以上方复核清单为准。

### 后续阶段

M2 在 web/temp/ 以原生 TypeScript + Vite 构建，内嵌静态产物，运行无需 Node、外部字体、追踪或 CDN。验证 Docker、CI、源码构建、交叉编译与反代。严格 CSP，不用 innerHTML 渲染消息。Playwright 独立上下文测复制、过期、断网与 bfcache。M3 Android 负责来源隔离，M4 真机兼容回归。后文 Mac 原生入口、网址打开偏好和访客文件均后置。

## 现有能力与边界

接手先读 [AGENTS.md](../../AGENTS.md)、[HANDOFF.md](../../HANDOFF.md)、[设计决策](../decisions.md)、[协议](../protocol.md) 和 [协作记录](../COLLAB.md)，再核对实际分支与未提交变更。以下路径均相对项目根目录。

| 当前依据 | 复用或调整建议 |
| --- | --- |
| [服务端路由](../../crates/server/src/main.rs)、[Caddy 配置](../../deploy/Caddyfile) | 保留 /ws、/v2/ws 和 /v2/rooms 的鉴权与行为。新增独立临时路由，验证部署实际转发、缓存和日志配置 |
| [协议库](../../crates/protocol/src/lib.rs) | 评估复用消息载荷、加密封装、大小检查。主房间掉线补发最新密文的语义不直接带入临时会话 |
| [Android 同步服务](../../android/app/src/main/java/com/loez/cliprelay/RelayService.kt)、[扫码入口](../../android/app/src/main/java/com/loez/cliprelay/QrScannerActivity.kt) | 复用扫码、敏感过滤、复制与图片处理。新建独立会话控制器，与主服务共用来源判断 |
| [桌面 CLI](../../crates/cli/src/main.rs)、[macOS](../../apps/macos) | CLI 持有临时连接、处理剪贴板来源和会话秘密，菜单栏只调用 CLI，保留标准标题栏和原生主菜单 |
| [Android 文件界面](../../android/app/src/main/java/com/loez/cliprelay/TransferPage.kt)、[CLI 传输](../../crates/cli/src/managed/transfer.rs) | §17、§18 已允许显式原文件传输。新增范围是临时访客与网页，需重审常驻成员授权依赖 |

保留 AGPL-3.0-or-later、无需私有组网、Android 无 root、端到端加密和服务端剪贴板零落盘。未来涉及协议改动先更新 protocol.md，改变设计边界先在 decisions.md 追加经确认的决策。

## 接口索引（/t 页面留待 M2）

| 路径或组件 | 责任 |
| --- | --- |
| GET /t | 分发内嵌在服务端的页面与本地静态资源，无外部 CDN。配置严格内容安全策略、禁止嵌入和不必要的来源泄漏 |
| POST /v3/temp/pair、/v3/temp/join、/v3/temp/approve | 分别登记申请与审批。status、cancel、lock、unlock、extend、end 同前缀，状态变更禁止 GET |
| GET /v3/temp/ws | 独立 WebSocket。浏览器使用首帧鉴权，校验网页 Origin、消息长度和状态。匿名等待连接只能登记配对、询问状态及取消，无法读写会话内容 |
| crates/server 候选临时模块 | 独立内存表、生命周期、角色、限流、撤销、定时清理。不得写入常驻房间文件，公开状态只给聚合数字 |
| crates/protocol 与 Android、Web | 版本协商、消息类型、统一大小限制和跨端测试向量。控制帧和内容帧分离，旧协议不认识的新类型不得回落成普通剪贴板 |
| Android 临时页与客户端 | 复用扫码器，独立管理配对与断开。主服务只接入必要的来源判断、暂停与恢复协调 |
| CLI 与 macOS | 候选操作包括创建、加入、审批、发送、接收、状态和结束。通过受控本地通信传递敏感数据，禁止凭据或内容进入命令行参数和日志 |

建议消息流程为登记请求 → 申请加入 → 审批或拒绝 → 双端确认 → 发送与回执 → 撤销或结束。正式协议需列出各状态可接受的消息、超时、错误码、幂等性和版本兼容。首次连接、重连和每次权限变更都要验证会话仍有效。临时消息默认只投递给在线且已获授权的接收者，不沿用主房间最新快照回放。

## 资源预算

网页历史最多 20 条，合计先按 16 MiB 评估。与服务端实例缓冲预算分开。客户端另限像素、解码内存和预览生命周期。

以下为压测前的建议值。硬限制沿用现有项目，其他参数可由管理员收紧。

| 项目 | 建议 |
| --- | --- |
| 剪贴板明文 / 密文 | 2 MiB / 8 MiB 硬上限，发送前和接收端校验，服务端限制帧与密文 |
| 会话时长 | 支持自定义下课时间，服务端强制到期，详见快速连接方案 |
| 配对请求 / 邀请 | 二维码 2 分钟，邀请 5 分钟。刷新废止旧码，过期不得兑换 |
| 人数 | 固定一对一，待审批最多 3 个 |
| 首帧 / 空房 | 5 秒内完成首帧校验，无人 60 秒回收，主动结束不等待 |
| 容量 | 单连接、单房间与全局分别限制缓冲字节、并发、待审批和发送频率，慢接收方不得拖垮全局。压测后确定具体预算 |

组合使用申请者、会话、来源地址与全局限流，兼顾校园网和网吧共享出口。连续失败优先限制申请者，不让旁人输错几次就销毁合法房间。资源耗尽时优先拒绝新申请，确保常驻同步可用。

## 临时文件扩展（单独确认）

复用既有显式传输模型，先检查常驻成员身份、网络选择、分块和取消机制能否用于临时访客。发送文件名与大小预览，对方同意后才传块。限制单文件及并发，20–50 MiB 仅作压测候选。流式处理、背压、进度、取消和失败重试与剪贴板独立。服务器不落盘、不缓存完整文件。禁止静默从直连转公网，浏览器须明示实际路径。接收方主动保存，不自动执行。退出时取消传输并提示检查残留下载。

## 验收矩阵（均待执行）

| 场景 | 通过标准 |
| --- | --- |
| 自建与兼容 | 自建域名可独立打开，匿名建房开关有效。旧客户端仍可使用主房间，关闭临时功能后原有操作正常 |
| 配对 | 扫码、短码、核对不一致、重复审批、过期、取消、不同服务器、旧二维码刷新均给出可理解结果，未批准者收不到消息 |
| 双向隔离 | 三端同时在线，访客发 A，手机复制 A，常驻 Mac 不收到 A。Mac 发 B，手机接收 B，访客不收到 B。再手动发 C，仅目标收到一次 |
| 采集回归 | 上述用例覆盖普通路径、USB、Shizuku、磁贴、桌面轮询，并测图片、相同文本、快速连续写入、延迟回调、重启与原先已暂停的情况 |
| 公共电脑 | 切后台、无操作、刷新、后退恢复、断网、房主结束、重启服务后不能靠旧页面恢复已撤销访问。确认无持久凭据和明文日志 |
| 网页兼容 | Windows Chrome/Edge/Firefox、macOS Safari/Chrome，分别测试拒绝权限、粘贴截图、复制失败降级、键盘、窄屏与中文输入法。移动网页单列实测结果 |
| 资源 | 明密文边界值、超限、慢连接、并发等待、共享出口、过期回收均受控，服务端无内容落盘，主房间服务不中断 |
| 应用打开 | 对比系统默认浏览器和关联 App，测试指定 Via、无默认项、每次询问、包失效和恶意格式。未点击不跳转，系统默认项前后一致 |
| 后续功能 | 新成员无旧记录，撤销成员无后续消息，文件未同意不上传，取消后资源释放，不静默切换公网 |

未来实施时按范围运行 make verify-rust、make verify-android、make verify-macos 或跨端 make verify，并补充网页自动化与真机验证。打包、真机验收及窗口排障遵守仓库设备 QA 约定。记录实测版本、设备和失败项，不能用设计稿代替验收证据。

## 需要补测的边界

1. 临时池建议先按 16 房、32 连接、16 MiB 缓冲预算压测，另算未配对连接、解码和发送队列。验证共享进程 CPU、内存、带宽、慢消费者和常驻房间延迟，不能把独立配额等同于零影响。
2. 拒绝剪贴板权限或模拟接口报告成功但目标处无内容，确认可用键盘选中原文。复制 0042，再复制其他内容，超过 60 秒后回来重复取用。确认未复制的卡片也保留。
3. 下课前后持续操作网页，包括电脑休眠、断网、前进后退恢复、手机锁屏、提醒未送达。过期后旧码、缓存和队列均不能恢复会话。短暂重连不得延长时限。
4. 手动清理手机记录，验证另一设备的已授权副本仍可复制。到期清理时，用户刚复制的新内容必须保留。验证仅预览与完整副本的界面区分。
5. 分别测试纯内网、手机流量加学校网络、公网 IP 证书、域名、旧客户端、自建仅 v1 服务和跨服务器拒绝。结果写明真实设备、浏览器版本与失败原因。
