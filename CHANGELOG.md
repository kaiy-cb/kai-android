# Changelog

本项目自开源版本开始记录变更。

## 1.0.0 — 2026-12-04

首个开源版本（Android 客户端）。

### 包含

- Agent 运行时：工具调用循环、计划/待办、子代理与团队、长任务恢复、上下文压缩、审批与风险分级；
- 工具：shell（含内置 Ubuntu/PRoot Linux）、文件读写/编辑/补丁、Git、浏览器、界面自动化
  （无障碍 / root / Shizuku 三通道）、MCP、技能导入、工作区、定时任务；
- 模型接入（BYOK）：OpenAI 兼容 / Anthropic / Gemini / Responses 协议，内置常见供应商预设，支持中转地址；
- Compose UI：流式回答、工具过程折叠、深色/AMOLED 主题、权限与设置页；
- JVM 单元测试（Robolectric + MockWebServer）。

### 服务端功能（默认禁用，可注入自建后端）

账号登录、会员/权益、云同步、云端环境、插件市场精选、在线更新、云端提示词与技能下发。
地址通过 `-PkaiServerBase` 构建期注入，详见 `docs/BACKEND-INTEGRATION.md`。

### 开源适配

- 移除作者私有后端地址、生产验签公钥、Turnstile 站点 key、运营群号、第三方 OAuth 凭据、
  官方签名证书指纹、真实设备指纹与本机路径；
- 未配置后端时：跳过登录门禁、提示词门禁放行、使用最小系统提示（环境事实+注意事项），
  BYOK 单机可完整运行；
- 服务端提示词包（1.9MB/168 版）与技能包正文（3.2MB/549 文件）不包含在本仓库；
  客户端自带的离线兜底提示词/能力包（约 100KB）随源码公开（已获作者确认，README 有明细）。

### 许可

AGPL-3.0；第三方内容与许可见 `THIRD_PARTY_NOTICES.md`。
