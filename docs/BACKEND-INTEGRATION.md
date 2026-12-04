# 自建后端对接指南

本仓库**只包含 Android 客户端**，不含服务端实现。客户端所有"账号 / 会员 / 云同步 / 云端环境 /
内容下发 / 在线更新"功能都通过构建期注入的地址访问一个 HTTP JSON 服务端；不注入时这些功能全部禁用，
App 以 BYOK 单机模式运行（不需要任何服务端）。

本指南说明：客户端会对服务端做什么、必须实现哪些路径、请求/响应约定、以及如何本地联调。

---

## 0. 最短路径：不接后端

只想用模型对话 + 本地工具：**无需服务端**。安装后直接进开箱设置，填自己的模型 API Key 即可。
本指南其余内容仅在你要启用账号/云功能时需要。

## 1. 构建期注入

| 参数 / 环境变量 | 作用 | 默认 |
|---|---|---|
| `-PkaiServerBase=https://your.host` / `KAI_SERVER_BASE` | 服务端根地址（写入 `BuildConfig.KAI_SERVER_BASE`） | 空 = 禁用全部服务端功能 |
| `-PkaiSyncPubKey=<base64>` / `KAI_SYNC_PUBKEY` | 云同步响应 Ed25519 验签公钥（32 字节 base64） | 空 = 不验签 |
| `KaiAccountClient.TURNSTILE_SITE_KEY`（源码常量） | 注册人机校验站点 key | 空 = 不渲染 |
| `KaiEndpointGuard.PIN_SPECS`（源码常量） | 证书 SPKI pin（`sha256/<base64>`） | 空 = 不做证书固定 |
| `KaiEndpointGuard.ALLOWED_PORTS`（源码常量） | 允许的后端端口 | 仅 `443` |
| `-PkaiChannel=<name>` / `KAI_CHANNEL` | 渠道标记，随请求头 `X-KAI-Channel` 上报 | `oss` |

## 2. 网络层约定（客户端强制）

- 只允许 **https**；本机调试地址（`127.0.0.1`、`localhost`、`10.0.2.2`）允许 http；
- URL 的 host 必须与注入地址一致，**不允许 userinfo**（`https://user:pass@host` 直接拒绝）；
- 非本机地址的端口必须在 `ALLOWED_PORTS` 里（默认 443，自建其他端口请改常量）；
- 拦截范围仅限：`/api/kai/`、`/api/collections/users`、`/api/files/token`；
  **BYOK 模型供应商请求不受这些规则限制**；
- 未注入地址时，网络层指向本机 discard 端口（`127.0.0.1:9`），不会产生外部流量。

请求头（客户端按需发送，服务端可选择校验）：

| 头 | 含义 | 备注 |
|---|---|---|
| `Authorization: Bearer <token>` | 登录态 | 账号/内容/同步等接口 |
| `X-KAI-Channel` | 渠道标记 | 所有账号请求 |
| `X-KAI-Device` | 设备 ID | 服务端开启严格设备绑定后需要 |
| `X-KAI-Ts` / `X-KAI-Nonce` / `X-KAI-Sig` | 设备 HMAC 签名 | 仅对 `/api/kai/content/`、`/api/kai/sync/`、`/api/kai/ent/`、`/api/kai/me` 等前缀；未注册设备时客户端跳过 |
| `X-KAI-Ent-Token` | 会员权益 token | 权益校验开启时 |

## 3. 客户端会调用的路径

> 方法是客户端实际使用的 HTTP 方法。响应体字段以客户端解析代码为准（`app/src/main/java/com/mobileagent/data/remote/`）。
> 客户端用 JSON、未知字段会被忽略，因此服务端可以只实现用到的字段。

