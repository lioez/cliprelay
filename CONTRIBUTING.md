# 参与 ClipRelay 开发

在 [Issues](https://github.com/lioez/cliprelay/issues) 报告问题。请附版本、设备和系统版本、
复现步骤、预期结果及实际结果。Android 磁贴和保活问题请说明是否熄屏、是否开启无障碍、
操作发生在什么界面。分享日志和截图前移除 token、口令及剪贴板内容。

1. 从 `main` 创建功能分支。外部协作者可使用 Fork 提交 Pull Request。
2. 阅读 [项目约定](AGENTS.md)、[设计记录](docs/decisions.md) 和 [协议](docs/protocol.md)。
3. 用 `cargo fmt --all --check`、`make clippy` 和 `make test` 检查 Rust。
   Android 运行 `cd android && ./gradlew :app:testDebugUnitTest`。macOS 运行
   `swift test --package-path apps/macos`。
4. 提交 Pull Request，说明改动、测试结果和未验证的设备场景。协议变更先同步协议文档。
5. 发布时同步更新 Cargo、Android 和 macOS 的版本配置。Android 每次递增 `versionCode`。
   在 Release 中附平台、架构、签名类型和 SHA-256 校验文件。
