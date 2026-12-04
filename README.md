# KAI · Android AI Agent

> 跑在 Android 手机上的通用 AI Agent：有真实终端与文件工具，也能操作手机 App 界面。
> 客户端源码开源；模型由你自备（BYOK）。
>
> 仓库地址：<https://github.com/kaiy-cb/kai-android>

```bash
git clone https://github.com/kaiy-cb/kai-android.git
```

> **想直接用官方版本？** 官方版由作者运营，开箱即用：账号登录、云端提示词/技能包、云同步、
> 云端环境等在线能力都已配好，不需要自己构建、也不需要自备服务器：
> **<https://kaibot.top/>**
>
> 本仓库是**开源客户端源码**（自己构建、模型 BYOK）；官方版是作者提供的在线服务，两者互不影响。

<details>
<summary><b>English</b> — open-source AI agent for Android (short version)</summary>

**KAI** is an open-source general-purpose AI agent that runs on an Android phone. It has real terminal
and file tools, can automate app UIs (Accessibility / root / Shizuku), ships a built-in Ubuntu
environment via PRoot, and supports MCP, skills, sub-agents and approval gates. Models are BYOK
(OpenAI-compatible / Anthropic / Gemini).

Server-side features (accounts, cloud sync, remote build, hosted prompts/skills, plugin market,
in-app updates) are **not included**; the client works fully offline in BYOK mode.

- License: **AGPL-3.0**
- Build: JDK 21 + Android SDK 36, `./gradlew assembleDebug` (see `docs/BUILD.md`)
- Self-hosted backend integration: `docs/BACKEND-INTEGRATION.md`
- Official hosted version (accounts / cloud, ready to use): <https://kaibot.top/>

</details>

**本项目是客户端源码仓库**。作者线上运营时用到的账号/会员/云同步/云端构建/插件市场/
云端系统提示词正文与技能包等后端服务**不在本仓库内**。客户端里这些功能的代码被保留为
"未配置即禁用"：除上方作者主动公开的官网入口外，仓库不包含任何私有后端接口地址或密钥，
默认构建不连接任何外部私有服务。

> **关于提示词（重要，逐项披露）**：客户端源码里公开的提示词相关内容合计约 100KB，包括：
> - `SystemPrompt.kt`：提示词分段装配框架与本地规则文本（离线时实际注入的是其中一段"最小提示"，约几百字）；
> - `ModeCapabilityPacks.kt`：四套执行模式的"能力包"正文；
> - `app/src/main/assets/plugins/*.json`：5 个内置插件的 prompt 片段与关联技能名；
> - `PromptOptimizer.kt` / `MemoryDistiller.kt` / `ToolCatalog.kt` 等少量本地兜底文案。
>
> 这些是**客户端离线可用**所需，经作者确认随客户端源码公开。
> **完整云端系统提示词正文（约 1.9MB / 168 个版本）与技能包正文（约 3.2MB / 549 个文件）不在本仓库。**
> 第三方 OAuth 凭据、官方签名证书指纹等商业/第三方标识也已清空（见下）。

---

## 文档

- [自建后端对接指南](docs/BACKEND-INTEGRATION.md)：客户端会调用哪些接口、如何接自己的服务端
- [构建与测试](docs/BUILD.md)：环境要求、构建参数、Release 签名、常见问题
- [架构说明](docs/ARCHITECTURE.md) · [FAQ](docs/FAQ.md)
- [贡献指南](CONTRIBUTING.md) · [安全政策](SECURITY.md) · [更新日志](CHANGELOG.md)
- [第三方许可声明](THIRD_PARTY_NOTICES.md) · [LICENSE（AGPL-3.0）](LICENSE)

## 它是什么

KAI 是一个跑在 Android 手机上的 AI Agent，能执行终端与文件操作，也能操作手机 App 界面：

- **模型接入（BYOK）**：OpenAI 兼容 / Anthropic / Gemini 三种原生协议，内置常见供应商预设，也可填任意中转地址；
- **执行层**：真实 shell（内置 Ubuntu via PRoot）、文件读写、代码编辑与补丁、Git、浏览器；
- **界面操作**：无障碍 / root / Shizuku 三条通道，自动选择可用的一条；
- **Agent 能力**：工具调用、计划与待办、子代理、团队协作、长任务恢复、上下文压缩、审批与风险分级；
- **扩展**：技能导入（Codex 格式）、MCP 插件、工作区、定时任务；
- **UI**：Kotlin + Jetpack Compose，流式回答、工具过程折叠、深色 / AMOLED 主题。

## 不包含什么（重要）

以下功能依赖作者未开源的私有后端，**默认构建下不可用**，代码保留为可配置扩展点：