### 3.1 账号（启用登录时必需）

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/api/collections/users/auth-with-password` | 邮箱密码登录，返回 `{token, record}` |
| POST | `/api/collections/users/auth-refresh` | 刷新登录态 |
| POST | `/api/kai/auth/register` | 注册（可带 `turnstile_token`） |
| POST | `/api/kai/auth/agree` | 同意用户协议/隐私政策（带版本号） |
| POST | `/api/kai/auth/password` | 修改密码 |
| POST | `/api/kai/auth/logout-all` | 登出所有设备（服务端应让旧 token 失效） |
| GET | `/api/kai/me` | 账号心跳：封禁状态、公告、内容版本号、权益概要 |

### 3.2 设备与完整性（严格模式才需要）

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/api/kai/devices/register` | 设备注册（也用于匿名 bootstrap） |
| POST | `/api/kai/dev/register` / `dev/challenge` / `dev/hwkey` | 设备密钥注册流程 |
| POST | `/api/kai/attest/challenge` / `attest/verify` | 完整性证明挑战/校验 |
| POST | `/api/kai/security/integrity` | 上报完整性信号（TracerPid、Frida/Xposed 痕迹等） |

### 3.3 内容下发（可选，客户端有本地兜底）

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/kai/content/prompt_pack` | 云端系统提示词包（`version` + 正文） |
| GET | `/api/kai/content/skills/manifest` | 技能清单/版本 |
| GET | `/api/kai/content/skills/bundle` | 技能包下载（可带版本/设备参数） |
| GET | `/api/kai/content/mcp_presets` | MCP 预设 |
| GET | `/api/kai/content/assets/agent_pack` | 内容包（工具说明书/方法论/领域正文） |
| GET | `/api/kai/content/assets/agent_pack_pro` | 会员内容包（可选） |
| GET | `/api/kai/content/assets/frida_templates` | Frida 模板（可选） |
| GET | `/api/kai/content/guide_pack` | 使用说明/引导文案包 |

### 3.4 会员/权益（启用会员时）

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/kai/ent/snapshot` | 权益快照 |
| GET | `/api/kai/ent/membership` | 会员信息（档位/到期/价格文案） |
| POST | `/api/kai/ent/check` | 功能可用性检查 |
| POST | `/api/kai/ent/token` | 权益 token 换取 |
| POST | `/api/kai/ent/redeem` | 兑换码 |
| POST | `/api/kai/ent/event` | 会员事件上报 |

### 3.5 云同步（可选）

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/api/kai/sync/push` | 上传变更 |
| GET | `/api/kai/sync/pull?kind=<kind>` | 拉取变更 |
| POST | `/api/kai/sync/delete` | 删除 |
| POST | `/api/kai/sync/blocks` | 分块拉取 |
| POST | `/api/kai/sync/conversations` | 会话级同步 |

启用验签时，服务端需在响应头返回 `X-KAI-Sync-Sig`（Ed25519，base64）；V2 摘要签名用
`X-KAI-Sync-Sig2` + 请求头 `X-KAI-Sync-Sig-V` 声明版本。客户端用注入的 `kaiSyncPubKey` 验签，
验签失败按"非官方云数据"处理（拒绝落盘）。

### 3.6 云端环境（可选）

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/kai/cloud/config` | 云端能力清单/开关 |
| POST | `/api/kai/cloud/jobs` | 创建任务 |
| GET | `/api/kai/cloud/jobs/<jobId>` | 查询状态 |
| POST | `/api/kai/cloud/jobs/<jobId>/chunk` / `direct-token` / `finish` | 分片上传 |
| GET | `/api/kai/cloud/jobs/<jobId>/artifact/chunk` / `apk/chunk` | 分片下载产物 |
| GET | `/api/kai/cloud/jobs/<jobId>/log` | 拉取日志 |
| POST | `/api/kai/cloud/jobs/<jobId>/ack` / `cancel` | 确认删除/取消 |
| POST | `/api/kai/cloud/ws/*` | 云端工作区（create/start/status/op/upload/download/files/list/close/cancel） |

### 3.7 运行计量（云端/会员计费时才需要）

