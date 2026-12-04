# 第三方内容与许可声明

本仓库是 KAI Android 客户端的开源版本，包含/依赖以下第三方内容。按各自许可证要求保留声明。

## 1. PRoot（GPL-2.0，聚合分发）

- 文件：`app/src/main/jniLibs/arm64-v8a/libproot.so`、`libproot_loader.so`
- 来源：Termux 的 PRoot 构建产物（<https://github.com/termux/proot>），
  上游项目为 <https://github.com/proot-me/proot>
- 许可：GPL-2.0（许可证全文见 [`licenses/GPL-2.0.txt`](licenses/GPL-2.0.txt)）
- 说明：PRoot 是可执行程序，App 通过 `exec` 启动独立进程运行，不链接进主程序，
  属于 GPL 第 5 条意义上的"聚合（aggregate）"；主程序仍按 AGPL-3.0 发布。
  仓库分发的二进制未修改代码逻辑；如需对应源码，请从上述上游仓库获取同版本源码。
- 另：`app/src/debug/jniLibs/x86_64/` 在作者原项目里用于 MuMu 模拟器调试，
  因涉及额外 GPL 组件与体积，**开源版未包含**。

## 2. TweetNaCl（public domain）

- 文件：`app/src/main/cpp/tweetnacl.c`、`tweetnacl.h`、`randombytes_stub.c`
- 来源：<https://tweetnacl.cr.yp.to/>（C 版）
- 许可：public domain / Unlicense
- 用途：云同步响应的 Ed25519 验签（自建后端启用时使用）。

## 3. Vosk（Apache-2.0）

- 依赖：`com.alphacephei:vosk-android`
- 用途：离线语音输入；模型文件在首次使用时从 Vosk 官方源下载。

## 4. Shizuku（Apache-2.0）

- 依赖：`dev.rikka.shizuku:api` / `provider`
- 用途：免 root 的 shell 权限通道，由用户自行安装 Shizuku 并授权。

## 5. AndroidX / Jetpack Compose / Hilt / Room / OkHttp / Jsoup / kotlinx

- 通过 Maven 依赖引入，按各自许可证（Apache-2.0 / MIT 等）随构建分发。

## 6. DeepSeek Harness（MIT，思路参考）

- 项目：<https://github.com/deepseek-ai/deepseek-harness>
- 本仓库的工程约定（防御性模式、测试规则等）在写作时参考过该项目文档，
  代码为按 Kotlin/Android 场景重写；未逐字复制其源代码。
- HTML 解析依赖 Jsoup（MIT）：<https://jsoup.org/>

---

若你是权利人并认为本仓库内容侵犯了你的权益，请通过仓库 Issue 联系维护者处理。
