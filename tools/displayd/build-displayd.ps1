# 2026-11-01：把 tools/displayd/DisplaydMain.java 编译成 KAI 特权显示守护进程 jar（dex 容器），
# 产物写入 app/src/main/assets/kai-displayd.jar，随 APK 打包；运行时由 KAI 解压到 files，
# 再用 root 复制到 /data/local/tmp 并以 `app_process` 启动。
#
# 为什么用 app_process 特权进程：普通 App 没有 ADD_TRUSTED_DISPLAY，无法建"受信任虚拟屏"，
# 部分游戏（Unity6+Vulkan）会崩、子 Activity 会跳回主屏；shell/root 身份建屏则对所有 App 通用。
#
# 依赖本机环境：
#   JAVA_HOME / ANDROID_HOME（或通过参数传入）
# 用法：
#   powershell -NoProfile -File tools\displayd\build-displayd.ps1
#   或指定参数： -JavaHome <jdk> -AndroidHome <android-sdk>
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
)
$ErrorActionPreference = "Stop"
if (-not $JavaHome) { throw "请设置 JAVA_HOME 或用 -JavaHome 指定 JDK 21" }
if (-not $AndroidHome) { throw "请设置 ANDROID_HOME 或用 -AndroidHome 指定 Android SDK" }
$javac = Join-Path $JavaHome "bin\javac.exe"
$jarTool = Join-Path $JavaHome "bin\jar.exe"
if (-not (Test-Path $javac)) { throw "找不到 javac：$javac（设置 JAVA_HOME）" }

# Android 平台 android.jar（取 platforms 下最高版本）
$platform = Get-ChildItem (Join-Path $AndroidHome "platforms") -Directory |
    Sort-Object Name -Descending | Select-Object -First 1
if (-not $platform) { throw "找不到 Android platforms：$AndroidHome\platforms" }
$androidJar = Join-Path $platform.FullName "android.jar"
if (-not (Test-Path $androidJar)) { throw "找不到 android.jar：$androidJar" }

# d8（取 build-tools 下最高版本）
$bt = Get-ChildItem (Join-Path $AndroidHome "build-tools") -Directory |
    Sort-Object Name -Descending | Select-Object -First 1
if (-not $bt) { throw "找不到 build-tools：$AndroidHome\build-tools" }
$d8 = Join-Path $bt.FullName "d8.bat"
if (-not (Test-Path $d8)) { throw "找不到 d8：$d8" }

$src = Join-Path $PSScriptRoot "DisplaydMain.java"
# 注意：d8（R8）在含中文的路径上会抛 Paths.get 异常（本仓库路径含中文），
# 所以中间产物与输出先落在纯 ASCII 的临时目录，最后再拷回仓库 assets。
$work = Join-Path $env:TEMP "kai-displayd-build"
$classes = Join-Path $work "classes"
$dexDir = Join-Path $work "dex"
Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $classes, $dexDir | Out-Null

Write-Host "[displayd] javac ($($platform.Name))"
& $javac -source 8 -target 8 -encoding UTF-8 -cp $androidJar -d $classes $src
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host "[displayd] d8 ($($bt.Name))"
$classFiles = Get-ChildItem $classes -Recurse -Filter *.class | ForEach-Object { $_.FullName }
# 注意：这里不要用 @classFiles（PowerShell splatting 在调用 .bat 时会把路径拆坏，d8 报 "Error in D:"）。
& $d8 --min-api 26 --output $dexDir $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

$assets = Join-Path $RepoRoot "app\src\main\assets"
New-Item -ItemType Directory -Force -Path $assets | Out-Null
$tmpJar = Join-Path $work "kai-displayd.jar"
& $jarTool --create --file $tmpJar -C $dexDir classes.dex
if ($LASTEXITCODE -ne 0) { throw "jar 打包失败" }
$outJar = Join-Path $assets "kai-displayd.jar"
Copy-Item $tmpJar $outJar -Force
$hash = (Get-FileHash $outJar -Algorithm SHA256).Hash.ToLower()
Write-Host "[displayd] 产物：$outJar ($((Get-Item $outJar).Length) bytes) sha256=$hash"
