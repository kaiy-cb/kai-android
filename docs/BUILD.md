# 构建与测试

## 1. 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | Gradle 与 AGP 需要 |
| Android SDK Platform | 36 | `compileSdk = 36` |
| Android SDK Build-Tools | 最新即可 | AGP 自动选择 |
| NDK | `28.2.13676358` | `app/src/main/cpp` 的 native 校验模块 |
| CMake | `3.22.1` | 同上 |
| Gradle | 8.13（仓库自带 wrapper） | 首次构建自动下载 |

Android SDK / NDK / CMake 建议用 Android Studio 的 SDK Manager 安装，或自行放到任意目录后通过
`ANDROID_HOME`（或仓库根目录 `local.properties` 的 `sdk.dir=`）指定。

```properties
# local.properties（不要提交到 git）
sdk.dir=D:/Your/Android/sdk
```

## 2. Debug 构建

```bash
# Linux / macOS
./gradlew assembleDebug

# Windows
gradlew.bat assembleDebug
```

产物默认在 `app/build/outputs/apk/debug/app-debug.apk`。

### 构建参数

| 参数 | 作用 | 默认 |
|---|---|---|
| `-PkaiAbi=arm64-v8a` / `x86_64` | 目标 ABI（release 强制 arm64） | `arm64-v8a` |
| `-PkaiBuildDir=<目录>` | 构建输出目录（纯 ASCII 路径） | `app/build` |
| `-PkaiServerBase=https://...` | 自建后端地址 | 空（服务端功能禁用） |
| `-PkaiSyncPubKey=<base64>` | 云同步响应验签公钥 | 空 |
| `-PkaiChannel=<name>` | 渠道标记 | `oss` |

示例：

```bash
# 给 MuMu / Android 模拟器（x86_64）打调试包
./gradlew assembleDebug -PkaiAbi=x86_64 -PkaiBuildDir=D:/Temp/kai-build-x86_64

# 接自建后端
./gradlew assembleDebug -PkaiServerBase=https://api.example.com
```

## 3. 测试

```bash
./gradlew testDebugUnitTest
```

- 全部是 JVM 单测（Robolectric + MockWebServer），不需要真机；
- 首次运行 Robolectric 会下载对应 SDK 的 Android 运行时 jar（需要网络）；
- 内网/国内网络可通过 `-PkaiMavenMirror=https://maven.aliyun.com/repository/public` 指定镜像
  （默认已使用阿里云公共镜像）。

### 只看某个测试类

```bash
./gradlew testDebugUnitTest --tests "com.mobileagent.security.KaiEndpointGuardTest"
```

### Windows 常见问题

- **路径含中文/空格**：测试 worker 可能加载不到类，用 `-PkaiBuildDir=D:/Temp/kai-build` 指定纯 ASCII 输出目录；
- **报 "Unable to create parent directories of C:\Users\...\.m2"**：多为旧 Gradle daemon 的权限问题，
  执行 `gradlew --stop` 后重试；
- **daemon 持有文件导致目录删不掉**：先 `gradlew --stop` 再删。

## 4. Release 签名（可选）

仓库**不包含**任何签名材料。要打可安装的正式包：

```bash
keytool -genkeypair -v -keystore release.keystore -alias kai \
  -keyalg RSA -keysize 2048 -validity 10000
```

在仓库根目录创建 `release.properties`（**绝不提交**）：

```properties
storePassword=你的密钥库密码
keyAlias=kai
keyPassword=你的key密码
```

然后：

```bash
./gradlew assembleRelease
```

- 缺少 `release.keystore` / `release.properties` 时 release 产物**不签名**（构建仍会成功）；
- release 强制 `arm64-v8a`，并开启 R8 混淆 + 资源压缩；
- 换签名证书后：`AppIntegrity.EXPECTED_RELEASE_CERT_SHA256` 与
  `IntegrityGuard.OFFICIAL_CERT_SHA256` 按需填入自己的证书 SHA-256。

## 5. Native 编译

`app/src/main/cpp/CMakeLists.txt` 编译 `libkai_guard.so`（HMAC/完整性信号/native 地址校验）。
NDK 与 CMake 由 AGP 自动调用，无需手动执行；`tweetnacl` 源码随仓库提供（public domain）。

## 6. CI 示例（可选）

```yaml
name: android
on: [push, pull_request]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - uses: android-actions/setup-android@v3
      - run: yes | sdkmanager "platforms;android-36" "ndk;28.2.13676358" "cmake;3.22.1"
      - run: ./gradlew testDebugUnitTest assembleDebug
```

> 上传 GitHub 前请确认 `local.properties`、`release.keystore`、`release.properties` 均被 `.gitignore` 排除。

## 7. 常见问题

| 现象 | 处理 |
|---|---|
| `SDK location not found` | 设置 `ANDROID_HOME` 或写 `local.properties` |
| `NDK not configured` / 下载慢 | SDK Manager 手动安装 `28.2.13676358`，或配置代理 |
| 依赖下载慢/失败 | 默认走阿里云公共镜像；可换回官方源 |
| `Source file or directory not found` | 路径含中文导致，改用 `-PkaiBuildDir` 纯 ASCII 目录 |
| Robolectric 首次测试很慢 | 首次下载 Android 运行时 jar，属正常现象 |
| release 构建失败提示签名 | 你没放 `release.keystore`/`release.properties`；不签名可忽略签名配置 |