`POST /api/kai/run/start`、`run/check`、`run/execute`、`run/finish`。

### 3.8 运营与辅助

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/kai/update?channel=<channel>&versionCode=<n>` | 应用更新（返回 `has_update`/`latest`） |
| GET | `/api/kai/legal/<key>` | 用户协议/隐私政策（`user_agreement`、`privacy_policy`） |
| GET | `/api/kai/config/public_flags` | 公开开关（如是否需要 Turnstile） |
| GET | `/api/kai/config/community` | 交流入口配置（QQ 群/TG 等） |
| POST | `/api/kai/activity` | 活跃/启动上报 |
| POST | `/api/collections/crash_reports/records` | 崩溃上报（可选） |
| POST | `/api/files/token` | 文件访问 token（PocketBase 风格） |

## 4. 响应与错误约定

- 成功：HTTP 2xx + JSON；
- 登录类响应：`{"token": "<jwt>", "record": {...}}`，客户端只强依赖 `token` 非空；
- 业务错误：非 2xx，或 HTTP 200 但响应体不是正常 JSON；建议返回
  `{"code": "<机器码>", "message": "<中文提示>"}`；
- 客户端识别的错误码（会映射成用户可读文案）：
  `unauthorized`、`agreement_required`、`app_update_required`、`banned`、`device_not_bound`、
  `device_restricted`、`device_identity_mismatch`、`feature_required`、`plan_required`、
  `signature_required`、`hw_identity_required`、`hw_signature_required`、`official_apk_required`、
  `identity_headers_required`、`turnstile_required`、`validation_values_mismatch`；
- 401：客户端会尝试刷新 token，刷新失败回登录页；
- 服务端新增字段对客户端是兼容的（JSON 解析忽略未知字段）；删字段会导致对应功能降级。

## 5. 建议的实现顺序

1. **只要单机**：不实现任何接口；
2. **账号**：3.1 全部 + `/api/kai/me`（内容版本号可以先返回 0，表示不下发内容）；
3. **内容**：先接提示词包与技能清单，客户端会对缺失内容降级（离线兜底）；
4. **同步/会员/云环境**：按需接入，建议先只做同步；
5. **更新通道**：只想发版再加，务必做 sha256 与签名校验。

## 6. 本地联调

```bash
# 1) 起一个 OpenAI 兼容的本地假模型（仓库自带）
python tools/mock_llm_server.py
# 2) 把手机的 8080 映射到电脑
adb reverse tcp:8080 tcp:8080
# 3) 在 App「设置 → 模型与渠道」填 Base URL http://127.0.0.1:8080/v1，模型名 mock
```

对接自己的后端时可复用 `tools/mock_llm_server.py` 的写法，用任意语言实现第 3 节的路径。
Debug 包还提供调试广播（见 `app/src/debug/java/com/mobileagent/DebugRunner.kt`）：

```bash
adb shell am broadcast -n com.KAI.ai/com.mobileagent.DebugReceiver --es op set_config \
  --es provider custom --es base_url http://127.0.0.1:8080/v1 --es model mock
adb shell am broadcast -n com.KAI.ai/com.mobileagent.DebugReceiver --es op probe_llm
adb shell am broadcast -n com.KAI.ai/com.mobileagent.DebugReceiver --es op ask --es prompt "你好"
```

## 7. 安全边界（重要）

- 客户端的地址校验、签名、审批都只是**提高改造成本**，不是安全边界；
- 服务端必须自己做鉴权、限流、参数校验、越权检查、幂等与重放防护；
- 不要信任客户端上报的权益/积分/完整性结论，敏感判定必须在服务端完成；
- 服务端不要返回任何密钥、管理令牌或内部路径。

## 8. 兼容策略

- 客户端会长期存在多个版本：**只加字段、不删字段**；
- 内容包更新保持版本号单调，客户端按版本号判断是否替换；
- 失败要"保旧"：服务端异常时客户端保留缓存，不允许把 App 变砖。
