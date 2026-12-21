# xq-assist Android

中国象棋辅助 App：悬浮窗 + 屏幕识别 + 皮卡鱼引擎分析 + 开局库（云库 / 本地库）。

当前版本：`0.2.103`（versionCode 103），仅 `arm64-v8a`。

## 功能概览

- 本地人机对练、持续分析、棋盘编辑、FEN 导入 / 导出、棋谱与变招浏览
- 皮卡鱼（Pikafish）UCCI 引擎：思考时间、搜索深度、候选着法数可调；支持下载并切换其他引擎
- 开局库：chessdb.cn 云库查询 + 本地 .obk 开局库下载 / 切换 / 管理
- 连线分析：MediaProjection 抓屏识别棋盘（YOLO / ncnn + 模板匹配 + 网格定位），悬浮窗实时显示分析，可选无障碍自动走子

## 目录

- `app/src/main/java/com/xqassist/core/` 局面 / 记谱纯逻辑（FEN、ICCS、中文记谱）
- `app/src/main/java/com/xqassist/game/` 对局控制与规则
- `app/src/main/java/com/xqassist/engine/` UCCI 引擎封装、引擎安装与持有、云库客户端
- `app/src/main/java/com/xqassist/book/` 本地开局库、Zobrist、云端文件（引擎 / 开局库）下载
- `app/src/main/java/com/xqassist/capture/` MediaProjection 抓屏服务
- `app/src/main/java/com/xqassist/vision/` 棋盘识别：YOLO 检测、模板匹配、线条网格定位、棋子优先读取
- `app/src/main/java/com/xqassist/overlay/` 悬浮窗服务
- `app/src/main/java/com/xqassist/connection/` 连线会话与无障碍服务（LiveLink）
- `app/src/main/java/com/xqassist/ui/` 棋盘 / 迷你棋盘自定义 View
- `app/src/main/cpp/` ncnn YOLO 推理 JNI 层（`yolo_jni.cpp` + 预编译 ncnn）
- `app/src/main/assets/engine/` 内置皮卡鱼二进制与 NNUE 权重
- `app/src/main/assets/yolo/` YOLO 模型（param / bin）
- `app/src/main/assets/books/` 内置开局库
- `app/src/main/jniLibs/arm64-v8a/` 引擎与推理的原生库

## 构建

前置：JDK 17 + Android SDK（platform 34、build-tools 34）+ Gradle 8.5（wrapper 自动下载）。

本地构建：

    cd android
    ./gradlew assembleDebug
    # 产物: app/build/outputs/apk/debug/app-debug.apk

CI 构建（GitHub Actions）：

- `Build APK`：push 或手动触发，产物为 Actions Artifacts 中的 `xq-assist-debug`
- `Release APK`：推送 `v*` 标签或手动触发，自动创建 GitHub Release 并附带 APK 与 SHA-256

Debian/Ubuntu 服务器一次性准备：

    sudo apt update && sudo apt install -y openjdk-17-jdk unzip
    mkdir -p $HOME/Android/Sdk
    cd $HOME/Android && curl -O https://dl.google.com/android/repository/commandlinetools-linux-latest.zip
    unzip commandlinetools-linux-latest.zip -d cmdline-tools
    mv cmdline-tools/cmdline-tools cmdline-tools/latest
    export ANDROID_HOME=$HOME/Android/Sdk
    cmdline-tools/latest/bin/sdkmanager --licenses
    cmdline-tools/latest/bin/sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"

## 说明 / 注意

- 引擎与 YOLO 推理均为 arm64 原生代码，APK 限制 `arm64-v8a`，x86 模拟器无法运行。
- `targetSdk = 28`、`compileSdk = 34`、`minSdk = 26`：targetSdk 压低与引擎进程启动、悬浮窗和无障碍行为兼容有关，升级前需在真机逐项验证权限与前台服务行为。
- 云库走 `http`（chessdb.cn），已在 `network_security_config` 中放行该域名。
- 连线分析需要三项权限：悬浮窗（显示在其他应用上层）、无障碍（自动走子）、截屏授权（MediaProjection）；App 内有权限检查清单引导开启。
- 识别精度依赖目标 App 的棋盘皮肤与画面比例；识别异常时可用开发者模式的「识别实验室」做两点标定，并复制最近识别 FEN 排查。
- 当前发布包为 debug 签名，release 未开启代码混淆。
