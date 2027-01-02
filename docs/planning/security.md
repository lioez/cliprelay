# 加密现状与临时配对安全评审

## 临时会话要求（独立测试端已互通，真实网页待验）

- 公网使用 HTTPS/WSS，自建局域网优先可信 HTTPS。普通 HTTP 不列为安全交付方式。浏览器需要信任网页提供方和本机环境，端到端加密不防被篡改的网页或终端。
- 房间秘密由终端安全随机生成，与常驻房间和短码分离。原案候选为 256 位随机会话密钥、X25519 配对和沿用 XChaCha20-Poly1305 内容封装。采用成熟库与经过审查的认证配对方案，算法名称本身不构成完整协议。先评审双方身份核对、请求绑定、密钥确认、撤销、重放保护及跨端互操作。禁止自写底层密码算法或修改主房间口令派生流程。
- 短码、二维码和邀请只用于本次申请。原案四位核对码仅为交互候选，须双方实际比对，失败或不一致即取消。房主审批必须绑定具体申请。服务端只接收必要临时元数据与密文。
- 凭据不得出现在 URL 查询参数、分析服务、异常报告、代理日志或浏览器持久存储。链接片段仍可能留在分享记录或被页面脚本读取，故只允许短期单次邀请。前端与代理日志都要检查。
- 不可信输入限制长度、图片像素和解码内存。超限先拒绝，错误提示说明原因，不截断、不泄露原文。

## M2-C 图片与确认安全加固

- **C1 显式人工核对**：`key_confirm` 仅在用户主动确认双方 4 位核对码一致后发送；不一致即终止并撤销会话。
- **C2 受限真实解码验证**：[v3.ts](../../web/temp/src/protocol/v3.ts) `verifyImageDecodable` 在像素预算与头校验后执行 PNG chunk CRC-32 + 受限 zlib 解压（`DecompressionStream("deflate")`）及浏览器 `createImageBitmap` 校验，完成后立即 `bitmap.close()`。发送与接收两端均须通过解码验证后才能发包或返回 `ack`，损坏 IDAT PNG 不产生成功回执。
- **异步防护**：解码完成前后均核对 `generation`、`sessionId` 与 `phase`，防止已结束/锁定/换房后写回旧图片。

P1 批准后取最终参数、P2 服务端编码、P3 写回绑定连接已验证。独立 TS 与 Rust 双向图文通过。已提供严格字段校验函数，现有测试客户端部分入口仍直接使用通用解码。

M2-B 先按[实施清单](engineering.md)验证截止时刻与真实图片信息。写入成功不能替代客户端验证。机房长时间离开须房主重新授权。令牌及正文不得进入日志或截图，正式构建移除演示控制。

### 原评审输入

二维码仅含版本、真实服务来源、一次性申请标识及临时公钥等公开信息。六位码只定位，双方独立核对。将具体申请、双方角色与公钥、服务器、权限和期限绑定到经审查的认证流程。核对不一致、审批被替换或密钥确认失败即终止。候选 X25519、HKDF-SHA256 和 XChaCha20-Poly1305，采用成熟库并记录版本。写清随机数、方向隔离、重放和撤销规则，准备跨端测试向量与篡改反例，区分服务端鉴权与客户端端到端确认。未验证前不宣称协议安全。

## v0.3.1 的实际职责

| 环节 | 依据与用途 |
| --- | --- |
| 派生密钥 | [Rust 协议库](../../crates/protocol/src/lib.rs) 与 [Android Crypto](../../android/app/src/main/java/com/loez/cliprelay/Crypto.kt) 使用 Argon2id，64 MiB、3 次、并行度 1，输出 32 字节。v1 以令牌参与生成盐值，v2 使用房间 ID，成员认证凭据与内容密钥分开 |
| 内容加解密 | [Android 服务](../../android/app/src/main/java/com/loez/cliprelay/RelayService.kt) 与 [CLI](../../crates/cli/src/main.rs) 发送前用 XChaCha20-Poly1305 加密，接收端验证并解密。Android 使用 HChaCha20 子密钥步骤。Mac 菜单栏不另做一套加密 |
| 文件 | [Android](../../android/app/src/main/java/com/loez/cliprelay/FileExchange.kt) 与 [桌面端](../../crates/cli/src/managed/transfer.rs) 加密元数据和内容块。SHA-256 也用于文件校验、内容去重和凭据摘要，摘要不用于还原原文 |
| 签名 | [已有插件](../../android/plugins/README.md) 用 ECDSA P-256 配合 SHA-256 验证配置来源，不承担剪贴板加密 |
| 传输与可见信息 | HTTPS/WSS 保护到服务端的传输。中转仍处理连接、成员与必要路由元数据。常驻邀请含密钥材料，按机密处理，禁止当作临时访客邀请。终端已复制的明文不会因撤销自动消失 |

## 后量子技术放在哪里

建议保留当前内容加密。分别评估传输层混合 TLS 与应用层设备配对，前者不能证明后者具备后量子保护。ML-KEM 用于建立共享秘密，ML-DSA、SLH-DSA 用于签名。X25519 与 ML-KEM-768 的混合方案仅作标准化技术跟踪，未部署，不自行拼接协议。

评估门槛包括成熟库、认证配对、安全审查、版本兼容、Android / Rust / Web 互操作、二维码容量、页面与安装包体积、握手时间及耗电。先处理授权和到期，避免把加密升级当成换班防泄露措施。参考 [NIST 标准目录](https://csrc.nist.gov/projects/post-quantum-cryptography)、[FIPS 203](https://csrc.nist.gov/pubs/fips/203/final) 和 [IETF TLS 方案](https://datatracker.ietf.org/doc/draft-ietf-tls-ecdhe-mlkem/)。