| 功能 | 默认状态 |
|---|---|
| 账号登录 / 注册 | 未配置：启动不强制登录，直接进单机模式 |
| 会员 / 权益 / 支付 | 未配置：会员页显示不可用 |
| 云同步 | 未配置：仅本机存储 |
| 云端环境（远程构建/分析） | 未配置：工具不出现在模型能力里 |
| 插件市场精选 | 未配置：精选区隐藏 |
| 在线更新通道 | 未配置：检查更新直接返回"无更新" |
| 云端完整提示词正文 / 技能包 | 未包含：客户端只带离线兜底文案（约 100KB，明细见上），完整规则与技能只在服务端 |
| Gemini OAuth 登录 | 未配置：仓库不内置第三方 OAuth 凭据，需自建并填入 |
| "官方证书"判定 | 未配置：仓库不带作者签名指纹，默认不判定官方包 |

想接自己的后端：构建时注入地址（见下）。仓库里所有请求都走这个地址，
未注入时网络层指向本机 discard 端口（`127.0.0.1:9`），不会产生任何外部流量。

## 构建

环境要求：

- JDK 21
- Android SDK：compileSdk 36（Platform 36）
- NDK 28.2.13676358、CMake 3.22.1（`app/src/main/cpp` 的 native 校验模块）
- Gradle 8.x（仓库自带 wrapper，首次构建会自行下载）

```bash
# 1) 指向本机 SDK（二选一）
export ANDROID_HOME=/path/to/android-sdk      # 或写 local.properties: sdk.dir=...
# 2) Debug 包
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Windows 下项目路径如果含中文/空格，Gradle 测试 worker 可能加载不到类，
可用纯 ASCII 输出目录：`./gradlew test -PkaiBuildDir=D:/Temp/kai-build`。

可选构建参数：

| 参数 | 作用 |
|---|---|
| `-PkaiServerBase=https://your.host` | 接自建后端（账号/云同步等），默认空 |
| `-PkaiSyncPubKey=<base64>` | 自建后端的云同步响应验签公钥（Ed25519，32 字节 base64） |
| `-PkaiAbi=x86_64` | 打 x86_64 调试包（模拟器），release 强制 arm64-v8a |
| `-PkaiBuildDir=<dir>` | 指定构建输出目录 |
| `-PkaiChannel=<name>` | 构建渠道标记（默认 `oss`） |

正式包签名是可选的：把 `release.keystore` + `release.properties` 放进仓库根目录才会签名，
仓库本身不包含任何签名材料。

## 自建后端

客户端约定了一套 PocketBase 风格的 HTTP 接口（`/api/kai/...`），
本仓库**不包含服务端实现**。接入自建后端时：

1. 构建参数注入 `-PkaiServerBase=https://your.host`；
2. 如启用云同步验签，注入 `-PkaiSyncPubKey`；
3. 如启用注册人机校验（Turnstile），把站点 key 填到 `KaiAccountClient.TURNSTILE_SITE_KEY`（默认空）；
4. 如启用证书固定，把证书 SPKI pin 填进 `KaiEndpointGuard.PIN_SPECS`；
5. 未在 `KaiEndpointGuard.ALLOWED_PORTS` 里的端口（如 `:8443`）需要自行加入白名单；
6. 如需 Gemini OAuth 登录：自建 Google OAuth 桌面客户端，填入 `GeminiOAuth.CLIENT_ID/CLIENT_SECRET`（默认空；
   也可直接用 API Key 方式接 Gemini）；
7. 如需"官方包"自检：把自家签名证书 SHA-256 填到 `AppIntegrity.EXPECTED_RELEASE_CERT_SHA256`
   与 `IntegrityGuard` 的 `OFFICIAL_CERT_SHA256`（默认空 = 不判定）。

接口形状以客户端调用处为准（`app/src/main/java/com/mobileagent/data/remote/`）。

## 目录结构

```
app/src/main/java/com/mobileagent/
├── agent/          Agent 循环、系统提示词装配、计划/待办、上下文压缩、子代理、团队
├── tools/          工具实现（shell/文件/界面/浏览器/云/MCP/补丁/验证……）
├── execution/      执行通道（无障碍、root、Shizuku、内置 Linux/PRoot）
├── llm/            模型协议适配（OpenAI 兼容 / Anthropic / Gemini / Responses）
├── data/           数据层（Room、DataStore、远程客户端、仓库）
├── ui/             Compose 界面（对话、设置、插件、任务、权限……）
├── security/       审批、风险评估、地址校验、原生校验
├── plugin/         插件系统（数据插件 / 本地代码插件）
└── service/        前台服务、悬浮窗、通知
app/src/test/       JVM 单元测试（Robolectric）
tools/displayd/     kai-displayd.jar 的源码（虚拟显示辅助进程）
tools/mock_llm_server.py  离线联调用假模型服务
docs/               架构、构建、后端对接、FAQ
CONTRIBUTING.md / SECURITY.md / CHANGELOG.md  贡献、安全、更新日志
```

