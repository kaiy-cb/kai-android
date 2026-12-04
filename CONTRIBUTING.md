# 贡献指南

感谢你愿意参与 KAI。动手前请先读这份约定。

## 1. 先讨论再动手

- Bug：直接提 Issue，附**复现步骤、设备/Android 版本、日志**；
- 新功能：先提 Issue 说明场景与方案，避免做完才发现方向不对；
- 安全问题：不要公开提 Issue，按 [SECURITY.md](SECURITY.md) 私密报告。

## 2. 开发环境

见 [docs/BUILD.md](docs/BUILD.md)。最小验证命令：

```bash
./gradlew testDebugUnitTest assembleDebug
```

## 3. 提交要求

- 一次提交只做一件事，提交信息用 `type(scope): summary`（`feat` / `fix` / `docs` / `refactor` / `test` / `chore`）；
- **测试必须全绿**：涉及行为变更的，补对应单测；修 bug 的，先写能复现缺陷的测试；
- 不要把测试删掉换绿；不依赖服务端资产的测试应改为 `assumeTrue` 跳过并注明原因；
- 不提交 `local.properties`、`release.keystore`、`release.properties`、`.secrets/`、构建产物；
- 不要夹带无关重构/格式化（独立 PR 更好）。

## 4. 代码约定

- Kotlin + Compose；注释用中文，写清"为什么"而不是"是什么"；
- 新增工具必须接入 `ToolCatalog` 分组（否则会影响每步暴露的 schema 体积）；
- 与服务器交互的代码集中在 `data/remote/`，不要在 UI 层直接发请求；
- 涉及生命周期/并发/共享状态时，先读 `docs/ARCHITECTURE.md` 的分层约定。

## 5. 许可证与贡献授权

本项目以 **AGPL-3.0** 发布。你提交的代码/文档默认按 AGPL-3.0 授权（与项目一致），
并确认你有权提交这些内容（没有复制不兼容的第三方代码）。

- 引用第三方代码必须查 LICENSE 并在 `THIRD_PARTY_NOTICES.md` 登记；
- 不接受把 GPL/AGPL 之外的不兼容许可代码粘进本仓库；
- 不要提交任何人的真实个人信息（手机号、邮箱、设备指纹、本机路径、密钥）。

## 6. PR 检查清单

- [ ] `./gradlew testDebugUnitTest` 通过
- [ ] `./gradlew assembleDebug` 通过
- [ ] 新增/修改行为有测试覆盖
- [ ] 没有提交密钥/签名材料/个人路径
- [ ] 更新了受影响的文档（README / docs）
