# FAQ

## 为什么装上去没有登录页？

这是设计行为。开源版默认不连接任何后端，启动直接进单机（BYOK）模式。
自行构建时用 `-PkaiServerBase=https://your.host` 注入后端才会出现登录页。
想要带账号/云能力的现成版本，请用官方版：<https://kaibot.top/>

## 为什么模型填了 API Key 还是不能聊？

先检查：

1. 「设置 → 模型与渠道」里当前供应商的 Base URL 与 Key 是否已保存；
2. 点一次「测试连接」看返回的具体错误；
3. 如果用的是 OpenAI 兼容中转，确认 Base URL 以 `/v1` 结尾（或按中转商要求填写）。

## 云端环境 / 会员 / 插件市场为什么用不了？

这些功能依赖作者未开源的私有后端，开源仓库只有客户端。接自己的后端即可启用对应模块；
不接后端时它们是"优雅禁用"状态，不影响本地工具和对话。

**只想开箱即用、不想自己构建和后端联调？** 可以直接使用作者运营的官方版本（含账号、云端提示词/技能包、
云同步、云端环境等在线能力）：<https://kaibot.top/>

## 内置 Linux 起不来？

- 只打包了 arm64-v8a；x86_64 模拟器请加 `-PkaiAbi=x86_64` 自行构建调试包；
- 首次使用需要下载 Ubuntu rootfs（约 30MB），网络不通会失败，设置页可重试；
- PRoot 使用 GPL-2.0 许可，见 `THIRD_PARTY_NOTICES.md`。

## 为什么没有签名/上架材料？

仓库不包含签名材料（keystore）与商店合规材料。自行分发前请：

1. 生成自己的 keystore 并放进仓库根目录（`release.keystore` + `release.properties`）；
2. 替换 `app/src/main/assets/legal/` 下的示例协议文本为你的正式文本；
3. 按目标商店要求补隐私政策链接等材料。

## 构建报 "source file or directory not found" / 测试类加载不到？

项目路径含中文/空格时，Windows 上的 Kotlin 编译 daemon 与测试 worker 可能出问题。
用纯 ASCII 输出目录即可：`./gradlew test -PkaiBuildDir=D:/Temp/kai-build`。

## 能商用吗？

AGPL-3.0 允许商用，但如果你修改后在网络上提供服务，必须按 AGPL-3.0 公开修改后的源码。
具体以 `LICENSE` 原文为准；涉及合规请咨询律师。