## 测试

```bash
./gradlew testDebugUnitTest
```

测试全部跑在 JVM 上（Robolectric + MockWebServer），不依赖真机。

### 开源适配的测试改动（如实记录）

为去掉私有后端依赖，以下测试被**改写**（没有静默删除；依赖服务端资产的一律"资产不存在则跳过"）：

| 测试 | 改动 |
|---|---|
| `AgentPackAssetTest` | 保留原文件；服务端内容包不存在时 `assumeTrue` 跳过 |
| `SkillContentCurationTest` | 保留原文件；`server/skill-content` 不存在时 `assumeTrue` 跳过 |
| `FridaDeviceArgTest` 的云端模板用例 | 保留；`server/.../frida_templates.json` 不存在时 `assumeTrue` 跳过 |
| `KaiEndpointGuardTest` / `TlsPinningTest` | 改为验证"地址由构建期配置决定、未配置时拒绝"；原线上证书 pin 用例随自建后端默认关闭而移除 |
| `SyncSignatureTest` / `SyncSignatureV2Test` | 去掉"服务端源码必须一致"的断言（服务端不在仓库），保留客户端验签接线断言 |
| `AppSignatureTest` / `PluginMarketTest` | 断言改为"未配置后端时为空/不附加"，不再依赖作者域名 |
| `SystemPromptOfflineFallbackTest` | 新增：无后端时必须给最小系统提示，而不是空串 |

## 验证状态（发布前实测）

- **干净构建**：清空输出目录后 `--rerun-tasks` 全量构建，54/54 任务全部执行，
  `assembleDebug` + `testDebugUnitTest` BUILD SUCCESSFUL（JDK 21 / Android SDK 36 / NDK 28.2）；
  APK `27.9MB`，sha256 `397044daa15dc939e9f9ce3ea51d98cd5cbd2c02903b987a3fead9d799a1945f`；
- **单测**：430 个测试类、2875 个用例，**0 失败 / 0 错误 / 7 跳过**；
  跳过项全部有原因：4 个依赖服务端资产（内容包/技能库/Frida 模板，服务端不在本仓库）、
  2 个 Windows 下的 Unix 文件名用例、1 个内容包覆盖检查（同属服务端资产）；
- **设备级验收（MuMu 12 / Android 15 x86_64，`-PkaiAbi=x86_64` 调试包）**：
  冷启动直接进入"开箱设置"（**无登录墙**）；配置本地 mock 模型（BYOK，`adb reverse`）后，
  `probe_llm` 的 OpenAI 兼容 / Responses 两种协议均 HTTP 200；`ask` 跑通完整 Agent 循环
  （`dump_screen` 工具调用 → 工具结果回灌 → 最终回答），无崩溃；
- **脱敏扫描**：除 README 中作者主动公开的官网入口（<https://kaibot.top/>）外，仓库内无私有后端
  接口地址、生产验签公钥、Turnstile 站点密钥、运营群号、作者签名指纹、第三方 OAuth 凭据、
  真实设备指纹与本机路径；
- **未验证项**：用户真机的 root/无障碍/Shizuku 通道、自建后端联调、release 签名包
  （需要对应环境与签名材料，不在本仓库范围）。

## 已知限制

- 内置 Linux 依赖 PRoot（GPL-2.0，独立可执行文件）：只打包 arm64-v8a；
- 界面操作需要用户授予无障碍 / root / Shizuku 之一；
- 云端环境、会员、插件市场、在线更新需要自建后端；
- 仓库不包含签名材料与应用商店合规材料（隐私政策为示例文本，正式分发前请自行完善）。

## 第三方与许可

- 本项目以 **AGPL-3.0** 发布，见 [`LICENSE`](LICENSE)；
- PRoot 等第三方二进制与代码的许可见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)；
- 引用/改写过思路的开源项目已在 `THIRD_PARTY_NOTICES.md` 中致谢。

## 免责声明

本项目仅供学习、研究与合法用途。请遵守当地法律法规与第三方服务条款；
对未授权的游戏、软件进行逆向/修改可能违反其协议或法律，此类内容仅限你有权测试的目标。
模型输出可能出错，执行不可逆操作前请自行确认。

---

Copyright (C) 2026 kaiy-cb，以 GNU AGPL-3.0 发布（见 [`LICENSE`](LICENSE)）。

