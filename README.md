# xq-assist · 中国象棋助手

Android 象棋辅助 App：本地人机对练、皮卡鱼引擎分析、开局库查询，以及悬浮窗 + 屏幕识别的实战连线分析。

当前版本：`0.2.101`（仅支持 arm64-v8a 设备）

## 下载 APK

1. 打开 [Releases](https://github.com/xiaofeididi/xiangqi/releases)。
2. 选择 `xq-assist 最新测试版` 下载最新测试版；有正式版本时优先下载正式版本。
3. 下载 `app-debug.apk` 并安装。

也可以在 [Actions](https://github.com/xiaofeididi/xiangqi/actions) 中选择最近一次成功的 `Build APK`，从 Artifacts 下载 `xq-assist-debug`。

## 功能

### 本地对练与分析

- 人机对练：可切换执红 / 执黑与 AI 回招，新局、悔棋、局面浏览（前进 / 后退 / 终局）
- 皮卡鱼提示：引擎计算最优着法，棋盘上以绿色连线箭头标出；支持持续分析、换招打破重复局面
- 引擎设置：思考时间（1–60 秒）、搜索深度、候选着法数（MultiPV）
- 棋盘编辑：手动摆子、翻转局面、FEN 导入 / 导出与复制
- 棋谱页：中文记谱列表与着法注释、变招浏览

### 开局库

- 云库查询：访问 chessdb.cn 开局库，按胜率与分数展示推荐着法，可一键执行
- 本地开局库：内置 .obk 开局库，支持在设置页下载、切换与管理多个开局库
- 引擎下载 / 切换：可在设置页下载其他引擎（含 NNUE）并切换，失败时自动回退内置皮卡鱼

### 连线分析（悬浮窗 + 屏幕识别）

- 悬浮窗分析条：前台服务 + Overlay，显示局面、分数与最优解，可拖动
- 屏幕识别：MediaProjection 抓屏，自动定位棋盘并识别棋子生成 FEN；识别管线包括 YOLO（ncnn 原生推理）、模板匹配与线条网格定位，多重校验（将帅存在性、局面合法性）
- 连线会话：持续识别对方走子并实时分析；可选自动走子（需开启无障碍服务）
- 权限检查清单：悬浮窗、无障碍、截屏授权一键检查与跳转设置
- 识别实验室（开发者模式）：识别测试、两点标定、复制最近识别 FEN，方便调试不同棋盘皮肤

## 项目结构

```
android/                     Android 应用（Kotlin）
  app/src/main/java/com/xqassist/
    core/                    局面 / 记谱纯逻辑（FEN、ICCS、中文记谱）
    game/                    对局控制与规则
    engine/                  皮卡鱼 UCCI 封装、云库客户端
    book/                    本地开局库、Zobrist 哈希、云端文件下载
    capture/                 MediaProjection 抓屏
    vision/                  棋盘识别（YOLO / 模板 / 网格定位）
    overlay/                 悬浮窗服务
    connection/              连线会话与无障碍服务
    ui/                      棋盘 / 迷你棋盘自定义 View
  app/src/main/cpp/          ncnn YOLO 推理的 JNI 层
  app/src/main/assets/       引擎二进制与 NNUE、YOLO 模型、棋子贴图、开局库
xq_assist/                   早期 Python 原型（局面 / 记谱 / 引擎）
assets/                      棋盘与棋子皮肤素材
.github/workflows/           GitHub Actions 自动构建与发布
```

构建说明见 [`android/README.md`](android/README.md)。

## 后续规划

- 识别精度与速度优化（更多棋盘皮肤适配、识别样本回归测试）
- 历史记录与复盘
- 核心逻辑单元测试与 CI 校验
- UI 打磨

## 免责声明

本应用仅供象棋学习、研究和个人娱乐使用，不保证识别、分析与自动功能在任何环境下的准确性与可用性。使用者应遵守相关平台、赛事和服务方的规则，因使用本应用产生的任何后果由使用者自行承担。
