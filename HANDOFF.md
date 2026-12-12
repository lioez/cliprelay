# HANDOFF — 剪贴桥

- 2026-12-12，Codex。发布版本 v0.2.6，Android 和 macOS 构建号 14。
- 用户已验收两处修复并授权发布。公开下载站与 GitHub Release 的实际发布状态以在线版本和校验和为准。

## 本版改动

- macOS CLI 写文本改为预构造 UTF-8 NSData，清空后立即调用 setData；PNG 同样提前准备数据。缩短 PasteMemo 可能读到空剪贴板的时间，两次系统调用仍有间隔。
- Android 无障碍点击按文本和描述分别匹配，去首尾空白后最多 24 个字符。资源名独立匹配，日志使用命中项。补测长正文、短按钮、资源名和长度边界。

## 验证

- 用户已在验收包确认手机复制后 PasteMemo 收录正常、点含“复制”的长便签无误触发。
- 0.2.6 的 make verify 通过。Mac CLI 和一体化 App 已替换并验签，launchd 代理已重连。
- vivo X100 Ultra 已覆盖安装 deviceTest（14），同步和无障碍服务已恢复，安装后检查 ClipRelay 和 AndroidRuntime 日志未见报错。
- Linux x86_64 musl 服务端已交叉编译，未部署到服务器。

## 约束与待办

- Mac App 只走本机控制面或内置 CLI，不直接读取密钥。电脑创建房间并展示二维码供手机扫描。
- 公开仓库禁止私人中转域名、IP、凭据和本机路径。公开下载站 https://apps.lioez.top 可保留。
- Android 强杀恢复边界仍待验证。Windows 托盘和文件同步尚未开始。
