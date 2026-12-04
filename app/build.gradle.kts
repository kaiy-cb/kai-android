import java.util.Properties
import org.gradle.api.tasks.testing.Test

// 构建输出目录：默认 app/build（.gitignore 已排除）。
// **必须放在 android{} 之前**：AGP 在配置期用它定位默认 proguard 文件
// （放后面会出现 "Supplied proguard configuration does not exist"）。
//
// 可选：如果项目放在含中文/空格的路径下，Windows 上 Gradle 测试 worker 可能
// 加载不到测试类（ClassNotFoundException: initializationError）。这时用纯 ASCII
// 目录即可：./gradlew test -PkaiBuildDir=D:/Temp/kai-open-build
val kaiTargetAbi = (
    providers.gradleProperty("kaiAbi").orNull
        ?: System.getenv("KAI_ABI")
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "arm64-v8a"
val kaiBuildDir = (project.findProperty("kaiBuildDir") as String?)?.trim()?.takeIf { it.isNotEmpty() }
if (kaiBuildDir != null) {
    layout.buildDirectory.set(file(kaiBuildDir).resolve("app"))
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// 云同步响应验签公钥（Ed25519，客户端只放公钥）。开源版默认空 = 不做云同步验签；
// 接自建后端时用 -PkaiSyncPubKey=<base64> 或环境变量 KAI_SYNC_PUBKEY 注入。
val syncPubKey = ((project.findProperty("kaiSyncPubKey") as String?) ?: System.getenv("KAI_SYNC_PUBKEY"))
    ?.trim().orEmpty()

// 分发渠道标记（自建分发可注入不同值；开源版默认 oss）。
val kaiChannel = ((project.findProperty("kaiChannel") as String?) ?: System.getenv("KAI_CHANNEL"))
    ?.trim()?.takeUnless { it.isEmpty() } ?: "oss"

// 自建后端根地址（可选）。默认空 = 不连接任何私有服务，
// 账号/会员/云同步/云端环境/插件市场/在线更新全部不可用，App 以 BYOK 单机模式运行。
val kaiServerBase = ((project.findProperty("kaiServerBase") as String?) ?: System.getenv("KAI_SERVER_BASE"))
    ?.trim().orEmpty()

// 正式签名可选：仓库不包含 keystore（.gitignore 已排除 release.keystore / release.properties）。
// 没有这两个文件时 release 产物不签名（assembleRelease 仍可跑通）；要发正式包就自己放文件进去。
val hasReleaseSigning = rootProject.file("release.keystore").exists() &&
    rootProject.file("release.properties").exists()

android {
    namespace = "com.mobileagent"
    compileSdk = 36

    defaultConfig {
        // 保留原包名：代码里的路径安全规则、快捷方式、崩溃解析都按这个包名写死。
        // 自行分发时如要改包名，需要同步替换源码中的 com.KAI.ai 常量（或用构建注入）。
        applicationId = "com.KAI.ai"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // 默认只打包 arm64-v8a 的原生库。
        //
        // 为什么：Vosk 升级到 0.3.75 后 AAR 带 7 个 ABI 的原生库，APK 从 57MB 涨到 86MB，
        // 冷启动从 687ms 变成 20 秒才开始响应；绝大多数设备是 arm64，其余 ABI 是纯废重量。
        // 模拟器调试：加 -PkaiAbi=x86_64。
        // 正式 release 在 taskGraph 中强制 arm64-v8a，避免误发模拟器包。
        ndk {
            abiFilters += listOf(kaiTargetAbi)
        }

        buildConfigField("String", "KAI_SYNC_PUBKEY", "\"$syncPubKey\"")
        buildConfigField("String", "KAI_CHANNEL", "\"$kaiChannel\"")
        buildConfigField("String", "KAI_SERVER_BASE", "\"$kaiServerBase\"")
        // 只在验证「云端内容未就绪」这类稀有失败态时打开（默认 false，构建时用 -PkaiSimulatePromptGate=true）。
        // 用途：门禁横幅/发送拦截的真机验收，不用清用户缓存或登录态。
        val simulatePromptGate = (project.findProperty("kaiSimulatePromptGate") as String?) == "true"
        buildConfigField("Boolean", "SIMULATE_PROMPT_GATE_NOT_READY", simulatePromptGate.toString())
    }

    // H9（2026-11-01）：核心校验 native 化（HMAC / 完整性信号）。
    // 说明：本机 OLLVM NDK 与标准 NDK 包 id 冲突，AGP 无法直接使用；先用标准 NDK 28.2 落地，
    // OLLVM 放到后续手动构建/商业加固阶段（见 DEVLOG）。
    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("release") {
            // 正式签名（可选）：仓库根目录 release.keystore + release.properties（都在 .gitignore）。
            // 仓库不自带签名材料；缺失时下面的 storeFile 为空，release 构建不签名。
            val ks = rootProject.file("release.keystore")
            val props = rootProject.file("release.properties")
            if (ks.exists() && props.exists()) {
                val p = Properties().apply { props.inputStream().use { load(it) } }
                storeFile = ks
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 开发默认目标：可调试（run-as/logcat 全可用）、不混淆、不裁剪资源，
            // 并包含 debug 源集里的调试入口（DebugReceiver）。
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            // 正式包：开启混淆 + 资源压缩（体积更小、更难被改包）。
            // 依赖（Hilt/Room/kotlinx.serialization/Compose）的 keep 规则见 proguard-rules.pro。
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.navigation.compose)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.jsoup)
    implementation(libs.vosk.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Shizuku（免 root 特权通道）：设备装了 Shizuku 并授权后，shell/界面操作走 shell 身份执行——
    // 覆盖「没 root、又不想开无障碍」的用户（上架分发友好度）。没装/没授权时整个通道静默。
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.17")
    // 2026-11-08 反代理验收 #2/#3：JVM 起本地 HTTPS/HTTP 服务验证 TLS pinning 与地址拦截
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}

// Robolectric downloads its Android runtime jars through its own Maven resolver, not repositories{}.
// In this network environment the upstream default is slow/unstable; pin the same public Aliyun
// mirror used by Gradle so unit tests can run reproducibly after a machine reset.
tasks.withType<Test>().configureEach {
    systemProperty(
        "robolectric.dependency.repo.url",
        providers.gradleProperty("kaiMavenMirror").orNull ?: "https://maven.aliyun.com/repository/public",
    )
    systemProperty("robolectric.dependency.repo.id", "aliyun-public")
}

// ---------------------------------------------------------------------------
// 资源类型防呆检查。
//
// 真机事故（2026-10-15 秒闪退）：空会话欢迎页写了
//     Image(painterResource(R.mipmap.ic_launcher))
// 但 R.mipmap.ic_launcher 是 **<adaptive-icon> 自适应图标 XML**，
// Compose 的 painterResource 只认 VectorDrawable / 位图 —— 直接抛
//     IllegalArgumentException: Only VectorDrawables and rasterized asset types are supported
// 而且它发生在首帧合成里，表现为「一打开就闪退」，且**单元测试全绿也照样崩**。
//
// 这类错误纯靠人记不可靠，所以做成构建期检查：让"写错就编译不过"。
// ---------------------------------------------------------------------------
val resourceTypeGuards = tasks.register("resourceTypeGuards") {
    group = "verification"
    description = "拦截 Compose 资源类型误用（自适应图标 / 字符串资源当图片加载等）"
    // 源文件在配置期就读进来，避免 build 目录里的生成文件干扰
    val kotlinSources = fileTree("src") { include("**/*.kt") }
    val sourceDir = layout.projectDirectory.dir("src")
    inputs.dir(sourceDir).withPropertyName("kotlinSources")
    doLast {
        // 只允许图片入口用 painterResource；用别的资源类型加载会运行时崩溃
        val forbidden = listOf(
            Regex("""painterResource\(\s*R\.mipmap\.""") to "R.mipmap.* 是自适应图标/位图，painterResource 不认自适应图标 XML",
            Regex("""painterResource\(\s*R\.string\.""") to "R.string.* 不是图片",
            Regex("""painterResource\(\s*R\.color\.""") to "R.color.* 不是图片",
            Regex("""painterResource\(\s*R\.dimen\.""") to "R.dimen.* 不是图片",
            Regex("""painterResource\(\s*R\.bool\.""") to "R.bool.* 不是图片",
        )
        val problems = ArrayList<String>()
        kotlinSources.files.filter { it.isFile }.forEach { f ->
            val lines = f.readLines()
            lines.forEachIndexed { i, line ->
                val code = line.substringBefore("//")
                forbidden.forEach { (re, why) ->
                    if (re.containsMatchIn(code)) {
                        problems += f.relativeTo(sourceDir.asFile).path + ":" + (i + 1) + "  " + line.trim() + "\n      → " + why
                    }
                }
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "资源类型误用（会运行时崩溃，真机踩过）：\n  " + problems.joinToString("\n  ") +
                    "\n  图片请用 R.drawable 里的 VectorDrawable 或位图；要用 App 图标就自己拼（背景色 + ic_launcher_foreground）。",
            )
        }
        logger.lifecycle("resourceTypeGuards: 通过（没有把非图片资源当图片加载）")
    }
}

tasks.named("preBuild") { dependsOn(resourceTypeGuards) }

// ---------------------------------------------------------------------------
// 打包前清掉 assets 里的工具钩子状态（.mimosa 等）。
//
// 为什么：编辑器/安全钩子会在被编辑过的目录旁写会话状态文件。实测发生过一次——
// `assets/skills/.mimosa/hook-status/*.json` 带着个人路径（D:\...）被写进来，
// 差点随 APK 出厂（ShippedContentAuditTest 抓到的）。这类"别人机器上的状态"
// 一律不该进安装包，所以在**每次构建前**物理删除，而不是只靠人记得清。
// ---------------------------------------------------------------------------
val stripHookStateFromAssets = tasks.register("stripHookStateFromAssets") {
    group = "verification"
    description = "删除 assets 里的 .mimosa 等工具钩子状态目录（不得随 APK 出厂）"
    val assetsDir = layout.projectDirectory.dir("src/main/assets").asFile
    doLast {
        var removed = 0
        assetsDir.walkTopDown()
            .filter { it.isDirectory && it.name == ".mimosa" }
            .forEach { dir ->
                if (dir.deleteRecursively()) {
                    removed++
                    logger.lifecycle("stripHookStateFromAssets: 已删除 ${dir.relativeTo(assetsDir).path}")
                }
            }
        if (removed == 0) logger.lifecycle("stripHookStateFromAssets: 无需清理")
    }
}
tasks.named("preBuild") { dependsOn(stripHookStateFromAssets) }


// 安全护栏：正式 release 只允许 arm64-v8a（模拟器 x86_64 只用于 debug 调试）。
gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { it.name == "assembleRelease" || it.name == "bundleRelease" }
    if (buildingRelease && kaiTargetAbi != "arm64-v8a") {
        throw GradleException(
            "正式 release 只允许 arm64-v8a；当前 kaiAbi=$kaiTargetAbi。模拟器调试请使用 assembleDebug。",
        )
    }
}










